package com.telamin.mongoose.replay;

import com.telamin.fluxtion.runtime.event.ReplayRecord;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.EventFeedConfig;
import com.telamin.mongoose.config.EventProcessorConfig;
import com.telamin.mongoose.config.EventProcessorGroupConfig;
import com.telamin.mongoose.config.EventSinkConfig;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.config.ServiceConfig;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import com.telamin.mongoose.connector.memory.InMemoryMessageSink;
import com.telamin.mongoose.dispatch.EventToQueuePublisher;
import com.telamin.mongoose.service.admin.AdminCommandRegistry;
import com.telamin.mongoose.service.admin.impl.AdminCommandProcessor;
import com.telamin.mongoose.service.pool.PoolAware;
import com.telamin.mongoose.service.pool.impl.PoolTracker;
import com.telamin.mongoose.service.pool.impl.Pools;
import com.telamin.mongoose.service.scheduler.SchedulerService;
import com.telamin.mongoose.spike.replay.ReplayableEventSource;
import com.telamin.fluxtion.runtime.annotations.runtime.ServiceRegistered;
import com.telamin.fluxtion.runtime.output.MessageSink;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regressions for the review of #47, one per finding, each failing on the reviewed code (31ef97b): a replay that
 * diverged, stalled, recorded the wrong thing or corrupted its store, silently.
 */
class ReplayReviewRegressionTest {

    static final String ORDERS = "orders", CONTROLS = "controls", PROCESSOR = "quotes", OTHER = "other";

