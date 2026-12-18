// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.ObjectPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.telamin.mongoose.service.pool.impl.PoolTransitionFork.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class PoolTransitionTest {
    @Test
    void legacyRetainAcrossThreadsIsUncheckedOnlyAfterReborrow(@TempDir Path dir) throws Exception {
        run(dir, getClass(), "legacy");
    }

    @Test
    void resetCanBorrowOnlyTheOtherPrimedItem(@TempDir Path dir) throws Exception {
        run(dir, getClass(), "reentrant");
    }

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "legacy" -> legacy();
            case "reentrant" -> reentrant(false);
            default -> fail(args[0]);
        }
        System.out.println("Completed " + args[0]);
    }

    // U6: the same handle on the same worker crosses both sides of the reuse boundary.
    private static void legacy() throws Exception {
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, i -> resets.incrementAndGet(), 1, 1);
        Item first = pool.acquire();
        var handle = first.tracker;
        handle.releaseReference();
        var refused = new CountDownLatch(1);
        var reborrowed = new CountDownLatch(1);
        var worker = start(() -> {
            assertThrows(IllegalStateException.class, handle::acquireReference);
            refused.countDown();
            await(reborrowed);
            handle.acquireReference();
        });
        try {
            await(refused);
            assertEquals(0, handle.currentRefCount());
            assertEquals(1, pool.availableCount());
            assertSame(first, pool.acquire());
        } finally {
            reborrowed.countDown();
            worker.get(5, SECONDS);
        }
        assertEquals(2, first.tracker.currentRefCount());
        handle.releaseReference();
        assertEquals(0, pool.availableCount());
        assertEquals(1, resets.get());
        first.tracker.releaseReference();
        assertEquals(2, resets.get());
        assertEquals(1, pool.availableCount());
    }

    // U8: acquire is safe here because a different item is already free. Never assert
    // inside reset: a failing callback may be swallowed by the pool.
    static void reentrant(boolean injectAlias) throws Exception {
        var calls = new AtomicInteger();
        var resets = new AtomicInteger();
        var target = new AtomicReference<Item>();
        var nested = new AtomicReference<Item>();
        var ref = new AtomicReference<ObjectPool<Item>>();
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var callback = new FutureTask<Void>(() -> {
            try {
                nested.set(ref.get().acquire());
            } finally {
                entered.countDown();
            }
            await(finish);
        }, null);
        var pool = new ObjectPoolManager<>(() -> {
            calls.incrementAndGet();
            return new Item();
        }, item -> {
            if (target.get() == item && resets.incrementAndGet() == 1) {
                callback.run(); // same thread, capture callback failures for the test
            }
            item.value = 0;
        }, 2, 1);
        ref.set(pool);
        Item returning = pool.acquire();
        Item spare = pool.acquire();
        // The contract variant puts a stale entry ahead of the valid spare. Even
        // if enqueue is delayed, publishing FREE before reset would admit it.
        if (injectAlias) PoolPublicationTest.injectPrematureReturn(pool, returning);
        spare.tracker.releaseReference();
        if (!injectAlias) assertEquals(1, pool.availableCount());
        returning.value = 42;
        target.set(returning);
        var worker = start(returning.tracker::releaseReference);
        try {
            await(entered);
            assertSame(spare, nested.get(), "reset reborrowed the item still being reset");
            if (injectAlias) assertEquals(1, PoolAcquisitionSupport.counter(pool, "invariantFaults"));
            assertEquals(0, pool.availableCount());
            assertEquals(0, returning.tracker.currentRefCount());
            returning.tracker.releaseReference(); // late while RETURNING
            assertThrows(IllegalStateException.class, returning.tracker::acquireReference);
            assertEquals(42, returning.value);
            assertEquals(0, pool.availableCount());
        } finally {
            finish.countDown();
            worker.get(5, SECONDS);
            callback.get(1, SECONDS);
        }
        assertEquals(1, resets.get());
        assertEquals(1, pool.availableCount());
        target.set(null);
        assertSame(returning, pool.acquire());
        assertEquals(0, returning.value);
        returning.tracker.releaseReference();
        spare.tracker.releaseReference();
        assertEquals(2, pool.availableCount());
        assertEquals(2, calls.get());
    }
}
