/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.service.pool;

/** Caller-owned lifecycle counters. Only live and creating are captured atomically together. */
public final class PoolStats {
    public int capacity, live, creating, available, waiters, spares, partitions, queueSlots, spillSlots;
    public long waits, probeMisses, timeouts, interruptions, configConflicts;
    public long retired, factoryFailures, resetFailures, invariantFaults;
    public long rejectedStale, lateRelease, rejectedDirectRelease;
}
