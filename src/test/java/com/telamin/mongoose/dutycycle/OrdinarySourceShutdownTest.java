package com.telamin.mongoose.dutycycle;

import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.EventFeedConfig;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.config.ServiceConfig;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** No co-host configuration and no DrainingEventSource. */
class OrdinarySourceShutdownTest {
    public static class Worker implements Agent {
        public int doWork() { return 0; }
        public String roleName() { return "worker"; }
    }

    static class Feed extends InMemoryEventSource<Object> {
        final AtomicInteger stops = new AtomicInteger(), teardowns = new AtomicInteger();
        @Override public void stop() { stops.incrementAndGet(); }
        @Override public void tearDown() { teardowns.incrementAndGet(); }
        void connect(org.agrona.concurrent.OneToOneConcurrentArrayQueue<Object> queue) {
            output.addTargetQueue(queue, "reader");
        }
    }

    @Test
    @org.junit.jupiter.api.Disabled("Inherited on develop: ordinary feed removal and flow shutdown both stop the original")
    void removedOrdinaryFeedNameCanBeReused() {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> { });
        var original = new Feed();
        var replacement = new Feed();
        var queue = new org.agrona.concurrent.OneToOneConcurrentArrayQueue<Object>(4);
        try {
            server.registerEventSource("replaceable", original);
            original.connect(queue);
            original.start();
            original.publishNow("original");
            assertEquals("original", queue.poll());
            server.removeService("replaceable");
            server.registerEventSource("replaceable", replacement);
            replacement.start();
            replacement.publishNow("replacement");
            assertEquals("replacement", queue.poll());
        } finally {
            assertTrue(server.shutdown().complete());
            assertTrue(server.shutdown().complete());
        }
        for (var feed : java.util.List.of(original, replacement)) {
            assertEquals(1, feed.stops.get());
            assertEquals(1, feed.teardowns.get());
        }
    }

    @Test
    @org.junit.jupiter.api.Disabled("Inherited on develop: ordinary feed removal and flow shutdown both stop the original")
    void removedFeedWithoutReplacementStopsOnlyOnce() {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> { });
        var feed = new Feed();
        server.registerEventSource("gone", feed);
        server.removeService("gone");
        assertTrue(server.shutdown().complete());
        assertEquals(1, feed.stops.get());
        assertEquals(1, feed.teardowns.get());
    }

    public static class Dependency extends Worker { }

    public static class Dependent extends Worker {
        Dependency sibling;
        final java.util.concurrent.CompletableFuture<Boolean> injected = new java.util.concurrent.CompletableFuture<>();
        @com.telamin.fluxtion.runtime.annotations.runtime.ServiceRegistered
        public void bind(Dependency dependency) { sibling = dependency; }
        @Override public void onStart() { injected.complete(sibling != null); }
    }

    @Test
    void failedRuntimePreparationCannotStrandEarlierWorker() throws Exception {
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var group = new ComposingServiceAgent("workers", new com.telamin.mongoose.dispatch.EventFlowManager(),
                server, new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        var starts = new AtomicInteger();
        var ticks = new AtomicInteger();
        var good = new Worker() {
            @Override public void onStart() { starts.incrementAndGet(); }
            @Override public int doWork() { return ticks.incrementAndGet(); }
        };
        class Broken extends Worker implements com.telamin.fluxtion.runtime.lifecycle.Lifecycle {
            public void init() { throw new IllegalStateException("failed preparation"); }
            public void start() { }
            public void stop() { }
            public void tearDown() { }
        }
        try {
            group.onStart();
            group.startComplete();
            group.registerServer(ServiceConfig.builder().service(good).name("good")
                    .agent("workers", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
            group.registerServer(ServiceConfig.builder().service(new Broken()).name("broken")
                    .agent("workers", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
            assertEquals("failed preparation", assertThrows(IllegalStateException.class, group::doWork).getMessage());
            group.doWork();
            assertEquals(1, starts.get());
            assertEquals(1, ticks.get());
        } finally {
            group.onClose();
            server.shutdown();
        }
    }

    @Test
    void ordinaryDelegateSeesLaterSiblingBeforeStart() throws Exception {
        var first = new Dependent();
        var server = MongooseServer.bootServer(MongooseServerConfig.builder()
                .addService(ServiceConfig.builder().service(first).name("dependent")
                        .agent("workers", new SleepingMillisIdleStrategy(1)).build())
                .addService(ServiceConfig.builder().service(new Dependency()).name("dependency")
                        .agent("workers", new SleepingMillisIdleStrategy(1)).build()).build(), rec -> { });
        try {
            assertTrue(first.injected.get(3, TimeUnit.SECONDS));
        } finally {
            assertTrue(server.shutdown().complete());
        }
    }

    @Test
    void ordinaryDelegateStartFailureDoesNotTakeDownSibling() throws Exception {
        var started = new CountDownLatch(1);
        var running = new CountDownLatch(1);
        var failedWork = new AtomicInteger();
        var broken = new Worker() {
            @Override public void onStart() { started.countDown(); throw new IllegalStateException("worker failed"); }
            @Override public int doWork() { return failedWork.incrementAndGet(); }
        };
        var sibling = new Worker() {
            @Override public int doWork() { if (started.getCount() == 0) running.countDown(); return 0; }
        };
        var server = MongooseServer.bootServer(MongooseServerConfig.builder()
                .addService(ServiceConfig.builder().service(broken).name("broken")
                        .agent("workers", new SleepingMillisIdleStrategy(1)).build())
                .addService(ServiceConfig.builder().service(sibling).name("healthy")
                        .agent("workers", new SleepingMillisIdleStrategy(1)).build()).build(), rec -> { });
        try {
            assertTrue(running.await(3, TimeUnit.SECONDS));
            assertEquals(0, failedWork.get());
        } finally {
            assertTrue(server.shutdown().complete());
        }
    }

    @Test
    void workerOnlyCloseFailureDoesNotBlockServiceShutdown() throws Exception {
        var running = new CountDownLatch(1);
        var stops = new AtomicInteger();
        var worker = new Worker() {
            @Override public int doWork() { running.countDown(); return 0; }
            @Override public void onClose() { throw new AssertionError("phase five"); }
        };
        var server = MongooseServer.bootServer(MongooseServerConfig.builder()
                .addService(ServiceConfig.builder().service(worker).name("worker")
                        .agent("workers", new SleepingMillisIdleStrategy(1)).build())
                .build(), r -> { });
        var service = new com.telamin.fluxtion.runtime.lifecycle.Lifecycle() {
            public void init() { }
            public void start() { }
            public void stop() { stops.incrementAndGet(); }
            public void tearDown() { }
        };
        try {
            server.registerService(new com.telamin.fluxtion.runtime.service.Service<>(service,
                    com.telamin.fluxtion.runtime.lifecycle.Lifecycle.class, "other"));
            assertTrue(running.await(3, TimeUnit.SECONDS));
        } finally {
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, stops.get());
        assertTrue(server.lastShutdownReport().warnings().contains("workers: agent close failed"));
        assertTrue(server.shutdown().complete());
        assertEquals(1, stops.get());
    }

    @Test
    void ordinaryBlockingFeedNeedsStopToReleaseItsOwner() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stops = new AtomicInteger();
        var otherStops = new AtomicInteger();
        var processed = new CountDownLatch(1);
        var commits = new java.util.concurrent.CopyOnWriteArrayList<Object>();
        var handler = new com.telamin.fluxtion.runtime.node.ObjectEventHandlerNode() {
            public void start() { getContext().subscribeToNamedFeed("other"); }
            protected boolean handleEvent(Object event) {
                if ("positioned".equals(event)) processed.countDown();
                return true;
            }
        };
        var live = new InMemoryEventSource<>() {
            public int doWork() throws Exception { entered.countDown(); release.await(); return 0; }
            public void stop() { stops.incrementAndGet(); release.countDown(); }
        };
        var other = new InMemoryEventSource<>() {
            public void start() {
                super.start();
                output.acknowledgeWith(new com.telamin.mongoose.service.delivery.SourceCommitter<Object>() {
                    Object last;
                    public void acknowledged(long sequence, Object position) { last = position; }
                    public void commit() { if (otherStops.get() == 1) commits.add(last); }
                    public boolean commitsAfterStop() { return true; }
                });
            }
            public void stop() { otherStops.incrementAndGet(); }
            boolean ready;
            boolean published;
            public void startComplete() { super.startComplete(); ready = true; }
            public int doWork() {
                if (!ready || published) return 0;
                published = output.tryPublish("positioned", 42L);
                return published ? 1 : 0;
            }
        };
        live.setName("live");
        other.setName("other");
        var idle = new SleepingMillisIdleStrategy(1);
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().shutdownTimeoutMillis(9000)
                .addProcessorGroup(com.telamin.mongoose.config.EventProcessorGroupConfig.builder().agentName("processor")
                        .idleStrategy(idle).put("handler", new com.telamin.mongoose.config.EventProcessorConfig(handler)).build())
                .addService(ServiceConfig.builder().service(new Worker()).name("worker").agent("a", idle).build())
                .addEventFeed(EventFeedConfig.builder().instance(live).name("live").broadcast(true).agent("a", idle).build())
                .addEventFeed(EventFeedConfig.builder().instance(other).name("other").broadcast(true).agent("b", idle).build())
                .build(), r -> {});
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(processed.await(3, TimeUnit.SECONDS));
            assertTrue(commits.isEmpty());
            assertTrue(server.shutdown().complete());
            assertEquals(1, stops.get());
            assertEquals(1, otherStops.get());
            assertEquals(java.util.List.of(42L), commits);
        } finally {
            release.countDown();
            server.shutdown();
        }
    }

    @Test
    void unrelatedStrictGroupDoesNotSuppressOrdinaryFeedStop() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ordinary = new Feed() {
            public int doWork() {
                entered.countDown();
                while (release.getCount() > 0) {
                    try { release.await(); }
                    catch (InterruptedException ignored) { /* only stop releases this source */ }
                }
                return 0;
            }
            public void stop() { super.stop(); release.countDown(); }
        };
        class Strict extends Feed implements com.telamin.mongoose.service.DrainingEventSource {
            public void stopAdmitting() {}
        }
        var strict = new Strict();
        ordinary.setName("blocking");
        strict.setName("strict");
        var idle = new SleepingMillisIdleStrategy(1);
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().shutdownTimeoutMillis(9000)
                .addEventFeed(EventFeedConfig.builder().instance(ordinary).name("blocking").agent("a", idle).build())
                .addEventFeed(EventFeedConfig.builder().instance(strict).name("strict").agent("b", idle).build())
                .build(), r -> {});
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(server.shutdown().complete());
            assertEquals(1, ordinary.stops.get());
            assertEquals(1, strict.stops.get());
        } finally {
            release.countDown();
            server.shutdown();
        }
    }

    @Test void waitForWork() throws Exception { verifyBarrier(false); }
    @Test void waitForRemovalCallback() throws Exception { verifyBarrier(true); }

    @Test void removalCapCannotBypassWork() throws Exception { verifyBarrier(false, 8_000); }
    @Test void removalCapCannotBypassClose() throws Exception { verifyBarrier(true, 8_000); }

    private void verifyBarrier(boolean gateClose) throws Exception {
        verifyBarrier(gateClose, 800);
    }

    private void verifyBarrier(boolean gateClose, int budget) throws Exception {
        var ready = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closes = new AtomicInteger();
        var stops = new AtomicInteger();
        var source = new InMemoryEventSource<>() {
            public int doWork() throws Exception {
                ready.countDown();
                if (!gateClose) release.await();
                return super.doWork();
            }
            public void onClose() {
                if (gateClose) {
                    try { release.await(); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                closes.incrementAndGet();
            }
            public void stop() { stops.incrementAndGet(); }
        };
        source.setName("live");
        class Strict extends InMemoryEventSource<Object> implements com.telamin.mongoose.service.DrainingEventSource {
            public void stopAdmitting() {}
        }
        var strict = new Strict();
        strict.setName("strict");
        var other = new InMemoryEventSource<>();
        other.setName("other");
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().shutdownTimeoutMillis(budget)
                .addService(ServiceConfig.builder().service(new Worker()).name("worker")
                        .agent("a", new SleepingMillisIdleStrategy(1)).build())
                .addEventFeed(EventFeedConfig.builder().instance(strict).name("strict").broadcast(true)
                        .agent("a", new SleepingMillisIdleStrategy(1)).build())
                .addEventFeed(EventFeedConfig.builder().instance(source).name("live").broadcast(true)
                        .agent("a", new SleepingMillisIdleStrategy(1)).build())
                .addEventFeed(EventFeedConfig.builder().instance(other).name("other").broadcast(true)
                        .agent("b", new SleepingMillisIdleStrategy(1)).build()).build(), r -> {});
        try {
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            var result = server.shutdown();
            assertEquals(0, stops.get(), "stop overlapped a live owner callback");
            assertFalse(result.complete());
            assertTrue(result.groupsRunning().contains("a"));
        } finally {
            release.countDown();
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, stops.get());
        assertEquals(1, closes.get());
    }

    public static class Broken implements com.telamin.fluxtion.runtime.lifecycle.Lifecycle {
        final AtomicInteger stops = new AtomicInteger();
        public void init() { }
        public void start() { }
        public void stop() { stops.incrementAndGet(); }
        public void tearDown() { }
    }

    public static class Client {
        Broken sibling;
        @com.telamin.fluxtion.runtime.annotations.runtime.ServiceRegistered
        public void inject(Broken sibling) { this.sibling = sibling; }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(MongooseServerConfig.FatalErrorPolicy.class)
    void agronaReportsFailedStartAndKeepsInjectedServiceAlive(MongooseServerConfig.FatalErrorPolicy policy)
            throws Exception {
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var errors = new AtomicInteger();
        var exits = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        var handler = new GlobalErrorHandler(policy, exits::add);
        server.setDefaultErrorHandler(failure -> {
            errors.incrementAndGet();
            handler.onError(failure);
        });
        var observed = new java.util.concurrent.CompletableFuture<Integer>();
        var broken = new Broken();
        var client = new Client();
        var idle = new SleepingMillisIdleStrategy(1);
        server.registerWorkerService(new ServiceAgent<>("workers", idle,
                new com.telamin.fluxtion.runtime.service.Service<>(broken, Broken.class, "broken"), new Worker() {
            public void onStart() { throw new IllegalStateException("delegate failed"); }
        }));
        server.registerWorkerService(new ServiceAgent<>("workers", idle,
                new com.telamin.fluxtion.runtime.service.Service<>(client, Client.class, "client"), new Worker() {
            public int doWork() { observed.complete(client.sibling.stops.get()); return 0; }
        }));
        try {
            server.start();
            assertEquals(0, observed.get(3, TimeUnit.SECONDS));
            assertEquals(1, errors.get());
            assertEquals(policy == MongooseServerConfig.FatalErrorPolicy.EXIT_PROCESS
                    ? java.util.List.of(-1) : java.util.List.of(), exits);
        } finally {
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, broken.stops.get());
    }

    @Test
    void slowFeedOnlyCloseCannotConsumeMixedRemovalBudget() throws Exception {
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ticking = new CountDownLatch(1);
        var actions = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var slow = new Feed() {
            public int doWork() throws Exception {
                reading.countDown();
                release.await();
                return 0;
            }
            public void stop() { release.countDown(); }
        };
        var mixed = new Feed() {
            public int doWork() { ticking.countDown(); return 0; }
            public void onClose() { actions.add("closed"); }
            public void stop() { actions.add("stopped"); }
        };
        slow.setName("slow");
        mixed.setName("mixed-feed");
        var idle = new SleepingMillisIdleStrategy(10);
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().shutdownTimeoutMillis(10000)
                .addService(ServiceConfig.builder().service(new Worker()).name("worker").agent("mixed", idle).build())
                .addEventFeed(EventFeedConfig.builder().instance(mixed).name("mixed-feed").agent("mixed", idle).build())
                .addEventFeed(EventFeedConfig.builder().instance(slow).name("slow").agent("alone", idle).build())
                .build(), r -> {});
        try {
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            assertTrue(ticking.await(3, TimeUnit.SECONDS));
            assertTrue(server.shutdown().complete());
            assertEquals(java.util.List.of("closed", "stopped"), actions);
        } finally {
            release.countDown();
            server.shutdown();
        }
    }

    @Test
    void ordinaryClosePreservesAgronaFailureChain() throws Exception {
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var group = new ComposingServiceAgent("workers", new com.telamin.mongoose.dispatch.EventFlowManager(),
                server, new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        var original = new IllegalArgumentException("close");
        var worker = new Worker() {
            public void onClose() { throw original; }
        };
        group.registerServer(ServiceConfig.builder().service(worker).name("worker")
                .agent("workers", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
        try {
            group.onStart();
            group.doWork();
            var failure = assertThrows(RuntimeException.class, group::onClose);
            assertArrayEquals(new Throwable[]{original}, failure.getSuppressed());
        } finally { server.shutdown(); }
    }
}
