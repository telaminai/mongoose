/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.service.pool;

/** Effective registration without access to application callbacks. */
public record PoolSettings(int capacity, int partitions, boolean hasReset, String configId) {}
