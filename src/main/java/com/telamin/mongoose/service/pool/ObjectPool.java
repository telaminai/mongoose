/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.service.pool;

import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Public interface representing a per-type pool of PoolAware objects.
 * Only the non-creating probe is intended for non-stalling callers.
 */
public interface ObjectPool<T extends PoolAware> {

    /**
     * Acquire an instance from the pool (creating up to capacity). The instance carries one reference, the caller's;
     * publishing it hands that reference to the framework, which returns the instance when its last holder releases.
     * <p>
     * Never returns null: at capacity, with no free instance, it waits (spinning, then yielding) until one is
     * returned. That wait is the pool's back-pressure and is unbounded, so an instance that is never released (a
     * missing {@link com.telamin.mongoose.service.pool.impl.PoolTracker#releaseReference()}) shows as a caller that
     * waits here for good once the pool has run dry. Removing a built-in pool closes it:
     * waiting or subsequent acquisitions fail with {@link IllegalStateException}.
     */
    T acquire();

    /** One scan of existing inventory. No creation or waiting for supply; null on a miss. */
    default T tryAcquire() { throw new UnsupportedOperationException(); }

    /** Can invoke the factory; returns null if no object or permit is available. */
    default T tryAcquireOrCreate() { throw new UnsupportedOperationException(); }

    /**
     * Never creates. Zero means one probe; a negative duration is invalid.
     * @throws PoolExhaustedException on timeout or interruption (interrupt takes priority)
     */
    default T acquire(long timeout, TimeUnit unit) { throw new UnsupportedOperationException(); }

    /** Create up to n additional objects off-thread, spares first. Returns the number created. */
    default int prefill(int n) { throw new UnsupportedOperationException(); }

    /** Fill unused capacity off-thread, including spent spares. Returns the number created. */
    default int replenish() { throw new UnsupportedOperationException(); }

    /**
     * Observed availability for tests/metrics, not a reservation. The built-in
     * pool may scan up to eight cells per partition; use tryAcquire for admission.
     */
    int availableCount();

    /** Copy lifecycle counters into a caller-owned holder. */
    default void stats(PoolStats into) { throw new UnsupportedOperationException(); }

    /** @deprecated Direct return bypasses ownership; use the tracker to release a reference. */
    @Deprecated
    void release(T t, Consumer<T> reset);

    /** @deprecated Direct removal bypasses ownership; use the tracker to detach. */
    @Deprecated
    void removeFromPool(T t);
}
