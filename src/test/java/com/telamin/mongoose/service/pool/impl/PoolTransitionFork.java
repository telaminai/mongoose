// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.PoolAware;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** Legacy acquire and enqueue can spin past interruption. Bound the entire scenario, including cleanup. */
final class PoolTransitionFork {
    static final class Item implements PoolAware {
        final PoolTracker<Item> tracker;
        int value;

        Item() {
            this(new PoolTracker<>());
        }

        Item(PoolTracker<Item> tracker) {
            this.tracker = tracker;
        }

        @Override
        public PoolTracker<Item> getPoolTracker() {
            return tracker;
        }
    }

    @SuppressWarnings("unchecked")
    static Queue<Item> freeList(ObjectPoolManager<Item> pool) throws ReflectiveOperationException {
        var lists = ObjectPoolManager.class.getDeclaredField("freePartitions");
        lists.setAccessible(true);
        return ((Queue<Item>[]) lists.get(pool))[0];
    }

    static String classPath() {
        return System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    }

    static void run(Path dir, Class<?> driver, String scenario) throws Exception {
        Path output = dir.resolve("result.txt");
        Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-Dmongoose.pool.strictRegistration=true",
                "-cp", dir + File.pathSeparator + classPath(), driver.getName(), scenario)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(child.waitFor(10, SECONDS), scenario + " stalled");
            String result = Files.readString(output);
            assertEquals(0, child.exitValue(), result);
            assertTrue(result.contains("Completed " + scenario), result);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, SECONDS), "child still running");
            }
        }
    }

    static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(4, SECONDS), "transition gate timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    static FutureTask<Void> start(Runnable action) {
        var task = new FutureTask<Void>(action, null);
        Thread.ofPlatform().daemon().start(task);
        return task;
    }
}
