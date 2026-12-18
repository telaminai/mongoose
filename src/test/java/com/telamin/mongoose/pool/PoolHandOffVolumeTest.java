/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.pool;

import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.PoolAware;
import com.telamin.mongoose.service.pool.impl.PoolTracker;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class PoolHandOffVolumeTest {
    private static final int CAPACITY = 16;
    private static final int POISON = -1;
    private static final int INVENTORY = -2;

    // acquire() and recycle can spin through interrupts. Contain even a broken free list.
    @ParameterizedTest(name = "{0} producers -> {1} destinations")
    @CsvSource({"8,1", "1,4", "8,4"})
    void handOff(int producers, int destinations, @TempDir Path temp) throws Exception {
        int transfers = Integer.parseInt(System.getProperty("pool.transfers", "20000"));
        assertTrue(transfers >= producers, "Every producer needs at least one transfer");
        int seconds = transfers <= 100_000 ? 60 : 600;
        Path log = temp.resolve("handoff.log");
        Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-Dmongoose.pool.strictRegistration=true",
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                PoolHandOffVolumeTest.class.getName(), Integer.toString(producers),
                Integer.toString(destinations), Integer.toString(transfers), Integer.toString(seconds))
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(seconds + 10, SECONDS), "Pool hand-off timed out");
            String output = Files.readString(log);
            assertEquals(0, child.exitValue(), output);
            assertTrue(output.contains("Hand-off verified"), output);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, SECONDS), "Hand-off process did not terminate");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        int producers = Integer.parseInt(args[0]);
        int destinations = Integer.parseInt(args[1]);
        int transfers = Integer.parseInt(args[2]);
        long deadline = System.nanoTime() + SECONDS.toNanos(Integer.parseInt(args[3]));
        AtomicInteger created = new AtomicInteger();
        AtomicReference<Throwable> resetFailure = new AtomicReference<>();
        ObjectPool<Message> pool = Pools.SHARED.getOrCreate(Message.class, () -> {
            created.incrementAndGet();
            return new Message();
        }, message -> {
            // The pool can swallow exceptions from the reset hook.
            try {
                message.reset();
            } catch (Throwable failure) {
                resetFailure.compareAndSet(null, failure);
            }
        }, CAPACITY);

        Set<Message> primed;
        try {
            primed = inventory(pool);
            assertEquals(CAPACITY, created.get());
            transfer(pool, producers, destinations, transfers, deadline);
            assertEquals(CAPACITY, pool.availableCount());
            assertEquals(primed, inventory(pool));
        } catch (Exception | AssertionError failure) {
            if (resetFailure.get() != null) {
                failure.addSuppressed(resetFailure.get());
            }
            throw failure;
        }
        if (resetFailure.get() != null) {
            throw new AssertionError("Reset failed", resetFailure.get());
        }
        assertEquals(CAPACITY, created.get());
        long resets = 0;
        for (Message message : primed) {
            message.checkFree();
            assertEquals(0, message.tracker.currentRefCount());
            resets += message.resets;
        }
        assertEquals(transfers + 2L * CAPACITY, resets);
        System.out.println("Hand-off verified");
    }

    // Hold the entire inventory simultaneously, both to prime the lazy pool and to detect aliases.
    private static Set<Message> inventory(ObjectPool<Message> pool) {
        Set<Message> held = new HashSet<>();
        for (int i = 0; i < CAPACITY; i++) {
            Message message = pool.acquire();
            assertTrue(held.add(message), "Duplicate free-list identity");
            message.begin(INVENTORY);
        }
        assertEquals(0, pool.availableCount());
        held.forEach(Message::release);
        assertEquals(CAPACITY, pool.availableCount());
        return held;
    }

    private static void transfer(ObjectPool<Message> pool, int producers, int destinations,
                                 int transfers, long deadline) throws Exception {
        int workers = producers + destinations;
        var executor = Executors.newFixedThreadPool(workers, Thread.ofPlatform().daemon().factory());
        var completed = new ExecutorCompletionService<Void>(executor);
        List<ArrayBlockingQueue<Delivery>> queues = new ArrayList<>();
        try {
            for (int i = 0; i < destinations; i++) {
                var queue = new ArrayBlockingQueue<Delivery>(CAPACITY / 2);
                queues.add(queue);
                completed.submit(() -> {
                    consume(queue, transfers, deadline);
                    return null;
                });
            }
            for (int i = 0; i < producers; i++) {
                int first = i;
                completed.submit(() -> {
                    for (long seq = first; seq < transfers; seq += producers) {
                        publish(pool, queues, (int) seq, deadline);
                    }
                    return null;
                });
            }
            for (int i = 0; i < workers; i++) {
                var result = completed.poll(remaining(deadline), NANOSECONDS);
                assertNotNull(result, "Hand-off workers timed out");
                result.get();
            }
            for (var queue : queues) {
                assertTrue(queue.isEmpty(), "Unexpected extra delivery");
            }
        } finally {
            executor.shutdownNow();
            if (!executor.awaitTermination(5, SECONDS)) {
                // Keep the original worker failure when a peer is stuck in acquire().
                System.err.println("Hand-off worker stuck after cancellation");
            }
        }
        assertTrue(executor.isTerminated(), "Hand-off worker stuck");
    }

    private static void publish(ObjectPool<Message> pool, List<ArrayBlockingQueue<Delivery>> queues,
                                int seq, long deadline) throws InterruptedException {
        Message message = pool.acquire();
        message.begin(seq);
        try {
            Delivery delivery = new Delivery(seq, message);
            for (var queue : queues) {
                message.retain();
                boolean offered = false;
                try {
                    offered = queue.offer(delivery, remaining(deadline), NANOSECONDS);
                    assertTrue(offered, "Destination stalled");
                } finally {
                    if (!offered) {
                        message.release();
                    }
                }
            }
            message.checkLive(seq);
        } finally {
            message.release(); // producer owns a reference throughout fan-out
        }
    }

    private static long remaining(long deadline) {
        long nanos = deadline - System.nanoTime();
        assertTrue(nanos > 0, "Hand-off deadline expired");
        return nanos;
    }

    // The expected sequence must survive even if the pool incorrectly resets or reissues the payload.
    private record Delivery(int sequence, Message message) {}

    private static void consume(ArrayBlockingQueue<Delivery> queue, int transfers, long deadline)
            throws InterruptedException {
        BitSet received = new BitSet(transfers);
        for (int i = 0; i < transfers; i++) {
            Delivery delivery = queue.poll(remaining(deadline), NANOSECONDS);
            assertNotNull(delivery, "Missing delivery");
            Message message = delivery.message();
            try {
                int seq = delivery.sequence();
                message.checkLive(seq);
                assertTrue(seq >= 0 && seq < transfers);
                assertFalse(received.get(seq), "Duplicate sequence");
                received.set(seq);
                message.checkLive(seq);
            } finally {
                message.release();
            }
        }
        assertEquals(transfers, received.nextClearBit(0), "First missing sequence");
    }

    private static final class Message implements PoolAware {
        private final PoolTracker<Message> tracker = new PoolTracker<>();
        // Independent ownership check: -1 free, 0 awaiting reset, positive while held.
        private final AtomicInteger holders = new AtomicInteger(-1);
        private int sequence = POISON;
        private long sentinel;
        private long borrows;
        private long resets;

        @Override
        public PoolTracker<Message> getPoolTracker() {
            return tracker;
        }

        void checkFree() {
            assertEquals(-1, holders.get());
            assertEquals(POISON, sequence);
            assertEquals(0L, sentinel);
            assertEquals(borrows, resets);
        }

        void begin(int seq) {
            checkFree();
            assertTrue(holders.compareAndSet(-1, 1), "Concurrent borrow");
            assertEquals(1, tracker.currentRefCount());
            borrows++;
            sequence = seq;
            sentinel = ~((long) seq);
        }

        void checkLive(int expected) {
            assertTrue(holders.get() > 0);
            assertTrue(tracker.currentRefCount() > 0);
            assertEquals(expected, sequence);
            assertEquals(~((long) expected), sentinel);
        }

        void retain() {
            tracker.acquireReference();
            holders.incrementAndGet();
        }

        void release() {
            assertTrue(holders.decrementAndGet() >= 0, "Extra release");
            tracker.releaseReference();
        }

        void reset() {
            assertEquals(0, holders.get(), "Reset with outstanding holders");
            assertEquals(0, tracker.currentRefCount());
            assertNotEquals(POISON, sequence);
            assertEquals(~((long) sequence), sentinel);
            sequence = POISON;
            sentinel = 0;
            resets++;
            assertTrue(holders.compareAndSet(0, -1), "Duplicate reset");
        }
    }
}
