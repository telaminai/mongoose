// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.pool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.telamin.mongoose.pool.MoveTraceTest.Actor.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Event oracle for a capacity-one service channel. These are positive and negative controls
 * for the oracle, not evidence that a particular transport implements the move protocol.
 * Feed it observed events, including accesses and cleanup, not just send return values.
 */
class MoveTraceTest {
    enum Actor { SENDER, RECEIVER, DRAINER }
    record Ref(int objectId, int trackerId, long stamp) {}
    private static final Ref A = new Ref(1, 10, 1);
    private static final Ref B = new Ref(2, 20, 1);
    private static final Ref C = new Ref(3, 30, 1);

    static final class Trace {
        private long version;
        private Actor owner;
        private List<Ref> descriptor;
        private final Set<Ref> pending = new HashSet<>();
        private final Set<Ref> stale = new HashSet<>();
        private boolean failed;
        private boolean publishable;
        private boolean abandoned;

        // FILLED is the transfer point, not the subsequent return to the caller.
        void filled(long token, Ref... refs) {
            assertEquals(version, token, "wrong send version");
            assertNull(descriptor, "overwrote a live slot");
            assertTrue(refs.length > 0);
            var objects = new HashSet<Integer>();
            var trackers = new HashSet<Integer>();
            for (Ref ref : refs) {
                assertTrue(objects.add(ref.objectId()), "duplicate chunk");
                assertTrue(trackers.add(ref.trackerId()), "aliased tracker");
            }
            descriptor = List.of(refs);
            pending.addAll(descriptor);
            abandoned = false;
            failed = publishable = false;
        }

        // Only successful claim, cancel or drain transitions are recorded here.
        void won(long token, Actor actor) {
            assertEquals(version, token, "late token");
            assertNotNull(descriptor);
            assertNull(owner, "two owners");
            owner = actor;
        }

        void stale(Ref ref) {
            assertTrue(pending.contains(ref));
            stale.add(ref);
            failed = true;
        }

        void read(Actor actor, Ref ref) {
            assertEquals(owner, actor, "read without ownership");
            assertTrue(pending.contains(ref), "read outside borrow");
            assertFalse(stale.contains(ref), "read stale bytes");
        }

        void released(Actor actor, Ref ref) {
            assertEquals(owner, actor, "release without ownership");
            assertFalse(stale.contains(ref), "decremented a newer borrow");
            assertTrue(pending.remove(ref), "duplicate or foreign release");
        }

        void retired(Actor actor, Ref ref) {
            released(actor, ref);
            failed = true;
        }

        void digestMismatch() { failed = true; }

        // A partially sent batch can fail while the receiver still owns this job.
        void abandoned(long token) {
            assertEquals(version, token);
            assertNotNull(descriptor);
            abandoned = true;
        }

        void empty(long token) {
            assertEquals(version, token);
            assertNotNull(owner);
            assertEquals(stale, pending, "valid sibling left outstanding");
            publishable = owner == RECEIVER && !failed && !abandoned;
            pending.clear();
            stale.clear();
            descriptor = null;
            owner = null;
            version = Math.incrementExact(version);
        }

        void published(long jobVersion) {
            assertTrue(publishable && version - 1 == jobVersion, "incomplete, cancelled or failed job");
            publishable = false;
        }
    }

    @Test
    void earlyConsumerCanFinishBeforeSendReturns() {
        Trace trace = new Trace();
        trace.filled(0, A);
        trace.won(0, RECEIVER);
        trace.read(RECEIVER, A);
        trace.released(RECEIVER, A);
        trace.empty(0);
        assertThrows(AssertionError.class, () -> trace.read(SENDER, A));
        assertThrows(AssertionError.class, () -> trace.released(SENDER, A));
        trace.published(0);
    }

