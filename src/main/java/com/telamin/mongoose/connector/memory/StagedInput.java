// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.connector.memory;

import com.telamin.mongoose.internal.QueuePayload;
import com.telamin.mongoose.dutycycle.ManagedAccess;
import lombok.extern.java.Log;

import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One producer reference per accepted item. Only the owner polls, including during
 * terminal cleanup after the original owner has joined. Never hold the admission
 * lock across a mapper, pool reset, or other application callback.
 */
@Log
public final class StagedInput<T> {
    private static final int MAX_PER_TURN = 64;
    private final ConcurrentLinkedQueue<T> pending = new ConcurrentLinkedQueue<>();
    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong refused = new AtomicLong();
    private final boolean strict;
    // A handler pipe's producers are processors, which shutdown drains after source removal.
    private volatile boolean pipe;
    // A pre-start offer must serialize with cancellation. Once placement is
    // known, ordinary sources only pay for one dispatch to the open policy.
    private static final Policy PENDING = new Policy();
    private static final Policy OPEN = new Policy() {
        @Override <E> boolean offer(StagedInput<E> input, E item) {
            return input.enqueue(item);
        }
        @Override boolean tryBeginImmediate(StagedInput<?> input) {
            input.accepted.incrementAndGet();
            return true;
        }
    };

    private volatile Policy policy = PENDING;
    // An accepted ordinary mailbox entry owns its delegate before start() opens the policy.
    private int ordinaryClaims;

    private static class Policy {
        <E> boolean offer(StagedInput<E> input, E item) {
            synchronized (input.pending) {
                return input.cutoff() < 0 && input.enqueue(item);
            }
        }

        boolean tryBeginImmediate(StagedInput<?> input) {
            synchronized (input.pending) {
                if (input.foreignOwner()) throw new IllegalStateException("use offer from outside the co-host owner");
                if (input.cutoff() >= 0) return false;
                input.accepted.incrementAndGet();
                return true;
            }
        }

        <E> int drain(StagedInput<E> input, InMemoryEventSource<E> source) {
            int count = 0;
            E item;
            while ((item = input.pending.poll()) != null) {
                source.publishItem(item);
                count++;
            }
            return count;
        }
    }

    private static final class Gate extends Policy {
        volatile Thread owner;
        volatile long cutoff = -1;
        volatile boolean discarding;
        volatile boolean claimed;
        long deadline;
        volatile boolean timed;
        final AtomicLong discarded = new AtomicLong();
        final AtomicLong releaseFailures = new AtomicLong();

        @Override <E> int drain(StagedInput<E> input, InMemoryEventSource<E> source) {
            if (discarding) return 0;
            // Dedicated strict feeds also need to yield so their owner can fence admission.
            int count = 0;
            E item;
            while (count < MAX_PER_TURN && (!timed || System.nanoTime() - deadline < 0)
                    && (item = input.pending.poll()) != null) {
                source.publishItem(item);
                count++;
            }
            return count;
        }
    }

    StagedInput(boolean strict) {
        this.strict = strict;
        if (strict) policy = new Gate();
    }

    public static <E> StagedInput<E> of(InMemoryEventSource<E> source) {
        return source.staging;
    }

    private synchronized Gate managed() {
        if (policy instanceof Gate gate) return gate;
        var gate = new Gate();
        policy = gate;
        return gate;
    }

    /** A source can have only one pending or live managed registration, across groups. */
    public synchronized void claim(ManagedAccess access) {
        Objects.requireNonNull(access);
        if (ordinaryClaims != 0 || policy == OPEN || managed().claimed) throw new IllegalStateException("input already owned");
        synchronized (pending) {
            // A refused initial attachment remains fenced until explicit re-registration.
            if (cutoff() >= 0) {
                if (!empty() || releaseFailures() != 0) throw new IllegalStateException("input cleanup incomplete");
                accepted.set(0);
                published.set(0);
                policy = new Gate();
            }
            managed().claimed = true;
        }
    }

    public synchronized void allowRetry(ManagedAccess access) {
        Objects.requireNonNull(access);
        managed().claimed = false;
    }

    public synchronized void claimOrdinary(ManagedAccess access) {
        Objects.requireNonNull(access);
        checkOrdinary();
        ordinaryClaims++;
    }

