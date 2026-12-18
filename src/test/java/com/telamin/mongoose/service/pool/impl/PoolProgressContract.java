// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.impl.PoolLifecycleTest.Item;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** A watchdog in a separate JVM is necessary: neither legacy spin loop observes interrupts. */
class PoolProgressContract {
    @ParameterizedTest
    @ValueSource(strings = {"overflow", "partitions", "capacity", "throw", "null", "replacement"})
    void aBadArgumentOrFailedCreationCannotHangTheNextBorrow(String scenario) throws Exception {
        var child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx192m", "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                PoolProgressContract.class.getName(), scenario).inheritIO().start();
        try {
            assertTrue(child.waitFor(3, TimeUnit.SECONDS), "no progress after " + scenario);
            assertEquals(0, child.exitValue(), scenario);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    public static void main(String[] args) {
        switch (args[0]) {
            case "overflow" -> invalid(1, (1 << 30) + 1);
            case "partitions" -> invalid(1, 1 << 17);
            case "capacity" -> invalid(1 << 24, 1);
            case "throw", "null", "replacement" -> retryAfterFailure(args[0]);
            default -> fail("unrecognized scenario");
        }
    }

    private static void invalid(int capacity, int partitions) {
        assertThrows(IllegalArgumentException.class,
                () -> new ObjectPoolManager<>(Item::new, null, capacity, partitions));
    }

    private static void retryAfterFailure(String scenario) {
        var calls = new AtomicInteger();
        boolean detach = scenario.equals("replacement");
        var failure = new IllegalStateException("factory failed");
        Supplier<Item> factory = () -> {
            if (calls.incrementAndGet() != (detach ? 2 : 1)) return new Item();
            if (scenario.equals("null")) return null;
            throw failure;
        };
        var pool = new ObjectPoolManager<>(factory, null, 1, 1);
        Item detached = detach ? pool.acquire() : null;
        if (detach) {
            detached.value = 42;
            try {
                detached.getPoolTracker().removeFromPool();
            } catch (IllegalStateException reported) {
                assertSame(failure, reported);
            }
            assertEquals(42, detached.value);
        } else {
            assertThrows(RuntimeException.class, pool::acquire);
        }
        var next = pool.acquire();
        assertNotSame(detached, next);
        assertEquals(detach ? 3 : 2, calls.get());
        next.getPoolTracker().releaseReference();
        assertEquals(1, pool.availableCount());
    }
}