    @ParameterizedTest
    @EnumSource(Actor.class)
    void onlyTheWinnerMayCleanUpAndSlotCannotBeReusedUntilThen(Actor winner) {
        Trace trace = new Trace();
        trace.filled(0, A);
        trace.won(0, winner);
        for (Actor other : Actor.values()) {
            assertThrows(AssertionError.class, () -> trace.won(0, other));
            if (other != winner) assertThrows(AssertionError.class, () -> trace.released(other, A));
        }
        assertThrows(AssertionError.class, () -> trace.empty(0));
        assertThrows(AssertionError.class, () -> trace.filled(0, B));
        trace.released(winner, A);
        assertThrows(AssertionError.class, () -> trace.released(winner, A));
        trace.empty(0);
        if (winner != RECEIVER) assertThrows(AssertionError.class, () -> trace.published(0));
        trace.filled(1, B);
        for (Actor old : Actor.values()) assertThrows(AssertionError.class, () -> trace.won(0, old));
        trace.won(1, RECEIVER);
        trace.released(RECEIVER, B);
        trace.empty(1);
        trace.published(1);
    }

    @Test
    void equalStampsDoNotIdentifyChunks() {
        assertThrows(AssertionError.class, () -> new Trace().filled(0, A, A));
        assertThrows(AssertionError.class, () -> new Trace().filled(0, A, new Ref(2, 10, 1)));
        Trace trace = new Trace();
        trace.filled(0, A, B);
        trace.won(0, RECEIVER);
        assertThrows(AssertionError.class, () -> trace.released(RECEIVER, new Ref(1, 20, 1)));
        trace.released(RECEIVER, A);
        trace.released(RECEIVER, B);
        trace.empty(0);
        trace.published(0);
    }

    @Test
    void fullSecondOfferAndDelayedCompletionCannotReviveAnAbandonedBatch() {
        Trace trace = new Trace();
        trace.filled(0, A);
        trace.won(0, RECEIVER);
        // B was never transferred. Cancel the batch, not the receiver's ownership of A.
        assertThrows(AssertionError.class, () -> trace.filled(0, B));
        trace.abandoned(0);
        assertThrows(AssertionError.class, () -> trace.won(0, SENDER));
        trace.released(RECEIVER, A);
        trace.empty(0);
        assertThrows(AssertionError.class, () -> trace.published(0));
        trace.filled(1, C);
        trace.won(1, RECEIVER);
        trace.released(RECEIVER, C);
        trace.empty(1);
        assertThrows(AssertionError.class, () -> trace.published(0));
        trace.published(1);
    }

    @Test
    void mixedChainNeverReadsOrDecrementsTheNewBorrow() {
        Trace trace = new Trace();
        trace.filled(0, A, B, C);
        trace.won(0, RECEIVER);
        trace.stale(B);
        assertThrows(AssertionError.class, () -> trace.read(RECEIVER, B));
        assertThrows(AssertionError.class, () -> trace.released(RECEIVER, B));
        trace.released(RECEIVER, A);
        assertThrows(AssertionError.class, () -> trace.empty(0));
        trace.released(RECEIVER, C);
        trace.empty(0);
        assertThrows(AssertionError.class, () -> trace.published(0));
    }

    @Test
    void digestMismatchSuppressesPublicationEvenWhenEveryReleaseSucceeds() {
        Trace trace = new Trace();
        trace.filled(0, A, B);
        trace.won(0, RECEIVER);
        trace.digestMismatch();
        trace.released(RECEIVER, A);
        trace.released(RECEIVER, B);
        trace.empty(0);
        assertThrows(AssertionError.class, () -> trace.published(0));
    }

    @Test
    void midChainRetirementStillRequiresRemainingCleanup() {
        Trace trace = new Trace();
        trace.filled(0, A, B, C);
        trace.won(0, RECEIVER);
        trace.released(RECEIVER, A);
        trace.retired(RECEIVER, B);
        assertThrows(AssertionError.class, () -> trace.published(0));
        assertThrows(AssertionError.class, () -> trace.empty(0));
        trace.released(RECEIVER, C);
        trace.empty(0);
        assertThrows(AssertionError.class, () -> trace.published(0));
    }
}
