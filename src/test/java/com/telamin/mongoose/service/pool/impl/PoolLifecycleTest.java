// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.PoolAware;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class PoolLifecycleTest {
    static final class Item implements PoolAware {
        private final PoolTracker<Item> tracker = new PoolTracker<>();
        int value;

        @Override
        public PoolTracker<Item> getPoolTracker() {
            return tracker;
        }
    }

    @Test
    void legacyCallsDistinguishFreeFromReborrowButCannotIdentifyTheCaller() {
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, i -> resets.incrementAndGet(), 1, 1);
        Item first = pool.acquire();
        var oldHandle = first.getPoolTracker();
        oldHandle.releaseReference();
        assertThrows(IllegalStateException.class, oldHandle::acquireReference);
        oldHandle.releaseReference();
        assertEquals(1, resets.get());
        assertEquals(1, pool.availableCount());

        Item next = pool.acquire();
        assertSame(first, next);
        oldHandle.returnToPool();
        assertEquals(1, next.getPoolTracker().currentRefCount());
        oldHandle.acquireReference(); // no stamp: this belongs to the current borrow
        assertEquals(2, next.getPoolTracker().currentRefCount());
        oldHandle.releaseReference();
        assertEquals(0, pool.availableCount());
        next.getPoolTracker().releaseReference();
        assertEquals(2, resets.get());
    }

    @Test
    void twoOwnersReleaseConcurrentlyAndOnlyOneResetPublishesTheItem() throws Exception {
        var inReset = new CountDownLatch(1);
        var finishReset = new CountDownLatch(1);
        var start = new CountDownLatch(1);
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, i -> {
            resets.incrementAndGet();
            inReset.countDown();
            await(finishReset);
            i.value = 0;
        }, 1, 1);
        Item item = pool.acquire();
        item.value = 42;
        var tracker = item.getPoolTracker();
        tracker.acquireReference();
        Runnable release = () -> {
            await(start);
            tracker.releaseReference();
        };
        var workers = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());
        try {
            var first = workers.submit(release);
            var second = workers.submit(release);
            start.countDown();
            assertTrue(inReset.await(2, TimeUnit.SECONDS));
            assertEquals(0, pool.availableCount(), "reset has not completed");
            assertEquals(42, item.value);
            assertThrows(IllegalStateException.class, tracker::acquireReference);
            finishReset.countDown();
            first.get(2, TimeUnit.SECONDS);
            second.get(2, TimeUnit.SECONDS);
            assertEquals(1, resets.get());
            assertEquals(1, pool.availableCount());
            Item next = pool.acquire();
            assertEquals(0, next.value);
            next.getPoolTracker().releaseReference();
        } finally {
            finishReset.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void blockedBorrowResumesOnlyAfterFinalRelease() throws Exception {
        var started = new CountDownLatch(1);
        ObjectPool<Item> pool = new ObjectPoolManager<>(Item::new, null, 1, 1);
        Item held = pool.acquire();
        var worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        try {
            var waiting = worker.submit(() -> {
                started.countDown();
                return pool.acquire();
            });
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                assertThrows(java.util.concurrent.TimeoutException.class, () -> waiting.get(50, TimeUnit.MILLISECONDS));
            } finally {
                held.getPoolTracker().releaseReference();
            }
            Item next = waiting.get(2, TimeUnit.SECONDS);
            assertSame(held, next);
            next.getPoolTracker().releaseReference();
            assertEquals(1, pool.availableCount());
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(4, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
