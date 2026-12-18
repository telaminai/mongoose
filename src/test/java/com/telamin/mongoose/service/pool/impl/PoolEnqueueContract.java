// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static com.telamin.mongoose.service.pool.impl.PoolTransitionFork.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** Inject a full free list: a failed final enqueue must not turn release into a blocking operation. */
class PoolEnqueueContract {
    @Test
    void temporaryRingPressurePreservesTheBorrowAndCloseDrainsIt(@TempDir Path dir) throws Exception {
        run(dir, getClass(), "pressure");
    }

    @Test
    void failedEnqueueRetiresAndRestoresCapacity(@TempDir Path dir) throws Exception {
        run(dir, getClass(), "enqueue");
    }

    public static void main(String[] args) throws Exception {
        var reset = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, x -> reset.incrementAndGet(), 1, 1);
        var first = pool.acquire();
        var queue = freeList(pool);
        Item sentinel = new Item();
        while (queue.offer(sentinel)) assertTrue(queue.size() <= 16, "unexpected unbounded fixture");
        int before = queue.size();
        assertTrue(before > 0);
        if (args[0].equals("pressure")) {
            first.tracker.releaseReference();
            for (int i = 0; i < before; i++) assertSame(sentinel, queue.poll());
            assertEquals(1, pool.availableCount());
            assertSame(first, pool.acquire());
            assertEquals(1, reset.get());
            for (int i = 0; i < before; i++) assertTrue(queue.offer(sentinel));
            first.tracker.releaseReference();
            for (int i = 0; i < before; i++) assertSame(sentinel, queue.poll());
            assertEquals(0, PoolAcquisitionSupport.counter(pool, "invariantFaults"));
            assertEquals(0, PoolAcquisitionSupport.counter(pool, "retired"));
            pool.close();
            assertEquals(0, pool.availableCount());
            assertEquals(0, PoolAcquisitionSupport.counter(pool, "live"));
            assertEquals(1, PoolAcquisitionSupport.counter(pool, "retired"));
            System.out.println("Completed pressure");
            return;
        }
        var field = ObjectPoolManager.class.getDeclaredField("spill");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var spill = (AtomicReferenceArray<Object>) field.get(pool);
        assertEquals(1, spill.length());
        assertNotNull(spill.getAndSet(0, sentinel)); // corrupt the reserved fallback cell as well
        var release = start(first.tracker::releaseReference);
        try {
            release.get(2, SECONDS);
        } catch (java.util.concurrent.TimeoutException stalled) {
            throw new AssertionError("final return stalled on a full list after " + reset.get() + " resets", stalled);
        }
        assertEquals(1, reset.get());
        assertEquals(0, first.tracker.currentRefCount());
        for (int i = 0; i < before; i++) assertSame(sentinel, queue.poll());
        assertTrue(queue.isEmpty());
        assertNull(spill.get(0), "retirement did not free the reservation");
        Item next = pool.acquire();
        assertNotSame(first, next);
        next.tracker.releaseReference();
        assertEquals(1, pool.availableCount());
        assertEquals(1, PoolAcquisitionSupport.counter(pool, "invariantFaults"));
        System.out.println("Completed enqueue");
    }
}
