// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.ObjectPoolsRegistry;
import com.telamin.mongoose.service.pool.impl.PoolLifecycleTest.Item;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;

import static com.telamin.mongoose.service.pool.impl.PoolAcquisitionSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class PoolRegistrationContract {
    // U15: the larger overflow and capacity watchdogs are in PoolProgressContract.
    // Isolate the partition limit from the capacity < partitions guard.
    @ParameterizedTest
    @ValueSource(strings = {"tooFewSlots", "tooManyPartitions", "strictPartitions", "strictReset",
            "concurrentConflict", "namedSettings"})
    void strict(String scenario) throws Exception {
        run(PoolRegistrationContract.class, scenario, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"defaultCapacity", "defaultPartitions", "defaultReset", "strictPerCall"})
    void withoutGlobalStrictness(String scenario) throws Exception {
        run(PoolRegistrationContract.class, scenario, false);
    }

    static void tooFewSlots() {
        assertThrows(IllegalArgumentException.class, () -> new ObjectPoolManager<>(Item::new, null, 2, 4));
    }

    static void tooManyPartitions() {
        assertThrows(IllegalArgumentException.class,
                () -> new ObjectPoolManager<>(Item::new, null, 1 << 17, 1 << 17));
    }

    static void defaultCapacity() { warnOnce(16, 4, i -> i.value = 0); }
    static void defaultPartitions() { warnOnce(8, 2, i -> i.value = 0); }
    static void defaultReset() { warnOnce(8, 4, null); }

    private static void warnOnce(int capacity, int partitions, Consumer<Item> reset) {
        var registry = new GlobalObjectPool();
        var warnings = records(Level.WARNING);
        var first = registry.getOrCreate(Item.class, Item::new, i -> i.value = 0, 8, 3);
        assertSame(first, registry.getOrCreate(Item.class, () -> new Item(), i -> i.value = 0, 8, 4));
        assertEquals(0, warnings.get(), "equivalent callbacks and normalised partitions");
        for (int i = 0; i < 3; i++) {
            assertSame(first, registry.getOrCreate(Item.class, Item::new, reset, capacity, partitions));
            assertEquals(1, warnings.get(), "exactly one conflict warning");
        }
    }

    static void strictPartitions() { rejectConflict(2, null); }
    static void strictReset() { rejectConflict(4, i -> i.value = 0); }

    private static void rejectConflict(int partitions, Consumer<Item> reset) {
        var registry = new GlobalObjectPool();
        var first = registry.getOrCreate(Item.class, Item::new, null, 8, 3);
        assertSame(first, registry.getOrCreate(Item.class, () -> new Item(), null, 8, 4));
        assertThrows(IllegalStateException.class,
                () -> registry.getOrCreate(Item.class, Item::new, reset, 8, partitions));
        assertSame(first, registry.getOrCreate(Item.class, Item::new, null, 8, 4));
    }

    static void concurrentConflict() throws Exception {
        var registry = new GlobalObjectPool();
        var start = new CyclicBarrier(2);
        var other = new FutureTask<>(() -> register(registry, start, 2));
        Thread.startVirtualThread(other);
        var one = register(registry, start, 1);
        var two = other.get(3, TimeUnit.SECONDS);
        assertNotEquals(one == null, two == null, "exactly one first configuration must win");
        int winner = one != null ? 1 : 2;
        assertSame(one != null ? one : two, registry.getOrCreate(Item.class, Item::new, null, winner, 1));
        assertThrows(IllegalStateException.class,
                () -> registry.getOrCreate(Item.class, Item::new, null, 3 - winner, 1));
    }

    private static ObjectPool<Item> register(GlobalObjectPool registry, CyclicBarrier start, int capacity)
            throws Exception {
        start.await(2, TimeUnit.SECONDS);
        try {
            return registry.getOrCreate(Item.class, Item::new, null, capacity, 1);
        } catch (IllegalStateException conflict) {
            return null;
        }
    }

    static void strictPerCall() throws Throwable {
        var registry = new GlobalObjectPool();
        var first = named(registry, "a", 2, false, 500);
        assertThrows(IllegalStateException.class, () -> named(registry, "a", 4, true, 500));
        assertSame(first, named(registry, "a", 2, true, 500));
    }

    static void namedSettings() throws Throwable {
        var plain = required(ObjectPoolsRegistry.class, "effectiveSettings", Class.class);
        var named = required(ObjectPoolsRegistry.class, "effectiveSettings", Class.class, String.class);
        var remove = required(ObjectPoolsRegistry.class, "remove", Class.class, String.class);
        var registry = new GlobalObjectPool();
        assertEquals(Optional.empty(), plain.invoke(registry, Item.class));
        assertEquals(Optional.empty(), named.invoke(registry, Item.class, "a"));
        var original = registry.getOrCreate(Item.class, Item::new, null, 8, 3);
        var a = named(registry, "a", 2, true, 500);
        var b = named(registry, "b", 4, true, 500);
        assertNotSame(a, b);
        assertNotSame(original, a);
        assertSame(a, named(registry, "a", 2, true, 500));
        assertEquals(Optional.empty(), named.invoke(registry, Other.class, "a"));
        var other = named(registry, "a", 4, true, 500, Other.class, Other::new, null);
        assertNotSame(a, other);
        checkSettings(named.invoke(registry, Other.class, "a"), 4, 1, false, "id-a");
        assertThrows(IllegalStateException.class, () -> named(registry, "a", 4, false, 500),
                "global strictness must also apply to named registrations");
        checkSettings(plain.invoke(registry, Item.class), 8, 4, false, null);
        checkSettings(named.invoke(registry, Item.class, "a"), 2, 1, true, "id-a");
        checkSettings(named.invoke(registry, Item.class, "b"), 4, 1, true, "id-b");
        remove.invoke(registry, Item.class, "a");
        assertEquals(Optional.empty(), named.invoke(registry, Item.class, "a"));
        checkSettings(named.invoke(registry, Other.class, "a"), 4, 1, false, "id-a");
        assertNotSame(a, named(registry, "a", 2, true, 500));
        assertSame(b, named(registry, "b", 4, true, 500));
        assertSame(original, registry.getOrCreate(Item.class, Item::new, null, 8, 4));
    }

    private static void checkSettings(Object result, int capacity, int partitions, boolean reset, String id)
            throws ReflectiveOperationException {
        Object settings = assertInstanceOf(Optional.class, result).orElseThrow();
        var type = settings.getClass();
        assertTrue(type.isRecord());
        assertEquals(List.of("capacity", "partitions", "hasReset", "configId"),
                Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList());
        assertEquals(capacity, type.getMethod("capacity").invoke(settings));
        assertEquals(partitions, type.getMethod("partitions").invoke(settings));
        assertEquals(reset, type.getMethod("hasReset").invoke(settings));
        if (id != null) assertEquals(id, type.getMethod("configId").invoke(settings));
    }

    private static final class Other extends BasePoolAware {}

    static ObjectPool<Item> named(ObjectPoolsRegistry registry, String name, int capacity,
                                  boolean strict, long intervalMs) throws Throwable {
        return named(registry, name, capacity, strict, intervalMs, Item.class, Item::new, i -> i.value = 0);
    }

    @SuppressWarnings("unchecked")
    private static <T extends com.telamin.mongoose.service.pool.PoolAware> ObjectPool<T> named(
            ObjectPoolsRegistry registry, String name, int capacity, boolean strict, long intervalMs,
            Class<T> type, Supplier<T> factory, Consumer<T> reset) throws Throwable {
        var config = Arrays.stream(ObjectPoolsRegistry.class.getMethods())
                .filter(m -> m.getName().equals("getOrCreate") && m.getParameterCount() == 3
                        && m.getParameterTypes()[2].getSimpleName().equals("PoolConfig"))
                .map(m -> m.getParameterTypes()[2]).findFirst()
                .orElseThrow(() -> new AssertionError("Missing pool API: getOrCreate(String, Class, PoolConfig)"));
        var register = required(ObjectPoolsRegistry.class, "getOrCreate", String.class, Class.class, config);
        var value = config.getConstructor(Supplier.class, Consumer.class, int.class, int.class,
                        int.class, String.class, boolean.class, long.class)
                .newInstance(factory, reset, capacity, 1, 0, "id-" + name, strict, intervalMs);
        return (ObjectPool<T>) register.invoke(registry, name, type, value);
    }
}
