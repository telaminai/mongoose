// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.impl.PoolLifecycleTest.Item;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Desired safety guarantees. Run explicitly with -Dtest=PoolSafetyContract on the unfixed pool. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PoolSafetyContract {
    @Test
    void aDuplicateFreeListEntryCannotHandOutALiveBorrow() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 2, 1);
        var first = pool.acquire();
        // A test-only fault: emulate a second free-list entry independently of raw-release guards.
        var lists = ObjectPoolManager.class.getDeclaredField("freePartitions");
        lists.setAccessible(true);
        @SuppressWarnings("unchecked")
        var partitions = (java.util.Queue<Item>[]) lists.get(pool);
        assertTrue(partitions[0].offer(first));
        var second = pool.acquire();
        assertNotSame(first, second);
        assertEquals(1, first.getPoolTracker().currentRefCount());
        first.getPoolTracker().releaseReference();
        second.getPoolTracker().releaseReference();
        assertEquals(2, pool.availableCount());
    }

    @Test
    void aSuccessfulRetainExcludesReturnUntilItsOwnRelease() throws Exception {
        // Race the real operations. Never reborrow until both calls have completed.
        var pool = new ObjectPoolManager<>(Item::new, null, 1, 1);
        var barrier = new java.util.concurrent.Phaser(2);
        var target = new AtomicReference<PoolTracker<Item>>();
        int rounds = 100_000;
        var worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        try {
            var release = worker.submit(() -> {
                try {
                    for (int round = 0; round < rounds; round++) {
                        if (barrier.arriveAndAwaitAdvance() < 0) return;
                        target.get().releaseReference();
                        if (barrier.arriveAndAwaitAdvance() < 0) return;
                    }
                } catch (Throwable t) {
                    barrier.forceTermination();
                    throw t;
                }
            });
            for (int round = 0; round < rounds; round++) {
                var tracker = pool.acquire().getPoolTracker();
                target.set(tracker);
                if (barrier.arriveAndAwaitAdvance() < 0) break;
                boolean retained;
                try {
                    tracker.acquireReference();
                    retained = true;
                } catch (IllegalStateException alreadyReturned) {
                    retained = false;
                }
                if (barrier.arriveAndAwaitAdvance() < 0) break;
                if (retained) {
                    assertEquals(0, pool.availableCount(), "retained object is also on the free list");
                    assertEquals(1, tracker.currentRefCount());
                    tracker.releaseReference();
                }
                assertEquals(0, tracker.currentRefCount());
                assertEquals(1, pool.availableCount());
            }
            release.get(2, TimeUnit.SECONDS);
        } finally {
            barrier.forceTermination();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void singletonCannotBeBoundByTwoPoolsAtOnce() throws Exception {
        var singleton = new Item();
        var rendezvous = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());
        try {
            var a = workers.submit(() -> bind(rendezvous, singleton));
            var b = workers.submit(() -> bind(rendezvous, singleton));
            var left = a.get(3, TimeUnit.SECONDS);
            var right = b.get(3, TimeUnit.SECONDS);
            assertNotEquals(left == null, right == null, "exactly one pool must reject the alias");
            assertEquals(1, singleton.getPoolTracker().currentRefCount());
            singleton.getPoolTracker().releaseReference();
            assertEquals(1, (left != null ? left : right).availableCount());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    private static ObjectPool<Item> bind(CyclicBarrier start, Item singleton) throws Exception {
        var pool = new ObjectPoolManager<>(() -> singleton, null, 1, 1);
        start.await(2, TimeUnit.SECONDS);
        try {
            assertSame(singleton, pool.acquire());
            return pool;
        } catch (IllegalStateException rejected) {
            return null;
        }
    }

    @Test
    void aliasFromFactoryCannotResetAnotherHoldersCount() {
        var item = new Item();
        var pool = new ObjectPoolManager<>(() -> item, null, 2, 1);
        var first = pool.acquire();
        first.getPoolTracker().acquireReference();
        assertAll(
                () -> assertThrows(IllegalStateException.class, pool::acquire),
                () -> assertEquals(2, first.getPoolTracker().currentRefCount()));
    }

    @Test
    void throwingResetRetiresInsteadOfRecyclingDirtyContents() {
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, item -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("reset failed");
        }, 1, 1);
        var dirty = pool.acquire();
        dirty.value = 42;
        dirty.getPoolTracker().releaseReference();
        assertEquals(1, calls.get());
        assertEquals(0, pool.availableCount(), "dirty slot re-enqueued");
        var next = pool.acquire();
        assertNotSame(dirty, next);
        assertEquals(0, next.value);
        next.getPoolTracker().releaseReference();
        assertEquals(1, pool.availableCount());
    }

    @Test
    void fatalResetIsPropagatedAfterCleanup() {
        var fatal = new VirtualMachineError("synthetic reset failure") {};
        var pool = new ObjectPoolManager<>(Item::new, item -> { throw fatal; }, 1, 1);
        var item = pool.acquire();
        assertAll(
                () -> assertSame(fatal, assertThrows(VirtualMachineError.class,
                        item.getPoolTracker()::releaseReference)),
                () -> assertEquals(0, pool.availableCount()));
    }

    @Test
    void rawReturnCannotRunACallerSuppliedResetOrEnqueue() {
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, null, 1, 1);
        var held = pool.acquire();
        assertAll(
                () -> assertThrows(IllegalStateException.class,
                        () -> pool.release(held, item -> resets.incrementAndGet())),
                () -> assertEquals(0, resets.get()),
                () -> assertEquals(0, pool.availableCount()),
                () -> assertEquals(1, held.getPoolTracker().currentRefCount()));
    }

    @Test
    void foreignObjectCannotBeAddedOrReplaced() {
        var creations = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            creations.incrementAndGet();
            return new Item();
        }, null, 1, 1);
        var foreign = new Item();
        assertAll(
                () -> assertThrows(IllegalStateException.class, () -> pool.release(foreign, null)),
                () -> assertThrows(IllegalStateException.class, () -> pool.removeFromPool(foreign)),
                () -> assertEquals(0, creations.get()),
                () -> assertEquals(0, pool.availableCount()));
    }

    @Test
    void rawReturnIsRejectedEvenDuringReset() {
        var ref = new AtomicReference<ObjectPool<Item>>();
        var rejection = new AtomicReference<IllegalStateException>();
        var pool = new ObjectPoolManager<>(Item::new, item -> {
            try {
                ref.get().release(item, null);
            } catch (IllegalStateException expected) {
                rejection.set(expected);
            }
        }, 1, 1);
        ref.set(pool);
        pool.acquire().getPoolTracker().releaseReference();
        // Assertions outside reset: baseline reset failures are swallowed.
        assertNotNull(rejection.get());
        assertEquals(1, pool.availableCount());
    }

    @Test
    void repeatedDetachDoesNotCreateASurplusReplacement() {
        var pool = new ObjectPoolManager<>(Item::new, null, 1, 1);
        var tracker = pool.acquire().getPoolTracker();
        tracker.removeFromPool();
        assertEquals(1, pool.availableCount());
        assertAll(
                () -> assertThrows(IllegalStateException.class, tracker::removeFromPool),
                () -> assertEquals(1, pool.availableCount()));
    }

    @Test
    void sharedBorrowCannotBeDetached() {
        var pool = new ObjectPoolManager<>(Item::new, null, 1, 1);
        var tracker = pool.acquire().getPoolTracker();
        tracker.acquireReference();
        assertThrows(IllegalStateException.class, tracker::removeFromPool);
        assertEquals(0, pool.availableCount());
        assertEquals(2, tracker.currentRefCount());
        tracker.releaseReference();
        tracker.releaseReference();
        assertEquals(1, pool.availableCount());
    }

    @Test
    void returnsToRemovedPoolAreRetired() {
        var registry = new GlobalObjectPool();
        var old = registry.getOrCreate(Item.class, Item::new, null, 1, 1);
        var held = old.acquire();
        registry.remove(Item.class);
        var replacement = registry.getOrCreate(Item.class, Item::new, null, 1, 1);
        assertNotSame(old, replacement);
        held.getPoolTracker().releaseReference();
        assertEquals(0, replacement.availableCount());
        assertEquals(0, old.availableCount());
    }

    @Test
    @org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES)
    void strictRegistrationRejectsConflictingCapacity() {
        var key = "mongoose.pool.strictRegistration";
        var before = System.setProperty(key, "true");
        try {
            var registry = new GlobalObjectPool();
            var pool = registry.getOrCreate(Item.class, Item::new, null, 1, 1);
            assertSame(pool, registry.getOrCreate(Item.class, () -> new Item(), null, 1, 1));
            assertThrows(IllegalStateException.class,
                    () -> registry.getOrCreate(Item.class, Item::new, null, 2, 1));
        } finally {
            if (before == null) System.clearProperty(key);
            else System.setProperty(key, before);
        }
    }
}
