/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.input.EventFeed;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.EventFeedConfig;
import com.telamin.mongoose.config.EventProcessorConfig;
import com.telamin.mongoose.config.EventProcessorGroupConfig;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.config.ThreadConfig;
import com.telamin.mongoose.service.CallBackType;
import com.telamin.mongoose.service.EventSourceKey;
import com.telamin.mongoose.service.EventSubscriptionKey;
import com.telamin.mongoose.service.extension.AbstractAgentHostedEventSourceService;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class InlineDispatchTest {
    private static byte[] packet(int n) {
        return ByteBuffer.allocate(4).putInt(n).array();
    }

    static final class Feed extends AbstractAgentHostedEventSourceService<Object> implements InlineBinary {
        volatile Thread owner;
        volatile boolean ready;
        volatile Runnable next;
        boolean inGuest;
        int closes;
        long turnNumber;

        Feed() { super("input"); }
        public void start() {}
        public void stop() {}
        public void onStart() { owner = Thread.currentThread(); }
        public void startComplete() {
            output.setDataMapper(PASS);
            output.startComplete();
            output.feedStatusProbe(() -> true, false);
            ready = true;
        }
        public void onClose() { closes++; }

        public int doWork() {
            turnNumber++;
            Runnable task = next;
            if (!ready || task == null) return 0;
            next = null;
            inGuest = true;
            try { task.run(); }
            finally { inGuest = false; }
            return 1;
        }

        // Return owner-thread assertion failures to the test, not to the agent's error policy.
        void turn(Runnable action) throws Exception {
            CompletableFuture<Void> done = new CompletableFuture<>();
            next = () -> {
                try { action.run(); done.complete(null); }
                catch (Throwable t) { done.completeExceptionally(t); }
            };
            done.get(10, TimeUnit.SECONDS);
        }

        boolean send(int n) { return output.publishInline(packet(n)); }
        EventToQueuePublisher<Object> publisher() { return output; }
    }

    static final class App implements DataFlow {
        final Feed source;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        EventFeed feed;
        Thread owner;
        boolean inside;
        long firstBurstTurn;
        volatile int count;
        volatile Throwable failure;

        App(Feed source) { this.source = source; }
        public void addEventFeed(EventFeed feed) { this.feed = feed; }
        public void init() {}
        public void stop() {}
        public void tearDown() {}
        public void start() {
            owner = Thread.currentThread();
            feed.subscribe(this, new EventSubscriptionKey<>(new EventSourceKey<>("input"),
                    CallBackType.ON_EVENT_CALL_BACK));
        }

        public void onEvent(Object event) {
            if (!(event instanceof byte[] bytes)) return;
            try {
                assertFalse(inside || source.inGuest, "recursive or premature delivery");
                assertSame(source.owner, owner);
                assertSame(owner, Thread.currentThread());
                assertEquals(count + 1, ByteBuffer.wrap(bytes).getInt());
                inside = true;
                if (count == 0) {
                    entered.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                    assertFalse(source.send(2), "nested sends must use the ring");
                }
                if (count == 6) firstBurstTurn = source.turnNumber;
                if (count == 69) assertEquals(firstBurstTurn, source.turnNumber);
                if (count == 70) assertTrue(source.turnNumber > firstBurstTurn);
                count++;
            } catch (Throwable t) {
                failure = t;
            } finally {
                inside = false;
            }
        }

        void await(int n) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (count < n && failure == null && System.nanoTime() - deadline < 0) Thread.sleep(1);
            assertNull(failure);
            assertEquals(n, count);
        }
    }

    @Test
    void readerOwnsOrderingDrainAndTurnBudget() throws Exception {
        Feed source = new Feed();
        App app = new App(source);
        var config = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("host")
                        .idleStrategy(new SleepingMillisIdleStrategy(1))
                        .put("reader", EventProcessorConfig.builder().handler(app).build()).build())
                .addEventFeed(EventFeedConfig.builder().instance(source).name("input").broadcast(true)
                        .agent("ingress", null).build())
                .addThread(ThreadConfig.builder().agentName("ingress").coHostProcessorGroup("host").build())
                .build();
        var server = MongooseServer.bootServer(config, rec -> {});
        try {
            source.turn(() -> assertTrue(source.send(1)));
            assertTrue(app.entered.await(10, TimeUnit.SECONDS));
            var pending = server.feedStatus("input").feed("input");
            assertEquals(1, pending.subscribers().getFirst().position());
            assertFalse(pending.drained());
            app.release.countDown();
            app.await(2);

            var publisher = source.publisher();
            source.turn(() -> {
                publisher.publish(packet(3));
                assertFalse(source.send(4), "backlog must not be overtaken");
            });
            app.await(4);
            assertFalse(source.send(5), "foreign sender");
            app.await(5);
            source.turn(() -> assertTrue(source.send(6)));
            app.await(6);
            assertEquals(2, publisher.inlineConsumed());

            source.turn(() -> {
                for (int i = 7; i <= 71; i++) assertEquals(i == 7, source.send(i));
            });
            app.await(71);
            source.turn(() -> {
                // A nested publish of the very same array must not steal an outer reservation.
                publisher.setDataMapper(item -> {
                    publisher.setDataMapper(InlineBinary.PASS);
                    if (publisher.publishInline(item)) throw new IllegalStateException("nested admission");
                    return packet(73);
                });
                assertFalse(source.send(72));
            });
            app.await(73);
            source.turn(() -> {
                var other = new EventToQueuePublisher<byte[]>("other");
                other.setDataMapper(item -> {
                    source.send(74);
                    return item;
                });
                other.publish(packet(0));
                assertEquals(73, app.count, "processor ran under another publisher's lock");
            });
            app.await(74);
            source.turn(() -> {
                for (int i = 75; i < 1099; i++) assertEquals(i == 75, source.send(i));
                var queue = publisher.getTargetQueues().getFirst().targetQueue();
                assertEquals(1024, queue.size());
                assertEquals(0, queue.remainingCapacity());
                assertArrayEquals(packet(75), (byte[]) queue.peek());
                assertFalse(source.send(2000));
                assertEquals(1, publisher.droppedCount());
            });
            app.await(1098);
            source.turn(() -> assertTrue(source.send(1099)));
            app.await(1099);
            source.turn(() -> {
                assertEquals(6, publisher.inlineConsumed(), "check slot polls, not just admission results");
                assertEquals(1, publisher.droppedCount());
            });
            var finished = server.feedStatus("input").feed("input");
            assertTrue(finished.drained());
            assertEquals(1099, finished.subscribers().getFirst().dispatched());
            assertEquals(1099, finished.subscribers().getFirst().position());
        } finally {
            app.release.countDown();
            var report = server.shutdownReport();
            assertTrue(report.result().complete(), report::toString);
            assertTrue(report.warnings().isEmpty(), report::toString);
            assertEquals(1, source.closes);
        }
    }
}
