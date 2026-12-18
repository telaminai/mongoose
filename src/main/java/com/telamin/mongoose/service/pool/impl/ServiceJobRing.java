// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.PoolAware;

import java.security.MessageDigest;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Bounded single-sender, single-writer service channel. Not for framework fan-out.
 * The first begin binds the sender thread. Stage only exclusively owned, unretained
 * borrows. Do not access them again, including through aliases. A successful send
 * moves ownership at the FILLED CAS, possibly before trySend returns.
 *
 * <p>One batch at a time. Job numbers are unique increasing ordinals within a batch.
 * Only tryComplete grants permission to publish, never a write or an acknowledgement
 * alone. The sender must abandon a missing/timed-out completion, discard any unsent
 * chunks, and use a higher batch id for a retry. Abandoned writes are orphans.
 * This channel does not implement storage durability or checkpoint publication.
 */
public final class ServiceJobRing<T extends PoolAware> {
    public static final long NOT_SENT = -1;

    public enum Result {
        NONE, ACCEPTED, ABANDONED, INVALID_BORROW, DIGEST_MISMATCH, RETIRED, REPLY_FULL
    }

    /** Read-only for the dynamic extent of write only. Never save the view or its chunks. */
    public interface Chunks<T> {
        int size();
        T get(int index);
    }

    @FunctionalInterface
    public interface Writer<T> {
        /** Write uncommitted data and return its actual SHA-256 digest (a reusable array is fine). */
        byte[] write(long batch, int job, Chunks<T> chunks);
    }

    private static final int EMPTY = 0, FILLING = 1, FILLED = 2, CLAIMED = 3,
            CANCELLED = 4, DRAINED = 5, STOPPED = 6, STOPPING = 7;
    private static final int SHIFT = 3;
    private static final long MAX_TOKEN = Long.MAX_VALUE >>> SHIFT;
    private static final long CLOSED = -1;
    private final Slot<T>[] slots;
    private final AtomicLongArray replies;
    private volatile long head;
    private final AtomicLong active = new AtomicLong(); // 0 idle, positive batch id, -1 shutdown
    private final AtomicReference<Thread> sender = new AtomicReference<>();
    private final AtomicBoolean receiving = new AtomicBoolean();
    private final AtomicLong failures = new AtomicLong();

    // Sender-owned; no other thread may inspect staging even during shutdown.
    private Descriptor<T> staged;
    private long lastBatch;
    private int expected, sent, acknowledged, cursor;
    private boolean cleaning;
    private volatile long sequence;

    private static final class Slot<T extends PoolAware> {
        // High bits encode version * capacity + slot index. Never wrap.
        final AtomicLong state;
        volatile long order;
        Descriptor<T> descriptor;

        Slot(int index, int maxChunks) {
            state = new AtomicLong((long) index << SHIFT);
            descriptor = new Descriptor<>(maxChunks);
        }
    }

    @SuppressWarnings("unchecked")
    public ServiceJobRing(int capacity, int maxChunksPerJob, int replyCapacity) {
        if (capacity <= 0 || maxChunksPerJob <= 0 || replyCapacity <= 0) {
            throw new IllegalArgumentException("Positive ring, chunk and reply limits required");
        }
        slots = new Slot[capacity];
        for (int i = 0; i < capacity; i++) slots[i] = new Slot<>(i, maxChunksPerJob);
        staged = new Descriptor<>(maxChunksPerJob);
        replies = new AtomicLongArray(replyCapacity);
    }

    private void checkSender() {
        if (sender.get() != Thread.currentThread() || cleaning) {
            throw new IllegalStateException("Requires the non-reentrant sender");
        }
    }

    /** Begin one batch. Ids must be strictly increasing and positive. */
    public void begin(long batch, int jobs) {
        if (batch <= 0 || jobs <= 0) throw new IllegalArgumentException("Invalid batch");
        sender.compareAndSet(null, Thread.currentThread());
        checkSender();
        if (staged.size != 0 || batch <= lastBatch || !active.compareAndSet(0, batch)) {
            throw new IllegalStateException("Pending work, reused batch id or closed channel");
        }
        head = sequence; // previous batches have no credit in this batch
        lastBatch = batch;
        expected = jobs;
        sent = acknowledged = 0;
    }

    /** On success this borrow belongs to sender staging. On rejection nothing is added. */
    public void stage(long batch, int ordinal, T chunk, long stamp) {
        checkSender();
        if (batch <= 0 || active.get() != batch || sent == expected || ordinal != sent + 1) {
            throw new IllegalStateException("No matching open job");
        }
        cleaning = true;
        try {
            staged.add(chunk, stamp);
        } finally {
            cleaning = false;
        }
    }

