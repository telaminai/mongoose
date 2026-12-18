// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.control.AgentThreads;
import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.PoolStats;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.telamin.mongoose.service.pool.impl.PoolTransitionFork.*;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

/** Check the permit ledger directly, including removal during creation and reset. */
class PoolInventoryTest {
    @Test
    void agentCannotDetachWithoutAPreallocatedReplacement() {
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            calls.incrementAndGet();
            return new Item();
        }, null, 1, 1);
        var item = pool.acquire();
        AgentThreads.enter(this);
        try {
            assertFalse(item.tracker.detach(item.tracker.stamp()));
            assertThrows(IllegalStateException.class, item.tracker::removeFromPool);
            assertEquals(1, item.tracker.currentRefCount());
            assertEquals(1, calls.get());
        } finally {
            AgentThreads.exit();
            item.tracker.releaseReference();
        }
        inventory(pool, 1, 0, 1);
    }

    @Test
    void reservationsAndWaitersCannotSurviveRemoval(@TempDir Path dir) throws Exception {
        run(dir, getClass(), "inventory");
    }

    private static PoolStats inventory(ObjectPool<Item> pool, int live, int creating, int free) {
        PoolStats counters = new PoolStats();
        pool.stats(counters);
        assertEquals(live, counters.live);
        assertEquals(creating, counters.creating);
        assertTrue(counters.live + counters.creating <= counters.capacity);
        assertEquals(free, pool.availableCount());
        return counters;
    }

    public static void main(String[] args) throws Exception {
        var registry = new GlobalObjectPool();
        var creating = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var old = registry.getOrCreate(Item.class, () -> {
            creating.countDown();
            await(finish);
            return new Item();
        }, null, 1, 1);
        var creator = start(old::acquire);
        try {
            await(creating);
            inventory(old, 0, 1, 0);
            var entered = new CountDownLatch(1);
            var waiter = start(() -> {
                entered.countDown();
                old.acquire();
            });
            await(entered);
            assertThrows(TimeoutException.class, () -> waiter.get(50, MILLISECONDS));
            registry.remove(Item.class);
            assertInstanceOf(IllegalStateException.class,
                    assertThrows(ExecutionException.class, () -> waiter.get(2, SECONDS)).getCause());
        } finally {
            finish.countDown();
        }
        assertInstanceOf(IllegalStateException.class,
                assertThrows(ExecutionException.class, () -> creator.get(2, SECONDS)).getCause());
        assertEquals(1, inventory(old, 0, 0, 0).retired);

        var calls = new AtomicInteger();
        var pool = registry.getOrCreate(Item.class, () -> {
            if (calls.incrementAndGet() == 2) throw new IllegalStateException("replacement failed");
            return new Item();
        }, item -> {
            if (item.value != 0) throw new IllegalStateException("bad reset");
        }, 1, 1);
        Item detached = pool.acquire();
        assertThrows(IllegalStateException.class, detached.tracker::removeFromPool);
        assertTrue(detached.tracker.isDetached());
        assertEquals(1, inventory(pool, 0, 0, 0).factoryFailures);
        Item dirty = pool.acquire();
        dirty.value = 1;
        dirty.tracker.releaseReference();
        var after = inventory(pool, 0, 0, 0);
        assertEquals(1, after.retired);
        assertEquals(1, after.resetFailures);
        Item clean = pool.acquire();
        assertNotSame(dirty, clean);
        clean.tracker.releaseReference();
        inventory(pool, 1, 0, 1);
        registry.remove(Item.class);
        assertEquals(2, inventory(pool, 0, 0, 0).retired);
        System.out.println("Completed inventory");
    }
}
