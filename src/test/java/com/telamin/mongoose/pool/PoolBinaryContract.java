// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.pool;

import com.telamin.mongoose.service.pool.ObjectPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit compatibility suite. Only javac sees the old jar; both old binaries run on the candidate. */
class PoolBinaryContract {
    @TempDir Path out;

    private URLClassLoader compileLegacy() throws Exception {
        Path jar = Path.of(System.getProperty("pool.legacyJar", Path.of(System.getProperty("user.home"),
                ".m2/repository/com/telamin/mongoose/1.1.4/mongoose-1.1.4.jar").toString()));
        assertTrue(Files.isRegularFile(jar), "Pass -Dpool.legacyJar=... pointing to the released 1.1.4 jar");
        Path source = Files.writeString(out.resolve("Legacy.java"), """
                import com.telamin.mongoose.service.pool.*;
                import com.telamin.mongoose.service.pool.impl.*;
                import java.util.function.Consumer;
                public final class Legacy implements ObjectPool<PoolAware> {
                    public PoolAware acquire() { throw new AssertionError("unexpected fallback"); }
                    public void release(PoolAware item, Consumer<PoolAware> reset) { throw new AssertionError(); }
                    public void removeFromPool(PoolAware item) { throw new AssertionError(); }
                    public int availableCount() { return 17; }

                    static final class Item implements PoolAware {
                        final PoolTracker<Item> tracker = new PoolTracker<>();
                        public PoolTracker<Item> getPoolTracker() { return tracker; }
                    }
                    public static int roundTrip() {
                        ObjectPoolsRegistry registry = Pools.SHARED;
                        try {
                            ObjectPool<Item> pool = registry.getOrCreate(Item.class, Item::new, null, 1, 1);
                            PoolTracker<?> tracker = pool.acquire().getPoolTracker();
                            tracker.acquireReference();
                            if (tracker.currentRefCount() != 2) throw new AssertionError();
                            tracker.releaseReference();
                            tracker.releaseReference();
                            return pool.availableCount();
                        } finally {
                            registry.remove(Item.class);
                        }
                    }
                }
                """);
        var errors = new ByteArrayOutputStream();
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, errors, "-proc:none",
                "-classpath", jar.toString(), "-d", out.toString(), source.toString());
        assertEquals(0, status, errors::toString);
        return new URLClassLoader(new URL[]{out.toUri().toURL()}, ObjectPool.class.getClassLoader());
    }

    @Test
    void oldCallerLinksAndOldImplementationLoads() throws Exception {
        try (var loader = compileLegacy()) {
            Class<?> old = loader.loadClass("Legacy");
            assertSame(loader, old.getClassLoader());
            assertEquals(1, old.getMethod("roundTrip").invoke(null));
            assertEquals(17, ((ObjectPool<?>) old.getConstructor().newInstance()).availableCount());
        }
    }

    @Test
    void newDefaultsFailExplicitlyForAnOldProvider() throws Exception {
        try (var loader = compileLegacy()) {
            Object provider = loader.loadClass("Legacy").getConstructor().newInstance();
            assertAll("provider defaults",
                    () -> unsupported(provider, "tryAcquire"),
                    () -> unsupported(provider, "tryAcquireOrCreate"),
                    () -> unsupported(provider, "acquire", 0L, TimeUnit.NANOSECONDS),
                    () -> unsupported(provider, "prefill", 1),
                    () -> unsupported(provider, "replenish"),
                    () -> unsupported(provider, "stats", (Object) null));
        }
    }

    private static void unsupported(Object provider, String name, Object... args) {
        var method = Arrays.stream(ObjectPool.class.getMethods())
                .filter(m -> m.getName().equals(name) && m.getParameterCount() == args.length)
                .findFirst().orElseThrow(() -> new AssertionError("missing API: " + name));
        assertTrue(method.isDefault(), method::toString);
        var failure = assertThrows(InvocationTargetException.class, () -> method.invoke(provider, args));
        assertInstanceOf(UnsupportedOperationException.class, failure.getCause());
    }
}
