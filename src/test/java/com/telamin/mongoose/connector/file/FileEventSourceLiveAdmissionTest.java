/*
 * SPDX-FileCopyrightText: © 2027 Gregory Higgins <greg.higgins@telamin.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.connector.file;

import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.*;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import com.telamin.fluxtion.runtime.node.ObjectEventHandlerNode;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

/** Latch-controlled reproduction: the source polls before the processor can subscribe. */
class FileEventSourceLiveAdmissionTest {
    @TempDir Path dir;
    public static class Recorder extends ObjectEventHandlerNode {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final List<String> seen = new CopyOnWriteArrayList<>();
        protected boolean handleEvent(Object event) {
            if ("HOLD".equals(event)) {
                entered.countDown();
                try { assertTrue(release.await(15, TimeUnit.SECONDS), "hold timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            } else if (event instanceof String s) seen.add(s);
            return true;
        }
    }
    public static class ObservedFile extends FileEventSource {
        final CountDownLatch turns = new CountDownLatch(10);
        public int doWork() { int work = super.doWork(); turns.countDown(); return work; }
    }
    static void await(BooleanSupplier condition, String description) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(1);
        assertTrue(condition.getAsBoolean(), description);
    }

    @ParameterizedTest
    @CsvSource({"EARLIEST,false,false", "EARLIEST,true,false",
        "COMMITED,false,false", "COMMITED,true,false",
        "ONCE_EARLIEST,false,false", "ONCE_EARLIEST,true,false",
        "LATEST,false,false", "LATEST,true,false",
        "ONCE_LATEST,false,false", "ONCE_LATEST,true,false",
        "EARLIEST,true,true", "ONCE_EARLIEST,true,true"})
    void preservesStrategyAcrossLiveRegistration(ReadStrategy strategy, boolean dynamic, boolean cache) throws Exception {
        exercise(strategy, dynamic, cache, false);
    }

    @ParameterizedTest
    @CsvSource({"EARLIEST,false", "EARLIEST,true", "ONCE_EARLIEST,false", "ONCE_EARLIEST,true"})
    void noSubscriberIsNotReportedAsSuccessfulDelivery(ReadStrategy strategy, boolean cache) throws Exception {
        exercise(strategy, true, cache, true);
    }

    private void exercise(ReadStrategy strategy, boolean dynamic, boolean cache, boolean checkStatus) throws Exception {
        Path file = dir.resolve("input.txt");
        Files.writeString(file, "A\nB\nC\nD\nE\n");
        Recorder recorder = new Recorder();
        InMemoryEventSource<String> control = new InMemoryEventSource<>();
        ObservedFile source = new ObservedFile();
        source.setFilename(file.toString()); source.setReadStrategy(strategy); source.setCacheEventLog(cache);
        MongooseServerConfig cfg = new MongooseServerConfig(); cfg.setShutdownTimeoutMillis(2000);
        cfg.addProcessor("processors", recorder, "recorder");
        cfg.addEventSourceWorker(control, "control", true, "control-agent", new SleepingMillisIdleStrategy(1));
        if (!dynamic) cfg.addEventSourceWorker(source, "file", true, "file-agent", new SleepingMillisIdleStrategy(1));
        MongooseServer server = MongooseServer.bootServer(cfg);
        try {
            if (dynamic) {
                control.offer("HOLD"); assertTrue(recorder.entered.await(5, TimeUnit.SECONDS));
                EventFeedConfig<String> feed = new EventFeedConfig<>();
                feed.setInstance(source); feed.setName("file"); feed.setBroadcast(true);
                feed.setAgentName("control-agent"); feed.setIdleStrategy(new SleepingMillisIdleStrategy(1));
                server.registerEventFeedWorker(feed.toServiceAgent(), feed.getValueMapper());
            }
            assertTrue(source.turns.await(5, TimeUnit.SECONDS), "source did not poll");
            if (checkStatus) {
                var status = server.feedStatus("file");
                assertAll(() -> assertFalse(status.settled(), status.toJson()),
                          () -> assertFalse(status.lossless(), status.toJson()),
                          () -> assertNotNull(status.feed("file").delivery().stalled(), status.toJson()));
            }
            recorder.release.countDown();
            await(() -> server.feedStatus("file").feed("file").delivery().consumers() > 0, "no subscription");
            boolean tails = strategy == ReadStrategy.COMMITED || strategy == ReadStrategy.EARLIEST || strategy == ReadStrategy.LATEST;
            if (tails) {
                Files.writeString(file, "AFTER\n", StandardOpenOption.APPEND);
                await(() -> recorder.seen.contains("AFTER"), "tail marker not delivered");
            } else {
                await(() -> server.feedStatus("file").settled(), "once feed not settled");
            }
            List<String> expected = strategy == ReadStrategy.LATEST || strategy == ReadStrategy.ONCE_LATEST
                    ? new ArrayList<>() : new ArrayList<>(List.of("A", "B", "C", "D", "E"));
            if (tails) expected.add("AFTER");
            assertEquals(expected, recorder.seen, "exact ordered delivery, without duplicates");
        } finally { recorder.release.countDown(); server.stop(); }
    }
}
