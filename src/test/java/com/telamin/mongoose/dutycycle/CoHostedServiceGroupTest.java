package com.telamin.mongoose.dutycycle;

import com.telamin.fluxtion.runtime.node.ObjectEventHandlerNode;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.EventFeedConfig;
import com.telamin.mongoose.config.EventProcessorConfig;
import com.telamin.mongoose.config.EventProcessorGroupConfig;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.config.ThreadConfig;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import org.agrona.concurrent.AgentTerminationException;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** ThreadConfig.coHostProcessorGroup: a service agent group driven on a processor group's own thread. */
class CoHostedServiceGroupTest {

    static final List<Thread> HANDLER_THREADS = new CopyOnWriteArrayList<>();
    static final List<Object> EVENTS = new CopyOnWriteArrayList<>();

    /** Subscribes to both feeds and records each test event and the thread that handled it. */
    public static final class Recorder extends ObjectEventHandlerNode {
        @Override public void start() {
            getContext().subscribeToNamedFeed("web");
            getContext().subscribeToNamedFeed("other");
        }

        @Override protected boolean handleEvent(Object event) {
            if (!(event instanceof String)) return false;     // the test's events only, not processor control events
            HANDLER_THREADS.add(Thread.currentThread());
            EVENTS.add(event);
            return true;
        }
    }

    /** An in-memory source that records the threads running its duty cycle and can be made to fail. */
    static final class RecordingSource extends InMemoryEventSource<Object> {
        final Set<Thread> workThreads = java.util.concurrent.ConcurrentHashMap.newKeySet();
        volatile Throwable throwNext;
        volatile boolean failStart;
        volatile boolean closed;

        @Override public void start() {
            if (failStart) throw new IllegalStateException("injected co-hosted source start failure");
            super.start();
        }

        @Override public int doWork() throws Exception {
            workThreads.add(Thread.currentThread());
            Throwable t = throwNext;
            if (t != null) {
                throwNext = null;
                if (t instanceof Error e) throw e;
                throw (RuntimeException) t;
            }
            return super.doWork();
        }

        @Override public void onClose() {
            closed = true;
        }
    }

    /** A co-hosted worker service (not an event source). */
    public static final class Worker implements org.agrona.concurrent.Agent {
        static volatile boolean closed;
        @Override public int doWork() { return 0; }
        @Override public void onClose() { closed = true; }
        @Override public String roleName() { return "worker"; }
    }

    /** In another processor group: records whether the co-hosted worker was still open when it stopped. */
    public static final class Stopper extends ObjectEventHandlerNode {
        static volatile Boolean workerOpenAtStop;
        @Override public void stop() {
            // long enough that a co-hosting group closed in parallel would certainly have closed the worker by now
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            workerOpenAtStop = !Worker.closed;
        }
    }

    @BeforeEach
    void reset() {
        HANDLER_THREADS.clear();
        EVENTS.clear();
    }

