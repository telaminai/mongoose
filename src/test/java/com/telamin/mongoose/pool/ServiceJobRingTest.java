// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.pool;

import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.PoolAware;
import com.telamin.mongoose.service.pool.PoolStats;
import com.telamin.mongoose.service.pool.impl.PoolTracker;
import com.telamin.mongoose.service.pool.impl.Pools;
import com.telamin.mongoose.service.pool.impl.ServiceJobRing;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

import static com.telamin.mongoose.pool.MoveTraceTest.Actor.RECEIVER;
import static com.telamin.mongoose.service.pool.impl.ServiceJobRing.NOT_SENT;
import static com.telamin.mongoose.service.pool.impl.ServiceJobRing.Result.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 12, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ServiceJobRingTest {
    private static final byte[] HASH = new byte[32];
    private final AtomicInteger ids = new AtomicInteger();
    private final ObjectPool<Chunk> pool = Pools.SHARED.getOrCreate(Chunk.class,
            () -> new Chunk(ids.incrementAndGet()), Chunk::reset, 4, 1);
    private final ServiceJobRing<Chunk> ring = new ServiceJobRing<>(1, 3, 1);
    private static final ServiceJobRing.Writer<Chunk> NEVER = (b, j, data) -> fail("unexpected payload access");

    @AfterEach
    void remove() {
        Pools.SHARED.remove(Chunk.class);
    }

    private static final class Chunk implements PoolAware {
        final int id;
        PoolTracker<Chunk> tracker = new PoolTracker<>();
        int resets, value;
        Runnable hook;

        Chunk(int id) {
            this.id = id;
        }

        public PoolTracker<Chunk> getPoolTracker() {
            return tracker;
        }

        void reset() {
            resets++;
            value = -1;
            if (hook != null) hook.run();
        }

        MoveTraceTest.Ref ref() {
            return new MoveTraceTest.Ref(id, id, tracker.stamp());
        }
    }

    private void add(long batch, int ordinal, Chunk item) {
        ring.stage(batch, ordinal, item, item.tracker.stamp());
    }

    private void noDuplicateRelease() {
        var stats = new PoolStats();
        pool.stats(stats);
        assertEquals(0, stats.lateRelease);
        assertEquals(0, stats.rejectedStale);
        assertEquals(0, stats.invariantFaults);
        assertEquals(stats.live, stats.available);
    }

    @Test
    void equalStampsAndRealResetEventsMatchTheMoveOracle() {
        var trace = new MoveTraceTest.Trace();
        ring.begin(1, 1);
        var a = pool.acquire();
        var b = pool.acquire();
        var x = a.ref();
        var y = b.ref();
        assertEquals(x.stamp(), y.stamp());
        a.hook = () -> trace.released(RECEIVER, x);
        b.hook = () -> trace.released(RECEIVER, y);
        add(1, 1, a);
        assertThrows(IllegalArgumentException.class, () -> add(1, 1, a));
        var alias = new Chunk(99);
        alias.tracker = b.tracker;
        assertThrows(IllegalArgumentException.class, () -> add(1, 1, alias));
        b.tracker.acquireReference();
        assertThrows(IllegalArgumentException.class, () -> add(1, 1, b));
        b.tracker.releaseReference();
        add(1, 1, b);
        var digest = HASH.clone();
        long token = ring.trySend(1, 1, digest);
        digest[0] = 42; // caller buffer may be reused
        trace.filled(token, x, y);
        assertEquals(ACCEPTED, ring.receive((batch, job, chunks) -> {
            trace.won(token, RECEIVER);
            assertEquals(2, chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                var c = chunks.get(i);
                assertEquals(1, c.tracker.currentRefCount());
                trace.read(RECEIVER, c.ref());
            }
            return HASH;
        }));
        trace.empty(token);
        assertTrue(ring.tryComplete(1));
        trace.published(token);
        assertFalse(ring.tryComplete(1));
        assertEquals(NONE, ring.receive(NEVER));
        assertEquals(NONE, ring.cancel(token));
        assertEquals(NONE, ring.discardStaged(1, 1));
        noDuplicateRelease();
    }

    @Test
    void staleMiddleBorrowSuppressesAllReadsAndReturnsBothSiblings() {
        ring.begin(1, 1);
        var first = pool.acquire();
        var stale = pool.acquire();
        var last = pool.acquire();
        long stamp = stale.tracker.stamp();
        add(1, 1, first);
        add(1, 1, stale);
        add(1, 1, last);
        assertNotEquals(NOT_SENT, ring.trySend(1, 1, HASH));
        // Deliberate protocol violation after send: the next owner must be protected.
        assertTrue(stale.tracker.release(stamp));
        var current = pool.acquire();
        assertSame(stale, current);
        current.value = 81;
        assertEquals(INVALID_BORROW, ring.receive(NEVER));
        assertFalse(ring.tryComplete(1));
        assertEquals(1, first.resets);
        assertEquals(1, last.resets);
        assertEquals(1, current.resets);
        assertEquals(1, current.tracker.currentRefCount());
        assertEquals(81, current.value);
        assertEquals(1, ring.failures());
        current.tracker.releaseReference();
        assertEquals(3, pool.availableCount());
    }

    @Test
    void delayedCleanupCannotReleaseNewStaging() {
        ring.begin(1, 1);
        var first = pool.acquire();
        add(1, 1, first);
        assertTrue(ring.abandon(1));
        assertEquals(NOT_SENT, ring.trySend(1, 1, HASH));
        assertEquals(ABANDONED, ring.discardStaged(1, 1));
        ring.begin(2, 1);
        var current = pool.acquire();
        assertSame(first, current);
        add(2, 1, current);
        assertEquals(NONE, ring.discardStaged(1, 1));
        assertEquals(1, current.tracker.currentRefCount());
        assertEquals(1, current.resets);
        assertNotEquals(NOT_SENT, ring.trySend(2, 1, HASH));
        assertEquals(ACCEPTED, ring.receive((b, j, c) -> HASH));
        assertTrue(ring.tryComplete(2));
        noDuplicateRelease();
    }

    @Test
    void mismatchCannotPublishAndDoesNotPoisonTheNextVersion() {
        ring.begin(1, 1);
        add(1, 1, pool.acquire());
        long old = ring.trySend(1, 1, HASH);
        assertEquals(DIGEST_MISMATCH, ring.receive((b, j, c) -> new byte[31]));
        assertFalse(ring.tryComplete(1));
        ring.begin(2, 1);
        add(2, 1, pool.acquire());
        assertNotEquals(old, ring.trySend(2, 1, HASH));
        assertEquals(NONE, ring.cancel(old));
        assertEquals(ACCEPTED, ring.receive((b, j, c) -> HASH));
        assertFalse(ring.tryComplete(1));
        assertTrue(ring.tryComplete(2));
        noDuplicateRelease();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retirementVetoesCompletionAndFatalIsDeferredUntilCleanup(boolean fatal) {
        var problem = new VirtualMachineError("reset") {};
        var middle = pool.acquire();
        middle.hook = () -> {
            if (fatal) throw problem;
            throw new IllegalStateException("reset");
        };
        ring.begin(1, 1);
        add(1, 1, pool.acquire());
        add(1, 1, middle);
        add(1, 1, pool.acquire());
        long token = ring.trySend(1, 1, HASH);
        if (fatal) {
            assertSame(problem, assertThrows(VirtualMachineError.class,
                    () -> ring.receive((b, j, c) -> HASH)));
        } else {
            assertEquals(RETIRED, ring.receive((b, j, c) -> HASH));
        }
        assertFalse(ring.tryComplete(1));
        assertEquals(1, middle.resets);
        assertEquals(2, pool.availableCount());
        assertEquals(2, pool.replenish()); // retired plus one never created
        assertEquals(NONE, ring.cancel(token));
        noDuplicateRelease();
    }

    @Test
    void twoFatalResetsStillReleaseLastChunkAndPreserveWriterFailure() {
        var error = new VirtualMachineError("writer") {};
        var one = new VirtualMachineError("first") {};
        var two = new VirtualMachineError("second") {};
        var a = pool.acquire();
        var b = pool.acquire();
        a.hook = () -> { throw one; };
        b.hook = () -> { throw two; };
        ring.begin(1, 1);
        add(1, 1, a);
        add(1, 1, b);
        add(1, 1, pool.acquire());
        ring.trySend(1, 1, HASH);
        assertSame(error, assertThrows(VirtualMachineError.class,
                () -> ring.receive((id, j, chunks) -> { throw error; })));
        assertArrayEquals(new Throwable[]{one, two}, error.getSuppressed());
        assertEquals(1, pool.availableCount());
        assertFalse(ring.tryComplete(1));
        assertTrue(ring.shutdown());
    }

    @Test
    void partialSendAbandonsBatchButNotTheWritersBorrow() throws Exception {
        ring.begin(1, 2);
        add(1, 1, pool.acquire());
        long token = ring.trySend(1, 1, HASH);
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var task = new FutureTask<>(() -> ring.receive((b, j, data) -> {
            entered.countDown();
            await(finish);
            assertEquals(1, data.get(0).tracker.currentRefCount());
            return HASH;
        }));
        Thread.startVirtualThread(task);
        try {
            await(entered);
            var unsent = pool.acquire();
            add(1, 2, unsent);
            assertEquals(NOT_SENT, ring.trySend(1, 2, HASH));
            assertEquals(1, unsent.tracker.currentRefCount());
            assertEquals(ABANDONED, ring.discardStaged(1, 2));
            assertEquals(NONE, ring.discardStaged(1, 2));
            assertEquals(NONE, ring.cancel(token));
            assertEquals(1, pool.availableCount());
            assertFalse(ring.tryComplete(1));
            ring.begin(2, 1);
        } finally {
            finish.countDown();
        }
        assertEquals(ABANDONED, task.get(3, SECONDS));
        assertEquals(2, pool.availableCount());
        add(2, 1, pool.acquire());
        assertNotEquals(NOT_SENT, ring.trySend(2, 1, HASH));
        assertEquals(NONE, ring.cancel(token));
        assertEquals(ACCEPTED, ring.receive((b, j, c) -> HASH));
        assertTrue(ring.tryComplete(2));
        noDuplicateRelease();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(3, SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void fullReturnChannelAndAbandonedAcksNeverCompleteANewerBatch() {
        ring.begin(1, 2);
        add(1, 1, pool.acquire());
        ring.trySend(1, 1, HASH);
        assertEquals(ACCEPTED, ring.receive((b, j, c) -> HASH));
        add(1, 2, pool.acquire());
        ring.trySend(1, 2, HASH);
        assertEquals(REPLY_FULL, ring.receive((b, j, c) -> HASH));
        assertFalse(ring.tryComplete(1));
        ring.begin(2, 1);
        add(2, 1, pool.acquire());
        ring.trySend(2, 1, HASH);
        assertFalse(ring.tryComplete(2));
        assertEquals(ACCEPTED, ring.receive((b, j, c) -> HASH));
        assertTrue(ring.abandon(2));
        assertFalse(ring.tryComplete(2));
        ring.begin(3, 2);
        for (int i = 1; i <= 2; i++) {
            int ordinal = i;
            add(3, ordinal, pool.acquire());
            ring.trySend(3, ordinal, HASH);
            assertEquals(ACCEPTED, ring.receive((b, j, c) -> {
                assertEquals(3, b);
                assertEquals(ordinal, j);
                return HASH;
            }));
            assertEquals(i == 2, ring.tryComplete(3));
        }
        noDuplicateRelease();
    }

    @Test
    void shutdownDoesNotReleaseAClaimedJobOrReportQuiescence() throws Exception {
        ring.begin(1, 1);
        add(1, 1, pool.acquire());
        long token = ring.trySend(1, 1, HASH);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var task = new FutureTask<>(() -> ring.receive((b, j, c) -> {
            entered.countDown();
            await(resume);
            return HASH;
        }));
        Thread.startVirtualThread(task);
        try {
            await(entered);
            assertFalse(ring.shutdown());
            assertEquals(NONE, ring.cancel(token));
            assertEquals(0, pool.availableCount());
        } finally {
            resume.countDown();
        }
        assertEquals(ABANDONED, task.get(3, SECONDS));
        assertTrue(ring.shutdown());
        assertFalse(ring.tryComplete(1));
        noDuplicateRelease();
    }

    @Test
    void staleSenderWorkCannotMutateOrSubmitAnotherJob() {
        ring.begin(1, 1);
        assertTrue(ring.abandon(1));
        ring.begin(2, 2);
        var a = pool.acquire();
        var b = pool.acquire();
        add(2, 1, a);
        assertThrows(IllegalStateException.class, () -> add(1, 1, b));
        assertEquals(NOT_SENT, ring.trySend(1, 1, HASH));
        assertNotEquals(NOT_SENT, ring.trySend(2, 1, HASH));
        assertEquals(ACCEPTED, ring.receive((batch, job, chunks) -> HASH));
        assertFalse(ring.tryComplete(2));
        assertThrows(IllegalStateException.class, () -> add(2, 1, b));
        add(2, 2, b);
        assertEquals(NONE, ring.discardStaged(2, 1));
        assertEquals(NOT_SENT, ring.trySend(2, 1, HASH));
        assertNotEquals(NOT_SENT, ring.trySend(2, 2, HASH));
        assertEquals(ACCEPTED, ring.receive((batch, job, chunks) -> HASH));
        assertTrue(ring.tryComplete(2));
        noDuplicateRelease();
    }

    @Test
    void aBorrowCanBeMovedOnlyOnceEvenAcrossChannels() {
        var other = new ServiceJobRing<Chunk>(1, 1, 1);
        ring.begin(1, 2);
        other.begin(1, 1);
        var item = pool.acquire();
        long stamp = item.tracker.stamp();
        add(1, 1, item);
        long token = ring.trySend(1, 1, HASH);
        assertThrows(IllegalArgumentException.class, () -> ring.stage(1, 2, item, stamp));
        assertThrows(IllegalArgumentException.class, () -> other.stage(1, 1, item, stamp));
        assertEquals(NONE, other.discardStaged(1, 1));
        assertEquals(ABANDONED, ring.cancel(token));
        var fresh = pool.acquire();
        assertSame(item, fresh);
        other.stage(1, 1, fresh, fresh.tracker.stamp());
        assertEquals(ABANDONED, other.discardStaged(1, 1));
        noDuplicateRelease();
    }

    @Test
    void fatalCleanupEscapesNonfatalWriterFailureAfterSiblingRelease() {
        var processing = new IllegalStateException("write");
        var fatal = new VirtualMachineError("cleanup") {};
        var first = pool.acquire();
        first.hook = () -> { throw fatal; };
        ring.begin(1, 1);
        add(1, 1, first);
        add(1, 1, pool.acquire());
        ring.trySend(1, 1, HASH);
        assertSame(fatal, assertThrows(VirtualMachineError.class,
                () -> ring.receive((b, j, chunks) -> { throw processing; })));
        assertArrayEquals(new Throwable[]{processing}, fatal.getSuppressed());
        assertFalse(ring.tryComplete(1));
        assertEquals(1, pool.availableCount());
        assertTrue(ring.shutdown());
    }
}