    /** Returns a channel-local token or NOT_SENT. A full ring abandons the batch.
     * On failure the sender still owns staging: call discardStaged once. */
    public long trySend(long batch, int ordinal, byte[] expectedDigest) {
        checkSender();
        if (batch <= 0 || batch != active.get() || ordinal != sent + 1) return NOT_SENT;
        if (staged.size == 0) throw new IllegalStateException("Empty job");
        if (expectedDigest.length != 32) throw new IllegalArgumentException("Expected SHA-256");
        if (sequence != Long.MAX_VALUE && staged.valid()) {
            for (int n = 0; n < slots.length; n++) {
                Slot<T> slot = slots[cursor];
                if (++cursor == slots.length) cursor = 0;
                long empty = slot.state.get();
                if (mode(empty) != EMPTY || !slot.state.compareAndSet(empty, empty | FILLING)) continue;
                // Swap already allocated buffers before publishing. Shutdown can veto
                // a fill but must never inspect or clean a producer's private descriptor.
                Descriptor<T> job = staged;
                staged = slot.descriptor;
                slot.descriptor = job;
                job.batch = batch;
                job.job = sent + 1;
                System.arraycopy(expectedDigest, 0, job.digest, 0, job.digest.length);
                slot.order = ++sequence;
                if (active.get() == batch && slot.state.compareAndSet(empty | FILLING, empty | FILLED)) {
                    sent++;
                    return empty >>> SHIFT;
                }
                slot.descriptor = staged;
                staged = job;
                if (!slot.state.compareAndSet(empty | FILLING, empty)) slot.state.set(STOPPED);
                return NOT_SENT;
            }
        }
        fail(batch);
        return NOT_SENT;
    }

    /** No reference moved on failed send. Retrying this cleanup is a no-op. */
    public Result discardStaged(long batch, int ordinal) {
        checkSender();
        if (batch != lastBatch || ordinal != sent + 1 || staged.size == 0) return Result.NONE;
        active.compareAndSet(lastBatch, 0);
        cleaning = true;
        try {
            return staged.release(Result.ABANDONED, null);
        } finally {
            cleaning = false;
        }
    }

    /** Sender timeout or partial batch abort. In-flight writers retain their cleanup duty. */
    public boolean abandon(long batch) {
        checkSender();
        return batch > 0 && active.compareAndSet(batch, 0);
    }

    /** Only the original slot version can be cancelled; a successful cancel does the cleanup. */
    public Result cancel(long token) {
        checkSender();
        if (token < 0 || token > MAX_TOKEN) return Result.NONE;
        Slot<T> slot = slots[(int) (token % slots.length)];
        cleaning = true;
        try {
            return finish(slot, token << SHIFT, CANCELLED, null);
        } finally {
            cleaning = false;
        }
    }

    private static int mode(long word) {
        return (int) (word & 7);
    }

    /** Poll the oldest published job. A lost race is a miss, not permission to retry its token. */
    public Result receive(Writer<T> writer) {
        Objects.requireNonNull(writer);
        if (!receiving.compareAndSet(false, true)) throw new IllegalStateException("Concurrent writer");
        try {
            long bound = sequence;
            Slot<T> first = null;
            long ticket = 0;
            for (Slot<T> slot : slots) {
                long word = slot.state.get();
                if (mode(word) != FILLED) continue;
                long order = slot.order;
                if (order <= bound && word == slot.state.get()) {
                    first = slot;
                    ticket = word & ~7L;
                    bound = order - 1;
                }
            }
            return first == null ? Result.NONE : finish(first, ticket, CLAIMED, writer);
        } finally {
            receiving.set(false);
        }
    }

    private Result finish(Slot<T> slot, long ticket, int winner, Writer<T> writer) {
        if (!slot.state.compareAndSet(ticket | FILLED, ticket | winner)) return Result.NONE;
        Descriptor<T> job = slot.descriptor;
        long batch = job.batch;
        long order = slot.order;
        Result result = Result.ABANDONED;
        try {
            Throwable primary = null;
            try {
                if (winner == CLAIMED && active.get() == batch) {
                    if (!job.valid()) {
                        result = Result.INVALID_BORROW;
                    } else {
                        byte[] actual = writer.write(batch, job.job, job);
                        result = MessageDigest.isEqual(job.digest, actual)
                                ? Result.ACCEPTED : Result.DIGEST_MISMATCH;
                    }
                }
            } catch (Throwable failure) {
                primary = failure;
            }
            result = job.release(result, primary);
        } catch (Throwable failure) {
            fail(batch);
            throw failure;
        } finally {
            long token = ticket >>> SHIFT;
            long next = winner == DRAINED || token > MAX_TOKEN - slots.length
                    ? STOPPED : (token + slots.length) << SHIFT;
            if (!slot.state.compareAndSet(ticket | winner, next)) {
                throw new IllegalStateException("Lost job ownership");
            }
        }
        // Only local scalars survive slot reuse. A reply is the unique send order,
        // never a reusable descriptor. Old orders cannot consume the new batch's
        // credits or complete it, even if a late writer publishes after begin.
        if (result == Result.ACCEPTED) {
            if (active.get() != batch) return Result.ABANDONED;
            if (order - head <= replies.length()) {
                replies.set((int) (order % replies.length()), order);
                return result;
            }
            result = Result.REPLY_FULL;
        }
        if (result == Result.ABANDONED) active.compareAndSet(batch, 0);
        else fail(batch);
        return result;
    }