    private static MongooseServer boot(RecordingSource web, InMemoryEventSource<Object> other, String coHost) {
        web.setName("web");
        other.setName("other");
        MongooseServerConfig config = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .idleStrategy(new SleepingMillisIdleStrategy(1))
                        .put("recorder", new EventProcessorConfig(new Recorder())).build())
                .addEventFeed(EventFeedConfig.builder().instance(web).name("web").broadcast(true)
                        .agent("web-agent", new SleepingMillisIdleStrategy(1)).build())
                .addEventFeed(EventFeedConfig.builder().instance(other).name("other").broadcast(true)
                        .agent("other-agent", new SleepingMillisIdleStrategy(1)).build())
                .addThread(ThreadConfig.builder().agentName("web-agent").coHostProcessorGroup(coHost).build())
                .build();
        return MongooseServer.bootServer(config, rec -> { });
    }

    @Test
    void coHostedSourceIsDispatchedOnTheProcessorGroupThreadInOrder() throws Exception {
        RecordingSource web = new RecordingSource();
        MongooseServer server = boot(web, new InMemoryEventSource<>(), "pg");
        try {
            for (String e : List.of("a", "b", "c")) web.offer(e);
            await(() -> EVENTS.size() >= 3, "three events handled");
            assertEquals(List.of("a", "b", "c"), EVENTS, "published order kept");
            Thread handler = HANDLER_THREADS.get(0);
            assertTrue(HANDLER_THREADS.stream().allMatch(t -> t == handler), "every event handled on one thread");
            assertEquals(Set.of(handler), web.workThreads, "the source's duty cycle ran on the handler's thread only");
            Set<String> names = Thread.getAllStackTraces().keySet().stream().map(Thread::getName).collect(Collectors.toSet());
            assertTrue(names.stream().noneMatch(n -> n.contains("web-agent")),
                    "no thread of its own for the co-hosted group: " + names);
            assertTrue(names.stream().anyMatch(n -> n.contains("other-agent")), "an ordinary group keeps its thread");
        } finally {
            server.stop();
        }
    }

    @Test
    void startFailsWhenTheCoHostingProcessorGroupDoesNotExist() {
        Throwable failed = assertThrows(Throwable.class,
                () -> boot(new RecordingSource(), new InMemoryEventSource<>(), "no-such-group"));
        String chain = chain(failed);
        assertTrue(chain.contains("co-hosted") && chain.contains("no-such-group"),
                "names the co-hosting problem, never falls back silently: " + chain);
    }

    @Test
    void aCoHostedStartFailureAtBootFailsTheBoot() {
        RecordingSource web = new RecordingSource();
        web.failStart = true;
        Throwable failed = assertThrows(Throwable.class, () -> boot(web, new InMemoryEventSource<>(), "pg"));
        // as for a processor's failed boot start: the group's start fails, so the server's does (the cause is reported)
        assertTrue(chain(failed).contains("[pg]"), "the boot fails, naming the processor group: " + chain(failed));
    }

    @Test
    void aCoHostedStartFailureFailsTheBootEvenWhenProcessorStartFailuresAreIsolated() {
        RecordingSource web = new RecordingSource();
        web.failStart = true;
        web.setName("web");
        MongooseServerConfig config = MongooseServerConfig.builder()
                .isolateProcessorStartFailuresAtBoot(true)
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .idleStrategy(new SleepingMillisIdleStrategy(1))
                        .put("recorder", new EventProcessorConfig(new Recorder())).build())
                .addEventFeed(EventFeedConfig.builder().instance(web).name("web").broadcast(true)
                        .agent("web-agent", new SleepingMillisIdleStrategy(1)).build())
                .addThread(ThreadConfig.builder().agentName("web-agent").coHostProcessorGroup("pg").build())
                .build();
        assertThrows(Throwable.class, () -> MongooseServer.bootServer(config, rec -> { }),
                "a configured feed that cannot start fails the boot, as with a thread of its own");
    }

    @Test
    void aCoHostedServiceIsStillOpenWhenAProcessorInAnotherGroupStops() throws Exception {
        Worker.closed = false;
        Stopper.workerOpenAtStop = null;
        MongooseServerConfig config = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .idleStrategy(new SleepingMillisIdleStrategy(1))
                        .put("recorder", new EventProcessorConfig(new Recorder())).build())
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg2")
                        .idleStrategy(new SleepingMillisIdleStrategy(1))
                        .put("stopper", new EventProcessorConfig(new Stopper())).build())
                .addService(com.telamin.mongoose.config.ServiceConfig.builder().service(new Worker())
                        .name("worker").agent("worker-agent", new SleepingMillisIdleStrategy(1)).build())
                .addThread(ThreadConfig.builder().agentName("worker-agent").coHostProcessorGroup("pg").build())
                .build();
        MongooseServer server = MongooseServer.bootServer(config, rec -> { });
        server.stop();
        assertEquals(Boolean.TRUE, Stopper.workerOpenAtStop, "the co-hosting group closes after every other processor group");
        assertTrue(Worker.closed, "and the worker is closed by the end of the stop");
    }

    @Test
    void anExceptionIsReportedAndTheCoHostedGroupRunsOn() throws Exception {
        RecordingSource web = new RecordingSource();
        MongooseServer server = boot(web, new InMemoryEventSource<>(), "pg");
        try {
            web.offer("before");
            await(() -> EVENTS.contains("before"), "co-hosted event handled");
            web.throwNext = new IllegalStateException("transient co-hosted failure");
            await(() -> web.throwNext == null, "the injected exception ran");
            web.offer("after-exception");
            await(() -> EVENTS.contains("after-exception"), "as on a thread of its own, an Exception does not end it");
            assertFalse(web.closed, "not closed");
        } finally {
            server.stop();
        }
    }

    @Test
    void aTerminatedCoHostedGroupIsDetachedAndClosedAndTheProcessorGroupRunsOn() throws Exception {
        RecordingSource web = new RecordingSource();
        InMemoryEventSource<Object> other = new InMemoryEventSource<>();
        MongooseServer server = boot(web, other, "pg");
        try {
            web.offer("before");
            await(() -> EVENTS.contains("before"), "co-hosted event handled");
            web.throwNext = new AgentTerminationException("co-hosted source ends");
            await(() -> web.closed, "the control processor detached and closed it");
            web.offer("after-termination");
            other.offer("other-after-termination");
            await(() -> EVENTS.contains("other-after-termination"), "the processor group still handles other feeds");
            Thread.sleep(100);
            assertFalse(EVENTS.contains("after-termination"), "the detached source publishes nothing more: " + EVENTS);
        } finally {
            server.stop();
        }
    }

    @Test
    void stopClosesTheCoHostedGroupAndEndsTheSharedThread() throws Exception {
        RecordingSource web = new RecordingSource();
        MongooseServer server = boot(web, new InMemoryEventSource<>(), "pg");
        web.offer("x");
        await(() -> EVENTS.contains("x"), "event handled");
        Thread shared = HANDLER_THREADS.get(0);
        server.stop();
        shared.join(5_000);
        assertFalse(shared.isAlive(), "the processor group's thread, which ran the co-hosted group, ended");
        assertTrue(web.closed, "the co-hosted source was closed");
    }

    @Test
    void aHostThreadKilledByAnErrorStillClosesItsCoHostedGroupAtStopWithoutWaitingOutTheRemoval() throws Exception {
        RecordingSource web = new RecordingSource();
        MongooseServer server = boot(web, new InMemoryEventSource<>(), "pg");
        web.offer("x");
        await(() -> EVENTS.contains("x"), "event handled");
        Thread shared = HANDLER_THREADS.get(0);
        web.throwNext = new StackOverflowError("injected VM error in the co-hosted group");
        shared.join(5_000);
        assertFalse(shared.isAlive(), "a VM error in the co-hosted group ends the shared thread");
        long t0 = System.nanoTime();
        server.stop();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(web.closed, "closed by the dead group's cleanup");
        assertTrue(ms < 3_000, "the stop did not wait for a dead thread to remove the source: " + ms + " ms");
    }

    /** The order is in the graph: on CloseIntent every processor release is requested before any co-host close. */
    @Test
    void generatedCloseDispatchReleasesProcessorsBeforeClosingCoHosts() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/telamin/mongoose/control/generated/GroupControlProcessor.java")).replaceAll("\\s+", " ");
        Matcher m = Pattern.compile("public void handleEvent\\(CloseIntent typedEvent\\) \\{(.*?)afterEvent\\(\\);").matcher(src);
        assertTrue(m.find(), "CloseIntent dispatch not found");
        String body = m.group(1);
        int lifecycle = body.indexOf("lifecycleRules.onClose");
        int coHost = body.indexOf("coHostRules.onClose");
        assertTrue(lifecycle >= 0 && coHost > lifecycle, "lifecycleRules.onClose must precede coHostRules.onClose: " + body);
    }

    private static String chain(Throwable failed) {
        StringBuilder chain = new StringBuilder();
        for (Throwable t = failed; t != null; t = t.getCause()) chain.append(t.getMessage()).append(" | ");
        return chain.toString();
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < end && !condition.getAsBoolean()) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), "timed out waiting for: " + what);
    }
}
