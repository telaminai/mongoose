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
        var other = new InMemoryEventSource<>();
        other.setName("other");
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().shutdownTimeoutMillis(budget)
                .addService(ServiceConfig.builder().service(new Worker()).name("worker")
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
}