    private void fail(long batch) {
        active.compareAndSet(batch, 0);
        failures.incrementAndGet();
    }

    /** Count failed jobs/offers without formatting any payload. */
    public long failures() {
        return failures.get();
    }

    /** Drain replies even before the last send. Exactly one successful call per complete batch. */
    public boolean tryComplete(long batch) {
        checkSender();
        if (batch <= 0 || active.get() != batch) return false;
        while (acknowledged < sent) {
            long next = head + 1;
            if (replies.get((int) (next % replies.length())) != next) break;
            acknowledged++;
            head = next;
        }
        return sent == expected && acknowledged == expected && active.compareAndSet(batch, 0);
    }

    /**
     * Either side may stop admission and drain. Never wait for a paused filler or
     * writer: retry until true. Sender-owned staging still requires discardStaged.
     */
    public boolean shutdown() {
        active.set(CLOSED);
        boolean done = true;
        Throwable failure = null;
        for (Slot<T> slot : slots) {
            long word = slot.state.get();
            switch (mode(word)) {
                case EMPTY -> done &= slot.state.compareAndSet(word, STOPPED);
                case FILLING -> {
                    slot.state.compareAndSet(word, STOPPING);
                    done = false;
                }
                case FILLED -> {
                    try {
                        if (finish(slot, word & ~7L, DRAINED, null) == Result.NONE) done = false;
                    } catch (Throwable cleanup) {
                        failure = combine(failure, cleanup);
                    }
                }
                case STOPPED -> { }
                default -> done = false;
            }
        }
        if (failure != null) throw propagate(failure);
        return done;
    }

    private static Throwable combine(Throwable first, Throwable next) {
        if (first == null || first == next) return next;
        if (next instanceof VirtualMachineError && !(first instanceof VirtualMachineError)) {
            next.addSuppressed(first);
            return next;
        }
        first.addSuppressed(next);
        return first;
    }

    private static RuntimeException propagate(Throwable failure) {
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) return runtime;
        return new IllegalStateException(failure);
    }

    private static final class Descriptor<T extends PoolAware> implements Chunks<T> {
        final PoolAware[] chunks;
        final PoolTracker<?>[] owners;
        final long[] stamps;
        final byte[] digest = new byte[32];
        long batch;
        int job, size;

        Descriptor(int limit) {
            chunks = new PoolAware[limit];
            owners = new PoolTracker<?>[limit];
            stamps = new long[limit];
        }

        void add(T chunk, long stamp) {
            if (size == chunks.length) throw new IllegalStateException("Job is full");
            PoolTracker<?> tracker = chunk.getPoolTracker();
            if (tracker == null || !tracker.reserveMove(chunk, stamp)) {
                throw new IllegalArgumentException("Invalid, duplicate or shared borrow");
            }
            chunks[size] = chunk;
            owners[size] = tracker;
            stamps[size++] = stamp;
        }

        boolean valid() {
            for (int i = 0; i < size; i++) {
                if (!owners[i].soleOwner(chunks[i], stamps[i])) return false;
            }
            return true;
        }

        @Override
        public int size() {
            return size;
        }

        @Override
        @SuppressWarnings("unchecked")
        public T get(int index) {
            Objects.checkIndex(index, size);
            if (!owners[index].soleOwner(chunks[index], stamps[index])) {
                throw new IllegalStateException("Stale service chunk");
            }
            return (T) chunks[index];
        }

        Result release(Result result, Throwable failure) {
            for (int i = 0; i < size; i++) {
                try {
                    switch (owners[i].releaseMoved(chunks[i], stamps[i])) {
                        case INVALID -> result = Result.INVALID_BORROW;
                        case RETIRED -> result = Result.RETIRED;
                        case RETURNED -> { }
                    }
                } catch (Throwable cleanup) {
                    failure = combine(failure, cleanup);
                } finally {
                    chunks[i] = null;
                    owners[i] = null;
                }
            }
            size = 0;
            if (failure != null) throw propagate(failure);
            return result;
        }
    }
}
