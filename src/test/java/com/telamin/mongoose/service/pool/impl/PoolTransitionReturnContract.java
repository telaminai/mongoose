// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.ObjectPool;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.telamin.mongoose.service.pool.impl.PoolTransitionFork.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class PoolTransitionReturnContract {
    enum Scenario {
        RETURN_WINS, DETACH_WINS, REPLACEMENT_FAILS,
        RELEASE_FOREIGN, RELEASE_FREE, RELEASE_RETURNING, RELEASE_REBORROWED,
        REMOVE_FOREIGN, REMOVE_FREE, REMOVE_RETURNING, REMOVE_REBORROWED,
        CLOSE_BEFORE_RETURN, CLOSE_DURING_RESET
    }

    @ParameterizedTest
    @EnumSource
    void returnAndRemoval(Scenario scenario, @TempDir Path dir) throws Exception {
        run(dir, getClass(), scenario.name());
    }

    public static void main(String[] args) throws Exception {
        Scenario scenario = Scenario.valueOf(args[0]);
        var test = new PoolTransitionReturnContract();
        switch (scenario) {
            case RETURN_WINS -> test.returnWins();
            case DETACH_WINS, REPLACEMENT_FAILS -> test.detachWins(scenario == Scenario.REPLACEMENT_FAILS);
            case CLOSE_BEFORE_RETURN, CLOSE_DURING_RESET -> test.close(scenario == Scenario.CLOSE_DURING_RESET);
            default -> test.raw(scenario);
        }
        System.out.println("Completed " + scenario);
    }

    private final AtomicInteger creations = new AtomicInteger();
    private final AtomicInteger resets = new AtomicInteger();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);
    private final AtomicReference<Item> pauseOnReset = new AtomicReference<>();
    private final AtomicReference<Throwable> callbackFailure = new AtomicReference<>();

    private Item create() {
        creations.incrementAndGet();
        return new Item();
    }

    private void reset(Item item) {
        resets.incrementAndGet();
        if (pauseOnReset.compareAndSet(item, null)) {
            entered.countDown();
            try {
                await(finish);
            } catch (Throwable failure) {
                callbackFailure.set(failure);
                throw failure;
            }
        }
        item.value = 0;
    }

    private void duringReset(Item item, Runnable action) throws Exception {
        pauseOnReset.set(item);
        var worker = start(item.tracker::releaseReference);
        try {
            await(entered);
            assertEquals(0, item.tracker.currentRefCount());
            action.run();
        } finally {
            finish.countDown();
            worker.get(5, SECONDS);
            if (callbackFailure.get() != null) throw new AssertionError(callbackFailure.get());
        }
    }

    // U10: force each winner by stopping it in its first observable side effect.
    private void returnWins() throws Exception {
        var pool = new ObjectPoolManager<>(this::create, this::reset, 1, 1);
        var held = pool.acquire();
        duringReset(held, () -> assertAll(
                () -> assertThrows(IllegalStateException.class, held.tracker::removeFromPool),
                () -> assertEquals(1, creations.get(), "unexpected replacement"),
                () -> assertEquals(0, pool.availableCount())));
        assertEquals(1, resets.get());
        assertEquals(1, pool.availableCount());
        assertSame(held, pool.acquire());
        held.tracker.releaseReference();
        assertEquals(2, resets.get());
    }

    private void detachWins(boolean failReplacement) throws Exception {
        var failure = new IllegalStateException("replacement failed");
        var replacement = new AtomicReference<Item>();
        var pool = new ObjectPoolManager<>(() -> {
            Item item = create();
            if (creations.get() == 2) {
                entered.countDown();
                await(finish);
                if (failReplacement) throw failure;
            }
            replacement.set(item);
            return item;
        }, this::reset, 1, 1);
        var held = pool.acquire();
        held.value = 42;
        var worker = start(() -> {
            try {
                held.tracker.removeFromPool();
            } catch (IllegalStateException reported) {
                if (!failReplacement || reported != failure) throw reported;
            }
        });
        try {
            await(entered);
            held.tracker.releaseReference();
            assertEquals(0, resets.get());
            assertEquals(0, pool.availableCount());
        } finally {
            finish.countDown();
            worker.get(5, SECONDS);
        }
        assertEquals(2, creations.get());
        assertEquals(failReplacement ? 0 : 1, pool.availableCount());
        held.tracker.releaseReference();
        assertAll("permanent detach",
                () -> assertEquals(0, held.tracker.currentRefCount()),
                () -> assertThrows(IllegalStateException.class, held.tracker::acquireReference),
                () -> assertEquals(0, resets.get()),
                () -> assertEquals(42, held.value));
        Item next = pool.acquire(); // after failure this must create using the restored permit
        assertNotSame(held, next);
        assertSame(replacement.get(), next);
        assertEquals(failReplacement ? 3 : 2, creations.get());
        next.tracker.releaseReference();
        assertEquals(1, resets.get());
        assertEquals(1, pool.availableCount());
    }

    // U11: use a different, live pool for the foreign case, not an unbound object.
    private void raw(Scenario scenario) throws Exception {
        var pool = new ObjectPoolManager<>(this::create, this::reset, 1, 1);
        Item local = pool.acquire();
        ObjectPool<Item> owner = pool;
        Item victim = local;
        switch (scenario) {
            case RELEASE_FOREIGN, REMOVE_FOREIGN -> {
                owner = new ObjectPoolManager<>(Item::new, null, 1, 1);
                victim = owner.acquire();
            }
            case RELEASE_FREE, REMOVE_FREE -> local.tracker.releaseReference();
            case RELEASE_REBORROWED, REMOVE_REBORROWED -> {
                local.tracker.releaseReference();
                assertSame(local, pool.acquire());
                local.value = 42;
                local.tracker.acquireReference();
            }
            case RELEASE_RETURNING, REMOVE_RETURNING -> {
                duringReset(local, () -> reject(pool, local, scenario));
                assertEquals(1, resets.get());
                assertEquals(1, pool.availableCount());
                assertSame(local, pool.acquire());
                local.tracker.releaseReference();
                return;
            }
            default -> fail(scenario.name());
        }
        reject(pool, victim, scenario);
        if (owner != pool) {
            assertEquals(0, owner.availableCount());
            victim.tracker.releaseReference();
            assertEquals(1, owner.availableCount());
        }
        if (local.tracker.currentRefCount() == 2) local.tracker.releaseReference();
        if (local.tracker.currentRefCount() == 1) local.tracker.releaseReference();
        assertEquals(1, pool.availableCount());
        assertSame(local, pool.acquire());
        local.tracker.releaseReference();
    }

    private void reject(ObjectPool<Item> pool, Item victim, Scenario scenario) {
        int free = pool.availableCount();
        int count = victim.tracker.currentRefCount();
        int value = victim.value;
        int before = resets.get();
        var callbacks = new AtomicInteger();
        Runnable raw = scenario.name().startsWith("RELEASE_")
                ? () -> pool.release(victim, i -> callbacks.incrementAndGet())
                : () -> pool.removeFromPool(victim);
        for (int attempt = 0; attempt < 2; attempt++) {
            assertAll("raw call " + attempt,
                    () -> assertThrows(IllegalStateException.class, raw::run),
                    () -> assertEquals(0, callbacks.get(), "caller reset"),
                    () -> assertEquals(before, resets.get(), "pool reset"),
                    () -> assertEquals(1, creations.get(), "replacement created"),
                    () -> assertEquals(free, pool.availableCount()),
                    () -> assertEquals(count, victim.tracker.currentRefCount()),
                    () -> assertEquals(value, victim.value));
        }
    }

    // U12: close with both a free item and an outstanding borrow. Keep the new
    // generation live while the old return completes, then check both inventories.
    private void close(boolean during) throws Exception {
        var registry = new GlobalObjectPool();
        var old = registry.getOrCreate(Item.class, this::create, this::reset, 2, 1);
        Item free = old.acquire();
        Item held = old.acquire();
        free.tracker.releaseReference();
        assertEquals(1, old.availableCount());
        var newResets = new AtomicInteger();
        var fresh = new AtomicReference<Item>();
        var onClose = new AtomicInteger();
        Runnable replace = () -> {
            registry.remove(Item.class);
            onClose.set(old.availableCount());
            var replacement = registry.getOrCreate(Item.class, this::create, i -> newResets.incrementAndGet(), 1, 1);
            assertNotSame(old, replacement);
            fresh.set(replacement.acquire());
        };
        if (during) {
            duringReset(held, replace);
        } else {
            replace.run();
            held.tracker.releaseReference();
        }
        var current = registry.getOrCreate(Item.class, this::create, i -> newResets.incrementAndGet(), 1, 1);
        Item live = fresh.get();
        assertNotSame(free, live);
        assertNotSame(held, live);
        assertEquals(3, creations.get());
        assertEquals(1, live.tracker.currentRefCount());
        assertEquals(0, current.availableCount());
        assertEquals(0, newResets.get());
        live.tracker.releaseReference();
        assertSame(live, current.acquire());
        live.tracker.releaseReference();
        assertAll(
                () -> assertEquals(0, onClose.get(), "old free list not drained"),
                () -> assertEquals(0, old.availableCount(), "closed pool accepted a return"),
                () -> assertEquals(2, resets.get()),
                () -> assertEquals(2, newResets.get()),
                () -> assertEquals(1, current.availableCount()));
    }
}
