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
    void replacementRefusedUntilStopReturns() throws Exception {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> { });
        var stopping = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var original = new Feed() {
            @Override public void stop() {
                super.stop();
                stopping.countDown();
                try { release.await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        try {
            server.registerEventSource("busy", original);
            var removal = java.util.concurrent.CompletableFuture.runAsync(() -> server.removeService("busy"));
            try {
                assertTrue(stopping.await(3, TimeUnit.SECONDS));
                assertThrows(com.telamin.mongoose.exception.ServiceRegistrationException.class,
                        () -> server.registerEventSource("busy", new Feed()));
            } finally {
                release.countDown();
                removal.get(3, TimeUnit.SECONDS);
            }
            server.registerEventSource("busy", new Feed());
        } finally {
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, original.stops.get());
        assertEquals(1, original.teardowns.get());
    }

    @Test
    void failedStopDoesNotReleasePublisherForReuse() {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> { });
        var broken = new Feed() {
            @Override public void stop() { super.stop(); throw new IllegalStateException("still running"); }
        };
        server.registerEventSource("broken", broken);
        try {
            assertThrows(IllegalStateException.class, () -> server.removeService("broken"));
            assertThrows(com.telamin.mongoose.exception.ServiceRegistrationException.class,
                    () -> server.registerEventSource("broken", new Feed()));
        } finally {
            assertFalse(server.shutdown().complete());
        }
        assertEquals(1, broken.stops.get());
        assertEquals(1, broken.teardowns.get());
    }

    @Test
    void removedFeedWithoutReplacementStopsOnlyOnce() {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> { });
        var feed = new Feed();
        server.registerEventSource("gone", feed);
        server.removeService("gone");
        assertTrue(server.shutdown().complete());
        assertEquals(1, feed.stops.get());
        assertEquals(1, feed.teardowns.get());
    }

    @Test
    void supersededRegistrationCannotOverwriteItsReplacement() {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> { });
        var stopped = new AtomicInteger();
        var fresh = new InMemoryEventSource<>() {
            @Override public void stop() { stopped.incrementAndGet(); }
        };
        var stale = new InMemoryEventSource<>() {
            @Override public void setEventFlowManager(com.telamin.mongoose.dispatch.EventFlowManager flow, String name) {
                server.removeService(name);
                server.registerEventSource(name, fresh);
                super.setEventFlowManager(flow, name);
            }
        };
        try {
            assertThrows(IllegalStateException.class, () -> server.registerEventSource("race", stale));
            assertSame(fresh, server.registeredServices().get("race").instance());
        } finally {
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, stopped.get());
    }

    @Test
    void supersededPublisherCallbackCannotReconfigureReplacement() {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> { });
        var mapped = new AtomicInteger();
        var fresh = new InMemoryEventSource<>();
        fresh.setDataMapper(value -> { mapped.incrementAndGet(); return value; });
        var stale = new InMemoryEventSource<>() {
            @Override public void setEventToQueuePublisher(com.telamin.mongoose.dispatch.EventToQueuePublisher<Object> p) {
                server.removeService("race");
                server.registerEventSource("race", fresh);
            }
        };
        try {
            assertThrows(IllegalStateException.class, () -> server.registerEventSource("race", stale));
            fresh.start();
            fresh.publishNow("item");
            assertEquals(1, mapped.get());
        } finally {
            assertTrue(server.shutdown().complete());
        }
    }

    @Test
    void replacementDoesNotOrphanFailedAgentLifecycle() throws Exception {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> { });
        class Source extends InMemoryEventSource<Object> {
            int stops, teardowns;
            @Override public void stop() { stops++; }
            @Override public void tearDown() { teardowns++; }
        }
        var old = new Source();
        var fresh = new Source();
        try {
            var service = new com.telamin.fluxtion.runtime.service.Service<>(old, "failed");
            server.registerAgentService(service);
            server.agentServiceFailed(service);
            server.registerEventSource("failed", fresh);
        } finally {
            assertTrue(server.shutdown().complete());
        }
        for (var source : java.util.List.of(old, fresh)) {
            assertEquals(1, source.stops);
            assertEquals(1, source.teardowns);
        }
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

    private void verifyBarrier(boolean gateClose) throws Exception {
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
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().shutdownTimeoutMillis(800)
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
}
