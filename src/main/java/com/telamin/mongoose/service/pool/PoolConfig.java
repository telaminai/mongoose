/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.service.pool;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Registration policy. Capacity includes spares reserved for non-blocking detach.
 * Call prefill or replenish off the agent thread to populate them before use.
 * A zero diagnostic interval disables wait notices, not wait accounting.
 */
public record PoolConfig<T extends PoolAware>(Supplier<T> factory, Consumer<T> reset, int capacity,
        int partitions, int spares, String configId, boolean strictRegistration, long diagnosticIntervalMs) {
    public PoolConfig {
        Objects.requireNonNull(factory, "factory");
        if (capacity <= 0 || capacity >= 1 << 24) throw new IllegalArgumentException("capacity out of range");
        if (partitions <= 0 || partitions > 1 << 16) throw new IllegalArgumentException("partitions out of range");
        partitions = Integer.highestOneBit(partitions * 2 - 1);
        if (partitions > capacity) throw new IllegalArgumentException("more partitions than capacity");
        if (spares < 0 || spares >= capacity) throw new IllegalArgumentException("invalid spare count");
        if (diagnosticIntervalMs < 0) throw new IllegalArgumentException("negative diagnostic interval");
    }
}
