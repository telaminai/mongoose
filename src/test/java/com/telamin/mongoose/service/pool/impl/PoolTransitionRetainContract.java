// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.telamin.mongoose.service.pool.impl.PoolTransitionFork.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** U5: gate the real conditional update; also prove this schedule rejects an unconditional update. */
class PoolTransitionRetainContract {
    @Test
    void pausedRetainCannotResurrectACompletedReturn(@TempDir Path dir) throws Exception {
        compile(dir, false);
        run(dir, getClass(), "retain");
    }

    @Test
    void splitCheckMutantIsCaughtAtTheFinalRelease(@TempDir Path dir) throws Exception {
        compile(dir, true);
        var failure = assertThrows(AssertionError.class, () -> run(dir, getClass(), "retain"));
        assertTrue(failure.getMessage().contains("retain succeeded after reset and enqueue"), failure::getMessage);
    }

    private void compile(Path dir, boolean mutant) throws Exception {
        String source = Files.readString(Path.of("src/main/java/com/telamin/mongoose/service/pool/impl/PoolTracker.java"))
                .replace("\r\n", "\n");
        String site = "if (state.compareAndSet(word, word + 1)) return;";
        int method = source.indexOf("public void retain(long stamp)");
        int position = source.indexOf(site);
        assertTrue(method >= 0 && position > method && position == source.lastIndexOf(site)
                        && position < source.indexOf("\n    }", method),
                "U5 setup: expected one retain CAS");
        String update = mutant ? "state.set(word + 1); return;" : site;
        String instrumented = source.replace(site, "PoolTransitionRetainContract.pause(); " + update);
        Path copy = Files.writeString(dir.resolve("PoolTracker.java"), instrumented);
        var diagnostics = new ByteArrayOutputStream();
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, diagnostics,
                "-proc:none", "-classpath", classPath(), "-d", dir.toString(), copy.toString());
        assertEquals(0, status, diagnostics::toString);
    }

    private static CountDownLatch checked;
    private static CountDownLatch resume;

    static void pause() {
        checked.countDown();
        await(resume);
    }

    public static void main(String[] args) throws Exception {
        exercise(false); // positive control: retain wins
        exercise(true);  // release wins in the gap, with no intervening reborrow
        System.out.println("Completed retain");
    }

    private static void exercise(boolean releaseFirst) throws Exception {
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, item -> resets.incrementAndGet(), 1, 1);
        var item = pool.acquire();
        checked = new CountDownLatch(1);
        resume = new CountDownLatch(1);
        var retained = new AtomicBoolean();
        var worker = start(() -> {
            try {
                item.tracker.acquireReference();
                retained.set(true);
            } catch (IllegalStateException rejected) {
                if (!releaseFirst) throw rejected;
            }
        });
        try {
            await(checked);
            assertEquals(1, item.tracker.currentRefCount());
            assertEquals(0, pool.availableCount());
            if (releaseFirst) {
                item.tracker.releaseReference();
                assertEquals(0, item.tracker.currentRefCount());
                assertEquals(1, resets.get());
                assertEquals(1, pool.availableCount());
            }
        } finally {
            resume.countDown();
            worker.get(5, SECONDS);
        }

        if (releaseFirst) {
            assertAll("final release won",
                    () -> assertFalse(retained.get(), "retain succeeded after reset and enqueue"),
                    () -> assertEquals(0, item.tracker.currentRefCount(), "free item resurrected"));
        } else {
            assertTrue(retained.get());
            assertEquals(2, item.tracker.currentRefCount());
            item.tracker.releaseReference();
            assertEquals(1, item.tracker.currentRefCount());
            assertEquals(0, pool.availableCount());
            assertEquals(0, resets.get());
            item.tracker.releaseReference();
        }
        assertEquals(1, resets.get());
        assertEquals(1, pool.availableCount());
        assertEquals(0, item.tracker.currentRefCount());
    }
}
