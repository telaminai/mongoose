// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.impl.PoolLifecycleTest.Item;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.invoke.MethodHandle;
import java.lang.management.ManagementFactory;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

import static com.telamin.mongoose.service.pool.impl.PoolAcquisitionSupport.*;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

class PoolAcquisitionContract {
    @ParameterizedTest
    @ValueSource(strings = {"coldAndSaturated", "prefillRace", "replenishRetired", "zeroDeadline",
            "finiteDeadline", "interruptAtDeadline", "interruptDuringWait", "timedHandoff",
            "legacyWaiters", "legacyDiagnostic", "warmedProbes"})
    void acquisition(String scenario) throws Exception {
        run(PoolAcquisitionContract.class, scenario, true);
    }

    private static ObjectPool<Item> lazy(AtomicInteger calls) {
        return new ObjectPoolManager<>(() -> {
            calls.incrementAndGet();
            return new Item();
        }, null, 1, 1);
    }

    static void coldAndSaturated() throws Throwable {
        var probe = required(ObjectPool.class, "tryAcquire");
        var create = required(ObjectPool.class, "tryAcquireOrCreate");
        var calls = new AtomicInteger();
        var pool = lazy(calls);
        for (int i = 0; i < 1_000; i++) assertNull(probe.invoke(pool));
        assertEquals(0, calls.get(), "probe-only callers cannot prime a cold pool");
        Item held = (Item) create.invoke(pool);
        assertNotNull(held);
        assertEquals(1, calls.get());
        for (int i = 0; i < 1_000; i++) assertNull(probe.invoke(pool));
        assertNull(create.invoke(pool));
        assertEquals(1, calls.get());
        held.getPoolTracker().releaseReference();
        assertSame(held, probe.invoke(pool));
        assertEquals(1, held.getPoolTracker().currentRefCount());
        held.getPoolTracker().releaseReference();
        assertEquals(1, pool.availableCount());
    }

