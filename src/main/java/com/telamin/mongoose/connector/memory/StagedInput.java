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
    private volatile Gate gate;
    private volatile boolean live;

    // Ordinary active feeds have no shared deadline or loss bookkeeping.
    private static final class Gate {
        volatile Thread owner;
        volatile long cutoff = -1;
        volatile boolean discarding;
        long deadline;
        volatile boolean timed;
        volatile long discarded;
        volatile long releaseFailures;
    }

    StagedInput(boolean strict) {
        this.strict = strict;
        if (strict) gate = new Gate();
    }

    public static <E> StagedInput<E> of(InMemoryEventSource<E> source) {
        return source.staging;
    }

    private synchronized Gate managed() {
        if (gate == null) gate = new Gate();
        return gate;
    }

    public void bindSharedOwner(Thread owner) {
        managed().owner = Objects.requireNonNull(owner);
    }

    void started() { live = true; }

    boolean foreignOwner() {
        Gate g = gate;
        return g != null && g.owner != null && g.owner != Thread.currentThread();
    }

    public boolean tryOffer(T item) {
        if (item == null) return false;
        // The group binds a shared owner before start. A not-yet-started feed can
        // still be cancelled during configuration, so its enqueue must be atomic too.
        if (!live || gate != null) {
            synchronized (pending) {
                Gate g = gate;
                if (g != null && g.cutoff >= 0) return false;
                accepted.incrementAndGet();
                return pending.offer(item);
            }
        }
        accepted.incrementAndGet();
        return pending.offer(item);
    }

    void beginImmediate() {
        if (gate == null && live) {
            accepted.incrementAndGet();
            return;
        }
        synchronized (pending) {
            if (foreignOwner()) throw new IllegalStateException("use offer from outside the co-host owner");
            if (cutoff() >= 0) throw new IllegalStateException("feed has stopped admitting input");
            accepted.incrementAndGet();
        }
    }

    void attempted() { published.incrementAndGet(); }
    boolean caughtUp() { return published.get() == accepted.get(); }
    public long accepted() { return accepted.get(); }
    public long published() { return published.get(); }
    public long cutoff() { return gate == null ? -1 : gate.cutoff; }
    public long discarded() { return gate == null ? 0 : gate.discarded; }
    public long releaseFailures() { return gate == null ? 0 : gate.releaseFailures; }
    public boolean empty() { return published.get() + discarded() == accepted.get(); }
    public boolean strict() { return strict; }

    int drain(InMemoryEventSource<T> source) {
        Gate g = gate;
        if (g != null && g.discarding) return 0;
        int count = 0;
        T item;
        if (g == null || g.owner == null) {
            while ((item = pending.poll()) != null) {
                source.publishItem(item);
                count++;
            }
        } else {
            while (count < MAX_PER_TURN && (!g.timed || System.nanoTime() - g.deadline < 0)
                    && (item = pending.poll()) != null) {
                source.publishItem(item);
                count++;
            }
        }
        return count;
    }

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
        Gate g = gate;
        if (g == null || g.cutoff < 0 || (strict && !g.discarding)) return;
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
