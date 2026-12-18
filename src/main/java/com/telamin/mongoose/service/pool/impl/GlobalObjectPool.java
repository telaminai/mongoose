/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.*;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** First registration wins for a given (class, name). No application callbacks run under the map lock. */
final class GlobalObjectPool implements ObjectPoolsRegistry {
    private static final Logger LOG = Logger.getLogger(GlobalObjectPool.class.getName());
    private final ConcurrentHashMap<Key, ObjectPoolManager<?>> pools = new ConcurrentHashMap<>();

    private record Key(Class<?> type, String name) {
        Key {
            Objects.requireNonNull(type, "type");
            if (name != null && name.isBlank()) throw new IllegalArgumentException("blank pool name");
        }
    }

    @Override
    public <T extends PoolAware> ObjectPool<T> getOrCreate(Class<T> type, Supplier<T> factory) {
        return getOrCreate(type, factory, null);
    }

    @Override
    public <T extends PoolAware> ObjectPool<T> getOrCreate(Class<T> type, Supplier<T> factory, Consumer<T> reset) {
        return getOrCreate(type, factory, reset, ObjectPoolManager.DEFAULT_CAPACITY);
    }

    @Override
    public <T extends PoolAware> ObjectPool<T> getOrCreate(Class<T> type, Supplier<T> factory, Consumer<T> reset,
                                                         int capacity) {
        return getOrCreate(type, factory, reset, capacity, ObjectPoolManager.defaultPartitions(capacity));
    }

    @Override
    public <T extends PoolAware> ObjectPool<T> getOrCreate(Class<T> type, Supplier<T> factory, Consumer<T> reset,
                                                         int capacity, int partitions) {
        return register(new Key(type, null), new PoolConfig<>(factory, reset, capacity, partitions,
                0, null, false, ObjectPoolManager.DEFAULT_DIAGNOSTIC_MS));
    }

    @Override
    public <T extends PoolAware> ObjectPool<T> getOrCreate(String name, Class<T> type, PoolConfig<T> config) {
        return register(new Key(type, Objects.requireNonNull(name, "name")), config);
    }

    private <T extends PoolAware> ObjectPool<T> register(Key key, PoolConfig<T> config) {
        Objects.requireNonNull(config, "config");
        @SuppressWarnings("unchecked")
        var pool = (ObjectPoolManager<T>) pools.computeIfAbsent(key, ignored -> new ObjectPoolManager<>(config));
        if (!pool.matches(config)) {
            String message = "Conflicting pool configuration for " + key.type().getName()
                    + (key.name() == null ? "" : " (" + key.name() + ")");
            if (config.strictRegistration() || Boolean.getBoolean("mongoose.pool.strictRegistration")) {
                throw new IllegalStateException(message);
            }
            if (pool.firstConflict()) LOG.warning(message + "; keeping original settings");
        }
        return pool;
    }

    @Override
    public Optional<PoolSettings> effectiveSettings(Class<?> type) {
        return settings(new Key(type, null));
    }

    @Override
    public Optional<PoolSettings> effectiveSettings(Class<?> type, String name) {
        return settings(new Key(type, Objects.requireNonNull(name, "name")));
    }

    private Optional<PoolSettings> settings(Key key) {
        return Optional.ofNullable(pools.get(key)).map(ObjectPoolManager::settings);
    }

    @Override
    public void remove(Class<?> type) {
        remove(new Key(type, null));
    }

    @Override
    public void remove(Class<?> type, String name) {
        remove(new Key(type, Objects.requireNonNull(name, "name")));
    }

    private void remove(Key key) {
        pools.computeIfPresent(key, (ignored, pool) -> {
            pool.close();
            return null;
        });
    }
}