    record Server(MongooseServer server, InMemoryEventSource<Object> orders, ReplayableEventSource controls,
                  InMemoryMessageSink sink) implements AutoCloseable {
        /** A replay's result is what the replayed processor sent, captured (L2); a live run's is the real sink's. */
        List<String> lines() {
            GroupReplayer replayer = server.replayers().get("processor-agent");
            return replayer != null
                    ? replayer.outputs(PROCESSOR).stream().map(String::valueOf).toList()
                    : sink.getMessages().stream().map(String::valueOf).toList();
        }

        /** What reached the real sink, replay or not. */
        List<String> sinkLines() {
            return sink.getMessages().stream().map(String::valueOf).toList();
        }

        void await(int n) throws InterruptedException {
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (lines().size() < n && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(lines().size() >= n, "expected " + n + " lines: " + lines());
        }

        GroupReplayer replayer() {
            return server.replayers().get("processor-agent");
        }

        /** Until the replay completes or stops; fails if it does neither. */
        void awaitReplayDone() throws InterruptedException {
            long deadline = System.nanoTime() + 8_000_000_000L;
            while ((replayer() == null || !replayer().complete()) && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(replayer() != null && replayer().complete(),
                    "the replay neither completed nor stopped: stopped=" + (replayer() == null ? null : replayer().stopped(PROCESSOR)));
            Thread.sleep(50);
        }

        @Override
        public void close() {
            server.stop();
        }
    }

    /** The demo processor, receiving a named-event feed's items as the demo expects them, bare. */
    public static class NamedFeedHandler extends ReplayDemoHandler {
        public NamedFeedHandler() {
            super(ORDERS, CONTROLS);
        }

        @Override
        protected boolean handleEvent(Object event) {
            return super.handleEvent(event instanceof com.telamin.fluxtion.runtime.event.NamedFeedEvent<?> n ? n.data() : event);
        }
    }

    /** The demo processor, and optionally a second one in the same group that is never replayed. */
    static Server boot(ReplayConfig replay, boolean withOther, boolean namedOrders) throws Exception {
        return boot(replay, withOther, namedOrders, namedOrders ? new NamedFeedHandler() : new ReplayDemoHandler(ORDERS, CONTROLS));
    }

    static Server boot(ReplayConfig replay, boolean withOther, boolean namedOrders, ReplayDemoHandler handler) throws Exception {
        InMemoryEventSource<Object> orders = new InMemoryEventSource<>();
        orders.setName(ORDERS);
        ReplayableEventSource controls = new ReplayableEventSource();
        controls.setName(CONTROLS);
        InMemoryMessageSink sink = new InMemoryMessageSink();
        EventProcessorGroupConfig.Builder group = EventProcessorGroupConfig.builder().agentName("processor-agent")
                .put(PROCESSOR, new EventProcessorConfig(handler));
        if (withOther) group.put(OTHER, new EventProcessorConfig(new ReplayDemoHandler(ORDERS, CONTROLS)));
        MongooseServerConfig config = MongooseServerConfig.builder()
                .addProcessorGroup(group.build())
                .addEventFeed(EventFeedConfig.builder().instance(orders).name(ORDERS).broadcast(true).wrapWithNamedEvent(namedOrders)
                        .agent("orders-agent", new BusySpinIdleStrategy()).build())
                .addEventFeed(EventFeedConfig.builder().instance(controls).name(CONTROLS).broadcast(true)
                        .agent("controls-agent", new BusySpinIdleStrategy()).build())
                .addEventSink(EventSinkConfig.<MessageSink<?>>builder().instance(sink).name("memSink").build())
                .addService(new ServiceConfig<>(new AdminCommandProcessor(), AdminCommandRegistry.class, "adminService"))
                .replay(replay)
                .build();
        MongooseServer server = MongooseServer.bootServer(config, rec -> { });
        Thread.sleep(200);
        return new Server(server, orders, controls, sink);
    }

    static ReplayConfig recording(ReplayStore store, EventJournal journal) {
        return ReplayConfig.record(Set.of(PROCESSOR), Map.of(ORDERS, new JavaSerializationCodec()), journal, store);
    }

    static ReplayConfig replaying(ReplayStore store, EventJournal journal) {
        return ReplayConfig.replay(Set.of(PROCESSOR), Map.of(ORDERS, new JavaSerializationCodec()), journal, store);
    }

    static ReplayRecord replayRecord(Object event, long time) {
        ReplayRecord r = new ReplayRecord();
        r.setEvent(event);
        r.setWallClockTime(time);
        return r;
    }

    // ---- 1: a ReplayRecord input -------------------------------------------------------------------------------

    @Test
    void f1_aReplayRecordInput_isRecordedAsItsEvent_andTheReplayMatches() throws Exception {
        InMemoryReplayStore store = new InMemoryReplayStore();
        InMemoryEventJournal journal = new InMemoryEventJournal();
        List<String> live;
        try (Server s = boot(recording(store, journal), false, false)) {
            s.orders().offer("ord-1");                                  s.await(1);
            s.controls().replay(replayRecord("suspend", 42));          s.await(2);
            s.orders().offer("ord-2");                                  s.await(4);
            live = s.lines();
        }
        assertTrue(live.get(1).equals("control=suspend time=42"), "the record's instant, live: " + live);
        try (Server r = boot(replaying(store, journal), false, false)) {
            r.awaitReplayDone();
            assertEquals(null, r.replayer().stopped(PROCESSOR));
            assertEquals(live, r.lines(), "the replay does what the recorded run did, the ReplayRecord's input included");
        }
    }

    // ---- 2: a replay that cannot deliver an entry --------------------------------------------------------------

    @Test
    void f2_aMissingAdminCommand_stopsTheReplayWithAReason_ratherThanStalling() throws Exception {
        InMemoryReplayStore store = new InMemoryReplayStore();
        store.append(PROCESSOR, new ReplayEntry.AdminInvoked("quotes.nosuch", List.of(), List.of(1_000L)));
        try (Server r = boot(replaying(store, new InMemoryEventJournal()), false, false)) {
            r.awaitReplayDone();
            String stopped = r.replayer().stopped(PROCESSOR);
            assertNotNull(stopped, "the replay stops and says why");
            assertTrue(stopped.contains("quotes.nosuch"), stopped);
        }
    }

    // ---- 3: a recording failure is not a dispatch failure ------------------------------------------------------

    /** A store whose appends fail. */
    static final class BrokenStore implements ReplayStore {
        final List<ReplayEntry> appended = new ArrayList<>();

        @Override
        public void append(String processor, ReplayEntry entry) {
            appended.add(entry);
            throw new IllegalStateException("DEMO store full");
        }

        @Override
        public List<ReplayEntry> entries(String processor) {
            return List.of();
        }
    }

    @Test
    void f3_aStoreThatFails_doesNotMakeTheProcessorHandleTheInputAgain() throws Exception {
        BrokenStore store = new BrokenStore();
        try (Server s = boot(recording(store, new InMemoryEventJournal()), false, false)) {
            s.controls().offer("suspend");
            s.await(1);
            Thread.sleep(300);                                          // room for the agent's retries
            assertEquals(List.of("control=suspend"), s.lines().stream().map(l -> l.substring(0, l.indexOf(" time="))).toList(),
                    "the processor handled its input once: a recording failure is not a dispatch failure to retry");
            assertTrue(store.appended.stream().noneMatch(e -> e instanceof ReplayEntry.Failed f && !f.source().equals("recording")),
                    "and it is not recorded as the processor failing on its input (only as the recording stopping): "
                            + store.appended);
        }
    }

    @Test
    void f3_anInlineNamedEventInput_isRecordedToACsvStore_andReplays(@TempDir Path dir) throws Exception {
        Path storeFile = dir.resolve("store.csv");
        List<String> live;
        try (CsvReplayStore store = new CsvReplayStore(storeFile, new JavaSerializationCodec());
             Server s = boot(ReplayConfig.record(Set.of(PROCESSOR), Map.of(), null, store), false, true)) {
            s.orders().offer("ord-1");
            s.await(1);
            live = s.lines();
        }
        try (CsvReplayStore store = new CsvReplayStore(storeFile, new JavaSerializationCodec());
             Server r = boot(ReplayConfig.replay(Set.of(PROCESSOR), Map.of(), null, store), false, true)) {
            assertTrue(store.entries(PROCESSOR).stream().noneMatch(e -> e instanceof ReplayEntry.Failed),
                    "the named event was recorded, not failed: " + store.entries(PROCESSOR));
            r.awaitReplayDone();
            assertEquals(live, r.lines());
        }
    }

    // ---- 4, 5: CSV files ---------------------------------------------------------------------------------------

    @Test
    void f4_recordingIntoAJournalThatAlreadyHoldsARecording_isRefused(@TempDir Path dir) throws Exception {
        Path journalFile = dir.resolve("journal.csv"), storeFile = dir.resolve("store.csv");
        try (CsvEventJournal journal = new CsvEventJournal(journalFile);
             CsvReplayStore store = new CsvReplayStore(storeFile, new JavaSerializationCodec());
             Server s = boot(recording(store, journal), false, false)) {
            s.orders().offer("ord-1");
            s.await(1);
        }
        try (CsvEventJournal journal = new CsvEventJournal(journalFile);
             CsvReplayStore store = new CsvReplayStore(storeFile, new JavaSerializationCodec())) {
            Exception refused = assertThrows(Exception.class, () -> boot(recording(store, journal), false, false).close());
            assertTrue(String.valueOf(refused.getMessage()).contains("already"), "says why: " + refused);
        }
    }

    @Test
    void f5_aTornLastLine_isDropped_andTheRestIsRead(@TempDir Path dir) throws Exception {
        Path storeFile = dir.resolve("store.csv");
        try (CsvReplayStore store = new CsvReplayStore(storeFile, new JavaSerializationCodec())) {
            store.append(PROCESSOR, new ReplayEntry.TimerFired(1, List.of(5L)));
        }
        Files.writeString(storeFile, Files.readString(storeFile) + "quotes,TIMER,,2", StandardCharsets.UTF_8);   // torn
        try (CsvReplayStore store = new CsvReplayStore(storeFile, new JavaSerializationCodec())) {
            assertEquals(List.of(new ReplayEntry.TimerFired(1, List.of(5L))), store.entries(PROCESSOR));
        }
    }

    // ---- 6, 7: a replay beside live work -----------------------------------------------------------------------

    @Test
    void f6_aLiveInputDuringAReplay_doesNotReachTheReplayedProcessor() throws Exception {
        InMemoryReplayStore store = new InMemoryReplayStore();
        store.append(PROCESSOR, new ReplayEntry.Inline(CONTROLS, "suspend", List.of(1_000L)));
        try (Server r = boot(replaying(store, new InMemoryEventJournal()), false, false)) {
            r.awaitReplayDone();
            r.orders().offer("ord-LIVE");
            Thread.sleep(300);
            assertTrue(r.lines().stream().noneMatch(l -> l.contains("ord-LIVE")),
                    "the replayed processor sees only the replay: " + r.lines());
        }
    }

    @Test
    void f7_aProcessorNotReplayed_keepsItsLiveTimers() throws Exception {
        try (Server r = boot(replaying(new InMemoryReplayStore(), new InMemoryEventJournal()), true, false)) {
            r.controls().offer("arm");                                  // the OTHER processor arms a 40 ms timer
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (r.sinkLines().stream().noneMatch(l -> l.startsWith("timeout")) && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(r.sinkLines().stream().anyMatch(l -> l.startsWith("timeout")),
                    "a processor that is not replayed runs on the live scheduler, and its output is delivered: " + r.sinkLines());
        }
    }

    @Test
    void l2_aReplayedProcessorsOutputs_areCaptured_andNeverDelivered() throws Exception {
        InMemoryReplayStore store = new InMemoryReplayStore();
        store.append(PROCESSOR, new ReplayEntry.Inline(CONTROLS, "suspend", List.of(1_000L)));
        try (Server r = boot(replaying(store, new InMemoryEventJournal()), false, false)) {
            r.awaitReplayDone();
            assertEquals(List.of("control=suspend time=1000"), r.lines(), "captured for comparison");
            assertEquals(List.of(), r.sinkLines(), "and a replay repeats no side effect: nothing reached the real sink");
        }
    }

    // ---- 8: divergence ----------------------------------------------------------------------------------------

    @Test
    void f8_aProcessorReadingItsClockOtherThanRecorded_isReported() throws Exception {
        InMemoryReplayStore store = new InMemoryReplayStore();
        // the recorded cycle read the clock three times; this build reads it once
        store.append(PROCESSOR, new ReplayEntry.Inline(CONTROLS, "suspend", List.of(1_000L, 1_001L, 1_002L)));
        try (Server r = boot(replaying(store, new InMemoryEventJournal()), false, false)) {
            r.awaitReplayDone();
            String stopped = r.replayer().stopped(PROCESSOR);
            assertNotNull(stopped, "a different number of clock reads is a divergence, and is reported");
            assertTrue(stopped.contains("clock"), stopped);
        }
    }

    // ---- 9: a timer that throws --------------------------------------------------------------------------------

    /**
     * A timer that throws, on the recording scheduler itself. Since mongoose#57 the scheduler reports a callback's
     * failure through ErrorReporting rather than let it reach the agent's error handler (which exits the process), so
     * the throw no longer escapes doWork; the recording still marks it a failure, not a firing.
     */
    @Test
    void f9_aTimerThatThrows_isRecordedAsAFailure() {
        InMemoryReplayStore store = new InMemoryReplayStore();
        GroupRecorder recorder = new GroupRecorder(ReplayConfig.record(Set.of(PROCESSOR), Map.of(), null, store), () -> 7L);
        com.telamin.fluxtion.runtime.DataFlow flow =
                new com.telamin.fluxtion.runtime.DefaultEventProcessor(new com.telamin.fluxtion.runtime.node.ObjectEventHandlerNode());
        recorder.attach(PROCESSOR, flow);
        RecordingScheduler scheduler = new RecordingScheduler(recorder);
        com.telamin.mongoose.dispatch.ProcessorContext.setCurrentProcessor(flow);
        try {
            scheduler.scheduleAfterDelay(0, () -> {
                throw new IllegalStateException("DEMO timer failure");
            });
        } finally {
            com.telamin.mongoose.dispatch.ProcessorContext.removeCurrentProcessor();
        }
        assertDoesNotThrow(() -> {
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (System.nanoTime() < deadline && store.entries(PROCESSOR).stream()
                    .noneMatch(e -> e instanceof ReplayEntry.Failed)) scheduler.doWork();
        }, "the timer's exception is reported, not propagated to the agent (mongoose#57), as it is without recording");
        List<ReplayEntry> entries = store.entries(PROCESSOR);
        assertTrue(entries.stream().noneMatch(e -> e instanceof ReplayEntry.TimerFired), "not recorded as fired: " + entries);
        assertTrue(entries.stream().anyMatch(e -> e instanceof ReplayEntry.Failed), "recorded as a failure: " + entries);
    }

    // ---- 12 (the #48 re-review's F4): a dispatch that a retry recovers -----------------------------------------

    /** Fails the first time it sees "flaky", then handles it: a retry recovers the dispatch. */
    public static class FlakyHandler extends ReplayDemoHandler {
        private boolean failedOnce;

        public FlakyHandler() {
            super(ORDERS, CONTROLS);
        }

        @Override
        protected boolean handleEvent(Object event) {
            if ("flaky".equals(event) && !failedOnce) {
                failedOnce = true;
                throw new IllegalStateException("DEMO first attempt fails");
            }
            return super.handleEvent(event);
        }
    }

    /**
     * D4, a retry is a failure: marked, not reproduced. A dispatch whose first attempt threw and whose retry succeeded
     * is recorded as Failed alone. Before, the retry also recorded the input, so the recording both marked it failed
     * and invoked it (a replay would re-run it), with the reads of the retry, not of the attempt that happened.
     */
    @Test
    void f12_aDispatchThatARetryRecovers_isRecordedAsFailedAlone() throws Exception {
        InMemoryReplayStore store = new InMemoryReplayStore();
        InMemoryEventSource<Object> controls = new InMemoryEventSource<>();
        controls.setName(CONTROLS);
        MongooseServerConfig config = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("processor-agent")
                        .put(PROCESSOR, new EventProcessorConfig(new FlakyHandler())).build())
                .addEventFeed(EventFeedConfig.builder().instance(controls).name(CONTROLS).broadcast(true)
                        .agent("controls-agent", new BusySpinIdleStrategy()).build())
                .replay(ReplayConfig.record(Set.of(PROCESSOR), Map.of(), null, store))
                .build();
        MongooseServer server = MongooseServer.bootServer(config, rec -> { });
        try {
            Thread.sleep(200);
            controls.offer("flaky");
            Thread.sleep(300);                                           // the retry (5 ms backoff) recovers it
        } finally {
            server.stop();
        }
        List<ReplayEntry> entries = store.entries(PROCESSOR);
        assertEquals(1, entries.size(), "one entry for the one input: " + entries);
        assertTrue(entries.get(0) instanceof ReplayEntry.Failed, "and it is the failure: " + entries);
    }

    // ---- re-review A: a live ReplayRecord during a replay ------------------------------------------------------

    /**
     * The original blocker's mirror on the REPLAY side: a live ReplayRecord on a queue the replayed processor is on is
     * muted (L1) but must not replace the processor's ReplayClock with its synthetic clock, or every later entry replays
     * on the live record's instant, silently.
     */
    /** Takes a millisecond over each "slow" input, so a replay of many lasts long enough for live input to arrive. */
    public static class SlowHandler extends ReplayDemoHandler {
        public SlowHandler() {
            super(ORDERS, CONTROLS);
        }

        @Override
        protected boolean handleEvent(Object event) {
            if ("slow".equals(event)) {
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
                return true;
            }
            return super.handleEvent(event);
        }
    }

    @Test
    void reA_aLiveReplayRecordDuringAReplay_doesNotReplaceTheReplayClock() throws Exception {
        InMemoryReplayStore store = new InMemoryReplayStore();
        for (int i = 0; i < 2_000; i++) store.append(PROCESSOR, new ReplayEntry.Inline(CONTROLS, "slow", List.of(1_000L + i)));
        store.append(PROCESSOR, new ReplayEntry.Inline(CONTROLS, "suspend", List.of(999_999L)));
        try (Server r = boot(replaying(store, new InMemoryEventJournal()), false, false, new SlowHandler())) {
            // live ReplayRecords, published continuously until the replay is done, so some arrive while it drains
            Thread live = new Thread(() -> {
                while (r.replayer() == null || !r.replayer().complete()) {
                    r.controls().replay(replayRecord("noop", 42));
                    java.util.concurrent.locks.LockSupport.parkNanos(200_000);
                }
            }, "DEMO-live-replay-records");
            live.start();
            r.awaitReplayDone();
            live.join(5_000);
            assertEquals(null, r.replayer().stopped(PROCESSOR));
            assertEquals(List.of("control=suspend time=999999"), r.lines(), "the last entry replays at its recorded instant");
        }
    }

    // ---- re-review B: a journal failure on the publish path ----------------------------------------------------

    /** A journal whose appends fail. */
    static final class BrokenJournal implements EventJournal {
        int appends;

        @Override
        public void append(String source, long seq, byte[] encoded) {
            appends++;
            throw new java.io.UncheckedIOException(new java.io.IOException("DEMO disk full"));
        }

        @Override
        public byte[] get(String source, long seq) {
            return null;
        }
    }

    /**
     * A journal that fails, or an item its codec cannot encode, must not escape publish(): from a feed agent it reaches
     * the default error handler, which exits the process. The item is still delivered with its number, so a replay of
     * the recording stops at the gap ("the journal holds no ...") rather than joining across it.
     */
    @Test
    void reB_aJournalFailure_neverEscapesPublish_andTheItemIsStillDeliveredWithItsNumber() {
        EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>(ORDERS);
        BrokenJournal journal = new BrokenJournal();
        publisher.journal(journal, new JavaSerializationCodec());
        OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(16);
        publisher.addTargetQueue(queue, "q");
        publisher.publish("ord-1");                                     // the journal throws
        publisher.publish("ord-2");
        assertEquals(new JournalledItem(1, "ord-1"), queue.poll(), "delivered, with its number");
        assertEquals(new JournalledItem(2, "ord-2"), queue.poll());
        assertEquals(1, journal.appends, "a broken journal is not retried on every item");
    }

    /** A recording whose journal failed replays up to the gap, and stops there naming it. */
    @Test
    void reB_aRecordingWithAJournalGap_replaysToItAndStopsThere() throws Exception {
        InMemoryReplayStore store = new InMemoryReplayStore();
        BrokenJournal journal = new BrokenJournal();
        try (Server s = boot(recording(store, journal), false, false)) {
            s.controls().offer("suspend");                             s.await(1);
            s.orders().offer("ord-1");                                  s.await(2);   // its journal append fails
        }
        try (Server r = boot(replaying(store, journal), false, false)) {
            r.awaitReplayDone();
            assertEquals(List.of("control=suspend"), r.lines().stream().map(l -> l.substring(0, l.indexOf(" time="))).toList(),
                    "up to the gap");
            String stopped = r.replayer().stopped(PROCESSOR);
            assertNotNull(stopped, "and it stops there");
            assertTrue(stopped.contains("the journal holds no orders#1"), stopped);
        }
    }

    @Test
    void reB_anItemTheCodecCannotEncode_neverEscapesPublish() {
        EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>(ORDERS);
        publisher.journal(new InMemoryEventJournal(), new JavaSerializationCodec());
        OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(16);
        publisher.addTargetQueue(queue, "q");
        Object notSerializable = new Object() {
            @Override
            public String toString() {
                return "DEMO-not-serialisable";
            }
        };
        publisher.publish(notSerializable);
        Object delivered = queue.poll();
        assertTrue(delivered instanceof JournalledItem j && j.item() == notSerializable, "still delivered: " + delivered);
    }

    // ---- 10: a pooled item in a late subscriber's catch-up -----------------------------------------------------

    public static final class Pooled implements PoolAware, com.telamin.mongoose.service.pool.RetentionCopy, java.io.Serializable {
        private final transient PoolTracker<Pooled> tracker = new PoolTracker<>();
        private String value;

        public Pooled() {
        }

        static Pooled of(String value) {
            Pooled p = Pools.SHARED.getOrCreate(Pooled.class, Pooled::new, x -> x.value = null).acquire();
            p.value = value;
            return p;
        }

        @Override
        public PoolTracker<?> getPoolTracker() {
            return tracker;
        }

        @Override
        public String copyForRetention() {
            return "Pooled[" + value + "]";
        }
    }

    /**
     * The review inferred that a late subscriber's catch-up delivers a pooled item's String snapshot under the journalled
     * original's sequence number. It does not: a published item's snapshot stays in the event log (read by a node through
     * {@code eventLog()}) and is never dispatched again. This holds that invariant.
     */
    @Test
    void f10_aPublishedPooledItemsSnapshot_isNeverRedispatched() {
        EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>(ORDERS);
        publisher.setCacheEventLog(true);
        publisher.journal(new InMemoryEventJournal(), new JavaSerializationCodec());
        publisher.publish(Pooled.of("A"));                              // published: its String snapshot is only logged
        OneToOneConcurrentArrayQueue<Object> late = new OneToOneConcurrentArrayQueue<>(16);
        publisher.addTargetQueue(late, "late");
        publisher.dispatchCachedEventLog();
        assertEquals(null, late.poll(), "the snapshot is never dispatched, so it can never be recorded by index");
        assertEquals("Pooled[A]", String.valueOf(publisher.getEventLog().get(0).data()), "it stays in the event log");
    }
}
