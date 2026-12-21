package com.telamin.mongoose.dutycycle;

import com.telamin.fluxtion.runtime.node.ObjectEventHandlerNode;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.*;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import com.telamin.mongoose.dispatch.EventFlowManager;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.junit.jupiter.api.Test;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.logging.*;

import static org.junit.jupiter.api.Assertions.*;

class CoHostRegressionTest {
    private static EventFeedConfig<?> feed(String name, String group, InMemoryEventSource<Object> source) {
        source.setName(name);
        return EventFeedConfig.builder().instance(source).name(name).broadcast(true)
                .agent(group, new SleepingMillisIdleStrategy(1)).build();
    }

    @Test
    void ordinaryProcessorRegistrationRetainsTheSpinBudget() throws Exception {
        var queue = new OneToOneConcurrentArrayQueue<Object>(2);
        var drops = new AtomicLong(-1);
        var readerReady = new CountDownLatch(1);
        var full = new CountDownLatch(1);
        var publisher = new ObjectEventHandlerNode() {
            @Override public void start() {
                var out = new EventFlowManager().registerEventSource("burst", new InMemoryEventSource<Object>());
                out.addTargetQueue(queue, "other");
                out.publish(1);
                out.publish(2);
                full.countDown();
                out.publish(3);
                drops.set(out.droppedCount());
            }
        };
        var reader = new Agent() {
            @Override public String roleName() { return "reader"; }
            @Override public int doWork() throws Exception {
                if (readerReady.getCount() == 0) return 0;
                readerReady.countDown();
                if (full.await(4, TimeUnit.SECONDS)) {
                    Thread.sleep(3);
                    queue.poll();
                }
                return 1;
            }
        };
        var peer = MongooseServer.bootServer(MongooseServerConfig.builder()
                .addService(ServiceConfig.builder().service(reader).name("reader")
                        .agent("other", new SleepingMillisIdleStrategy(1)).build())
                .build(), r -> { });
        try {
            assertTrue(readerReady.await(3, TimeUnit.SECONDS));
            var server = MongooseServer.bootServer(MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("publisher", new EventProcessorConfig(publisher)).build()).build(), r -> { });
            server.shutdown();
            assertEquals(0, drops.get());
            assertEquals(2, queue.poll());
            assertEquals(3, queue.poll());
        } finally {
            peer.shutdown();
        }
    }

    @Test
    void feedOnlyGroupsDoNotConsumeTheMixedGroupsBudget() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var armed = new AtomicBoolean();
        var overlapping = new AtomicBoolean();
        var warned = new AtomicBoolean();
        var source = new InMemoryEventSource<Object>() {
            volatile boolean inside;
            @Override public int doWork() throws Exception {
                if (armed.compareAndSet(true, false)) {
                    inside = true;
                    entered.countDown();
                    try { release.await(7, TimeUnit.SECONDS); } finally { inside = false; }
                }
                return super.doWork();
            }
            @Override public void stop() { if (inside) overlapping.set(true); }
        };
        var worker = new Agent() {
            @Override public int doWork() { return 0; }
            @Override public String roleName() { return "worker"; }
        };
        var cfg = MongooseServerConfig.builder()
                .addService(ServiceConfig.builder().service(worker).name("worker")
                        .agent("a", new SleepingMillisIdleStrategy(1)).build())
                .addEventFeed(feed("live", "a", source));
        for (String name : new String[]{"b", "c", "d"}) {
            cfg.addEventFeed(feed(name, name, new InMemoryEventSource<>()));
        }
        var logger = Logger.getLogger("com.telamin.mongoose.internal.LifecycleManager");
        var observer = new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getMessage().contains("stopping them anyway")) warned.set(true);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        var server = MongooseServer.bootServer(cfg.build(), r -> { });
        var timer = Executors.newSingleThreadScheduledExecutor();
        logger.addHandler(observer);
        try {
            armed.set(true);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            timer.schedule(release::countDown, 2, TimeUnit.SECONDS);
            assertTrue(server.shutdown().complete());
            assertAll(() -> assertFalse(overlapping.get(), "stop during work"),
                    () -> assertFalse(warned.get(), "removal timed out"));
        } finally {
            release.countDown();
            timer.shutdownNow();
            logger.removeHandler(observer);
            server.shutdown();
        }
    }

    @Test
    void ordinaryCoHostedSourceIsNotStoppedDuringStart() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var stops = new AtomicInteger();
        var source = new InMemoryEventSource<Object>() {
            @Override public void start() {
                entered.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (release.getCount() != 0 && System.nanoTime() < deadline) {
                    try { release.await(10, TimeUnit.MILLISECONDS); }
                    catch (InterruptedException ignored) { /* non-interruptible user start */ }
                }
                super.start();
                exited.countDown();
            }
            @Override public void stop() { stops.incrementAndGet(); }
        };
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().shutdownTimeoutMillis(900)
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg")
                        .put("p", new EventProcessorConfig(new ObjectEventHandlerNode() { })).build())
                .addThread(ThreadConfig.builder().agentName("a").coHostProcessorGroup("pg").build())
                .build(), r -> { });
        try {
            server.registerWorkerService(feed("live", "a", source).toServiceAgent());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var result = server.shutdown();
            assertFalse(result.complete());
            assertEquals(0, stops.get(), "stop while start still owns the source");
        } finally {
            release.countDown();
            assertTrue(exited.await(3, TimeUnit.SECONDS));
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, stops.get());
    }
}
