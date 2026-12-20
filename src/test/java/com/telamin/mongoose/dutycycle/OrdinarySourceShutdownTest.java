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