    // Hold the factory in flight: a probe must not wait for creation or create on its own.
    static void prefillRace() throws Throwable {
        var probe = required(ObjectPool.class, "tryAcquire");
        var prefill = required(ObjectPool.class, "prefill", int.class);
        var creating = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            calls.incrementAndGet();
            creating.countDown();
            try {
                if (!proceed.await(3, SECONDS)) throw new AssertionError("probe blocked by creation");
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            return new Item();
        }, null, 8, 4);
        var filling = new FutureTask<>(() -> {
            try {
                return (int) prefill.invoke(pool, 8);
            } catch (Throwable failure) {
                throw new AssertionError(failure);
            }
        });
        Thread.startVirtualThread(filling);
        try {
            if (!creating.await(2, SECONDS)) fail("factory not entered, prefilled " + filling.get(1, SECONDS));
            assertNull(probe.invoke(pool));
            assertEquals(1, calls.get());
        } finally {
            proceed.countDown();
        }
        var borrowed = new HashSet<Item>();
        for (int i = 0; i < 500; i++) {
            var hit = (Item) probe.invoke(pool);
            if (hit != null) assertTrue(borrowed.add(hit), "duplicate hand-out");
        }
        assertEquals(8, filling.get(3, SECONDS));
        while (borrowed.size() < 8) {
            var hit = (Item) probe.invoke(pool);
            assertNotNull(hit, "probe missed a free partition");
            assertTrue(borrowed.add(hit));
        }
        assertNull(probe.invoke(pool));
        assertEquals(8, calls.get());
        borrowed.forEach(i -> i.getPoolTracker().releaseReference());
        assertEquals(8, pool.availableCount());
    }

    static void replenishRetired() throws Throwable {
        var probe = required(ObjectPool.class, "tryAcquire");
        var replenish = required(ObjectPool.class, "replenish");
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            calls.incrementAndGet();
            return new Item();
        }, item -> {
            if (item.value != 0) throw new IllegalStateException("reset failed");
        }, 1, 1);
        var first = pool.acquire();
        first.value = 1;
        first.getPoolTracker().releaseReference();
        assertNull(probe.invoke(pool));
        assertEquals(1, calls.get(), "no synchronous replacement");
        assertEquals(1, (int) replenish.invoke(pool));
        assertEquals(2, calls.get());
        var clean = (Item) probe.invoke(pool);
        assertNotNull(clean);
        assertNotSame(first, clean);
        assertNull(probe.invoke(pool));
        clean.getPoolTracker().releaseReference();
        assertEquals(1, pool.availableCount());
    }

    private static MethodHandle timed() {
        return required(ObjectPool.class, "acquire", long.class, TimeUnit.class);
    }

    private static void exhausted(MethodHandle acquire, ObjectPool<Item> pool, long ms, boolean interrupted) {
        var failure = assertThrows(Exception.class, () -> { acquire.invoke(pool, ms, MILLISECONDS); });
        assertEquals("PoolExhaustedException", failure.getClass().getSimpleName(), failure::toString);
        assertEquals(interrupted, Thread.currentThread().isInterrupted(), "interrupt status");
    }

    static void zeroDeadline() throws Throwable {
        var acquire = timed();
        var calls = new AtomicInteger();
        var pool = lazy(calls);
        assertThrows(IllegalArgumentException.class, () -> { acquire.invoke(pool, -1L, MILLISECONDS); });
        exhausted(acquire, pool, 0, false);
        assertEquals(0, calls.get());
        var held = pool.acquire();
        exhausted(acquire, pool, 0, false);
        held.getPoolTracker().releaseReference();
        assertSame(held, acquire.invoke(pool, 0L, NANOSECONDS));
        held.getPoolTracker().releaseReference();
        assertEquals(1, calls.get());
        assertEquals(1, pool.availableCount());
    }

    static void finiteDeadline() throws Exception {
        var acquire = timed();
        var calls = new AtomicInteger();
        var pool = lazy(calls);
        long start = System.nanoTime();
        exhausted(acquire, pool, 40, false);
        long elapsed = System.nanoTime() - start;
        assertTrue(elapsed >= MILLISECONDS.toNanos(40), "premature timeout");
        assertTrue(elapsed < SECONDS.toNanos(2), "deadline ignored");
        assertEquals(0, calls.get(), "unused capacity must not trigger creation");
        assertEquals(0, counter(pool, "waiters"));
    }

    static void interruptAtDeadline() throws Exception {
        var acquire = timed();
        var pool = lazy(new AtomicInteger());
        var held = pool.acquire();
        Thread.currentThread().interrupt();
        try {
            exhausted(acquire, pool, 0, true);
        } finally {
            Thread.interrupted();
            held.getPoolTracker().releaseReference();
        }
        assertEquals(1, pool.availableCount());
        assertEquals(0, counter(pool, "waiters"));
    }

    static void interruptDuringWait() throws Throwable {
        var acquire = timed();
        var pool = lazy(new AtomicInteger());
        var held = pool.acquire();
        assertEquals(0, counter(pool, "waiters"));
        var blocked = new FutureTask<>(() -> {
            exhausted(acquire, pool, 30_000, true);
            return true;
        });
        var waiter = Thread.ofPlatform().daemon().start(blocked);
        try {
            awaitWaiter(pool, blocked);
            waiter.interrupt();
            assertTrue(blocked.get(2, SECONDS));
            assertEquals(0, counter(pool, "waiters"));
        } finally {
            held.getPoolTracker().releaseReference();
        }
        assertSame(held, acquire.invoke(pool, 0L, MILLISECONDS));
        held.getPoolTracker().releaseReference();
        assertEquals(1, pool.availableCount());
    }

    static void timedHandoff() throws Throwable {
        handoff(lazy(new AtomicInteger()), timed(), false);
    }

    static void legacyWaiters() throws Exception {
        handoff(lazy(new AtomicInteger()), null, false);
    }

    static void legacyDiagnostic() throws Throwable {
        var pool = PoolRegistrationContract.named(new GlobalObjectPool(), "wait", 1, true, 500);
        handoff(pool, null, true);
    }

    private static void handoff(ObjectPool<Item> pool, MethodHandle timed, boolean diagnostic) throws Exception {
        var held = pool.acquire();
        assertEquals(0, counter(pool, "waiters"));
        var logs = records(Level.INFO);
        var blocked = new FutureTask<>(() -> {
            if (timed == null) return pool.acquire();
            try {
                return (Item) timed.invoke(pool, 5L, SECONDS);
            } catch (Throwable failure) {
                throw new AssertionError(failure);
            }
        });
        Thread.ofPlatform().daemon().start(blocked);
        try {
            awaitWaiter(pool, blocked);
            if (diagnostic) {
                long start = System.nanoTime();
                while (logs.get() == 0 && System.nanoTime() - start < SECONDS.toNanos(2)) {
                    MILLISECONDS.sleep(2);
                }
                assertEquals(1, logs.get(), "one wait diagnostic");
                MILLISECONDS.sleep(50); // shorter than the configured rate limit
                assertEquals(1, logs.get());
            }
            assertEquals(1, counter(pool, "waiters"));
            assertFalse(blocked.isDone());
        } finally {
            held.getPoolTracker().releaseReference();
        }
        var next = blocked.get(2, SECONDS);
        assertSame(held, next);
        assertEquals(0, counter(pool, "waiters"));
        next.getPoolTracker().releaseReference();
        assertEquals(1, pool.availableCount());
    }

    private static void awaitWaiter(ObjectPool<Item> pool, FutureTask<?> blocked) throws Exception {
        long start = System.nanoTime();
        while (counter(pool, "waiters") == 0 && System.nanoTime() - start < SECONDS.toNanos(2)) {
            if (blocked.isDone()) fail("unexpected completion: " + blocked.get(1, SECONDS));
            MILLISECONDS.sleep(1);
        }
        assertEquals(1, counter(pool, "waiters"));
    }

    // U13 allocation smoke check, not a substitute for pinned performance qualification.
    static void warmedProbes() throws Throwable {
        var items = new Item[4096];
        ObjectPool<Item> pool = new ObjectPoolManager<>(Item::new, null, items.length, 1);
        assertEquals(items.length, pool.prefill(items.length));
        var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        assertNotNull(bean);
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        for (int round = 0; round < 64; round++) {
            long start = bean.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < items.length; i++) items[i] = pool.tryAcquire();
            for (int i = 0; i < items.length; i++) {
                if (pool.tryAcquire() != null) fail("hit while saturated");
            }
            long end = bean.getCurrentThreadAllocatedBytes();
            assertTrue(start >= 0);
            if (round >= 60) assertEquals(0, end - start, "warmed probe allocation");
            for (var item : items) {
                assertNotNull(item);
                item.getPoolTracker().releaseReference();
            }
        }
        assertEquals(items.length, pool.availableCount());
    }
}
