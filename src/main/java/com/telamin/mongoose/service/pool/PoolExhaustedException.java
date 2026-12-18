/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.service.pool;

/** A timed borrow failed. Interrupted callers retain their interrupt status. */
public final class PoolExhaustedException extends RuntimeException {
    private final boolean interrupted;

    public PoolExhaustedException(boolean interrupted) {
        super(interrupted ? "Pool wait interrupted" : "Pool wait timed out");
        this.interrupted = interrupted;
    }

    public boolean interrupted() {
        return interrupted;
    }
}
