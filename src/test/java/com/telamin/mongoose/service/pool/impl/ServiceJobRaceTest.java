// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.PoolStats;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.management.ManagementFactory;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.telamin.mongoose.service.pool.impl.PoolTransitionFork.*;
import static com.telamin.mongoose.service.pool.impl.ServiceJobRing.Result.*;
import static org.junit.jupiter.api.Assertions.*;
import static java.util.concurrent.TimeUnit.SECONDS;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ServiceJobRaceTest {
    private static final byte[] HASH = new byte[32];
    private static final ServiceJobRing.Writer<Item> WRITER = (b, j, chunks) -> HASH;
    private final AtomicInteger resets = new AtomicInteger();
    private final ObjectPoolManager<Item> pool = new ObjectPoolManager<>(Item::new, c -> resets.incrementAndGet(), 1, 1);

    private long send(ServiceJobRing<Item> ring, int id) {
        ring.begin(id, 1);
        var item = pool.acquire();
        ring.stage(id, 1, item, item.tracker.stamp());
        long token = ring.trySend(id, 1, HASH);
        assertNotEquals(ServiceJobRing.NOT_SENT, token);
        return token;
    }

    @Test
    void claimCancelAndDrainRaceToOneCleanup() throws Exception {
        for (int i = 1; i <= 500; i++) {
            var ring = new ServiceJobRing<Item>(1, 1, 1);
            long token = send(ring, i);
            var gate = new CountDownLatch(1);
            var claim = new FutureTask<>(() -> {
                await(gate);
                return ring.receive(WRITER);
            });
            Thread.startVirtualThread(claim);
            var drain = start(() -> {
                await(gate);
                ring.shutdown();
            });
            gate.countDown();
            var cancellation = ring.cancel(token);
            var claimed = claim.get(3, SECONDS);
            drain.get(3, SECONDS);
            assertTrue(ring.shutdown());
            assertTrue(cancellation == NONE || claimed == NONE);
            assertEquals(NONE, ring.cancel(token));
            assertEquals(NONE, ring.receive(WRITER));
            assertFalse(ring.tryComplete(i));
            assertEquals(i, resets.get());
            assertEquals(1, pool.availableCount());
        }
        var stats = new PoolStats();
        pool.stats(stats);
        assertEquals(0, stats.lateRelease);
        assertEquals(0, stats.rejectedStale);
    }

    @Test
    void deterministicCancelAndDrainWinners() {
        var ring = new ServiceJobRing<Item>(1, 1, 1);
        long old = send(ring, 1);
        assertEquals(ABANDONED, ring.cancel(old));
        assertEquals(NONE, ring.receive(WRITER));
        assertFalse(ring.tryComplete(1));
        long next = send(ring, 2);
        assertEquals(NONE, ring.cancel(old));
        assertTrue(ring.shutdown());
        assertEquals(NONE, ring.cancel(next));
        assertEquals(NONE, ring.receive(WRITER));
        assertFalse(ring.tryComplete(2));
        assertEquals(2, resets.get());
        assertEquals(1, pool.availableCount());
    }

    @Test
    void lastTokenRetiresSlotInsteadOfWrapping() throws Exception {
        var ring = new ServiceJobRing<Item>(1, 1, 1);
        var slots = ServiceJobRing.class.getDeclaredField("slots");
        slots.setAccessible(true);
        Object slot = ((Object[]) slots.get(ring))[0];
        var field = slot.getClass().getDeclaredField("state");
        field.setAccessible(true);
        long max = Long.MAX_VALUE >>> 3;
        ((AtomicLong) field.get(slot)).set(max << 3);
        assertEquals(max, send(ring, 1));
        assertEquals(ACCEPTED, ring.receive(WRITER));
        assertTrue(ring.tryComplete(1));
        ring.begin(2, 1);
        var item = pool.acquire();
        ring.stage(2, 1, item, item.tracker.stamp());
        assertEquals(ServiceJobRing.NOT_SENT, ring.trySend(2, 1, HASH));
        assertEquals(NONE, ring.cancel(0));
        assertEquals(ABANDONED, ring.discardStaged(2, 1));
    }

    @Test
    void warmedMovesDoNotAllocateOnTheCallingThread() {
        var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        var ring = new ServiceJobRing<Item>(2, 1, 1);
        pool.replenish();
        for (int round = 0; round < 64; round++) {
            long start = bean.getCurrentThreadAllocatedBytes();
            for (int i = 1; i <= 4096; i++) {
                int batch = round * 4096 + i;
                var item = pool.tryAcquire();
                ring.begin(batch, 1);
                ring.stage(batch, 1, item, item.tracker.stamp());
                if (ring.trySend(batch, 1, HASH) < 0 || ring.receive(WRITER) != ACCEPTED || !ring.tryComplete(batch)) {
                    fail("move failed");
                }
            }
            long used = bean.getCurrentThreadAllocatedBytes() - start;
            assertTrue(start >= 0);
            if (round >= 60) assertEquals(0, used, "allocated bytes in warmed moves");
        }
        assertEquals(64 * 4096, resets.get());
    }

    @Test
    void wrapsMultipleSlotsInOrderAcrossThreads() throws Exception {
        final int width = 8;
        final int batches = 12_500;
        var ring = new ServiceJobRing<Item>(width, 1, width);
        var multi = new ObjectPoolManager<>(Item::new, item -> item.value = -1, width, 1);
        assertEquals(width, multi.replenish());
        var reads = new AtomicInteger();
        long start = System.nanoTime();
        long budget = SECONDS.toNanos(10);
        var reader = start(() -> {
            ServiceJobRing.Writer<Item> check = (batch, ordinal, chunks) -> {
                int index = reads.getAndIncrement();
                assertEquals(index / width + 1, batch);
                assertEquals(index % width + 1, ordinal);
                Item chunk = chunks.get(0);
                assertEquals(index, chunk.value);
                assertEquals(1, chunk.tracker.currentRefCount());
                return HASH;
            };
            while (reads.get() < width * batches) {
                if (ring.receive(check) == NONE) {
                    assertTrue(System.nanoTime() - start < budget);
                    Thread.onSpinWait();
                }
            }
        });
        for (int batch = 1; batch <= batches; batch++) {
            ring.begin(batch, width);
            for (int job = 0; job < width; job++) {
                var item = multi.tryAcquire();
                assertNotNull(item);
                item.value = (batch - 1) * width + job;
                ring.stage(batch, job + 1, item, item.tracker.stamp());
                assertNotEquals(ServiceJobRing.NOT_SENT, ring.trySend(batch, job + 1, HASH));
            }
            while (!ring.tryComplete(batch)) {
                if (reader.isDone()) reader.get(1, SECONDS);
                assertTrue(System.nanoTime() - start < budget);
                Thread.onSpinWait();
            }
        }
        reader.get(1, SECONDS);
        assertEquals(width * batches, reads.get());
        assertEquals(0, ring.failures());
        assertEquals(width, multi.availableCount());
        assertTrue(ring.shutdown());
    }
}
