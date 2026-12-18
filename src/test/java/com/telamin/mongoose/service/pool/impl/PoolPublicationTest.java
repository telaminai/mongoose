// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.control.AgentThreads;
import com.telamin.mongoose.service.pool.*;
import org.agrona.concurrent.ManyToManyConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static com.telamin.mongoose.service.pool.impl.PoolTransitionFork.*;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PoolPublicationTest {
    @Test
    void directStripeRotatesAndDoesNotNeedQueueHints() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 8, 1);
        assertEquals(8, pool.replenish());
        assertTrue(freeList(pool).isEmpty());
        var seen = new java.util.HashSet<Item>();
        for (int i = 0; i < 8; i++) {
            Item item = pool.tryAcquire();
            assertNotNull(item);
            assertTrue(seen.add(item), "cursor kept recycling the same identity");
            assertEquals(7, pool.availableCount());
            item.tracker.releaseReference();
        }
        assertEquals(8, pool.availableCount());
        pool.close();
        assertClosed(pool, 8);
    }

    @Test
    void directAndHintedStockSurviveLostHintsAndBusyStripes() throws Exception {
        drainAfterHintLoss(19, true);
        drainAfterHintLoss(512, true);
        drainAfterHintLoss(513, false);
    }

    private static AtomicIntegerArray array(ObjectPoolManager<Item> pool, String name) throws Exception {
        var field = ObjectPoolManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return (AtomicIntegerArray) field.get(pool);
    }

    private static void drainAfterHintLoss(int capacity, boolean compact) throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, capacity, 2);
        assertEquals(capacity, pool.replenish());
        if (compact) {
            var history = array(pool, "history");
            assertNotNull(history);
            for (int i = 0; i < history.length(); i++) history.set(i, 0);
        } else {
            assertNull(array(pool, "history"));
            var queues = ObjectPoolManager.class.getDeclaredField("freePartitions");
            queues.setAccessible(true);
            for (Object q : (Object[]) queues.get(pool)) ((java.util.Queue<?>) q).clear();
        }
        var held = new java.util.HashSet<Item>();
        for (int i = 0; i < capacity; i++) {
            Item item = pool.tryAcquire();
            assertNotNull(item);
            assertTrue(held.add(item));
            assertEquals(capacity - 1 - i, pool.availableCount());
        }
        assertNull(pool.tryAcquire());
        for (Item item : held) item.tracker.releaseReference();
        assertEquals(capacity, pool.availableCount());
        pool.close();
        assertClosed(pool, capacity);
    }

    @Test
    void lostOrStaleHistoryCannotGrowHomeStockOrLendTwice() throws Exception {
        var creates = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            creates.incrementAndGet();
            return new Item();
        }, null, 256, 1);
        Item[] held = new Item[10];
        for (int i = 0; i < held.length; i++) held[i] = pool.acquire();
        var reads = array(pool, "reads");
        var writes = array(pool, "writes");
        reads.set(0, Integer.MAX_VALUE);
        writes.set(0, Integer.MAX_VALUE);
        held[9].tracker.releaseReference();
        assertEquals(Integer.MIN_VALUE, writes.get(0));
        assertSame(held[9], pool.tryAcquire());
        assertEquals(Integer.MIN_VALUE, reads.get(0));
        held[8].tracker.releaseReference();
        // A concurrent reader consumed the hint but the slot is still free.
        reads.set(0, writes.get(0));
        assertSame(held[8], pool.tryAcquireOrCreate());
        assertEquals(10, creates.get());
        reads.set(0, writes.get(0) + 1);
        assertNull(pool.tryAcquire(), "a stale cursor must not hand out a live borrow");
        assertEquals(writes.get(0) + 1, reads.get(0), "older writer snapshot rewound reader");
        held[8].tracker.releaseReference();
        assertSame(held[8], pool.tryAcquire(), "a skipped hint must still be found by scan");
        for (Item item : held) item.tracker.releaseReference();
        assertEquals(10, pool.availableCount());
        pool.close();
        assertClosed(pool, 10);
    }

    @Test
    void lostLastPartitionHintStillFindsTheOnlyFreeSlot() throws Exception {
        for (int parts : new int[]{2, 256, 512}) {
            int size = 9 * parts;
            var pool = new ObjectPoolManager<>(Item::new, null, size + 1, parts);
            Item[] held = new Item[size];
            for (int i = 0; i < size; i++) held[i] = pool.acquire();
            Item last = held[size - 1];
            last.tracker.releaseReference();
            var counts = array(pool, "localReady");
            int index = (parts - 1) * (counts.length() / parts);
            assertEquals(1, counts.get(index));
            var history = array(pool, "history");
            for (int i = 0; i < history.length(); i++) history.set(i, 0);
            assertSame(last, pool.tryAcquire());
            assertEquals(0, counts.get(index));
            assertNull(pool.tryAcquire());
            for (Item item : held) item.tracker.releaseReference();
            assertEquals(size, pool.availableCount());
            pool.close();
            for (int i = 0; i < counts.length(); i++) assertEquals(0, counts.get(i));
            assertClosed(pool, size);
        }
    }

    @Test
    void turnoverAcrossPartitionsPreservesEveryHintedSlot() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 83, 8);
        var direct = new Item[64];
        for (int i = 0; i < direct.length; i++) direct[i] = pool.acquire();
        assertEquals(19, pool.replenish());
        var gate = new CountDownLatch(1);
        var workers = new java.util.ArrayList<java.util.concurrent.FutureTask<Void>>();
        for (int i = 0; i < 8; i++) {
            workers.add(start(() -> {
                await(gate);
                int acquired = 0;
                for (int j = 0; j < 10_000; j++) {
                    Item item = pool.tryAcquire();
                    if (item == null) continue;
                    acquired++;
                    assertTrue(item.tracker.release(item.tracker.stamp()));
                }
                assertTrue(acquired > 0, "worker never borrowed from the hinted stock");
            }));
        }
        gate.countDown();
        for (var worker : workers) worker.get(3, SECONDS);
        var counts = array(pool, "localReady");
        for (int i = 0; i < 8; i++) assertEquals(i < 3 ? 3 : 2, counts.get(i * (counts.length() / 8)));
        var held = new java.util.HashSet<Item>();
        for (int i = 0; i < 19; i++) {
            Item item = pool.tryAcquire();
            assertNotNull(item);
            assertTrue(held.add(item));
        }
        assertNull(pool.tryAcquire());
        for (int i = 0; i < counts.length(); i++) assertEquals(0, counts.get(i));
        for (Item item : held) item.tracker.releaseReference();
        for (Item item : direct) item.tracker.releaseReference();
        pool.close();
        assertClosed(pool, 83);
    }

    @Test
    void delayedCursorStoresCannotHideStockOrDefeatClose() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 20, 2);
        var reads = array(pool, "reads");
        var writes = array(pool, "writes");
        int stride = writes.length() / 2;
        Item[] stock = new Item[20];
        for (int i = 0; i < stock.length; i++) stock[i] = pool.acquire();
        for (int i = 16; i < 20; i++) stock[i].tracker.releaseReference();
        var expected = java.util.Set.of(stock[16], stock[17], stock[18], stock[19]);
        var held = new java.util.HashSet<Item>();
        for (int i = 0; i < 4; i++) assertTrue(held.add(pool.tryAcquire()));
        assertEquals(expected, held);
        for (Item item : held) item.tracker.releaseReference();

        // Model a delayed publisher in partition zero and a delayed
        // reader in partition one overwriting newer cursor snapshots.
        assertTrue(writes.get(0) > 1 && reads.get(stride) > 1);
        start(() -> writes.setOpaque(0, 1)).get(2, SECONDS);
        start(() -> reads.setOpaque(stride, 1)).get(2, SECONDS);
        held.clear();
        for (int i = 0; i < 4; i++) {
            Item item = pool.tryAcquire();
            assertNotNull(item);
            assertTrue(held.add(item));
        }
        assertEquals(expected, held);
        assertNull(pool.tryAcquire());
        var gate = new CountDownLatch(1);
        var release = start(() -> {
            await(gate);
            for (Item item : held) item.tracker.releaseReference();
            writes.setOpaque(0, 2); // a late hint cannot reopen a closed slot
        });
        gate.countDown();
        pool.close();
        release.get(2, SECONDS);
        for (int i = 0; i < 16; i++) stock[i].tracker.releaseReference();
        assertClosed(pool, 20);
    }

    @Test
    void recentDirectHintWinsBeforeScanAndRejectionRestoresFullSearch() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 72, 8);
        Item[] stock = new Item[72];
        for (int i = 0; i < stock.length; i++) stock[i] = pool.acquire();
        var method = ObjectPoolManager.class.getDeclaredMethod("homePartitionForCurrentThread");
        method.setAccessible(true);
        int home = (int) method.invoke(pool);
        // The next two rotating probes hit occupied offsets 0 and 1.
        // A stripe scan alone would always find offset 2 before offset 7.
        Item earlier = stock[home + 2 * 8];
        Item recent = stock[home + 7 * 8];
        earlier.tracker.releaseReference();
        recent.tracker.releaseReference();
        assertSame(recent, pool.tryAcquire());
        recent.tracker.releaseReference();
        Item exhausted = stock[home + 6 * 8];
        exhausted.tracker.releaseReference();
        exhaustStamp(exhausted);
        assertSame(earlier, pool.tryAcquire());
        assertEquals(1, PoolAcquisitionSupport.counter(pool, "retired"));
        assertSame(recent, pool.tryAcquire());
        assertNull(pool.tryAcquire(), "retired direct hint was reused");
        for (Item item : stock) {
            if (item != exhausted) item.tracker.releaseReference();
        }
        pool.close();
        assertClosed(pool, stock.length);
    }

    @Test
    void recentDirectReturnIsOnlyAHint() throws Exception {
        for (int parts : new int[]{2, 8, 16, 256, 512}) {
            var pool = new ObjectPoolManager<>(Item::new, null, 9 * parts, parts);
            Item[] stock = new Item[9 * parts];
            for (int i = 0; i < stock.length; i++) stock[i] = pool.acquire();
            var cursors = array(pool, "cursors");
            int stride = cursors.length() / parts;
            int nextCursor = cursors.get(stride);
            stock[0].tracker.releaseReference();
            if (stride > 1) {
                assertEquals(1, cursors.get(1), "slot zero needs a nonzero hint");
                cursors.setOpaque(1, 0); // lost publication
            }
            assertEquals(nextCursor, cursors.get(stride), "return overwrote next rotation");
            assertSame(stock[0], pool.tryAcquire());
            stock[parts].tracker.releaseReference();
            if (stride > 1) cursors.setOpaque(1, 1); // delayed return now names a live item
            assertSame(stock[parts], pool.tryAcquire());
            assertNull(pool.tryAcquire());
            for (Item item : stock) item.tracker.releaseReference();
            pool.close();
            assertClosed(pool, stock.length);
        }
    }

    @Test
    void competingReadersOfOneDirectHintCannotShareTheBorrow() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 72, 8);
        Item[] stock = new Item[72];
        for (int i = 0; i < stock.length; i++) stock[i] = pool.acquire();
        stock[63].tracker.releaseReference();
        var gate = new CountDownLatch(1);
        var won = new AtomicInteger();
        Runnable claim = () -> {
            await(gate);
            Item item = pool.tryAcquire();
            if (item != null) {
                assertSame(stock[63], item);
                won.incrementAndGet();
            }
        };
        var first = start(claim);
        var second = start(claim);
        gate.countDown();
        first.get(2, SECONDS);
        second.get(2, SECONDS);
        assertEquals(1, won.get());
        var last = start(stock[63].tracker::releaseReference);
        pool.close();
        last.get(2, SECONDS);
        for (int i = 0; i < stock.length; i++) {
            if (i != 63) stock[i].tracker.releaseReference();
        }
        assertClosed(pool, 72);
    }

    @Test
    void fullPoolLookaheadCannotHideRemoteStock() throws Exception {
        for (int parts : new int[]{8, 16, 256}) {
            var pool = new ObjectPoolManager<>(Item::new, null, 9 * parts, parts);
            Item[] stock = new Item[9 * parts];
            for (int i = 0; i < stock.length; i++) stock[i] = pool.acquire();
            var method = ObjectPoolManager.class.getDeclaredMethod("homePartitionForCurrentThread");
            method.setAccessible(true);
            int home = (int) method.invoke(pool);
            int mask = parts - 1;
            // In the 8-way case recover an unvisited home slot. With more
            // partitions exercise the nearest remote direct slot instead.
            int direct = parts == 8 ? home + 7 * parts : (home + 1) & mask;
            int hinted = 8 * parts + ((home + 7) & mask);
            if (parts > 8) {
                // A hint just outside the window must not jump ahead of
                // the first neighbour's direct slot, but remains reachable.
                int beyond = 8 * parts + ((home + 8) & mask);
                stock[beyond].tracker.releaseReference();
                stock[direct].tracker.releaseReference();
                assertSame(stock[direct], pool.tryAcquire());
                assertSame(stock[beyond], pool.tryAcquire());
            }
            assertNull(pool.tryAcquire());
            stock[direct].tracker.releaseReference();
            stock[hinted].tracker.releaseReference();
            exhaustStamp(stock[hinted]);
            // A rejected hint must not mask a nearer, unvisited direct slot.
            assertSame(stock[direct], pool.tryAcquire());
            assertEquals(1, PoolAcquisitionSupport.counter(pool, "retired"));
            assertNull(pool.tryAcquire());
            for (int i = 0; i < stock.length; i++) {
                if (i != hinted) stock[i].tracker.releaseReference();
            }
            assertEquals(stock.length - 1, pool.availableCount());
            pool.close();
            assertClosed(pool, stock.length);
        }
    }

    @Test
    void retiredHintCannotHideAFreeDirectSlot() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 9, 1);
        Item[] stock = new Item[9];
        for (int i = 0; i < stock.length; i++) stock[i] = pool.acquire();
        // Nine probes leave the cursor at offset 1. Keep it occupied, so the
        // exhausted hinted tracker is encountered before the free slot at 0.
        stock[0].tracker.releaseReference();
        stock[8].tracker.releaseReference();
        exhaustStamp(stock[8]);
        assertSame(stock[0], pool.tryAcquire());
        assertEquals(1, PoolAcquisitionSupport.counter(pool, "retired"));
        for (int i = 0; i < 8; i++) stock[i].tracker.releaseReference();
        pool.close();
        assertClosed(pool, 9);
    }

    // Reproduce Agrona's exact reservation windows without touching production code.
    // Only the test thread writes the cursors during setup. No sequence is published.
    static final class PausedRing extends ManyToManyConcurrentArrayQueue<Object> {
        PausedRing() {
            super(2);
        }

        void pauseOffer() {
            tail++;
        }

        void pausePoll() {
            head++;
        }
    }

    private static PausedRing installRing(ObjectPoolManager<Item> pool) throws Exception {
        var field = ObjectPoolManager.class.getDeclaredField("freePartitions");
        field.setAccessible(true);
        var ring = new PausedRing();
        ((Object[]) field.get(pool))[0] = ring;
        return ring;
    }

    @Test
    void unpublishedOfferCannotHideACompletedReturn() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 2, 1);
        var ring = installRing(pool);
        var first = pool.acquire();
        var second = pool.acquire();
        ring.pauseOffer();
        start(second.tracker::releaseReference).get(2, SECONDS);
        assertEquals(2, ring.size());
        assertNull(ring.poll(), "must exercise an unpublished head");
        assertSame(second, pool.tryAcquire());
        assertNull(pool.tryAcquire());
        first.tracker.releaseReference();
        second.tracker.releaseReference();
        pool.close();
        assertClosed(pool, 2);
    }

    @Test
    void uncompletedPollCannotBlockAWrappingOffer() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 2, 1);
        var ring = installRing(pool);
        var first = pool.acquire();
        var second = pool.acquire();
        first.tracker.releaseReference();
        ring.pausePoll();
        second.tracker.releaseReference();
        assertSame(second, pool.tryAcquire());
        start(second.tracker::releaseReference).get(2, SECONDS);
        assertFalse(ring.offer(1), "tail cannot wrap until the poll completes");
        assertSame(first, pool.tryAcquire());
        assertSame(second, pool.tryAcquire());
        first.tracker.releaseReference();
        second.tracker.releaseReference();
        pool.close();
        assertClosed(pool, 2);
    }

    @Test
    void concurrentFinalReturnAndClose() throws Exception {
        for (int round = 0; round < 500; round++) {
            var pool = new ObjectPoolManager<>(Item::new, null, 1, 1);
            var item = pool.acquire();
            var gate = new CountDownLatch(1);
            var release = start(() -> {
                await(gate);
                item.tracker.releaseReference();
            });
            gate.countDown();
            pool.close();
            release.get(2, SECONDS);
            assertClosed(pool, 1);
        }
    }

    private static void assertClosed(ObjectPoolManager<Item> pool, int expected) {
        var stats = new PoolStats();
        pool.stats(stats);
        assertEquals(expected, stats.retired);
        assertEquals(0, stats.live);
        assertEquals(0, stats.creating);
        assertEquals(0, stats.spares);
        assertEquals(0, pool.availableCount());
        assertThrows(IllegalStateException.class, pool::tryAcquire);
    }

    static void injectPrematureReturn(ObjectPoolManager<Item> pool, Item item) throws Exception {
        var field = ObjectPoolManager.class.getDeclaredField("spill");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var cells = (AtomicReferenceArray<Object>) field.get(pool);
        cells.set(item.tracker.slot(), item.tracker);
        var count = ObjectPoolManager.class.getDeclaredField("ready");
        count.setAccessible(true);
        ((AtomicInteger) count.get(pool)).incrementAndGet();
        var queues = ObjectPoolManager.class.getDeclaredField("freePartitions");
        queues.setAccessible(true);
        @SuppressWarnings("unchecked")
        var ring = ((ManyToManyConcurrentArrayQueue<Object>[]) queues.get(pool))[0];
        assertTrue(ring.offer(item.tracker.hint()));
    }

    @Test
    void liveIdentityInAnAuthoritativeCellIsNeverLentTwice() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 1, 1);
        Item item = pool.acquire();
        injectPrematureReturn(pool, item);
        assertNull(pool.tryAcquire());
        assertEquals(1, item.tracker.currentRefCount());
        assertEquals(1, PoolAcquisitionSupport.counter(pool, "invariantFaults"));
        item.tracker.releaseReference();
        assertEquals(1, pool.availableCount());
    }

    @Test
    void sparesAreReservedAndPromotedOnlyOnce() {
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(new PoolConfig<>(() -> {
            calls.incrementAndGet();
            return new Item();
        }, null, 2, 1, 1, null, false, 0));
        Item item = pool.acquire();
        assertNull(pool.tryAcquireOrCreate(), "regular borrowers cannot spend spare capacity");
        assertEquals(1, pool.replenish());
        assertEquals(0, pool.replenish());
        var stats = new PoolStats();
        pool.stats(stats);
        assertEquals(1, stats.spares);
        assertEquals(2, stats.live);
        assertEquals(0, stats.available);
        AgentThreads.enter(this);
        try {
            long stamp = item.tracker.stamp();
            item.tracker.retain(stamp);
            assertFalse(item.tracker.detach(stamp));
            assertTrue(item.tracker.release(stamp));
            assertTrue(item.tracker.detach(stamp));
            assertFalse(item.tracker.detach(stamp));
            var next = pool.tryAcquire();
            assertNotNull(next);
            assertNotSame(item, next);
            assertFalse(next.tracker.detach(next.tracker.stamp()));
            assertEquals(1, next.tracker.currentRefCount());
            next.tracker.releaseReference();
            assertEquals(2, calls.get());
        } finally {
            AgentThreads.exit();
        }
        assertEquals(1, pool.replenish());
        assertEquals(1, pool.availableCount());
        pool.close();
        assertClosed(pool, 2);
    }

    @Test
    void closeDuringRefillCannotPromoteAnUnfinishedSpare() throws Exception {
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(new PoolConfig<>(() -> {
            if (calls.incrementAndGet() == 3) {
                entered.countDown();
                await(proceed);
            }
            return new Item();
        }, null, 2, 1, 1, null, false, 0));
        assertEquals(2, pool.replenish());
        AgentThreads.enter(this);
        try {
            var original = pool.tryAcquire();
            assertTrue(original.tracker.detach(original.tracker.stamp()));
            var current = pool.tryAcquire();
            var refill = start(pool::replenish);
            try {
                await(entered);
                assertFalse(current.tracker.detach(current.tracker.stamp()));
                pool.close();
                current.tracker.releaseReference();
            } finally {
                proceed.countDown();
                refill.get(2, SECONDS);
            }
            assertClosed(pool, 2);
        } finally {
            AgentThreads.exit();
        }
    }

    @Test
    void failedSpareCreationRestoresBothPermits() {
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(new PoolConfig<>(() -> {
            if (calls.incrementAndGet() == 1) throw new IllegalArgumentException();
            return new Item();
        }, null, 2, 1, 1, null, false, 0));
        assertThrows(IllegalArgumentException.class, pool::replenish);
        assertEquals(2, pool.replenish());
        assertEquals(0, pool.replenish());
        pool.close();
        assertClosed(pool, 2);
    }

    static final class Unstable implements PoolAware {
        PoolTracker<Unstable> tracker = new PoolTracker<>();
        boolean fail;
        int reads;

        @Override
        public PoolTracker<Unstable> getPoolTracker() {
            if (fail && ++reads == 2) throw new IllegalArgumentException("second lookup");
            return tracker;
        }
    }

    @Test
    void badTrackerLookupOrResetCannotStrandCapacity() {
        var calls = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            var item = new Unstable();
            item.fail = calls.incrementAndGet() == 1;
            return item;
        }, item -> item.tracker = new PoolTracker<>(), 1, 1);
        assertThrows(IllegalArgumentException.class, pool::tryAcquireOrCreate);
        var second = pool.tryAcquireOrCreate();
        assertNotNull(second);
        second.tracker.releaseReference();
        assertNull(pool.tryAcquire());
        var stats = new PoolStats();
        pool.stats(stats);
        assertEquals(0, stats.live);
        assertEquals(0, stats.creating);
        assertEquals(2, stats.retired);
        assertEquals(1, stats.resetFailures);
        assertNotNull(pool.tryAcquireOrCreate());
    }

    @Test
    void exhaustedStampDoesNotHideAnotherReadySlot() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 2, 1);
        Item first = pool.acquire();
        Item second = pool.acquire();
        first.tracker.releaseReference();
        second.tracker.releaseReference();
        exhaustStamp(first);
        assertSame(second, pool.tryAcquire());
        second.tracker.releaseReference();
        pool.close();
        assertClosed(pool, 2);
    }

    private static void exhaustStamp(Item first) throws Exception {
        var field = PoolTracker.class.getDeclaredField("state");
        field.setAccessible(true);
        var state = (java.util.concurrent.atomic.AtomicLong) field.get(first.tracker);
        assertTrue(state.compareAndSet((1L << 24) | 1, (-1L << 24) | 1));
    }

    @Test
    void countersAndPhysicalOverheadAreReportedWithoutResetting() {
        var pool = new ObjectPoolManager<>(Item::new, null, 5, 2);
        assertNull(pool.tryAcquire());
        assertThrows(PoolExhaustedException.class, () -> pool.acquire(0, NANOSECONDS));
        Thread.currentThread().interrupt();
        try {
            assertTrue(assertThrows(PoolExhaustedException.class,
                    () -> pool.acquire(0, NANOSECONDS)).interrupted());
        } finally {
            Thread.interrupted();
        }
        var stats = new PoolStats();
        for (int i = 0; i < 2; i++) {
            pool.stats(stats);
            assertEquals(5, stats.capacity);
            assertEquals(2, stats.partitions);
            assertEquals(6, stats.queueSlots);
            assertEquals(5, stats.spillSlots);
            assertEquals(1, stats.probeMisses);
            assertEquals(1, stats.timeouts);
            assertEquals(1, stats.interruptions);
            assertEquals(0, stats.waiters);
            assertEquals(0, stats.live);
        }
    }
}
