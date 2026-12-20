package com.telamin.mongoose.dutycycle;

import com.telamin.fluxtion.runtime.node.ObjectEventHandlerNode;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.EventFeedConfig;
import com.telamin.mongoose.config.EventProcessorConfig;
import com.telamin.mongoose.config.EventProcessorGroupConfig;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.config.ThreadConfig;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** ThreadConfig.coHostProcessorGroup: a service agent group driven on a processor group's own thread. */
class CoHostedServiceGroupTest {

    static final List<Thread> HANDLER_THREADS = new CopyOnWriteArrayList<>();
    static final List<Object> EVENTS = new CopyOnWriteArrayList<>();

    /** Subscribes to both feeds and records each event and the thread that handled it. */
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

    /** An in-memory source that records the threads running its duty cycle and can be made to fail once. */
    static final class RecordingSource extends InMemoryEventSource<Object> {
        final Set<Thread> workThreads = java.util.concurrent.ConcurrentHashMap.newKeySet();
        volatile boolean failNext;

        @Override public int doWork() throws Exception {
            workThreads.add(Thread.currentThread());
            if (failNext) {
                failNext = false;
                throw new IllegalStateException("injected co-hosted source failure");
            }
            return super.doWork();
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
        StringBuilder chain = new StringBuilder();
        for (Throwable t = failed; t != null; t = t.getCause()) chain.append(t.getMessage()).append(" | ");
        assertTrue(chain.toString().contains("co-hosted") && chain.toString().contains("no-such-group"),
                "names the co-hosting problem, never falls back silently: " + chain);
    }

    @Test
    void aFailingCoHostedGroupIsDetachedAndTheProcessorGroupRunsOn() throws Exception {
        RecordingSource web = new RecordingSource();
        InMemoryEventSource<Object> other = new InMemoryEventSource<>();
        MongooseServer server = boot(web, other, "pg");
        try {
            web.offer("before");
            await(() -> EVENTS.contains("before"), "co-hosted event handled");
            web.failNext = true;
            await(() -> !web.failNext, "the injected failure ran");
            Thread.sleep(50);
            web.offer("after-failure");
            other.offer("other-after-failure");
            await(() -> EVENTS.contains("other-after-failure"), "the processor group still handles other feeds");
            Thread.sleep(200);
            assertFalse(EVENTS.contains("after-failure"), "the detached source publishes nothing more: " + EVENTS);
        } finally {
            server.stop();
        }
    }

    @Test
    void stopEndsTheSharedThreadCleanly() throws Exception {
        RecordingSource web = new RecordingSource();
        MongooseServer server = boot(web, new InMemoryEventSource<>(), "pg");
        web.offer("x");
        await(() -> EVENTS.contains("x"), "event handled");
        Thread shared = HANDLER_THREADS.get(0);
        server.stop();
        shared.join(5_000);
        assertFalse(shared.isAlive(), "the processor group's thread, which ran the co-hosted group, ended");
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < end && !condition.getAsBoolean()) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), "timed out waiting for: " + what);
    }
}