    public synchronized void ordinaryOfferRefused(ManagedAccess access) {
        Objects.requireNonNull(access);
        ordinaryClaims--;
    }

    /** A refused managed source needs a fresh managed claim to reopen admission. */
    public static void checkOrdinaryRegistration(Object instance) {
        if (instance instanceof InMemoryEventSource<?> source) source.staging.checkOrdinary();
    }

    private void checkOrdinary() {
        if (policy instanceof Gate gate && (gate.claimed || gate.cutoff >= 0)) {
            throw new IllegalStateException("cannot register a managed or fenced in-memory source as an ordinary feed");
        }
    }

    public void bindSharedOwner(ManagedAccess access, Thread owner) {
        Objects.requireNonNull(access);
        managed().owner = Objects.requireNonNull(owner);
    }

    synchronized void started() {
        if (policy == PENDING) policy = OPEN;
    }

    boolean foreignOwner() {
        return policy instanceof Gate gate && gate.owner != null && gate.owner != Thread.currentThread();
    }

    public boolean tryOffer(T item) { return item != null && policy.offer(this, item); }

    private boolean enqueue(T item) {
        accepted.incrementAndGet();
        return pending.offer(item);
    }

    void beginImmediate() {
        if (!policy.tryBeginImmediate(this)) throw new IllegalStateException("feed has stopped admitting input");
    }
    boolean tryBeginImmediate() { return policy.tryBeginImmediate(this); }
    void markPipe() { pipe = true; }
    public boolean pipe() { return pipe; }
    public long refused() { return refused.get(); }

    /** A write that was never accepted: count it and return the producer's reference, exactly once. */
    void refuse(T item) {
        refused.incrementAndGet();
        try {
            var tracker = QueuePayload.trackerOf(item);
            if (tracker != null) tracker.releaseReference();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failed) {
            if (policy instanceof Gate g && g.releaseFailures.incrementAndGet() == 1) {
                log.log(java.util.logging.Level.WARNING, "refused reference release failed", failed);
            }
        }
    }
    int drain(InMemoryEventSource<T> source) { return policy.drain(this, source); }
    void attempted() { published.incrementAndGet(); }
    boolean caughtUp() { return published.get() == accepted.get(); }
    public long accepted() { return accepted.get(); }
    public long published() { return published.get(); }
    public long cutoff() { return policy instanceof Gate gate ? gate.cutoff : -1; }
    public long discarded() { return policy instanceof Gate gate ? gate.discarded.get() : 0; }
    public long releaseFailures() { return policy instanceof Gate gate ? gate.releaseFailures.get() : 0; }
    public boolean empty() { return published.get() + discarded() == accepted.get(); }
    public boolean strict() { return strict; }

    private void fenceInput() {
        Gate g = managed();
        synchronized (pending) {
            if (g.cutoff < 0) g.cutoff = accepted.get();
        }
    }

    public void fenceForDrain(ManagedAccess access, long deadline) {
        Objects.requireNonNull(access);
        Gate g = managed();
        if (!strict && !g.timed) {
            g.deadline = deadline;
            g.timed = true;
        }
        fenceInput();
    }

    /** Terminal only. Never use this for a retryable strict input timeout. */
    public void terminate(ManagedAccess access) {
        Objects.requireNonNull(access);
        managed().discarding = true;
        fenceInput();
    }

    public void discardStaged(ManagedAccess access, int limit) {
        Objects.requireNonNull(access);
        if (!(policy instanceof Gate g) || g.cutoff < 0 || (strict && !g.discarding)) return;
        g.discarding = true;
        for (int i = 0; i < limit; i++) {
            T item = pending.poll();
            if (item == null) return;
            try {
                var tracker = QueuePayload.trackerOf(item);
                if (tracker != null) tracker.releaseReference();
            } catch (VirtualMachineError fatal) {
                g.releaseFailures.incrementAndGet();
                throw fatal;
            } catch (Throwable failed) {
                // The reset callback may already have returned the reference.
                if (g.releaseFailures.incrementAndGet() == 1) {
                    log.log(java.util.logging.Level.WARNING, "staged reference release failed", failed);
                }
            } finally {
                g.discarded.incrementAndGet();
            }
        }
    }
}
