// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.ObjectPool;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

final class PoolAcquisitionSupport {
    // The baseline can spin through interrupts. Isolate both the watchdog and registration policy.
    static void run(Class<?> cases, String scenario, boolean strict) throws Exception {
        var command = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx128m", "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-Dmongoose.pool.strictRegistration=" + strict,
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                PoolAcquisitionSupport.class.getName(), cases.getName(), scenario);
        var output = Files.createTempFile("pool-contract-", ".log");
        try {
            var child = command.redirectErrorStream(true).redirectOutput(output.toFile()).start();
            boolean finished;
            try {
                finished = child.waitFor(12, TimeUnit.SECONDS);
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    assertTrue(child.waitFor(5, TimeUnit.SECONDS), "child still running: " + scenario);
                }
            }
            if (!finished || child.exitValue() != 0) {
                fail(scenario + (finished ? " failed" : " timed out") + ":\n" + Files.readString(output));
            }
        } finally {
            Files.deleteIfExists(output);
        }
    }

    public static void main(String[] args) throws Throwable {
        if (!Boolean.getBoolean("mongoose.pool.strictRegistration")) {
            System.clearProperty("mongoose.pool.strictRegistration");
        }
        try {
            Class.forName(args[0]).getDeclaredMethod(args[1]).invoke(null);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    // Resolve only what this scenario exercises. A missing API is distinct from a failed operation.
    static MethodHandle required(Class<?> type, String name, Class<?>... parameters) {
        try {
            return MethodHandles.lookup().unreflect(type.getMethod(name, parameters));
        } catch (ReflectiveOperationException missing) {
            return fail("Missing pool API: " + missing.getMessage(), missing);
        }
    }

    // The specification names counters, not their accessor style. Read the real caller-owned holder.
    static long counter(ObjectPool<?> pool, String name) throws ReflectiveOperationException {
        var stats = Arrays.stream(ObjectPool.class.getMethods())
                .filter(m -> m.getName().equals("stats") && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].getSimpleName().equals("PoolStats"))
                .findFirst().orElseThrow(() -> new AssertionError("Missing pool API: stats(PoolStats)"));
        var type = stats.getParameterTypes()[0];
        var holder = type.getConstructor().newInstance();
        stats.invoke(pool, holder);
        try {
            return ((Number) type.getField(name).get(holder)).longValue();
        } catch (NoSuchFieldException noField) {
            return ((Number) type.getMethod(name).invoke(holder)).longValue();
        }
    }

    static AtomicInteger records(Level minimum) {
        // Each case has its own JVM, logger and registration.
        var count = new AtomicInteger();
        Logger.getLogger("").addHandler(new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= minimum.intValue()
                        && record.getLoggerName() != null
                        && record.getLoggerName().startsWith(ObjectPool.class.getPackageName())) {
                    count.incrementAndGet();
                }
            }
            @Override public void flush() {}
            @Override public void close() {}
        });
        return count;
    }
}
