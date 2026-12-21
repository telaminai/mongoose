// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.stress;

import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.input.EventFeed;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.*;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import com.telamin.mongoose.connector.memory.StagedInput;
import com.telamin.mongoose.service.CallBackType;
import com.telamin.mongoose.service.EventSourceKey;
import com.telamin.mongoose.service.EventSubscriptionKey;
import com.telamin.mongoose.service.pool.impl.BasePoolAware;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

/** Small bounded pool keeps the outstanding window below queue capacity. */
@EnabledIfSystemProperty(named = "mongoose.pooled.delivery", matches = "true")
class PooledDeliverySoakTest {
    static final class Buffer extends BasePoolAware {
        long sequence;
        volatile boolean seen;
    }

    @Test
    @Timeout(value = 75, unit = TimeUnit.MINUTES)
    void sustainedDelivery() {
        StressSupport.quietLogging();
        long seconds = Long.getLong("mongoose.pooled.seconds", 3600L);
        assertTrue(seconds >= 1 && seconds <= 3600);
        var received = new AtomicLong();
        var resets = new AtomicLong();
        var errors = new AtomicLong();
        var created = new AtomicLong();
        var reader = new DataFlow() {
            EventFeed input;
            public void init() {}
            public void addEventFeed(EventFeed feed) { input = feed; }
            public void start() {
                input.subscribe(this, new EventSubscriptionKey<>(new EventSourceKey<>("items"),
                        CallBackType.ON_EVENT_CALL_BACK));
            }
            public void onEvent(Object event) {
                if (event instanceof Buffer item) {
                    if (item.seen || item.sequence != received.getAndIncrement()
                            || item.getPoolTracker().currentRefCount() <= 0) errors.incrementAndGet();
                    item.seen = true;
                }
            }
            public void stop() {}
            public void tearDown() {}
        };
        var source = new InMemoryEventSource<Buffer>() {
            long drops() { return output.droppedCount(); }
        };
        source.setName("items");
        var server = MongooseServer.bootServer(MongooseServerConfig.builder()
                .shutdownTimeoutMillis(10000).shutdownDrainTimeoutMillis(5000)
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("host")
                        .idleStrategy(new BackoffIdleStrategy())
                        .put("consumer", EventProcessorConfig.builder().handler(reader).build()).build())
                .addEventFeed(EventFeedConfig.builder().instance(source).name("items").broadcast(true)
                        .agent("producer", new BackoffIdleStrategy()).build())
                .addThread(StressSupport.host("producer", "host")).build(), rec -> {});
        try {
            StressSupport.checkHost(server, "producer", "host");
            var pool = Pools.SHARED.getOrCreate(Buffer.class,
                    () -> { created.incrementAndGet(); return new Buffer(); },
                    item -> {
                        if (!item.seen) errors.incrementAndGet();
                        item.seen = false;
                        resets.incrementAndGet();
                    }, 64, 1);
            long sent = 0;
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            long sample = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
            long last = 0;
            while (System.nanoTime() < end) {
                var item = pool.tryAcquire();
                if (item == null) LockSupport.parkNanos(50_000);
                else {
                    item.sequence = sent++;
                    source.offer(item);
                }
                if (System.nanoTime() >= sample) {
                    System.out.printf("progress sent=%d received=%d resets=%d errors=%d%n",
                            sent, received.get(), resets.get(), errors.get());
                    assertTrue(sent > last);
                    assertEquals(0, errors.get());
                    last = sent;
                    sample += TimeUnit.MINUTES.toNanos(1);
                }
            }
            var report = server.shutdownReport();
            var input = StagedInput.of(source);
            System.out.printf("delivery seconds=%d sent=%d received=%d resets=%d errors=%d drops=%d discards=%d%n",
                    seconds, sent, received.get(), resets.get(), errors.get(), source.drops(), input.discarded());
            assertTrue(report.result().complete() && report.warnings().isEmpty(), report.toString());
            assertTrue(sent > 0);
            assertEquals(sent, received.get());
            assertEquals(sent, resets.get());
            assertEquals(sent, input.accepted());
            assertEquals(sent, input.published());
            assertEquals(0, input.discarded());
            assertEquals(0, source.drops());
            assertEquals(0, errors.get());
            assertEquals(created.get(), pool.availableCount());
        } finally {
            server.shutdown();
            Pools.SHARED.remove(Buffer.class);
        }
    }
}
