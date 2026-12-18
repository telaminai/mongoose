/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.service.pool;

/**
 * Use try-with-resources only for a borrow that stays local to the scope.
 * Closing releases one reference; it is not idempotent. Never close a
 * reference after handing it to the publisher, even on scope exit.
 */
public interface AutoCloseablPoolAware extends PoolAware, AutoCloseable{

    @Override
    default void close() throws Exception {
        getPoolTracker().releaseReference();
        getPoolTracker().returnToPool();
    }
}
