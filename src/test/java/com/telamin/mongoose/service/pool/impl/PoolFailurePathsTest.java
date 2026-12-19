// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class PoolFailurePathsTest {
    static class Item extends BasePoolAware {
        int value;
        void release() { getPoolTracker().releaseReference(); }
    }

    @Test
    void failedCreationDoesNotSpendTheOnlyPermit() {
        AtomicInteger calls = new AtomicInteger();
        var pool = new ObjectPoolManager<Item>(() -> switch (calls.incrementAndGet()) {
            case 1 -> throw new IllegalStateException("factory");
            case 2 -> null;
            default -> new Item();
        }, null, 1, 1);
        assertThrows(IllegalStateException.class, pool::acquire);
        assertThrows(NullPointerException.class, pool::tryAcquire);
        Item first = pool.tryAcquire();
        assertNotNull(first);
        assertNull(pool.tryAcquire());
        first.release();
        assertSame(first, pool.tryAcquire());
        first.release();
        assertEquals(3, calls.get());
    }

    @Test
    void twoHoldersDetachOnlyOnce() throws Exception {
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            calls.incrementAndGet();
            return new Item();
        }, null, 2, 1);
        Item other = pool.acquire();
        var start = new CyclicBarrier(2);
        try (var worker = Executors.newSingleThreadExecutor()) {
            for (int round = 1; round <= 1000; round++) {
                Item shared = pool.tryAcquire();
                assertNotNull(shared);
                var tracker = shared.getPoolTracker();
                tracker.acquireReference();
                var task = worker.submit(() -> {
                    start.await(2, TimeUnit.SECONDS);
                    tracker.removeFromPool();
                    return null;
                });
                start.await(2, TimeUnit.SECONDS);
                pool.removeFromPool(shared);
                task.get(2, TimeUnit.SECONDS);
                assertEquals(2 + round, calls.get());
                assertEquals(1, pool.availableCount());
            }
        }
        other.release();
        assertEquals(2, pool.availableCount());
        assertThrows(IllegalStateException.class, () -> pool.removeFromPool(other));
    }

    @Test
    void failedReplacementLeavesOriginalDetachedAndPermitReusable() {
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            if (calls.incrementAndGet() == 2) throw new IllegalArgumentException("replacement");
            return new Item();
        }, null, 1, 1);
        Item original = pool.acquire();
        original.getPoolTracker().removeFromPool();
        original.getPoolTracker().removeFromPool();
        original.release();
        assertEquals(0, pool.availableCount());
        Item next = pool.tryAcquire();
        assertNotNull(next);
        assertNotSame(original, next);
        assertNull(pool.tryAcquire());
        next.release();
    }

    @Test
    void fatalResetRestoresCapacityBeforePropagating() {
        var fatal = new AssertionError("reset");
        var pool = new ObjectPoolManager<>(Item::new, item -> {
            if (item.value != 0) throw fatal;
        }, 1, 1);
        Item dirty = pool.acquire();
        dirty.value = 7;
        assertSame(fatal, assertThrows(AssertionError.class, dirty::release));
        Item replacement = pool.tryAcquire();
        assertNotNull(replacement);
        assertNotSame(dirty, replacement);
        assertNull(pool.tryAcquire());
        replacement.release();
    }

    @Test
    void failedResetRetiresDirtyInstanceAndRestoresCapacity() {
        var pool = new ObjectPoolManager<>(Item::new, item -> {
            if (item.value != 0) throw new IllegalArgumentException("reset");
        }, 1, 1);
        Item dirty = pool.acquire();
        dirty.value = 7;
        dirty.release();
        assertEquals(0, pool.availableCount());
        Item clean = pool.tryAcquire();
        assertNotNull(clean);
        assertNotSame(dirty, clean);
        assertEquals(0, clean.value);
        assertNull(pool.tryAcquire());
        clean.release();
    }
}
