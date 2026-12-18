// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.ObjectPool;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.telamin.mongoose.service.pool.impl.PoolTransitionFork.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class PoolTransitionBindingContract {
    enum Scenario { SINGLETON, SAME_ITEM, SHARED_TRACKER, DUPLICATE, RETIRED, RETURNING, DIRTY_RESET, FATAL_RESET }

    @ParameterizedTest
    @EnumSource
    void bindingAndInventory(Scenario scenario, @TempDir Path dir) throws Exception {
        run(dir, getClass(), scenario.name());
    }

    public static void main(String[] args) throws Exception {
        Scenario scenario = Scenario.valueOf(args[0]);
        switch (scenario) {
            case SINGLETON -> singleton();
            case SAME_ITEM, SHARED_TRACKER -> alias(scenario == Scenario.SAME_ITEM);
            case DUPLICATE, RETIRED -> badEntry(scenario == Scenario.RETIRED);
            case RETURNING -> PoolTransitionTest.reentrant(true);
            case DIRTY_RESET, FATAL_RESET -> failedReset(scenario == Scenario.FATAL_RESET);
        }
        System.out.println("Completed " + scenario);
    }

    // U1: both pools have reserved a slot before either factory delivers the singleton.
    private static void singleton() throws Exception {
        Item shared = new Item();
        var ready = new CountDownLatch(2);
        class Contender {
            final AtomicInteger calls = new AtomicInteger();
            final AtomicReference<Item> reset = new AtomicReference<>();
            final ObjectPool<Item> pool = new ObjectPoolManager<>(() -> {
                if (calls.incrementAndGet() != 1) return new Item();
                ready.countDown();
                await(ready);
                return shared;
            }, reset::set, 1, 1);
            boolean won;

            void bind() {
                try {
                    assertSame(shared, pool.acquire());
                    won = true;
                } catch (IllegalStateException alias) {
                    assertEquals(1, calls.get());
                }
            }
        }
        var a = new Contender();
        var b = new Contender();
        var worker = start(a::bind);
        try {
            b.bind();
        } finally {
            worker.get(5, SECONDS);
        }
        assertNotEquals(a.won, b.won, "exactly one successful binding");
        var winner = a.won ? a : b;
        var loser = a.won ? b : a;
        assertEquals(1, shared.tracker.currentRefCount());
        assertEquals(0, loser.pool.availableCount());
        Item retry = loser.pool.acquire();
        assertNotSame(shared, retry);
        assertEquals(2, loser.calls.get());
        shared.tracker.releaseReference();
        assertSame(shared, winner.reset.get());
        assertNull(loser.reset.get());
        assertEquals(1, winner.pool.availableCount());
        assertEquals(0, loser.pool.availableCount());
        retry.tracker.releaseReference();
        assertSame(retry, loser.reset.get());
        assertEquals(1, loser.pool.availableCount());
    }

    private static void alias(boolean sameItem) {
        var calls = new AtomicInteger();
        var reset = new AtomicReference<Item>();
        var first = new Item();
        var pool = new ObjectPoolManager<>(() -> switch (calls.incrementAndGet()) {
            case 1 -> first;
            case 2 -> sameItem ? first : new Item(first.tracker);
            default -> new Item();
        }, reset::set, 2, 1);
        assertSame(first, pool.acquire());
        first.tracker.acquireReference();
        assertAll(
                () -> assertThrows(IllegalStateException.class, pool::acquire),
                () -> assertEquals(2, first.tracker.currentRefCount()),
                () -> assertNull(reset.get()),
                () -> assertEquals(0, pool.availableCount()));
        Item retry = pool.acquire(); // permit rolled back while the first item is still held
        assertEquals(3, calls.get());
        assertNotSame(first.tracker, retry.tracker);
        first.tracker.releaseReference();
        assertNull(reset.get());
        first.tracker.releaseReference();
        assertSame(first, reset.get());
        retry.tracker.releaseReference();
        assertEquals(2, pool.availableCount());
    }

    // U2: inject a real duplicate or a retired identity directly, independently of raw return.
    private static void badEntry(boolean retired) throws Exception {
        var calls = new AtomicInteger();
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            calls.incrementAndGet();
            return new Item();
        }, item -> {
            if (resets.incrementAndGet() == 1 && retired) throw new IllegalStateException("reset");
        }, 2, 1);
        Queue<Item> queue = freeList(pool);
        Item bad = pool.acquire();
        Item good = pool.acquire();
        bad.tracker.releaseReference();
        assertEquals(1, resets.get());
        // Isolate the probe from the separate reset/enqueue defect on older pools.
        if (retired && !queue.isEmpty()) assertSame(bad, queue.poll());
        assertTrue(queue.offer(bad));
        if (!retired) {
            assertEquals(2, queue.size());
            assertSame(bad, pool.acquire());
            bad.tracker.acquireReference();
        }
        good.tracker.releaseReference();
        assertEquals(2, queue.size());
        Item next = pool.acquire();
        assertAll("discard invalid head without reactivating it",
                () -> assertNotSame(bad, next),
                () -> assertEquals(retired ? 0 : 2, bad.tracker.currentRefCount()));
        // Retirement, unlike a duplicate, leaves room for a fresh creation.
        boolean created = next != good;
        if (created) {
            assertTrue(retired, "creation beyond capacity");
            assertSame(good, pool.acquire());
        }
        assertEquals(created ? 3 : 2, calls.get());
        assertEquals(1, PoolAcquisitionSupport.counter(pool, "invariantFaults"));
        assertEquals(0, pool.availableCount());
        if (created) good.tracker.releaseReference();
        if (!retired) {
            bad.tracker.releaseReference();
            bad.tracker.releaseReference();
        }
        next.tracker.releaseReference();
        assertEquals(retired && !created ? 1 : 2, pool.availableCount());
    }

    // U9: a throwing reset changes the payload first. Check recovery even on a fatal error.
    private static void failedReset(boolean fatal) {
        var calls = new AtomicInteger();
        var resets = new AtomicInteger();
        var error = new VirtualMachineError("reset") {};
        var pool = new ObjectPoolManager<>(() -> {
            calls.incrementAndGet();
            return new Item();
        }, item -> {
            if (resets.incrementAndGet() == 1) {
                item.value = -1;
                if (fatal) throw error;
                throw new IllegalStateException("reset");
            }
        }, 1, 1);
        Item dirty = pool.acquire();
        VirtualMachineError observed = null;
        try {
            dirty.tracker.releaseReference();
        } catch (VirtualMachineError thrown) {
            observed = thrown;
        }
        int freeAfterFailure = pool.availableCount();
        dirty.tracker.releaseReference();
        assertEquals(1, resets.get());
        assertEquals(0, dirty.tracker.currentRefCount());
        assertThrows(IllegalStateException.class, dirty.tracker::acquireReference);
        Item clean = pool.acquire();
        var propagated = observed;
        assertAll(
                () -> assertSame(fatal ? error : null, propagated, "fatal reset propagation"),
                () -> assertEquals(0, freeAfterFailure, "retired item enqueued"),
                () -> assertNotSame(dirty, clean),
                () -> assertEquals(0, clean.value),
                () -> assertEquals(2, calls.get()));
        clean.tracker.releaseReference();
        assertSame(clean, pool.acquire());
        clean.tracker.releaseReference();
        assertEquals(2, calls.get());
        assertEquals(3, resets.get());
        assertEquals(1, pool.availableCount());
    }
}
