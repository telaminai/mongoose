// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.PoolAware;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;

import static com.telamin.mongoose.service.pool.impl.PoolTransitionFork.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** Pause the real sender immediately either side of its publication CAS, without a production test hook. */
class ServiceJobPublicationTest {
    @Test
    void earlyReceiverAndShutdownDuringFill(@TempDir Path dir) throws Exception {
        compile(dir, false);
        run(dir, getClass(), "early");
        run(dir, getClass(), "closing");
        run(dir, getClass(), "terminal");
        run(dir, getClass(), "staleClaim");
        run(dir, getClass(), "late");
    }

    @Test
    void closeBetweenOpenCheckAndCellPublicationVetoesCompletion(@TempDir Path dir) throws Exception {
        String file = "ObjectPoolManager.java";
        String source = Files.readString(Path.of("src/main/java/com/telamin/mongoose/service/pool/impl", file));
        String site = "if (spill.compareAndSet(slot, RESERVED, tracker))";
        assertTrue(source.contains(site));
        String copy = source.replace(site, "ServiceJobPublicationTest.closeOnReturn(); " + site);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-classpath", classPath(), "-d", dir.toString(),
                Files.writeString(dir.resolve(file), copy).toString()));
        run(dir, getClass(), "poolClose");
        run(dir, getClass(), "stripedClose");
    }

    static void closeOnReturn() {
        if ("stripedClose".equals(location)) {
            pauseAt(location);
            return;
        }
        runOtherSide(POOL::close);
    }

    @Test
    void aPostTransferAccessFailsTheGuard(@TempDir Path dir) throws Exception {
        compile(dir, true);
        var error = assertThrows(AssertionError.class, () -> run(dir, getClass(), "early"));
        assertTrue(error.getMessage().contains("sender accessed moved chunk"), error::getMessage);
    }

    private void compile(Path dir, boolean mutant) throws Exception {
        String file = "ServiceJobRing.java";
        String source = Files.readString(Path.of("src/main/java/com/telamin/mongoose/service/pool/impl", file));
        String before = "slot.order = ++sequence;";
        String after = "sent++;";
        assertTrue(source.contains(before) && source.contains(after));
        String copy = source
                .replace("if (!slot.state.compareAndSet(ticket | FILLED, ticket | winner))",
                        "if (winner == CLAIMED) ServiceJobPublicationTest.pauseAt(\"staleClaim\"); "
                                + "if (!slot.state.compareAndSet(ticket | FILLED, ticket | winner))")
                .replace("if (!slot.state.compareAndSet(ticket | winner, next))",
                        "ServiceJobPublicationTest.pauseAt(\"terminal\"); if (!slot.state.compareAndSet(ticket | winner, next))")
                .replace("replies.set(", "ServiceJobPublicationTest.pauseAt(\"late\"); replies.set(")
                .replace(before, before + " PoolAware guard = job.chunks[0]; ServiceJobPublicationTest.before();")
                .replace(after, "ServiceJobPublicationTest.after(); "
                        + (mutant ? "guard.getPoolTracker();" : "") + after);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-classpath", classPath(), "-d", dir.toString(),
                Files.writeString(dir.resolve(file), copy).toString()));
    }

    private static final Thread SENDER = Thread.currentThread();
    private static final byte[] DIGEST = new byte[32];
    private static final ServiceJobRing<Guarded> RING = new ServiceJobRing<>(1, 1, 1);
    private static final ObjectPoolManager<Guarded> POOL = new ObjectPoolManager<>(Guarded::new, null, 1, 1);
    private static boolean closing;
    private static volatile boolean moved;

    static final class Guarded implements PoolAware {
        final PoolTracker<Guarded> tracker = new PoolTracker<>();

        @Override
        public PoolTracker<Guarded> getPoolTracker() {
            if (moved && Thread.currentThread() == SENDER) throw new AssertionError("sender accessed moved chunk");
            return tracker;
        }
    }

    static void before() {
        if (closing) runOtherSide(() -> assertFalse(RING.shutdown()));
    }

    static void after() {
        if (location != null) return;
        assertFalse(closing);
        moved = true;
        runOtherSide(() -> {
            assertEquals(ServiceJobRing.Result.ACCEPTED, RING.receive((b, j, c) -> DIGEST));
            assertEquals(1, POOL.availableCount());
            Guarded next = POOL.tryAcquire();
            assertNotNull(next);
            assertEquals(2, next.tracker.stamp());
            assertTrue(next.tracker.release(2));
        });
    }

    private static void runOtherSide(Runnable action) {
        FutureTask<Void> task = start(action);
        try {
            task.get(3, SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static final java.util.concurrent.CountDownLatch paused = new java.util.concurrent.CountDownLatch(1);
    private static final java.util.concurrent.CountDownLatch resume = new java.util.concurrent.CountDownLatch(1);
    private static String location;

    static void pauseAt(String point) {
        if (point.equals(location)) {
            paused.countDown();
            await(resume);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("stripedClose")) {
            var pool = new ObjectPoolManager<>(Guarded::new, null, 18, 2);
            Guarded[] stock = new Guarded[18];
            for (int i = 0; i < stock.length; i++) stock[i] = pool.acquire();
            location = args[0];
            var release = start(stock[17].tracker::releaseReference);
            try {
                await(paused);
                assertEquals(1, pool.availableCount(), "return reserved a count");
                assertNull(pool.tryAcquire(), "the slot is not published yet");
                pool.close();
            } finally {
                resume.countDown();
            }
            release.get(3, SECONDS);
            for (int i = 0; i < 17; i++) stock[i].tracker.releaseReference();
            assertEquals(0, pool.availableCount());
            assertEquals(18, PoolAcquisitionSupport.counter(pool, "retired"));
            assertEquals(0, PoolAcquisitionSupport.counter(pool, "live"));
            System.out.println("Completed " + args[0]);
            return;
        }
        if (args[0].equals("staleClaim")) {
            location = args[0];
            offer(1);
            var old = start(() -> assertEquals(ServiceJobRing.Result.NONE,
                    RING.receive((b, j, c) -> fail("stale receiver touched new job"))));
            try {
                await(paused);
                assertEquals(ServiceJobRing.Result.ABANDONED, RING.cancel(0));
                offer(2);
            } finally {
                resume.countDown();
            }
            old.get(3, SECONDS);
            assertEquals(ServiceJobRing.Result.ACCEPTED, RING.receive((b, j, c) -> DIGEST));
            assertTrue(RING.tryComplete(2));
            System.out.println("Completed " + args[0]);
            return;
        }
        if (args[0].equals("poolClose")) {
            offer(1);
            assertEquals(ServiceJobRing.Result.RETIRED, RING.receive((b, j, c) -> DIGEST));
            assertFalse(RING.tryComplete(1));
            assertEquals(1, PoolAcquisitionSupport.counter(POOL, "retired"));
            assertEquals(0, PoolAcquisitionSupport.counter(POOL, "live"));
            assertEquals(0, POOL.availableCount());
            System.out.println("Completed " + args[0]);
            return;
        }
        if (args[0].equals("terminal") || args[0].equals("late")) {
            location = args[0];
            replyRace();
            System.out.println("Completed " + args[0]);
            return;
        }
        closing = args[0].equals("closing");
        RING.begin(1, 1);
        Guarded item = POOL.acquire();
        RING.stage(1, 1, item, item.tracker.stamp());
        long token = RING.trySend(1, 1, DIGEST);
        if (closing) {
            assertEquals(ServiceJobRing.NOT_SENT, token);
            assertEquals(0, POOL.availableCount());
            assertEquals(ServiceJobRing.Result.ABANDONED, RING.discardStaged(1, 1));
            assertFalse(RING.tryComplete(1));
        } else {
            assertTrue(moved);
            assertTrue(RING.tryComplete(1));
            assertEquals(ServiceJobRing.Result.NONE, RING.cancel(token));
        }
        assertTrue(RING.shutdown());
        assertEquals(1, POOL.availableCount());
        System.out.println("Completed " + args[0]);
    }

    private static void offer(int batch) {
        RING.begin(batch, 1);
        var item = POOL.acquire();
        RING.stage(batch, 1, item, item.tracker.stamp());
        assertNotEquals(ServiceJobRing.NOT_SENT, RING.trySend(batch, 1, DIGEST));
    }

    private static void replyRace() throws Exception {
        offer(1);
        var writer = start(() -> assertEquals(ServiceJobRing.Result.ACCEPTED,
                RING.receive((b, j, c) -> DIGEST)));
        try {
            await(paused);
            assertFalse(RING.tryComplete(1));
            if (location.equals("late")) {
                assertTrue(RING.abandon(1));
                offer(2);
            }
        } finally {
            resume.countDown();
        }
        writer.get(3, SECONDS);
        if (location.equals("late")) {
            assertFalse(RING.tryComplete(2));
            assertEquals(ServiceJobRing.Result.ACCEPTED, RING.receive((b, j, c) -> DIGEST));
            assertTrue(RING.tryComplete(2));
        } else {
            assertTrue(RING.tryComplete(1));
        }
    }
}
