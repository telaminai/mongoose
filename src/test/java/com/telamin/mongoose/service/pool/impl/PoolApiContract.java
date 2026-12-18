// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Compile each future call site separately without breaking testCompile on older releases. */
class PoolApiContract {
    @TempDir Path dir;

    @Test
    void checkedBorrow() throws IOException {
        compile("""
                long stamp = tracker.stamp();
                tracker.retain(stamp);
                boolean returned = tracker.release(stamp);
                boolean detached = tracker.detach(stamp);
                """);
    }

    @Test
    void probeAndReplenishment() throws IOException {
        compile("""
                int created = pool.prefill(1);
                PoolAware hit = pool.tryAcquire();
                PoolAware other = pool.tryAcquireOrCreate();
                int replenished = pool.replenish();
                """);
    }

    @Test
    void deadline() throws IOException {
        compile("PoolAware result = pool.acquire(0L, java.util.concurrent.TimeUnit.NANOSECONDS);");
    }

    @Test
    void namedSettings() throws IOException {
        compile("""
                boolean present = registry.effectiveSettings(PoolAware.class, "sample").isPresent();
                registry.remove(PoolAware.class, "sample");
                """);
    }

    private void compile(String body) throws IOException {
        // A positive control separates a missing compiler or classpath from a missing API.
        String template = """
                import com.telamin.mongoose.service.pool.*;
                import com.telamin.mongoose.service.pool.impl.PoolTracker;
                class Client {
                    void use(ObjectPool<PoolAware> pool, PoolTracker<?> tracker, ObjectPoolsRegistry registry) {
                        %s
                    }
                }
                """;
        check(template.formatted("pool.availableCount(); tracker.currentRefCount(); registry.remove(PoolAware.class);"));
        check(template.formatted(body));
    }

    private void check(String source) throws IOException {
        var file = Files.writeString(dir.resolve("Client.java"), source);
        var output = new ByteArrayOutputStream();
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, output,
                "-proc:none", "-classpath", System.getProperty("surefire.test.class.path",
                        System.getProperty("java.class.path")), "-d", dir.toString(), file.toString());
        assertEquals(0, status, output::toString);
    }
}
