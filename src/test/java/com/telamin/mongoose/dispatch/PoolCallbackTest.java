// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.fluxtion.runtime.event.ReplayRecord;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.service.CallBackType;
import com.telamin.mongoose.service.EventSource;
import com.telamin.mongoose.service.EventSourceKey;
import com.telamin.mongoose.service.EventSubscriptionKey;
import com.telamin.mongoose.service.counters.MongooseCounter;
import com.telamin.mongoose.service.delivery.SourceCommitter;
import com.telamin.mongoose.service.error.DefaultErrorReporter;
import com.telamin.mongoose.service.error.ErrorEvent;
import com.telamin.mongoose.service.error.ErrorReporting;
import com.telamin.mongoose.service.pool.impl.BasePoolAware;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PoolCallbackTest {
    private static final class Message extends BasePoolAware {}

    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");
    private final OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(2);
    private final List<Object> acknowledged = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        Pools.SHARED.remove(Message.class);
    }

    private void onFirstError(Runnable callback, Runnable operation) {
        var previous = ErrorReporting.getReporter();
        var reports = new AtomicInteger();
        try {
            ErrorReporting.setReporter(new DefaultErrorReporter() {
                @Override public void report(ErrorEvent event) {
                    if (reports.getAndIncrement() == 0) callback.run();
                }
            });
            operation.run();
            assertTrue(reports.get() > 0);
        } finally {
            ErrorReporting.setReporter(previous);
        }
    }

    private void trackPositions() {
        publisher.acknowledgeWith(new SourceCommitter<>() {
            @Override public void acknowledged(long sequence, Object position) {
                acknowledged.add(position);
            }
        });
    }

    @Test
    void resetReporterCannotStealLastPauseSlotOrAcknowledgeMissingItem() {
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new,
                m -> { throw new IllegalArgumentException("reset"); }, 1, 1);
        publisher.setOverload(FeedOverloadSettings.of(OverloadSettings.pause()));
        publisher.addTargetQueue(queue, "queue");
        trackPositions();
        publisher.bindAcknowledgementPoint(queue, queue::removedCount);
        publisher.setDataMapper(item -> item instanceof Message ? "outer" : item);
        publisher.startComplete();
        publisher.publish("first");

        onFirstError(() -> publisher.publish("diagnostic"),
                () -> assertTrue(publisher.tryPublish(pool.acquire(), 123L)));
        assertEquals("first", queue.poll());
        publisher.pollAcknowledgements();
        assertTrue(acknowledged.isEmpty());
        assertEquals("outer", assertInstanceOf(PositionedItem.class, queue.poll()).item());
        publisher.pollAcknowledgements();
        assertEquals(List.of(123L), acknowledged);
        assertEquals(1, publisher.droppedCount(), "only the nested diagnostic can be dropped");
    }

    @Test
    void resetReporterCannotRemoveTheOnlyTargetDuringPositionedAdmission() {
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new,
                m -> { throw new IllegalArgumentException("reset"); }, 1, 1);
        publisher.addTargetQueue(queue, "queue");
        trackPositions();
        publisher.setDataMapper(item -> "outer");
        publisher.startComplete();
        onFirstError(() -> assertThrows(IllegalStateException.class,
                        () -> publisher.removeTargetQueueByName("queue")),
                () -> assertTrue(publisher.tryPublish(pool.acquire(), 123L)));
        assertEquals(0, publisher.pollAcknowledgements());
        assertEquals("outer", assertInstanceOf(PositionedItem.class, queue.poll()).item());
        publisher.pollAcknowledgements();
        assertEquals(List.of(123L), acknowledged);
        publisher.removeTargetQueueByName("queue");
        assertEquals(0, publisher.liveConsumers());
    }

    @Test
    void rejectedDeregistrationLeavesTheLiveReaderIntact() {
        var manager = new EventFlowManager();
        var pub = manager.registerEventSource("feed", new ProcessingCheckpointRebindTest.NoSource());
        var sink = new ProcessingCheckpointRebindTest.Sink();
        var reader = (EventQueueToEventProcessorAgent) manager.getMappingAgent(new EventSourceKey<String>("feed"),
                CallBackType.ON_EVENT_CALL_BACK, new ProcessingCheckpointRebindTest.Group());
        reader.registerProcessor(sink);
        pub.acknowledgeWith(new SourceCommitter<Object>() {
            public void acknowledged(long sequence, Object position) { acknowledged.add(position); }
        });
        pub.setDataMapper(item -> {
            assertThrows(IllegalStateException.class, () -> reader.deregisterProcessor(sink));
            return item;
        });
        pub.startComplete();
        assertTrue(pub.tryPublish("outer", 10L));
        assertEquals(1, reader.listenerCount());
        assertEquals(1, reader.doWork());
        assertEquals(List.of("outer"), sink.got);
        pub.pollAcknowledgements();
        assertEquals(List.of(10L), acknowledged);
        reader.deregisterProcessor(sink);
        assertEquals(0, pub.liveConsumers());
    }

    @Test
    void targetRemovedByDeferredMappingDuringFlushPausesTheNextPosition() {
        publisher.setCacheEventLog(true);
        publisher.addTargetQueue(queue, "only", new MongooseCounter() {
            public long increment() { publisher.publish("remove"); return 1; }
            public long incrementRelease() { return increment(); }
            public void setOrdered(long value) {}
            public long get() { return 0; }
        }, null, null, "only");
        trackPositions();
        publisher.setDataMapper(item -> {
            if (!"remove".equals(item)) return item;
            publisher.removeTargetQueueByName("only");
            return null;
        });
        publisher.startComplete();
        queue.add("one");
        queue.add("two");
        publisher.cache("A");
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, null, 1, 1);
        var message = pool.acquire();
        assertFalse(publisher.tryPublish(message, 10L));
        assertEquals(0, publisher.pollAcknowledgements());
        assertEquals(0, pool.availableCount());
        message.getPoolTracker().releaseReference();
        assertEquals(1, pool.availableCount());
    }

    @Test
    void cacheFromDropCallbackCannotSuppressHealthyDelivery() {
        var full = new OneToOneConcurrentArrayQueue<Object>(2);
        full.add("one");
        full.add("two");
        publisher.setCacheEventLog(true);
        publisher.addTargetQueue(full, "slow", new MongooseCounter() {
            long count;
            public long increment() {
                if (++count == 1) publisher.cache("C");
                return count;
            }
            public long incrementRelease() { return increment(); }
            public void setOrdered(long value) { count = value; }
            public long get() { return count; }
        }, null, null, "slow");
        publisher.addTargetQueue(queue, "healthy");
        publisher.cache("A");
        publisher.publish("B");
        assertEquals("A", queue.poll());
        assertEquals("B", queue.poll());
        publisher.startComplete();
        assertEquals("C", queue.poll());
    }

    @Test
    void formattingFailureDoesNotStrandLaterPositions() {
        class Unprintable extends BasePoolAware {
            @Override public String toString() { throw new IllegalStateException("format"); }
        }
        var pool = Pools.SHARED.getOrCreate(Unprintable.class, Unprintable::new, null, 1, 1);
        try {
            publisher.setCacheEventLog(true);
            publisher.setRetainEventLogAfterStart(true);
            publisher.addTargetQueue(queue, "queue");
            trackPositions();
            publisher.startComplete();
            var item = new PositionedItem(1, 10L, 0, pool.acquire());
            assertThrows(IllegalStateException.class, () -> publisher.tryPublish(item, 10L));
            assertEquals(1, pool.availableCount());
            assertEquals(0, publisher.getSequenceNumber());
            assertTrue(publisher.tryPublish("retry", 10L));
            assertNotNull(queue.poll());
            publisher.pollAcknowledgements();
            assertEquals(List.of(10L), acknowledged);
        } finally {
            Pools.SHARED.remove(Unprintable.class);
        }
    }

    @Test
    void unpositionedBacklogDoesNotBlockHealthySubscriber() {
        publisher.setCacheEventLog(true);
        publisher.setOverload(FeedOverloadSettings.of(OverloadSettings.pause()));
        var full = new OneToOneConcurrentArrayQueue<Object>(2);
        full.add("one");
        full.add("two");
        publisher.addTargetQueue(full, "slow");
        publisher.addTargetQueue(queue, "healthy");
        trackPositions();
        publisher.cache("A");
        publisher.publish("B");
        assertEquals("A", queue.poll());
        assertEquals("B", queue.poll());
        assertEquals(2, publisher.droppedCount());
    }

    @Test
    void nestedPushCannotForceAPositionThroughAFullPauseQueue() {
        publisher.setCacheEventLog(true);
        publisher.setOverload(FeedOverloadSettings.of(OverloadSettings.pause()));
        publisher.addTargetQueue(queue, "queue");
        trackPositions();
        queue.add("first");
        publisher.setDataMapper(item -> {
            if ("A".equals(item)) {
                publisher.cache("B", 20L);
                publisher.publish("diagnostic");
            }
            return item;
        });
        publisher.cache("A");
        publisher.startComplete();
        assertEquals("first", queue.poll());
        assertEquals("A", queue.poll());
        assertEquals(0, publisher.pollAcknowledgements());
        publisher.flushPaused();
        assertEquals("B", assertInstanceOf(PositionedItem.class, queue.poll()).item());
        publisher.pollAcknowledgements();
        assertEquals(List.of(20L), acknowledged);
    }

    @Test
    void discardCannotRecursivelyDrainLaterWork() {
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new,
                m -> publisher.cache("cleanup"), 1, 1);
        publisher.addTargetQueue(queue, "queue");
        publisher.startComplete();
        publisher.setDataMapper(item -> {
            if ("outer".equals(item)) {
                publisher.publish(pool.acquire());
                publisher.publish("should be discarded");
                return new NamedFeedEventImpl<>("invalid") {
                    @Override public Object data() { throw new IllegalStateException("invalid"); }
                };
            }
            return item;
        });
        assertThrows(IllegalStateException.class, () -> publisher.tryPublish("outer", 10L));
        assertTrue(queue.isEmpty());
        assertEquals(1, pool.availableCount());
    }

    @Test
    void coalescingTwoFiltersCannotSkipEarlierCachedPosition() {
        publisher.setCacheEventLog(true);
        publisher.addTargetQueue(queue, "queue");
        trackPositions();
        publisher.setDataMapper(item -> "A".equals(item) ? item : null);
        publisher.cache("A", 10L);
        publisher.cache("B", 20L);
        publisher.cache("C", 30L);
        publisher.startComplete();
        assertEquals(0, publisher.pollAcknowledgements());
        assertEquals("A", assertInstanceOf(PositionedItem.class, queue.poll()).item());
        publisher.pollAcknowledgements();
        assertEquals(30L, acknowledged.getLast());
    }

    @Test
    void replacementFailureCannotRenumberCachedItem() {
        var calls = new AtomicInteger();
        var pool = Pools.SHARED.getOrCreate(Message.class, () -> {
            if (calls.incrementAndGet() == 2) throw new IllegalArgumentException("replacement");
            return new Message();
        }, null, 1, 1);
        publisher.setCacheEventLog(true);
        publisher.addTargetQueue(queue, "queue");
        Message first = pool.acquire();
        onFirstError(() -> publisher.cache("second"), () -> publisher.cache(first));
        var log = publisher.getEventLog();
        assertEquals(2, log.size());
        assertSame(first, log.get(0).data());
        assertEquals(1, log.get(0).sequenceNumber());
        assertEquals(2, log.get(1).sequenceNumber());
        publisher.startComplete();
        assertSame(first, queue.poll());
        assertEquals("second", queue.poll());
    }

    @Test
    void wrappingMovesOnlyTheOriginReference() {
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, null, 1, 1);
        for (boolean extraHolder : new boolean[]{false, true}) {
            var output = new EventToQueuePublisher<Message>("feed");
            output.addTargetQueue(queue, "q");
            output.setDataMapper(message -> {
                if (extraHolder) message.getPoolTracker().acquireReference();
                return new NamedFeedEventImpl<>("mapped").data(message);
            });
            var message = pool.tryAcquire();
            assertNotNull(message);
            output.publish(message);
            assertEquals(1, queue.size());
            output.removeTargetQueueByName("q");
            new EventQueueToEventProcessorAgent(queue, null, "reader").onClose();
            if (extraHolder) {
                // A legacy compensating retain would keep this object borrowed indefinitely.
                assertEquals(0, pool.availableCount());
                message.getPoolTracker().releaseReference();
            }
            assertEquals(1, pool.availableCount());
        }
    }

    @Test
    void beforeStartLoggingRefusesMappedNamedPayloadBeforeSequencing() {
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, null, 1, 1);
        publisher.setCacheEventLog(true);
        publisher.setDataMapper(message -> new NamedFeedEventImpl<>("mapped").data(message));
        publisher.addTargetQueue(queue, "queue");
        assertThrows(IllegalArgumentException.class, () -> publisher.publish(pool.acquire()));
        assertEquals(0, publisher.getSequenceNumber());
        assertTrue(queue.isEmpty());
        assertTrue(publisher.getEventLog().isEmpty());
        assertEquals(1, pool.availableCount());
    }

    @Test
    void failedMapperCreationDoesNotOwnBacklog() {
        var manager = new EventFlowManager();
        manager.registerEventMapperFactory(() -> { throw new IllegalStateException("mapper"); }, String.class);
        var feed = manager.registerEventSource("feed", new EventSource<Object>() {
            public void subscribe(EventSubscriptionKey<Object> key) {}
            public void unSubscribe(EventSubscriptionKey<Object> key) {}
            public void setEventToQueuePublisher(EventToQueuePublisher<Object> output) {}
        });
        var group = new ProcessingCheckpointRebindTest.Group();
        var sink = new ProcessingCheckpointRebindTest.Sink();
        var key = new EventSourceKey<Object>("feed");
        var reader = (EventQueueToEventProcessorAgent) manager.getMappingAgent(key, CallBackType.ON_EVENT_CALL_BACK, group);
        reader.registerProcessor(sink);
        feed.startComplete();
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, null, 1, 1);
        feed.publish(pool.acquire());
        var type = CallBackType.forClass(String.class);
        assertEquals("mapper", assertThrows(IllegalStateException.class,
                () -> manager.getMappingAgent(key, type, group)).getMessage());
        assertEquals(0, manager.readerCount(new EventSubscriptionKey<>(key, type)));
        manager.registerEventMapperFactory(EventToOnEventInvokeStrategy::new, String.class);
        var sibling = (EventQueueToEventProcessorAgent) manager.getMappingAgent(key, type, group);
        var other = new ProcessingCheckpointRebindTest.Sink();
        sibling.registerProcessor(other);
        sibling.deregisterProcessor(other);
        sibling.onClose();
        manager.releaseReader(new EventSubscriptionKey<>(key, type));
        assertEquals(0, pool.availableCount(), "sibling must leave the backlog to the first reader");
        assertEquals(1, reader.doWork());
        assertEquals(1, sink.got.size());
        assertEquals(1, pool.availableCount());
        feed.publish(pool.acquire());
        reader.deregisterProcessor(sink);
        reader.onClose();
        manager.releaseReader(new EventSubscriptionKey<>(key, CallBackType.ON_EVENT_CALL_BACK));
        assertEquals(1, pool.availableCount());
        assertEquals(0, manager.readerCount(new EventSubscriptionKey<>(key, type)));
        assertEquals(0, feed.liveConsumers());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void cannotOfferToRemovedOrReboundTarget(boolean replay) {
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, null, 1, 1);
        var full = new OneToOneConcurrentArrayQueue<Object>(2);
        var reader = new EventQueueToEventProcessorAgent(queue, null, "reader");
        publisher.addTargetQueue(full, "full", new MongooseCounter() {
            public long increment() {
                publisher.removeTargetQueueByName("removed");
                reader.onClose();
                publisher.addTargetQueue(queue, "removed"); // equal name and queue, different binding
                return 1;
            }
            public long incrementRelease() { return increment(); }
            public void setOrdered(long value) {}
            public long get() { return 0; }
        }, null, null, "full");
        publisher.addTargetQueue(queue, "removed");
        var survivor = new OneToOneConcurrentArrayQueue<Object>(2);
        publisher.addTargetQueue(survivor, "survivor");
        full.add("one");
        full.add("two");
        if (replay) {
            var record = new ReplayRecord();
            record.setEvent(pool.acquire());
            publisher.publishReplay(record);
        } else {
            publisher.publish(pool.acquire());
        }
        assertEquals(1, publisher.droppedCount());
        assertTrue(queue.isEmpty());
        assertEquals(1, survivor.size());
        assertEquals(0, pool.availableCount());
        publisher.removeTargetQueueByName("survivor");
        new EventQueueToEventProcessorAgent(survivor, null, "reader").onClose();
        assertEquals(1, pool.availableCount());
    }

    @Test
    void generatedPositionAndNamedEnvelopesDoNotConsumeInputDepthBudget() {
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, null, 1, 1);
        publisher.setEventWrapStrategy(EventSource.EventWrapStrategy.SUBSCRIPTION_NAMED_EVENT);
        publisher.addTargetQueue(queue, "queue");
        trackPositions();
        publisher.startComplete();
        var message = pool.acquire();
        Object nested = message;
        for (int i = 0; i < 64; i++) nested = new NamedFeedEventImpl<>("n").data(nested);
        var invalid = new NamedFeedEventImpl<>("too deep").data(nested);
        assertThrows(IllegalArgumentException.class, () -> publisher.tryPublish(invalid, 1L));
        assertEquals(0, publisher.getSequenceNumber());
        assertTrue(publisher.tryPublish(nested, 1L));
        assertEquals(1, queue.size());
        assertEquals(0, pool.availableCount());
        publisher.removeTargetQueueByName("queue");
        new EventQueueToEventProcessorAgent(queue, null, "reader").onClose();
        assertEquals(1, pool.availableCount());
    }
}
