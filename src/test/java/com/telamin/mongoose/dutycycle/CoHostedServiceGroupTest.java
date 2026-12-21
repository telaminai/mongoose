package com.telamin.mongoose.dutycycle;

import com.telamin.mongoose.connector.memory.StagedInput;
import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.input.EventFeed;
import com.telamin.fluxtion.runtime.node.ObjectEventHandlerNode;
import com.telamin.mongoose.service.CallBackType;
import com.telamin.mongoose.service.EventSourceKey;
import com.telamin.mongoose.service.EventSubscriptionKey;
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

import static com.telamin.mongoose.dutycycle.TestOwner.ACCESS;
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
    static class RecordingSource extends InMemoryEventSource<Object> {
        final Set<Thread> workThreads = java.util.concurrent.ConcurrentHashMap.newKeySet();
        volatile Throwable throwNext;
        volatile boolean failStart;
        volatile boolean closed;
        final java.util.concurrent.atomic.AtomicInteger stops = new java.util.concurrent.atomic.AtomicInteger();

        @Override public void stop() { stops.incrementAndGet(); }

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
        static volatile boolean requested;
        static volatile boolean replied;
        @Override public int doWork() {
            if (requested) replied = true;
            return 0;
        }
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
            Worker.requested = true;
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (!Worker.replied && System.nanoTime() < deadline) java.util.concurrent.locks.LockSupport.parkNanos(100_000);
        }
    }

    /** A co-hosted source that answers each event it admitted, as an HTTP service writes a response. */
    static class AnsweringSource extends RecordingSource implements com.telamin.mongoose.service.DrainingEventSource {
        static volatile AnsweringSource current;
        volatile Thread stoppedAdmittingOn;
        volatile boolean rejectFence;
        volatile boolean neverFlush;
        volatile boolean agentStarted;
        volatile boolean processorStopped;
        volatile boolean readyToFlush;
        @Override public void onStart() { agentStarted = true; }
        @Override public void tearDown() {
            if (!closed) problems.add("tearDown before agent close");
        }
        final java.util.concurrent.atomic.AtomicInteger answered = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger answeredAfterStopAdmitting = new java.util.concurrent.atomic.AtomicInteger();
        final List<String> problems = new CopyOnWriteArrayList<>();
        /** Answers are buffered and written only in the source's own duty cycle, as a socket write may be partial. */
        final java.util.concurrent.atomic.AtomicInteger unwritten = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger written = new java.util.concurrent.atomic.AtomicInteger();

        @Override public void stopAdmitting() {
            if (!agentStarted) problems.add("stop before agent start");
            if (rejectFence) throw new IllegalStateException("fence refused");
            stoppedAdmittingOn = Thread.currentThread();
        }

        @Override public boolean drained() {
            readyToFlush = true;
            return !neverFlush && unwritten.get() == 0;
        }

        @Override public int doWork() throws Exception {
            if (processorStopped && !readyToFlush) return 0;
            int n = unwritten.getAndSet(0);
            if (n > 0 && closed) problems.add("wrote after the source closed");
            written.addAndGet(n);
            return n + super.doWork();
        }

        void answer() {
            if (closed) problems.add("answered after the source closed");
            answered.incrementAndGet();
            unwritten.incrementAndGet();
            if (stoppedAdmittingOn != null) answeredAfterStopAdmitting.incrementAndGet();
        }
    }

    /** Answers every event through the co-hosted source, slowly enough that the stop overtakes it. */
    public static final class Answerer extends ObjectEventHandlerNode {
        @Override public void start() { getContext().subscribeToNamedFeed("web"); }

        /** A last message as the processor stops (a goodbye, a final status): only a flush after the stop writes it. */
        @Override public void stop() {
            AnsweringSource.current.processorStopped = true;
            AnsweringSource.current.answer();
        }

        @Override protected boolean handleEvent(Object event) {
            if (!(event instanceof String)) return false;
            HANDLER_THREADS.add(Thread.currentThread());
            try { Thread.sleep(3); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            AnsweringSource.current.answer();
            return true;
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

    // Unlike a named subscription, a keyed subscription resolves its publisher during start.
    static final class KeyedRecorder implements DataFlow {
        private EventFeed feed;
        @Override public void addEventFeed(EventFeed feed) { this.feed = feed; }
        @Override public void init() {}
        @Override public void stop() {}
        @Override public void tearDown() {}
        @Override public void start() {
            for (String name : List.of("web", "other")) {
                feed.subscribe(this, new EventSubscriptionKey<>(new EventSourceKey<>(name), CallBackType.ON_EVENT_CALL_BACK));
            }
        }
        @Override public void onEvent(Object event) {
            if (event instanceof String) {
                HANDLER_THREADS.add(Thread.currentThread());
                EVENTS.add(event);
            }
        }
    }

    @Test
    void bothHostsRegisterTheirConfiguredFeedsBeforeEitherProcessorSubscribes() throws Exception {
        var web = new RecordingSource() {
            @Override public void init() {
                try {
                    Thread.sleep(200); // the peer reaches its subscriptions first without a boot fence
                } catch (InterruptedException interrupted) {
                    throw new IllegalStateException(interrupted);
                }
                super.init();
            }
        };
        var other = new RecordingSource();
        web.setName("web");
        other.setName("other");
        var config = MongooseServerConfig.builder();
        for (RecordingSource feed : List.of(web, other)) {
            String name = feed.getName();
            String group = "pg-" + name;
            config.addProcessorGroup(EventProcessorGroupConfig.builder().agentName(group)
                    .idleStrategy(new SleepingMillisIdleStrategy(1))
                    .put("recorder-" + name, EventProcessorConfig.builder().handler(new KeyedRecorder()).build()).build())
                    .addEventFeed(EventFeedConfig.builder().instance(feed).name(name).broadcast(true)
                            .agent(name + "-agent", new SleepingMillisIdleStrategy(1)).build())
                    .addThread(ThreadConfig.builder().agentName(name + "-agent").coHostProcessorGroup(group).build());
        }
        var server = MongooseServer.bootServer(config.build(), rec -> { });
        try {
            web.offer("first");
            other.offer("second");
            await(() -> EVENTS.size() >= 4, "both feeds reached both groups");
            assertEquals(List.of("first", "first", "second", "second"), EVENTS.stream().map(Object::toString).sorted().toList());
            assertEquals(2, Set.copyOf(HANDLER_THREADS).size());
        } finally {
            assertTrue(server.shutdown().complete());
        }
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
    void delegateOnStartFailsBootBeforeStartComplete() {
        var started = new java.util.concurrent.atomic.AtomicBoolean();
        var completed = new java.util.concurrent.atomic.AtomicBoolean();
        var source = new RecordingSource() {
            @Override public void onStart() {
                started.set(true);
                throw new IllegalStateException("delegate refused");
            }
            @Override public void startComplete() { completed.set(true); }
        };
        assertThrows(Exception.class, () -> boot(source, new InMemoryEventSource<>(), "pg"));
        assertTrue(started.get());
        assertFalse(completed.get());
        assertTrue(source.closed);
    }

    @Test
    void rejectAmbiguousPlacementButLeaveUnrelatedOverridesAlone() {
        var shared = ThreadConfig.builder().agentName("a").coHostProcessorGroup("host").build();
        var plain = ThreadConfig.builder().agentName("a").build();
        assertThrows(IllegalArgumentException.class, () -> MongooseServerConfig.builder()
                .addThread(shared).addThread(plain).build().validateCoHosting());
        assertThrows(IllegalArgumentException.class, () -> MongooseServerConfig.builder()
                .addThread(ThreadConfig.builder().agentName("a").coHostProcessorGroup(" ").build())
                .build().validateCoHosting());
        assertDoesNotThrow(() -> MongooseServerConfig.builder()
                .addThread(plain).addThread(plain).build().validateCoHosting());
    }

    @Test
    void placementIsFixedBeforeTheFirstServiceIsQueued() {
        var group = new ComposingServiceAgent("ordinary", new com.telamin.mongoose.dispatch.EventFlowManager(),
                null, new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        var source = new RecordingSource();
        source.setName("feed");
        group.registerServer(EventFeedConfig.builder().instance(source).name("feed")
                .agent("ordinary", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
        assertThrows(IllegalStateException.class, () -> group.coHostedBy("pg"));
        assertNull(group.coHostedBy());
        group.onClose();
    }

    @Test
    void dedicatedRunnerKeepsItsWorkersWhenAStrictFeedJoinsAtRuntime() throws Exception {
        var idle = new SleepingMillisIdleStrategy(1);
        var ordinary = new RecordingSource();
        ordinary.setName("ordinary");
        var server = MongooseServer.bootServer(MongooseServerConfig.builder()
                .addEventFeed(EventFeedConfig.builder().instance(ordinary).name("ordinary").broadcast(true)
                        .agent("dedicated", idle).build()).build(), rec -> {});
        var strict = new AnsweringSource();
        strict.setName("strict");
        var late = new RecordingSource();
        late.setName("late");
        try {
            await(() -> !ordinary.workThreads.isEmpty(), "ordinary source active");
            Thread owner = ordinary.workThreads.iterator().next();
            for (var feed : List.of(strict, late)) {
                server.registerWorkerService(EventFeedConfig.builder().instance(feed).name(feed.getName())
                        .broadcast(true).agent("dedicated", idle).build().toServiceAgent());
                await(() -> !feed.workThreads.isEmpty(), "runtime source active");
                assertEquals(Set.of(owner), feed.workThreads);
            }
            assertThrows(IllegalStateException.class, () -> server.removeService("strict"));
            assertEquals(0, strict.stops.get());
            ordinary.offer("after activation");
            strict.offer("strict input");
            late.offer("late input");
            await(() -> StagedInput.of(ordinary).published() == 1 && StagedInput.of(strict).published() == 1
                    && StagedInput.of(late).published() == 1, "all three delegates make progress");
            assertTrue(server.shutdown().complete());
            assertSame(owner, strict.stoppedAdmittingOn);
            assertFalse(StagedInput.of(strict).tryOffer("late"));
            assertTrue(strict.problems.isEmpty(), strict.problems.toString());
            for (var feed : List.of(ordinary, strict, late)) {
                assertTrue(feed.closed);
                assertEquals(1, feed.stops.get());
            }
        } finally {
            server.shutdown();
        }
    }

    @Test
    void failedBootCanStopAnOrdinaryMixedGroupThatNeverLaunched() {
        var cfg = MongooseServerConfig.builder().shutdownTimeoutMillis(800).build();
        var server = new MongooseServer(cfg);
        var source = new RecordingSource();
        source.setName("source");
        server.registerWorkerService(EventFeedConfig.builder().instance(source).name("source")
                .agent("mixed", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
        var worker = new Worker();
        server.registerWorkerService(new ServiceAgent<>("mixed", new SleepingMillisIdleStrategy(1),
                new com.telamin.fluxtion.runtime.service.Service<>(worker, Worker.class, "worker"), worker));
        var broken = new com.telamin.fluxtion.runtime.lifecycle.Lifecycle() {
            public void init() { }
            public void start() { throw new IllegalStateException("before launch"); }
            public void stop() { }
            public void tearDown() { }
        };
        server.registerService(new com.telamin.fluxtion.runtime.service.Service<>(broken,
                com.telamin.fluxtion.runtime.lifecycle.Lifecycle.class, "broken"));
        server.init();
        assertThrows(Exception.class, server::start);
        var result = server.shutdown();
        assertTrue(result.complete(), result.toString());
        assertTrue(source.workThreads.isEmpty());
    }

    @Test
    void detachmentIsNotProofThatCloseReturned() throws Exception {
        assertCloseBarrier(false);
    }

    @Test
    void failedStartDoesNotUntrackASourceUntilCloseReturns() throws Exception {
        assertCloseBarrier(true);
    }

    private void assertCloseBarrier(boolean failStart) throws Exception {
        var entry = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var web = new RecordingSource() {
            @Override public void onClose() {
                entry.countDown();
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                super.onClose();
            }
        };
        web.setName("web");
        var service = EventFeedConfig.builder().instance(web).name("web").broadcast(true)
                .agent("web-agent", new SleepingMillisIdleStrategy(1)).build();
        var cfg = MongooseServerConfig.builder().shutdownTimeoutMillis(800)
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("p", new EventProcessorConfig(new Recorder())).build())
                .addThread(ThreadConfig.builder().agentName("web-agent").coHostProcessorGroup("pg").build());
        if (!failStart) cfg.addEventFeed(service);
        var server = MongooseServer.bootServer(cfg.build(), r -> { });
        try {
            if (failStart) {
                web.failStart = true;
                server.registerWorkerService(service.toServiceAgent());
            } else {
                web.throwNext = new AgentTerminationException("detach");
            }
            assertTrue(entry.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(server.shutdown().complete());
            assertEquals(0, web.stops.get());
        } finally {
            release.countDown();
            assertTrue(server.shutdown().complete());
        }
    }

    @Test
    void shutdownCleansStagingEvenIfAttachmentNeverRan() throws Exception {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().shutdownTimeoutMillis(400)
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("p", new EventProcessorConfig(new ObjectEventHandlerNode() { })).build())
                .addThread(ThreadConfig.builder().agentName("web-agent").coHostProcessorGroup("pg").build())
                .build(), rec -> { });
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            var field = MongooseServer.class.getDeclaredField("composingEventProcessorAgents");
            field.setAccessible(true);
            var groups = (java.util.Map<?, ?>) field.get(server);
            var host = (com.telamin.mongoose.internal.ComposingEventProcessorAgentRunner) groups.get("pg");
            var driver = host.group().control();
            var entered = new java.util.concurrent.CountDownLatch(1);
            java.util.function.Consumer<Runnable> submit = action -> driver.send(
                    new com.telamin.mongoose.control.ControlRequest(
                            com.telamin.mongoose.control.ControlRequest.Kind.RUN, "occupy",
                            com.telamin.mongoose.control.event.RunIntent::new, action));
            submit.accept(() -> {
                entered.countDown();
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            var source = new RecordingSource();
            source.setName("web");
            source.offer("pending");
            server.registerWorkerService(EventFeedConfig.builder().instance(source).name("web").broadcast(true)
                    .agent("web-agent", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
            assertFalse(server.shutdown().complete());
            assertFalse(StagedInput.of(source).tryOffer("late"));
            assertEquals(1, StagedInput.of(source).discarded());
            assertTrue(source.workThreads.isEmpty());
        } finally {
            release.countDown();
            assertTrue(server.shutdown().complete());
        }
    }

    @Test
    void repeatedPreparationFailuresReleaseTrackingAndPreserveLossCounts() throws Exception {
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var group = new ComposingServiceAgent("shared", new com.telamin.mongoose.dispatch.EventFlowManager(),
                server, new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        group.coHostedBy("pg");
        try {
            group.onStart();
            group.startComplete();
            for (int i = 0; i < 10; ++i) {
                var broken = new InMemoryEventSource<>() {
                    @Override public void init() { throw new IllegalArgumentException("broken"); }
                };
                broken.setName("retry");
                broken.offer("item");
                group.registerServer(EventFeedConfig.builder().instance(broken).name("retry")
                        .agent("shared", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
                assertEquals("broken", assertThrows(IllegalArgumentException.class, group::doWork).getMessage());
                assertEquals(1, StagedInput.of(broken).discarded());
            }
            var field = ComposingServiceAgent.class.getDeclaredField("managed");
            field.setAccessible(true);
            assertFalse(((CoHostedServiceGroup) field.get(group)).drain.hasStaging());
            var good = new RecordingSource();
            good.setName("retry");
            group.registerServer(EventFeedConfig.builder().instance(good).name("retry")
                    .agent("shared", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
            group.doWork();
            assertFalse(good.workThreads.isEmpty());
        } finally {
            group.onClose();
            server.shutdown();
        }
        var warnings = new java.util.ArrayList<String>();
        group.collectCloseWarnings(warnings);
        assertTrue(warnings.contains("shared: retry discarded 10 staged items"), warnings.toString());
    }

    @Test
    void aMailboxRefusalDoesNotReserveTheCoHostName() throws Exception {
        verifyFullMailbox(false);
    }

    @Test
    void competingRegistrationsCannotLoseAnAcceptedFeedOnMailboxRefusal() throws Exception {
        verifyFullMailbox(true);
    }

    private void verifyFullMailbox(boolean competing) throws Exception {
        verifyBlockedHost(competing, true);
    }

    @Test
    void pendingManagedClaimRejectsOrdinaryAlias() throws Exception {
        verifyBlockedHost(false, false);
    }

    @Test
    void queuedOrdinarySourceCannotAcquireASecondManagedOwner() throws Exception {
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var flow = new com.telamin.mongoose.dispatch.EventFlowManager();
        var ordinary = new ComposingServiceAgent("ordinary", flow, server,
                new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        var shared = new ComposingServiceAgent("shared", flow, server,
                new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        shared.coHostedBy("pg");
        var source = new RecordingSource();
        source.setName("web");
        var idle = new SleepingMillisIdleStrategy(1);
        try {
            ordinary.onStart();
            ordinary.startComplete();
            ordinary.registerServer(EventFeedConfig.builder().instance(source).name("web")
                    .agent("ordinary", idle).build().toServiceAgent());
            // The ordinary owner has accepted the command but has not taken its next turn.
            var alias = EventFeedConfig.builder().instance(source).name("alias")
                    .agent("shared", idle).build().toServiceAgent();
            assertThrows(IllegalStateException.class, () -> shared.registerServer(alias));
            source.offer("accepted");
            for (int i = 0; i < 3; i++) ordinary.doWork();
            assertEquals(1, StagedInput.of(source).published());
            assertEquals(0, StagedInput.of(source).discarded());
        } finally {
            shared.onClose();
            ordinary.onClose();
            server.shutdown();
        }
    }

    private void verifyBlockedHost(boolean competing, boolean fillMailbox) throws Exception {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("p", new EventProcessorConfig(new ObjectEventHandlerNode() { })).build())
                .addThread(ThreadConfig.builder().agentName("web-agent").coHostProcessorGroup("pg").build())
                .build(), rec -> { });
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            var field = MongooseServer.class.getDeclaredField("composingEventProcessorAgents");
            field.setAccessible(true);
            var groups = (java.util.Map<?, ?>) field.get(server);
            var host = (com.telamin.mongoose.internal.ComposingEventProcessorAgentRunner) groups.get("pg");
            var driver = host.group().control();
            var entered = new java.util.concurrent.CountDownLatch(1);
            java.util.function.Consumer<Runnable> submit = action -> driver.send(
                    new com.telamin.mongoose.control.ControlRequest(
                            com.telamin.mongoose.control.ControlRequest.Kind.RUN, "occupy",
                            com.telamin.mongoose.control.event.RunIntent::new, action));
            submit.accept(() -> {
                entered.countDown();
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            var drained = new java.util.concurrent.CountDownLatch(driver.capacity());
            if (fillMailbox) {
                for (int i = 0; i < driver.capacity(); ++i) submit.accept(drained::countDown);
            }
            var source = new RecordingSource();
            source.setName("web");
            var service = EventFeedConfig.builder().instance(source).name("web").broadcast(true)
                    .agent("web-agent", new SleepingMillisIdleStrategy(1)).build().toServiceAgent();
            if (!fillMailbox) {
                server.registerWorkerService(service);
                source.offer("accepted");
                assertThrows(IllegalStateException.class, () -> server.registerEventSource("alias", source));
                assertFalse(server.registeredServices().containsKey("alias"));
                release.countDown();
                await(() -> StagedInput.of(source).published() == 1, "original registration publishes");
                assertEquals(0, StagedInput.of(source).discarded());
                return;
            }
            class Buffer extends com.telamin.mongoose.service.pool.impl.BasePoolAware {}
            var resets = new java.util.concurrent.atomic.AtomicInteger();
            var pools = com.telamin.mongoose.service.pool.impl.Pools.SHARED;
            var pool = pools.getOrCreate(Buffer.class, Buffer::new, b -> resets.incrementAndGet(), 4, 1);
            for (int i = 0; i < 3; i++) source.offer(pool.acquire());
            if (competing) verifyCompetingRefusal(server, service);
            else assertThrows(IllegalStateException.class, () -> server.registerWorkerService(service));
            assertEquals(3, resets.get());
            assertEquals(3, pool.availableCount());
            assertEquals(3, StagedInput.of(source).discarded());
            assertFalse(StagedInput.of(source).tryOffer("late"));
            pools.remove(Buffer.class);
            var dedicated = EventFeedConfig.builder().instance(source).name("web").broadcast(true)
                    .agent("dedicated", new SleepingMillisIdleStrategy(1)).build().toServiceAgent();
            assertThrows(IllegalStateException.class, () -> server.registerWorkerService(dedicated));
            assertThrows(IllegalStateException.class, () -> server.registerEventSource("web", source));
            assertFalse(server.registeredServices().containsKey("web"));
            release.countDown();
            assertTrue(drained.await(5, java.util.concurrent.TimeUnit.SECONDS));
            server.registerWorkerService(service);
            await(() -> !source.workThreads.isEmpty(), "retry activated");
            assertTrue(StagedInput.of(source).tryOffer("retry"));
            await(() -> StagedInput.of(source).published() == 1, "retried feed publishes");
        } finally {
            release.countDown();
            server.shutdown();
        }
    }

    @SuppressWarnings("unchecked")
    private void verifyCompetingRefusal(MongooseServer server, ServiceAgent<?> service) throws Exception {
        // Pause the first caller at host lookup after enqueue. The second must
        // either wait for this attachment decision or see a refused group.
        var lookup = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var first = new java.util.concurrent.FutureTask<Void>(() -> { server.registerWorkerService(service); return null; });
        var caller = new Thread(first);
        var group = new ComposingServiceAgent("web-agent", new com.telamin.mongoose.dispatch.EventFlowManager(),
                server, new com.telamin.mongoose.service.scheduler.DeadWheelScheduler()) {
            @Override public String coHostedBy() {
                if (Thread.currentThread() == caller) {
                    lookup.countDown();
                    try { assertTrue(resume.await(3, java.util.concurrent.TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                }
                return super.coHostedBy();
            }
        };
        group.coHostedBy("pg");
        var field = MongooseServer.class.getDeclaredField("coHostedServiceAgents");
        field.setAccessible(true);
        ((java.util.Map<String, ComposingServiceAgent>) field.get(server)).put("web-agent", group);
        var other = EventFeedConfig.builder().instance(new RecordingSource()).name("other")
                .agent("web-agent", new SleepingMillisIdleStrategy(1)).build().toServiceAgent();
        var second = new java.util.concurrent.FutureTask<Void>(() -> { server.registerWorkerService(other); return null; });
        var competitor = new Thread(second);
        caller.start();
        try {
            assertTrue(lookup.await(2, java.util.concurrent.TimeUnit.SECONDS));
            competitor.start();
            await(() -> second.isDone() || competitor.getState() == Thread.State.BLOCKED, "second admission");
        } finally {
            resume.countDown();
        }
        for (var registration : List.of(first, second)) {
            var refusal = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> registration.get(2, java.util.concurrent.TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, refusal.getCause());
        }
    }

    @Test
    void aRuntimeAttachRaisesTheServiceGaugeAfterActivation() throws Exception {
        var cfg = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("p", new EventProcessorConfig(new ObjectEventHandlerNode() { })).build())
                .addThread(ThreadConfig.builder().agentName("web-agent").coHostProcessorGroup("pg").build())
                .build();
        var monitoring = new com.telamin.mongoose.config.PerformanceMonitoringConfig();
        monitoring.setEnabled(true);
        cfg.setPerformanceMonitoring(monitoring);
        var server = MongooseServer.bootServer(cfg, rec -> { });
        try {
            var source = new RecordingSource();
            source.setName("web");
            server.registerWorkerService(EventFeedConfig.builder().instance(source).name("web").broadcast(true)
                    .agent("web-agent", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
            var counters = (com.telamin.mongoose.service.counters.MongooseCountersService)
                    server.registeredServices().get(com.telamin.mongoose.service.counters.MongooseCountersService.SERVICE_NAME).instance();
            await(() -> !source.workThreads.isEmpty(), "live co-host");
            assertEquals(1, counters.counter("service.web.up").get());
        } finally {
            server.shutdown();
        }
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
        assertStopOrder(false);
    }

    @Test
    void hostingGroupsKeepEachOthersWorkersAliveUntilAllProcessorsStop() {
        assertStopOrder(true);
    }

    private void assertStopOrder(boolean bothHost) {
        Worker.closed = false;
        Worker.requested = Worker.replied = false;
        Stopper.workerOpenAtStop = null;
        var config = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .idleStrategy(new SleepingMillisIdleStrategy(1))
                        .put("recorder", new EventProcessorConfig(new Recorder())).build())
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg2")
                        .idleStrategy(new SleepingMillisIdleStrategy(1))
                        .put("stopper", new EventProcessorConfig(new Stopper())).build())
                .addService(com.telamin.mongoose.config.ServiceConfig.builder().service(new Worker())
                        .name("worker").agent("worker-agent", new SleepingMillisIdleStrategy(1)).build())
                .addThread(ThreadConfig.builder().agentName("worker-agent").coHostProcessorGroup("pg").build());
        if (bothHost) {
            var web = new RecordingSource();
            web.setName("web");
            config.addEventFeed(EventFeedConfig.builder().instance(web).name("web").broadcast(true)
                    .agent("web-agent", new SleepingMillisIdleStrategy(1)).build())
                    .addThread(ThreadConfig.builder().agentName("web-agent").coHostProcessorGroup("pg2").build());
        }
        MongooseServer server = MongooseServer.bootServer(config.build(), rec -> { });
        server.stop();
        assertEquals(Boolean.TRUE, Stopper.workerOpenAtStop, "the co-hosting group closes after every other processor group");
        assertTrue(Worker.closed, "and the worker is closed by the end of the stop");
        assertTrue(Worker.replied, "a peer's stop callback must be able to use a live worker");
    }

    @Test
    void plainCoHostDrainsSmallBacklogAcrossTurnsBeforeDiscard() {
        var source = new RecordingSource() {
            @Override public int doWork() throws Exception {
                return StagedInput.of(this).cutoff() < 0 ? 0 : super.doWork();
            }
        };
        var server = boot(source, new InMemoryEventSource<>(), "pg");
        try {
            for (int i = 0; i < 129; i++) source.offer("item" + i);
            var report = server.shutdownReport();
            assertTrue(report.result().complete(), report.toString());
            assertEquals(0, StagedInput.of(source).discarded());
            assertEquals(129, StagedInput.of(source).published());
            assertEquals(java.util.stream.IntStream.range(0, 129).mapToObj(i -> "item" + i).toList(), EVENTS);
            assertTrue(report.warnings().isEmpty());
        } finally {
            server.shutdown();
        }
    }

    @Test
    void drainingCoHostDrainsTheRemainingTurnsBeforeRemoval() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        var source = new AnsweringSource() {
            @Override public int doWork() throws Exception {
                if (first.compareAndSet(true, false)) {
                    entered.countDown();
                    release.await();
                }
                return super.doWork();
            }
        };
        var server = boot(source, new InMemoryEventSource<>(), "pg");
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            for (int i = 0; i < 129; i++) source.offer("item" + i);
            var stop = java.util.concurrent.CompletableFuture.supplyAsync(server::shutdown);
            await(() -> !server.isStarted(), "shutdown admitted while the first turn is held");
            release.countDown();
            assertTrue(stop.get(5, java.util.concurrent.TimeUnit.SECONDS).complete());
            assertEquals(java.util.stream.IntStream.range(0, 129).mapToObj(i -> "item" + i).toList(), EVENTS);
            assertThrows(IllegalStateException.class, () -> source.offer("late"));
        } finally {
            release.countDown();
            server.shutdown();
        }
    }

    @Test
    void stopDiscardsOnlyPlainStagingNotAlreadyPublishedOrStrictInput() throws Exception {
        var published = new java.util.concurrent.CountDownLatch(1);
        var source = new RecordingSource() {
            @Override public int doWork() throws Exception {
                if (published.getCount() == 0) return 0; // hold the rest before publication
                int n = super.doWork();
                if (n > 0) published.countDown();
                return n;
            }
        };
        var server = boot(source, new InMemoryEventSource<>(), "pg");
        try {
            source.offer("already published");
            assertTrue(published.await(3, java.util.concurrent.TimeUnit.SECONDS));
            for (int i = 0; i < 200_000; ++i) source.offer("pending");
            var report = server.shutdownReport();
            assertTrue(report.result().complete(), report.toString());
            assertEquals(List.of("already published"), EVENTS);
            assertEquals(List.of("web-agent: web discarded 200000 staged items"), report.warnings());
            assertEquals(report, server.shutdownReport());
            assertThrows(IllegalStateException.class, () -> source.offer("late"));
        } finally {
            server.shutdown();
        }
    }

    @Test
    void aBurstCannotSpinWaitingForItsOwnReader() throws Exception {
        var burst = new java.util.concurrent.atomic.AtomicBoolean();
        var web = new RecordingSource() {
            volatile long drops;
            volatile long turnNanos;
            @Override public int doWork() throws Exception {
                if (!burst.compareAndSet(true, false)) return super.doWork();
                long start = System.nanoTime();
                for (int i = 0; i < 2000; i++) publishNow("burst");
                drops = output.droppedCount();
                turnNanos = System.nanoTime() - start;
                return 2000;
            }
        };
        var server = boot(web, new InMemoryEventSource<>(), "pg");
        try {
            burst.set(true);
            await(() -> web.turnNanos > 0, "burst returned");
            assertTrue(web.drops > 0);
            await(() -> EVENTS.size() + web.drops == 2000, "every event delivered or counted");
            assertTrue(web.turnNanos < 2_000_000_000L, "a full target must not cost one spin deadline per item");
        } finally {
            assertTrue(server.shutdown().complete());
        }
    }

    @Test
    void aPeerStillUsingTheWorkerSurvivesTheFiveSecondCloseInterrupt() {
        var released = new java.util.concurrent.atomic.AtomicBoolean();
        var early = new java.util.concurrent.atomic.AtomicBoolean();
        var slow = new ObjectEventHandlerNode() {
            @Override public void stop() {
                long until = System.nanoTime() + 5_700_000_000L;
                while (System.nanoTime() < until) {
                    Thread.interrupted();
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
                }
                released.set(true);
            }
        };
        var config = MongooseServerConfig.builder().shutdownTimeoutMillis(10_000);
        for (String name : List.of("free", "slow")) {
            var worker = new org.agrona.concurrent.Agent() {
                @Override public String roleName() { return name; }
                @Override public int doWork() { return 0; }
                @Override public void onClose() {
                    if (!released.get() || Thread.currentThread().isInterrupted()) early.set(true);
                }
            };
            config.addProcessorGroup(EventProcessorGroupConfig.builder().agentName(name)
                    .put(name + "-p", new EventProcessorConfig(name.equals("free") ? new Recorder() : slow)).build())
                    .addService(com.telamin.mongoose.config.ServiceConfig.builder().service(worker)
                            .name(name + "-service").agent(name + "-worker", new SleepingMillisIdleStrategy(1)).build())
                    .addThread(ThreadConfig.builder().agentName(name + "-worker").coHostProcessorGroup(name).build());
        }
        var server = MongooseServer.bootServer(config.build(), rec -> { });
        var report = server.shutdownReport();
        assertTrue(report.result().complete(), report.toString());
        assertTrue(report.warnings().isEmpty(), report.toString());
        assertFalse(early.get());
    }

    @Test
    void aWedgedPeerCannotKeepAnOtherwiseStoppedOwnerSpinning() {
        var release = new java.util.concurrent.atomic.AtomicBoolean();
        var stuck = new ObjectEventHandlerNode() {
            @Override public void stop() {
                while (!release.get()) {
                    Thread.interrupted();
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
                }
            }
        };
        var config = MongooseServerConfig.builder().shutdownTimeoutMillis(800);
        for (String name : List.of("free", "stuck")) {
            config.addProcessorGroup(EventProcessorGroupConfig.builder().agentName(name)
                    .put(name + "-p", new EventProcessorConfig(name.equals("free") ? new Recorder() : stuck)).build())
                    .addService(com.telamin.mongoose.config.ServiceConfig.builder().service(new Worker())
                            .name(name + "-service").agent(name + "-worker", new SleepingMillisIdleStrategy(1)).build())
                    .addThread(ThreadConfig.builder().agentName(name + "-worker").coHostProcessorGroup(name).build());
        }
        var server = MongooseServer.bootServer(config.build(), rec -> { });
        try {
            var stop = server.shutdown();
            assertFalse(stop.complete());
            assertEquals(List.of("stuck"), stop.groupsRunning());
            assertTrue(server.lastShutdownReport().warnings().contains("free: peer release not confirmed"));
        } finally {
            release.set(true);
            assertTrue(server.shutdown().complete());
        }
    }

    @Test
    void joinedDelegateFailureIsVisibleButDoesNotStrandOtherServices() throws Exception {
        var source = new RecordingSource() {
            @Override public void onClose() {
                super.onClose();
                throw new IllegalStateException("unresolved resource");
            }
        };
        var server = boot(source, new InMemoryEventSource<>(), "pg");
        await(() -> !source.workThreads.isEmpty(), "delegate ready");
        var result = server.shutdown();
        assertTrue(source.closed);
        assertTrue(result.complete());
        assertEquals(List.of("web-agent: agent close failed"), server.lastShutdownReport().warnings());
        assertEquals(result, server.shutdown());
    }

    @Test
    void ordinaryAgentCloseFailureDoesNotPreventRegisteredServiceStop() throws Exception {
        var other = new RecordingSource() {
            @Override public void onClose() {
                super.onClose();
                throw new IllegalStateException("close failed");
            }
        };
        var server = boot(new RecordingSource(), other, "pg");
        var stopped = new java.util.concurrent.atomic.AtomicInteger();
        var service = new com.telamin.fluxtion.runtime.lifecycle.Lifecycle() {
            public void init() {}
            public void start() {}
            public void stop() { stopped.incrementAndGet(); }
            public void tearDown() {}
        };
        server.registerService(new com.telamin.fluxtion.runtime.service.Service<>(service,
                com.telamin.fluxtion.runtime.lifecycle.Lifecycle.class, "witness"));
        await(() -> !other.workThreads.isEmpty(), "ordinary agent ready");
        var result = server.shutdown();
        assertTrue(other.closed);
        assertTrue(result.complete());
        assertEquals(List.of("other-agent: agent close failed"), server.lastShutdownReport().warnings());
        assertEquals(result, server.shutdown());
        assertEquals(1, stopped.get());
    }

    @Test
    void flushDeadlineIsNotAnUnresolvedPhysicalClose() throws Exception {
        var web = new AnsweringSource();
        var server = boot(web, new InMemoryEventSource<>(), "pg");
        await(() -> web.agentStarted, "delegate ready");
        web.neverFlush = true;
        var result = server.shutdown();
        assertTrue(web.closed);
        assertTrue(result.complete(), "bounded delivery loss must not strand unrelated services");
        assertEquals(List.of("web-agent: replies not confirmed flushed"), server.lastShutdownReport().warnings());
    }

    @Test
    void stagedInputTimeoutIsIncompleteAndRetryDoesNotFenceTwice() throws Exception {
        var ready = new java.util.concurrent.atomic.AtomicBoolean();
        var fences = new java.util.concurrent.atomic.AtomicInteger();
        var web = new AnsweringSource() {
            @Override public void stopAdmitting() {
                super.stopAdmitting();
                fences.incrementAndGet();
            }
            @Override public boolean inputDrained() {
                if (Thread.currentThread() != stoppedAdmittingOn) problems.add("off-owner drain");
                return ready.get();
            }
        };
        var server = boot(web, new InMemoryEventSource<>(), "pg");
        try {
            await(() -> web.agentStarted, "delegate ready");
            assertFalse(server.shutdown().complete());
            assertFalse(web.closed);
        } finally {
            ready.set(true);
            assertTrue(server.shutdown().complete());
        }
        assertTrue(web.closed);
        assertEquals(1, fences.get());
        assertEquals(List.of(), web.problems);
    }

    @Test
    void strictSiblingCannotExtendPlainDeadlineAndIsNeverDiscarded() {
        var release = new java.util.concurrent.atomic.AtomicBoolean();
        var strict = new AnsweringSource() {
            @Override public int doWork() throws Exception { return release.get() ? super.doWork() : 0; }
        };
        var plain = new RecordingSource() {
            @Override public int doWork() { return 0; }
        };
        var config = MongooseServerConfig.builder().shutdownTimeoutMillis(600)
                .addThread(ThreadConfig.builder().agentName("mixed").coHostProcessorGroup("pg").build())
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("recorder", new EventProcessorConfig(new Recorder())).build());
        for (RecordingSource source : List.of(strict, plain)) {
            source.setName(source == strict ? "web" : "other");
            config.addEventFeed(EventFeedConfig.builder().instance(source).name(source.getName()).broadcast(true)
                    .agent("mixed", new SleepingMillisIdleStrategy(1)).build());
        }
        var server = MongooseServer.bootServer(config.build(), rec -> { });
        try {
            strict.offer("strict");
            plain.offer("stalled");
            assertFalse(server.shutdown().complete());
            assertEquals(1, StagedInput.of(plain).discarded());
            assertEquals(0, StagedInput.of(strict).discarded());
            assertEquals(0, StagedInput.of(strict).published());
        } finally {
            release.set(true);
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, StagedInput.of(plain).discarded());
        assertEquals(1, StagedInput.of(strict).published());
        assertEquals(0, StagedInput.of(strict).discarded());
    }

    @Test
    void aMixedGroupMustQuiesceBeforeOrdinaryFeedTeardown() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var ordinary = new RecordingSource() {
            @Override public int doWork() throws Exception {
                entered.countDown();
                release.await();
                return super.doWork();
            }
        };
        var draining = new AnsweringSource();
        var config = MongooseServerConfig.builder().shutdownTimeoutMillis(700);
        for (RecordingSource source : List.of(draining, ordinary)) {
            String name = source == draining ? "web" : "other";
            source.setName(name);
            config.addEventFeed(EventFeedConfig.builder().instance(source).name(name).broadcast(true)
                    .agent("mixed", new SleepingMillisIdleStrategy(1)).build());
        }
        var server = MongooseServer.bootServer(config.build(), rec -> { });
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(server.shutdown().complete());
            assertEquals(0, ordinary.stops.get(), "a live source must not be stopped");
        } finally {
            release.countDown();
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, ordinary.stops.get());
    }

    @Test
    void admissionFailureIsIncompleteUntilOwnerFencesOnRetry() throws Exception {
        var web = new AnsweringSource();
        var ordinary = new RecordingSource();
        var server = boot(web, ordinary, "pg");
        try {
            await(() -> web.agentStarted && !ordinary.workThreads.isEmpty(), "delegates ready");
            web.rejectFence = true;
            var failed = server.shutdown();
            assertFalse(failed.complete());
            assertTrue(failed.groupsRunning().containsAll(List.of("pg", "web-agent")));
            assertTrue(ordinary.closed, "a failed fence cannot keep an independent source running");
            assertFalse(web.closed);
        } finally {
            web.rejectFence = false;
            assertTrue(server.shutdown().complete());
        }
        assertNotNull(web.stoppedAdmittingOn);
    }

    @Test
    void cancelledBootDoesNotInterruptTheHostOrLeaveAnUnfencedLateStarter() {
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        var interruptedAtClose = new java.util.concurrent.atomic.AtomicBoolean();
        var web = new AnsweringSource() {
            @Override public void onClose() {
                interruptedAtClose.set(Thread.currentThread().isInterrupted());
                super.onClose();
            }
            @Override public void start() {
                if (!com.telamin.mongoose.control.AgentThreads.isAgentThread()) { super.start(); return; }
                try {
                    Thread.sleep(850); // outlast startup timeout, return within the shutdown deadline
                } catch (InterruptedException cancelled) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt(); // cooperative user code restores the interrupt
                    throw new IllegalStateException("startup cancelled", cancelled);
                }
                super.start();
            }
        };
        web.setName("web");
        var config = MongooseServerConfig.builder().startupTimeoutMillis(300).shutdownTimeoutMillis(2500)
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("recorder", new EventProcessorConfig(new Recorder())).build())
                .addEventFeed(EventFeedConfig.builder().instance(web).name("web").broadcast(true)
                        .agent("sources", new SleepingMillisIdleStrategy(1)).build())
                .addThread(ThreadConfig.builder().agentName("sources").coHostProcessorGroup("pg").build())
                .build();
        assertThrows(Exception.class, () -> MongooseServer.bootServer(config, rec -> { }));
        assertFalse(interrupted.get(), "cancelling a co-host must not interrupt its processor thread");
        assertTrue(web.closed);
        assertFalse(interruptedAtClose.get(), "startup cancellation must not interrupt shared-thread cleanup");
        assertFalse(web.agentStarted);
        assertNull(web.stoppedAdmittingOn);
    }

    @Test
    void closingServerBeforeStartReclaimsCoHostInput() {
        var server = new MongooseServer(MongooseServerConfig.builder()
                .addThread(ThreadConfig.builder().agentName("web-agent").coHostProcessorGroup("pg").build()).build());
        var feed = new RecordingSource();
        feed.setName("web");
        feed.offer("pending");
        server.registerWorkerService(EventFeedConfig.builder().instance(feed).name("web")
                .agent("web-agent", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
        assertTrue(server.shutdown().complete());
        assertEquals(1, StagedInput.of(feed).discarded());
        assertFalse(StagedInput.of(feed).tryOffer("late"));
        assertFalse(feed.closed);
        assertEquals(List.of("web-agent: web discarded 1 staged items"), server.lastShutdownReport().warnings());
    }

    @Test
    void unstartedPlainRegistrationStillOwnsItsStaging() {
        var group = new ComposingServiceAgent("pending", new com.telamin.mongoose.dispatch.EventFlowManager(),
                null, new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        group.coHostedBy("host");
        var feed = new RecordingSource() {
            @Override public String getFeedName() { throw new AssertionError("do not call from shutdown"); }
        };
        feed.setName("pending-input");
        feed.offer("pending");
        group.registerServer(EventFeedConfig.builder().instance(feed).name("pending-input")
                .agent("pending", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
        group.onClose();
        assertFalse(StagedInput.of(feed).tryOffer("late"));
        assertEquals(1, StagedInput.of(feed).discarded());
        var warnings = new java.util.ArrayList<String>();
        group.collectCloseWarnings(warnings);
        assertEquals(List.of("pending: pending-input discarded 1 staged items"), warnings);
        assertFalse(feed.closed, "unstarted delegate does not receive lifecycle callbacks");
    }

    @Test
    void removalDeadlineAppliesInsideAnAlreadyRunningTurn() throws Exception {
        var flow = new com.telamin.mongoose.dispatch.EventFlowManager();
        var group = new ComposingServiceAgent("sources", flow, null,
                new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        group.coHostedBy("pg");
        var feed = new RecordingSource() {
            void initPublisher() {
                setEventFlowManager(flow, "web");
                output.setDataMapper(item -> {
                    group.requestSourceRemoval(System.nanoTime());
                    return item;
                });
            }
        };
        feed.setName("web");
        group.registerServer(EventFeedConfig.builder().name("web").instance(feed)
                .agent("sources", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
        StagedInput.of(feed).bindSharedOwner(ACCESS, Thread.currentThread());
        feed.initPublisher();
        feed.start();
        feed.startComplete();
        feed.offer("already claimed");
        feed.offer("next");
        assertEquals(1, feed.doWork());
        group.onClose();
        assertEquals(1, StagedInput.of(feed).discarded());
    }

    @Test
    void unrelatedCachedPositionDoesNotPreventStagingRemoval() {
        var flow = new com.telamin.mongoose.dispatch.EventFlowManager();
        var file = new com.telamin.mongoose.connector.file.FileEventSource();
        var publisher = flow.registerEventSource("file", file);
        publisher.setCacheEventLog(true);
        publisher.acknowledgeWith(new com.telamin.mongoose.service.delivery.SourceCommitter<Long>() {
            @Override public void acknowledged(long sequence, Long position) { fail("unprocessed"); }
        });
        publisher.cache("unread", 1L);
        publisher.startComplete();
        assertFalse(publisher.flushPaused(), "unsubscribed position is still pending");
        assertTrue(flow.flushPending(List.of(new com.telamin.fluxtion.runtime.service.Service<>(file, "file"))));
        assertFalse(publisher.flushPaused(), "the position was not acknowledged");
    }

    @Test
    void removalMustNotLeaveALiveAgentOnTheReplacementPublisher() throws Exception {
        var web = new RecordingSource();
        var server = boot(web, new RecordingSource(), "pg");
        try {
            await(() -> !web.workThreads.isEmpty(), "active source");
            assertThrows(IllegalStateException.class, () -> server.removeService("web"));
            assertEquals(0, web.stops.get());
            web.offer("still active");
            await(() -> StagedInput.of(web).published() == 1, "original owner");
        } finally {
            assertTrue(server.shutdown().complete());
        }
    }

    @Test
    void configurationFailureReclaimsPreviouslyAdmittedInput() {
        var first = new RecordingSource();
        first.offer("registered");
        var config = MongooseServerConfig.builder()
                .addThread(ThreadConfig.builder().agentName("sources").coHostProcessorGroup("pg").build());
        for (var source : List.of(first, new RecordingSource())) {
            source.setName("dup");
            config.addEventFeed(EventFeedConfig.builder().instance(source).name("dup")
                    .agent("sources", new SleepingMillisIdleStrategy(1)).build());
        }
        assertThrows(IllegalStateException.class, () -> MongooseServer.bootServer(config.build(), rec -> {}));
        assertEquals(1, StagedInput.of(first).discarded());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void failedStartFencesSiblingsBeforePooledCleanup(boolean strictFirst) {
        var failed = new RecordingSource();
        failed.setName("failed");
        failed.failStart = true;
        var sibling = strictFirst ? new AnsweringSource() : new RecordingSource();
        sibling.setName("sibling");
        sibling.offer("pending");
        failed.offer((com.telamin.mongoose.service.pool.PoolAware) () -> {
            try { sibling.doWork(); }
            catch (Exception e) { throw new IllegalStateException(e); }
            return null;
        });
        var cfg = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("recorder", new EventProcessorConfig(new Recorder())).build())
                .addThread(ThreadConfig.builder().agentName("sources").coHostProcessorGroup("pg").build());
        for (var source : strictFirst ? List.of(sibling, failed) : List.of(failed, sibling)) {
            cfg.addEventFeed(EventFeedConfig.builder().instance(source).name(source.getName())
                    .agent("sources", new SleepingMillisIdleStrategy(1)).build());
        }
        assertThrows(Exception.class, () -> MongooseServer.bootServer(cfg.build(), rec -> { }));
        assertEquals(0, StagedInput.of(sibling).published());
        assertEquals(1, StagedInput.of(sibling).discarded());
        assertEquals(1, StagedInput.of(failed).discarded());
    }

    @Test
    void aFailedSiblingStartClosesThePendingDelegate() {
        var first = new RecordingSource();
        first.setName("first");
        var failed = new RecordingSource();
        failed.setName("second");
        failed.failStart = true;
        var config = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("recorder", new EventProcessorConfig(new Recorder())).build())
                .addEventFeed(EventFeedConfig.builder().instance(first).name("first").broadcast(true)
                        .agent("sources", new SleepingMillisIdleStrategy(1)).build())
                .addEventFeed(EventFeedConfig.builder().instance(failed).name("second").broadcast(true)
                        .agent("sources", new SleepingMillisIdleStrategy(1)).build())
                .addThread(ThreadConfig.builder().agentName("sources").coHostProcessorGroup("pg").build())
                .build();
        assertThrows(Exception.class, () -> MongooseServer.bootServer(config, rec -> { }));
        assertTrue(first.closed);
    }

    @Test
    void aDrainingSourceStopsAdmittingOnItsHostThreadAndAnswersEverythingQueuedBeforeItCloses() throws Exception {
        drainAtStop(true);
    }

    @Test
    void aDrainingSourceOnAThreadOfItsOwnAlsoStopsAdmittingAndAnswersEverythingQueued() throws Exception {
        drainAtStop(false);
    }

    private void drainAtStop(boolean coHosted) throws Exception {
        AnsweringSource web = new AnsweringSource();
        AnsweringSource.current = web;
        web.setName("web");
        MongooseServerConfig config = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .idleStrategy(new SleepingMillisIdleStrategy(1))
                        .put("answerer", new EventProcessorConfig(new Answerer())).build())
                .addEventFeed(EventFeedConfig.builder().instance(web).name("web").broadcast(true)
                        .agent("web-agent", new SleepingMillisIdleStrategy(1)).build())
                .addThread(ThreadConfig.builder().agentName("web-agent").coHostProcessorGroup(coHosted ? "pg" : null).build())
                .build();
        MongooseServer server = MongooseServer.bootServer(config, rec -> { });
        // Stop during a backlog spanning several source and reader turns. The queue may be momentarily
        // empty even though the source still has accepted input to publish.
        int requests = 400;
        for (int i = 0; i < requests; i++) web.offer("request-" + i);
        await(() -> web.answered.get() > 0, "the first answer");
        server.stop();
        assertEquals(requests + 1, web.answered.get(), "every admitted request, and the stop's message, answered");
        assertEquals(requests + 1, web.written.get(), "every answer written by the source before it closed");
        assertTrue(web.closed, "the source closed with its host group");
        assertEquals(List.of(), web.problems);
        if (coHosted) {
            assertSame(HANDLER_THREADS.get(0), web.stoppedAdmittingOn, "told to stop admitting on its host's thread");
        } else {
            assertTrue(web.workThreads.contains(web.stoppedAdmittingOn) && web.stoppedAdmittingOn != HANDLER_THREADS.get(0),
                    "told to stop admitting on its own thread: " + web.stoppedAdmittingOn);
        }
        assertTrue(web.answeredAfterStopAdmitting.get() > 0,
                "some answers were written after it stopped admitting, during the drain: " + web.answeredAfterStopAdmitting);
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
            var view = server.servicesRegistered().stream().map(s -> s.instance())
                    .filter(com.telamin.mongoose.service.introspection.MongooseIntrospectionService.class::isInstance)
                    .map(com.telamin.mongoose.service.introspection.MongooseIntrospectionService.class::cast)
                    .findFirst().orElseThrow();
            assertTrue(view.agentGroups().containsKey("web-agent"));
            assertEquals("pg", view.coHostedGroups().get("web-agent").processorGroup());
            assertTrue(view.coHostedGroups().get("web-agent").running());
            web.offer("before");
            await(() -> EVENTS.contains("before"), "co-hosted event handled");
            web.throwNext = new AgentTerminationException("co-hosted source ends");
            await(() -> web.closed, "the control processor detached and closed it");
            await(() -> server.servicesRegistered().stream().noneMatch(s -> s.instance() == web),
                    "detached service must not be injected into new processors");
            assertFalse(view.agentGroups().containsKey("web-agent"));
            assertEquals("pg", view.coHostedGroups().get("web-agent").processorGroup());
            assertFalse(view.coHostedGroups().get("web-agent").running());
            assertThrows(IllegalStateException.class, () -> web.offer("after-termination"));
            assertThrows(IllegalStateException.class, () -> web.publishNow("after-termination"));
            other.offer("other-after-termination");
            await(() -> EVENTS.contains("other-after-termination"), "the processor group still handles other feeds");
            Thread.sleep(100);
            assertFalse(EVENTS.contains("after-termination"), "the detached source publishes nothing more: " + EVENTS);
        } finally {
            server.stop();
        }
        assertEquals(1, web.stops.get(), "flow and retirement must not both stop the same feed");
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
        var web = new AnsweringSource();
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
        assertTrue(server.lastShutdownReport().warnings().contains("web-agent: replies not confirmed flushed"));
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

    @Test
    void startupCacheReplaysAfterSubscriptions() throws Exception {
        var source = new RecordingSource() {
            public void onStart() { publishNow("cached-at-start"); }
        };
        source.setCacheEventLog(true);
        var server = boot(source, new InMemoryEventSource<>(), "pg");
        try {
            source.offer("after-start");
            await(() -> EVENTS.contains("after-start"), "live item");
            assertEquals(List.of("cached-at-start", "after-start"), EVENTS);
        } finally {
            assertTrue(server.shutdown().complete());
        }
    }

    @Test
    void brokenDownGaugeCannotKeepATerminatedGuestRegistered() throws Exception {
        var source = new RecordingSource();
        var server = boot(source, new InMemoryEventSource<>(), "pg");
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var threw = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            String name = com.telamin.mongoose.service.counters.MongooseCountersService.SERVICE_NAME;
            var base = server.registeredServices().get(name).instance();
            var type = com.telamin.mongoose.service.counters.MongooseCountersService.class;
            var proxy = type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                    new Class<?>[]{type}, (p, m, args) -> {
                        if (armed.get() && m.getName().equals("isOperational") && threw.compareAndSet(false, true)) {
                            throw new IllegalStateException("down gauge unavailable");
                        }
                        return m.invoke(base, args);
                    }));
            server.removeService(name);
            server.registerService(new com.telamin.fluxtion.runtime.service.Service<>(proxy, type, name));
            armed.set(true);
            source.throwNext = new AgentTerminationException("end");
            await(() -> source.closed, "owner closed");
            assertTrue(threw.get());
            assertFalse(server.registeredServices().containsKey("web"));
        } finally {
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, source.stops.get());
    }

    @Test
    void strictRegistrationRequiresAnExistingRunnerAfterBoot() {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> {});
        try {
            var source = new AnsweringSource();
            source.setName("late");
            var service = EventFeedConfig.builder().instance(source).name("late")
                    .agent("missing", new SleepingMillisIdleStrategy(1)).build().toServiceAgent();
            assertThrows(IllegalStateException.class, () -> server.registerWorkerService(service));
            assertFalse(server.registeredServices().containsKey("late"));
        } finally { assertTrue(server.shutdown().complete()); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void replacementDoesNotOrphanFailedAgentLifecycle(boolean duringConnection) throws Exception {
        var owner = new RecordingSource();
        var failed = new RecordingSource() {
            public void setEventFlowManager(com.telamin.mongoose.dispatch.EventFlowManager flow, String name) {
                super.setEventFlowManager(flow, name);
                if (duringConnection) throw new IllegalStateException("failed connection");
            }
            final java.util.concurrent.atomic.AtomicInteger teardowns = new java.util.concurrent.atomic.AtomicInteger();
            public void onStart() { throw new IllegalArgumentException("failed after publisher binding"); }
            public void tearDown() { teardowns.incrementAndGet(); }
        };
        failed.setName("failed");
        var server = boot(owner, new InMemoryEventSource<>(), "pg");
        try {
            server.registerWorkerService(EventFeedConfig.builder().instance(failed).name("failed")
                    .agent("web-agent", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
            await(() -> failed.closed, "failed delegate closed");
            assertFalse(server.registeredServices().containsKey("failed"));
            var fresh = new RecordingSource();
            fresh.setName("failed");
            var replacement = EventFeedConfig.builder().instance(fresh).name("failed")
                    .agent("web-agent", new SleepingMillisIdleStrategy(1)).build().toServiceAgent();
            assertThrows(IllegalStateException.class, () -> server.registerWorkerService(replacement));
            assertThrows(IllegalStateException.class, () -> server.registerEventSource("failed", fresh));
            assertThrows(IllegalStateException.class, () -> server.registerEventSource("alias", failed));
            var alias = EventFeedConfig.builder().instance(failed).name("alias")
                    .agent("web-agent", new SleepingMillisIdleStrategy(1)).build().toServiceAgent();
            assertThrows(IllegalStateException.class, () -> server.registerWorkerService(alias));
            assertFalse(server.registeredServices().containsKey("failed"));
            assertTrue(fresh.workThreads.isEmpty());
        } finally {
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, failed.stops.get());
        assertEquals(1, failed.teardowns.get());
    }

    @Test
    void failedFirstStrictRegistrationDoesNotBreakDedicatedShutdown() throws Exception {
        var idle = new SleepingMillisIdleStrategy(1);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var ordinary = new RecordingSource() {
            public int doWork() throws Exception {
                int work = super.doWork();
                if (work > 0) {
                    entered.countDown();
                    release.await();
                }
                return work;
            }
            public void stop() { super.stop(); release.countDown(); }
        };
        ordinary.setName("live");
        var config = MongooseServerConfig.builder()
                .addEventFeed(EventFeedConfig.builder().instance(ordinary).name("live").agent("mixed", idle).build())
                .build();
        config.addWorkerService(new Worker(), org.agrona.concurrent.Agent.class, "worker", "mixed", idle);
        var server = MongooseServer.bootServer(config, r -> {});
        var strict = new AnsweringSource() {
            public void onStart() { throw new IllegalArgumentException("after binding"); }
        };
        strict.setName("failed");
        try {
            await(() -> !ordinary.workThreads.isEmpty(), "ordinary reader ready");
            server.registerWorkerService(EventFeedConfig.builder().instance(strict).name("failed")
                    .agent("mixed", idle).build().toServiceAgent());
            await(() -> strict.closed, "failed delegate closed");
            ordinary.offer("progress");
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(server.shutdown().complete());
        } finally {
            release.countDown();
            server.shutdown();
        }
        assertEquals(1, ordinary.stops.get());
        assertEquals(1, strict.stops.get());
    }

    private <T> MongooseServer bootSource(com.telamin.mongoose.service.extension.AbstractAgentHostedEventSourceService<T> source,
                                      boolean shared) {
        var idle = new SleepingMillisIdleStrategy(1);
        source.setName("web");
        var config = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg").idleStrategy(idle)
                        .put("reader", new EventProcessorConfig(new Recorder())).build())
                .addEventFeed(EventFeedConfig.builder().instance(source).name("web").broadcast(true)
                        .agent("source", idle).build());
        if (shared) config.addThread(ThreadConfig.builder().agentName("source").coHostProcessorGroup("pg").build());
        return MongooseServer.bootServer(config.build(), rec -> {});
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void cachedFileReplaysToBootSubscribers(boolean shared, @org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var lines = List.of("l1", "l2", "l3");
        var file = Files.write(dir.resolve("lines.txt"), lines);
        var source = new com.telamin.mongoose.connector.file.FileEventSource();
        source.setFilename(file.toString());
        source.setReadStrategy(com.telamin.mongoose.config.ReadStrategy.EARLIEST);
        source.setCacheEventLog(true);
        var server = bootSource(source, shared);
        try {
            await(() -> EVENTS.size() >= 3, "boot file cache delivered");
        } finally { assertTrue(server.shutdown().complete()); }
        assertEquals(lines, EVENTS);
    }

    static class StartupSource extends com.telamin.mongoose.service.extension.AbstractAgentHostedEventSourceService<String> {
        final List<Thread> callbacks = new CopyOnWriteArrayList<>();
        boolean sent;
        StartupSource() { super("web"); }
        public void start() { callbacks.add(Thread.currentThread()); output.setCacheEventLog(true); output.cache("cached"); }
        public void startComplete() {
            callbacks.add(Thread.currentThread());
            output.startComplete();
            output.publish("completion");
        }
        public int doWork() {
            if (!sent && callbacks.size() >= 2) {
                sent = true;
                callbacks.add(Thread.currentThread());
                output.publish("live");
                return 1;
            }
            return 0;
        }
        public void stop() {}
    }

    static final class StrictStartupSource extends StartupSource implements com.telamin.mongoose.service.DrainingEventSource {
        public void stopAdmitting() {}
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void dedicatedStartupPublicationsReachSubscribers(boolean strict) throws Exception {
        var source = strict ? new StrictStartupSource() : new StartupSource();
        var server = bootSource(source, false);
        try {
            await(() -> EVENTS.contains("live"), "live event delivered");
        } finally { assertTrue(server.shutdown().complete()); }
        assertEquals(List.of("cached", "completion", "live"), EVENTS);
        assertEquals(3, source.callbacks.size());
        assertEquals(1, Set.copyOf(source.callbacks).size());
    }

    @Test
    void liveReaderReceivesBootCacheAlongsideReplayedProcessor() throws Exception {
        var idle = new SleepingMillisIdleStrategy(1);
        var historicalEvents = new CopyOnWriteArrayList<String>();
        var historical = new ObjectEventHandlerNode() {
            @Override public void start() { getContext().subscribeToNamedFeed("web"); }
            @Override protected boolean handleEvent(Object event) {
                return event instanceof String value && historicalEvents.add(value);
            }
        };
        var replay = com.telamin.mongoose.replay.ReplayConfig.replay(Set.of("historical"),
                java.util.Map.of(), null, new com.telamin.mongoose.replay.InMemoryReplayStore());
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().replay(replay)
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg").idleStrategy(idle)
                        .put("historical", new EventProcessorConfig(historical))
                        .put("live", new EventProcessorConfig(new Recorder())).build())
                .addEventFeed(EventFeedConfig.builder().instance(new StartupSource()).name("web").broadcast(true)
                        .agent("source", idle).build())
                .addThread(ThreadConfig.builder().agentName("source").coHostProcessorGroup("pg").build())
                .build(), rec -> {});
        try {
            await(() -> EVENTS.contains("live"), "live reader received startup and first turn");
        } finally { assertTrue(server.shutdown().complete()); }
        assertEquals(List.of("cached", "completion", "live"), EVENTS);
        assertTrue(historicalEvents.isEmpty(), "replayed processor received live input");
    }

    public static class DependentSource extends StartupSource {
        public volatile Object dependency;
        public volatile boolean tick;
        @com.telamin.fluxtion.runtime.annotations.runtime.ServiceRegistered
        public void injected(com.telamin.fluxtion.runtime.input.NamedFeed feed, String name) {
            if (name.equals("web")) dependency = feed;
        }
        public int doWork() { tick = true; return 0; }
    }

    @Test
    void failedBootCompletionWithdrawsSourceAndNeverRunsIt() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var closes = new java.util.concurrent.atomic.AtomicInteger();
        var ticks = new java.util.concurrent.atomic.AtomicInteger();
        var source = new StartupSource() {
            public void startComplete() {
                calls.incrementAndGet();
                throw new IllegalStateException("injected completion failure");
            }
            public int doWork() { return ticks.incrementAndGet(); }
            public void onClose() { closes.incrementAndGet(); }
        };
        var idle = new SleepingMillisIdleStrategy(1);
        var sibling = new DependentSource();
        sibling.setName("second");
        var server = MongooseServer.bootServer(MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg").idleStrategy(idle)
                        .put("reader", new EventProcessorConfig(new Recorder())).build())
                .addEventFeed(EventFeedConfig.builder().instance(source).name("web").broadcast(true)
                        .agent("source", idle).build())
                .addEventFeed(EventFeedConfig.builder().instance(sibling).name("second").broadcast(true)
                        .agent("source", idle).build())
                .addThread(ThreadConfig.builder().agentName("source").coHostProcessorGroup("pg").build())
                .build(), rec -> {});
        try {
            await(() -> sibling.tick && closes.get() != 0 && !server.registeredServices().containsKey("web"),
                    "failed source withdrawn and sibling running");
            assertNull(sibling.dependency, "sibling retained a failed feed");
        } finally { assertTrue(server.shutdown().complete()); }
        assertEquals(1, calls.get());
        assertEquals(1, closes.get());
        assertEquals(0, ticks.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void interruptedStrictOwnerCannotReportCleanShutdown(boolean shared) throws Exception {
        var source = new AnsweringSource() {
            volatile boolean trigger;
            volatile Thread owner;
            @Override public int doWork() throws Exception {
                if (!trigger) return super.doWork();
                owner = Thread.currentThread();
                unwritten.set(1);
                if (!shared) throw new InterruptedException();
                owner.interrupt();
                return 0;
            }
        };
        var server = bootSource(source, shared);
        try {
            source.trigger = true;
            await(() -> source.closed, "interrupted source closed");
        } finally { server.shutdown(); }
        assertEquals(1, source.unwritten.get());
        assertSame(source.owner, source.stoppedAdmittingOn);
        var report = server.lastShutdownReport();
        assertTrue(report.warnings().contains("source: replies not confirmed flushed"), report.toString());
        assertEquals(report, server.shutdownReport());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void stopDuringStartupDrainsAcceptedInputOnceReadersAreActive(boolean shared) throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var completions = new java.util.concurrent.atomic.AtomicInteger();
        var idle = new SleepingMillisIdleStrategy(1);
        var config = MongooseServerConfig.builder().addProcessorGroup(EventProcessorGroupConfig.builder()
                .agentName("pg").build());
        if (shared) config.addThread(ThreadConfig.builder().agentName("source").coHostProcessorGroup("pg").build());
        var server = new MongooseServer(config.build());
        var blocker = new com.telamin.fluxtion.runtime.lifecycle.Lifecycle() {
            public void init() {}
            public void start() {}
            public void startComplete() {
                entered.countDown();
                try { release.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            public void stop() { release.countDown(); }
            public void tearDown() {}
        };
        server.registerService(new com.telamin.fluxtion.runtime.service.Service<>(blocker,
                com.telamin.fluxtion.runtime.lifecycle.Lifecycle.class, "barrier"));
        var owners = new CopyOnWriteArrayList<Thread>();
        class Source extends RecordingSource {
            public void start() { owners.add(Thread.currentThread()); super.start(); }
            public void startComplete() {
                completions.incrementAndGet();
                owners.add(Thread.currentThread());
                super.startComplete();
            }
        }
        class Strict extends Source implements com.telamin.mongoose.service.DrainingEventSource {
            public void stopAdmitting() {}
        }
        Source source = shared ? new Source() : new Strict();
        source.setName("web");
        server.registerWorkerService(EventFeedConfig.builder().instance(source).name("web").broadcast(true)
                .agent("source", idle).build().toServiceAgent());
        var keyed = new Keyed();
        server.registerWorkerService(new ServiceAgent<>("source", idle,
                new com.telamin.fluxtion.runtime.service.Service<>(keyed, Keyed.class, "keyed"), keyed));
        server.addEventProcessor("reader", "pg", idle, () -> {
            var processor = new EventProcessorConfig(new Recorder()).getEventHandler();
            processor.init();
            return processor;
        });
        server.init();
        var boot = java.util.concurrent.CompletableFuture.runAsync(server::start);
        try {
            assertTrue(entered.await(4, java.util.concurrent.TimeUnit.SECONDS));
            int extra = Integer.getInteger("mongoose.qualification.startupItems", 0);
            for (int i = 0; i < extra; i++) source.offer(new Object());
            for (String item : List.of("one", "two", "three")) source.offer(item);
            assertTrue(server.shutdown().complete());
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> boot.get(3, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(keyed.drained, "strict keyed source must finish without NamedFeed registration");
            assertEquals(3 + extra, StagedInput.of(source).published());
            assertEquals(0, StagedInput.of(source).discarded());
            assertEquals(1, completions.get());
            assertEquals(1, Set.copyOf(owners).size());
            assertEquals(List.of("one", "two", "three"), EVENTS);
        } finally {
            release.countDown();
            server.shutdown();
        }
    }

    @Test
    void failedCompletionsDoNotDeferHealthySiblingsToAnotherTurn() throws Exception {
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var group = new ComposingServiceAgent("shared", new com.telamin.mongoose.dispatch.EventFlowManager(),
                server, new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        group.coHostedBy("pg");
        var callbacks = new java.util.ArrayList<String>();
        try {
            for (String name : List.of("first", "second", "healthy")) {
                var source = new RecordingSource() {
                    public void startComplete() {
                        callbacks.add(name);
                        if (!name.equals("healthy")) throw new IllegalArgumentException(name);
                        super.startComplete();
                    }
                };
                source.setName(name);
                group.registerServer(EventFeedConfig.builder().instance(source).name(name)
                        .agent("shared", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
            }
            group.onStart();
            group.startComplete();
            var first = assertThrows(IllegalArgumentException.class, group::doWork);
            assertEquals("first", first.getMessage());
            assertEquals(List.of("first", "second", "healthy"), callbacks);
            assertEquals("second", first.getSuppressed()[0].getMessage());
            assertEquals(Set.of("healthy"), Set.copyOf(group.hostedServiceNames()));
            group.doWork();
            assertEquals(3, callbacks.size());
        } finally {
            group.onClose();
            server.shutdown();
        }
    }

    @Test
    void completedManagedFeedIsUpWhileServerStillStarting() throws Exception {
        var cfg = MongooseServerConfig.builder().build();
        var monitoring = new com.telamin.mongoose.config.PerformanceMonitoringConfig();
        monitoring.setEnabled(true);
        cfg.setPerformanceMonitoring(monitoring);
        var server = new MongooseServer(cfg);
        var group = new ComposingServiceAgent("shared", new com.telamin.mongoose.dispatch.EventFlowManager(),
                server, new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        group.coHostedBy("pg");
        var web = new RecordingSource();
        web.setName("web");
        group.registerServer(EventFeedConfig.builder().instance(web).name("web")
                .agent("shared", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
        var counters = (com.telamin.mongoose.service.counters.MongooseCountersService)
                server.registeredServices().get(com.telamin.mongoose.service.counters.MongooseCountersService.SERVICE_NAME).instance();
        var witness = new com.telamin.fluxtion.runtime.lifecycle.Lifecycle() {
            public void init() {}
            public void start() {}
            public void startComplete() {
                group.onStart();
                group.startComplete();
                try { group.doWork(); } catch (Exception e) { throw new IllegalStateException(e); }
                assertFalse(server.isStarted());
                assertEquals(1, counters.counter("service.web.up").get());
            }
            public void stop() {}
            public void tearDown() {}
        };
        server.registerService(new com.telamin.fluxtion.runtime.service.Service<>(witness,
                com.telamin.fluxtion.runtime.lifecycle.Lifecycle.class, "witness"));
        try {
            server.init();
            server.start();
        } finally {
            group.onClose();
            server.shutdown();
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "mongoose.qualification", matches = "true")
    void appendedBootRecordsSurviveRestart(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path file = Files.write(dir.resolve("tail.txt"), List.of("first"));
        for (String line : List.of("second", "third")) {
            EVENTS.clear();
            var source = new com.telamin.mongoose.connector.file.FileEventSource() {
                public void startComplete() {
                    try { Files.write(file, List.of(line), java.nio.file.StandardOpenOption.APPEND); }
                    catch (java.io.IOException failed) { throw new java.io.UncheckedIOException(failed); }
                    super.startComplete();
                }
            };
            source.setFilename(file.toString());
            source.setReadStrategy(com.telamin.mongoose.config.ReadStrategy.EARLIEST);
            source.setCacheEventLog(true);
            var server = bootSource(source, true);
            try { await(() -> EVENTS.contains(line), "appended line"); }
            finally { assertTrue(server.shutdown().complete()); }
            assertEquals(Files.readAllLines(file), EVENTS);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"recoverable", "error", "flush", "interrupt"})
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "mongoose.qualification", matches = "true")
    void pooledBacklogDuringFailure(String mode) throws Exception {
        var resets = new java.util.concurrent.atomic.AtomicInteger();
        class Item extends com.telamin.mongoose.service.pool.impl.BasePoolAware {}
        var pool = com.telamin.mongoose.service.pool.impl.Pools.SHARED.getOrCreate(Item.class, Item::new,
                item -> resets.incrementAndGet(), 4096, 1);
        var source = new AnsweringSource() {
            public void startComplete() {
                if (mode.equals("recoverable")) throw new IllegalArgumentException("expected failure");
                if (mode.equals("error")) throw new AssertionError("expected failure");
                super.startComplete();
            }
            public int doWork() throws Exception {
                if (mode.equals("interrupt")) throw new InterruptedException();
                if (mode.equals("flush")) {
                    int work = super.doWork();
                    unwritten.set(1);
                    return work;
                }
                return super.doWork();
            }
        };
        try {
            for (int i = 0; i < 4096; i++) source.offer(pool.acquire());
            var server = bootSource(source, !mode.equals("interrupt"));
            try {
                if (mode.equals("flush")) {
                    await(() -> StagedInput.of(source).published() == 4096, "staging published");
                } else await(() -> source.closed, "failed owner closed");
            } finally { assertTrue(server.shutdown().complete()); }
            if (mode.equals("flush") || mode.equals("interrupt")) {
                assertTrue(server.lastShutdownReport().warnings().contains("source: replies not confirmed flushed"));
            }
            assertEquals(4096, resets.get());
            assertEquals(4096, pool.availableCount());
            assertEquals(4096, StagedInput.of(source).published() + StagedInput.of(source).discarded());
            assertEquals(0, StagedInput.of(source).releaseFailures());
        } finally { com.telamin.mongoose.service.pool.impl.Pools.SHARED.remove(Item.class); }
    }

    static class Keyed implements com.telamin.mongoose.service.LifeCycleEventSource<Object>,
            com.telamin.mongoose.service.DrainingEventSource, org.agrona.concurrent.Agent {
        boolean ready;
        boolean fenced;
        volatile boolean drained;
        public String roleName() { return "keyed"; }
        public void init() {}
        public void start() {}
        public void startComplete() { ready = true; }
        public void stopAdmitting() { fenced = true; }
        public boolean inputDrained() { return drained; }
        public int doWork() { drained = ready && fenced; return 0; }
        public void stop() {}
        public void tearDown() {}
    }

    @Test
    void stopInsideKeyedCompletionStillDrains() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var keyed = new Keyed() {
            public void startComplete() {
                entered.countDown();
                try { release.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                super.startComplete();
            }
        };
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        server.registerWorkerService(new ServiceAgent<>("source", new SleepingMillisIdleStrategy(1),
                new com.telamin.fluxtion.runtime.service.Service<>(keyed, Keyed.class, "keyed"), keyed));
        server.init();
        try {
            server.start();
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            var stop = java.util.concurrent.CompletableFuture.supplyAsync(server::shutdown);
            await(() -> !server.isStarted(), "shutdown admitted");
            release.countDown();
            assertTrue(stop.get(5, java.util.concurrent.TimeUnit.SECONDS).complete());
            assertTrue(keyed.drained);
        } finally {
            release.countDown();
            server.shutdown();
        }
    }
}
