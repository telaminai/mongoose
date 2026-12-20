// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.connector.memory;

import com.telamin.mongoose.internal.QueuePayload;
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
    private final boolean strict;
    // A pre-start offer must serialize with cancellation. Once placement is
    // known, ordinary sources only pay for one dispatch to the open policy.
    private static final Policy PENDING = new Policy();
    private static final Policy OPEN = new Policy() {
        @Override <E> boolean offer(StagedInput<E> input, E item) {
            return input.enqueue(item);
        }
        @Override void beginImmediate(StagedInput<?> input) {
            input.accepted.incrementAndGet();
        }
    };

    private volatile Policy policy = PENDING;

    private static class Policy {
        <E> boolean offer(StagedInput<E> input, E item) {
            synchronized (input.pending) {
                return input.cutoff() < 0 && input.enqueue(item);
            }
        }

        void beginImmediate(StagedInput<?> input) {
            synchronized (input.pending) {
                if (input.foreignOwner()) throw new IllegalStateException("use offer from outside the co-host owner");
                if (input.cutoff() >= 0) throw new IllegalStateException("feed has stopped admitting input");
                input.accepted.incrementAndGet();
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
        long deadline;
        volatile boolean timed;
        volatile long discarded;
        volatile long releaseFailures;

        @Override <E> int drain(StagedInput<E> input, InMemoryEventSource<E> source) {
            if (discarding) return 0;
            if (owner == null) return super.drain(input, source);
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

    public void bindSharedOwner(Thread owner) {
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

    void beginImmediate() { policy.beginImmediate(this); }
    int drain(InMemoryEventSource<T> source) { return policy.drain(this, source); }
    void attempted() { published.incrementAndGet(); }
    boolean caughtUp() { return published.get() == accepted.get(); }
    public long accepted() { return accepted.get(); }
    public long published() { return published.get(); }
    public long cutoff() { return policy instanceof Gate gate ? gate.cutoff : -1; }
    public long discarded() { return policy instanceof Gate gate ? gate.discarded : 0; }
    public long releaseFailures() { return policy instanceof Gate gate ? gate.releaseFailures : 0; }
    public boolean empty() { return published.get() + discarded() == accepted.get(); }
    public boolean strict() { return strict; }

    public void fenceInput() {
        Gate g = managed();
        synchronized (pending) {
            if (g.cutoff < 0) g.cutoff = accepted.get();
        }
    }

    public void fenceForDrain(long deadline) {
        Gate g = managed();
        if (!strict && !g.timed) {
            g.deadline = deadline;
            g.timed = true;
        }
        fenceInput();
    }

    /** Terminal only. Never use this for a retryable strict input timeout. */
    public void terminate() {
        managed().discarding = true;
        fenceInput();
    }

    public void discardStaged(int limit) {
        if (!(policy instanceof Gate g) || g.cutoff < 0 || (strict && !g.discarding)) return;
        g.discarding = true;
        for (int i = 0; i < limit; i++) {
            T item = pending.poll();
            if (item == null) return;
            try {
                var tracker = QueuePayload.trackerOf(item);
                if (tracker != null) tracker.releaseReference();
            } catch (VirtualMachineError fatal) {
                g.releaseFailures++;
                throw fatal;
            } catch (Throwable failed) {
                // The reset callback may already have returned the reference.
                if (++g.releaseFailures == 1) {
                    log.log(java.util.logging.Level.WARNING, "staged reference release failed", failed);
                }
            } finally {
                g.discarded++;
            }
        }
    }
}
