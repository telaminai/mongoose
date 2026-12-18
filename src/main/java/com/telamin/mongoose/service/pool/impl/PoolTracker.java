/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.control.AgentThreads;
import com.telamin.mongoose.service.pool.PoolAware;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

/**
 * One tracker per object for its entire lifetime. A borrow owns one reference;
 * each extra holder must retain before transfer and release exactly once.
 * A stamp identifies a borrow, not an individual holder. No-argument operations
 * cannot distinguish an old reference from a later borrow of the same instance.
 */
public final class PoolTracker<T extends PoolAware> {
    private static final int SHIFT = 24;
    private static final long MASK = (1L << SHIFT) - 1;
    private static final long MAX_STAMP = (1L << 40) - 1;
    private static final int FREE = 1, RETURNING = 2, DETACHED = 3, RETIRED = 4, BINDING = 5;
    private static final int LIVE = 16; // one reference, then increment by one per retain

    private final AtomicLong state = new AtomicLong();
    // Admission history only, not a second lifecycle word. Stamps never wrap;
    // the same single borrow cannot be staged again, even on another channel.
    @SuppressWarnings("rawtypes")
    private static final AtomicLongFieldUpdater<PoolTracker> LAST_MOVE =
            AtomicLongFieldUpdater.newUpdater(PoolTracker.class, "lastMove");
    private volatile long lastMove;
    private ObjectPoolManager<T> pool;
    private T owner;
    private Integer slot; // boxed once at binding for the free-queue hint

    void bind(ObjectPoolManager<T> pool, T owner, Integer slot) {
        // Claim before touching either field. FREE publishes both to borrowers.
        if (!state.compareAndSet(0, BINDING)) throw new IllegalStateException("Tracker already bound");
        this.pool = pool;
        this.owner = owner;
        this.slot = slot;
        state.set(FREE);
    }

    int slot() {
        return slot;
    }

    Integer hint() {
        return slot;
    }

    T owner() {
        return owner;
    }

    private static int status(long word) {
        return (int) (word & MASK);
    }

    boolean borrow(ObjectPoolManager<T> source, T item) {
        long word = state.get();
        if (status(word) != FREE || pool != source || owner != item) {
            source.invalidEntry();
            return false;
        }
        long nextStamp = (word >>> SHIFT) + 1;
        if (nextStamp > MAX_STAMP) {
            if (state.compareAndSet(word, (word & ~MASK) | RETIRED)) pool.retired(slot);
            return false;
        }
        if (state.compareAndSet(word, (nextStamp << SHIFT) | LIVE)) return true;
        source.invalidEntry();
        return false;
    }

    boolean retireFree(ObjectPoolManager<T> source, T item) {
        long word = state.get();
        return status(word) == FREE && pool == source && owner == item
                && state.compareAndSet(word, (word & ~MASK) | RETIRED);
    }

    /** Read only while holding a reference. Keep this value outside the reusable object. */
    public long stamp() {
        long word = state.get();
        if (status(word) < LIVE) throw new IllegalStateException("No live borrow");
        return word >>> SHIFT;
    }

    // Service descriptors capture the tracker once, never via an already moved chunk.
    boolean soleOwner(PoolAware item, long stamp) {
        long word = state.get();
        return status(word) == LIVE && word >>> SHIFT == stamp && owner == item;
    }

    boolean reserveMove(PoolAware item, long stamp) {
        long previous = lastMove;
        return previous < stamp && soleOwner(item, stamp)
                && LAST_MOVE.compareAndSet(this, previous, stamp);
    }

    enum MoveRelease { RETURNED, RETIRED, INVALID }

    // Same checked final-release transition as release(stamp), but a move must
    // never decrement a shared borrow, and retirement vetoes job completion.
    MoveRelease releaseMoved(PoolAware item, long stamp) {
        long word = state.get();
        if (status(word) != LIVE || word >>> SHIFT != stamp || owner != item
                || !state.compareAndSet(word, (word & ~MASK) | RETURNING)) {
            if (status(word) != 0 && status(word) != BINDING) pool.rejectedRelease(true);
            return MoveRelease.INVALID;
        }
        return pool.recycle(owner, this) ? MoveRelease.RETURNED : MoveRelease.RETIRED;
    }

    public boolean isDetached() {
        return status(state.get()) == DETACHED;
    }

    public int currentRefCount() {
        return Math.max(0, status(state.get()) - LIVE + 1);
    }

    public void acquireReference() {
        retain(stamp());
    }

    /** Retain only within the same borrow, even if a competing CAS forces a retry. */
    public void retain(long stamp) {
        for (;;) {
            long word = state.get();
            if (word >>> SHIFT != stamp || status(word) < LIVE || status(word) == MASK) {
                throw new IllegalStateException("Invalid retain: stale, not live or reference limit reached");
            }
            if (state.compareAndSet(word, word + 1)) return;
        }
    }

    /** A late release is tolerated only until the next borrow. */
    public void releaseReference() {
        long word = boundState();
        releaseBorrow(word >>> SHIFT, word, false);
    }

    /** Returns false without decrementing a new owner's reference on a stale release. */
    public boolean release(long stamp) {
        return releaseBorrow(stamp, state.get(), true);
    }

    private boolean releaseBorrow(long stamp, long word, boolean checked) {
        for (;;) {
            int count = status(word);
            if (word >>> SHIFT != stamp || count < LIVE) {
                if (count != 0 && count != BINDING) pool.rejectedRelease(checked);
                return false;
            }
            long next = count == LIVE ? (word & ~MASK) | RETURNING : word - 1;
            if (state.compareAndSet(word, next)) {
                if (count == LIVE) pool.recycle(owner, this);
                return true;
            }
            word = state.get();
        }
    }

    void finishReturn(ObjectPoolManager<T> source, T item, boolean retire) {
        long word = state.get();
        if (status(word) != RETURNING || pool != source || item != owner
                || !state.compareAndSet(word, (word & ~MASK) | (retire ? RETIRED : FREE))) {
            throw new IllegalStateException("Not the final returning owner");
        }
    }

    /**
     * Detach a sole reference. On agent threads this requires a ready spare.
     * Off-thread, a failed replacement does not undo the transfer.
     */
    public boolean detach(long stamp) {
        long word = state.get();
        if (status(word) != LIVE || word >>> SHIFT != stamp) return false;
        if (AgentThreads.isAgentThread()) return pool.detachWithSpare(this, word);
        if (!markDetached(word)) return false;
        pool.replaceDetached(slot);
        return true;
    }

    boolean markDetached(long word) {
        return status(word) == LIVE && state.compareAndSet(word, (word & ~MASK) | DETACHED);
    }

    /** @deprecated Prefer {@link #detach(long)}. Refuses shared or inactive objects. */
    @Deprecated
    public void removeFromPool() {
        if (!detach(stamp())) throw new IllegalStateException("Detach requires sole ownership and a safe replacement");
    }

    /** @deprecated No-op; only releasing the last reference returns an object. */
    @Deprecated
    public void returnToPool() {
        boundState();
    }

    private long boundState() {
        long word = state.get();
        if (word == 0 || word == BINDING) throw new IllegalStateException("PoolTracker not initialised");
        return word;
    }
}
