// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.impl.PoolLifecycleTest.Item;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

import static com.telamin.mongoose.service.pool.impl.PoolAcquisitionSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class PoolRegistrationTest {
    @Test
    void equivalentConcurrentRegistrationsShareOnePool() throws Exception {
        run(PoolRegistrationTest.class, "equivalent", true);
    }

    static void equivalent() throws Exception {
        var registry = new GlobalObjectPool();
        var warnings = records(Level.WARNING);
        var calls = new AtomicInteger();
        var start = new CyclicBarrier(2);
        var other = new FutureTask<>(() -> {
            start.await(2, TimeUnit.SECONDS);
            return registry.getOrCreate(Item.class, () -> {
                calls.incrementAndGet();
                return new Item();
            }, item -> item.value = 0, 8, 3);
        });
        Thread.startVirtualThread(other);
        start.await(2, TimeUnit.SECONDS);
        var first = registry.getOrCreate(Item.class, () -> {
            calls.incrementAndGet();
            return new Item();
        }, item -> item.value = 0, 8, 4);
        var second = other.get(3, TimeUnit.SECONDS);
        assertSame(first, second);
        assertEquals(0, warnings.get());
        assertEquals(0, calls.get());
        var item = first.acquire();
        assertEquals(1, calls.get());
        item.value = 42;
        item.getPoolTracker().releaseReference();
        assertEquals(1, second.availableCount());
    }
}
