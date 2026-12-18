// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.BroadcastEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.fluxtion.runtime.event.ReplayRecord;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.exception.QueuePublishException;
import com.telamin.mongoose.replay.JournalledItem;
import com.telamin.mongoose.service.pool.PoolAware;
import com.telamin.mongoose.service.pool.RetentionCopy;
import com.telamin.mongoose.service.pool.impl.PoolTracker;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class PoolTransferTest extends DispatchPoolFixture {
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("source");
    private final OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(4);

    private static Object wrap(Object event) {
        return new BroadcastEvent(new NamedFeedEventImpl<>("feed")
                .data(new JournalledItem(1, new PositionedItem(1, 1L, 1, event))));
    }

    @Test
    void explicitTransferSurvivesFanOutAndAbandonedReader() {
        var second = new OneToOneConcurrentArrayQueue<Object>(4);
        publisher.addTargetQueue(queue, "first");
        publisher.addTargetQueue(second, "other");
        publisher.setDataMapper((OwnershipTransferringMapper<Object, Object>) PoolTransferTest::wrap);
        Item item = pool.acquire();
        publisher.publish(item);
        assertEquals(2, item.getPoolTracker().currentRefCount());
        assertSame(item.getPoolTracker(), PoolReferences.trackerOf(queue.peek()));
        assertEquals(1, new EventQueueToEventProcessorAgent(queue,
                new EventToOnEventInvokeStrategy(), "first").doWork());
        item.assertOwned();
        new EventQueueToEventProcessorAgent(second, new EventToOnEventInvokeStrategy(), "other").onClose();
        item.assertReturned(pool);
    }

    @Test
    void wrappedInputFilteredByMapperIsReleased() {
        Item item = pool.acquire();
        publisher.setDataMapper(ignored -> null);
        publisher.publish(wrap(item));
        item.assertReturned(pool);
        assertEquals(0, publisher.getSequenceNumber());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nestedAliasIsRefusedBeforeDeferral(boolean cache) {
        Item item = pool.acquire();
        item.getPoolTracker().acquireReference();
        publisher.acknowledgeWith((seq, position) -> {});
        publisher.setDataMapper(input -> input == item ? wrap(input) : input);
        var target = new OneToOneConcurrentArrayQueue<Object>(4) {
            @Override public boolean offer(Object event) {
                assertThrows(IllegalArgumentException.class, () -> {
                    if (cache) publisher.cache(item);
                    else publisher.publish(item);
                });
                return super.offer(event);
            }
        };
        publisher.addTargetQueue(target, "nested");
        publisher.publish("outer");
        assertEquals("outer", target.poll());
        assertTrue(target.isEmpty());
        assertEquals(1, publisher.getSequenceNumber());
        assertEquals(2, item.getPoolTracker().currentRefCount());
        item.getPoolTracker().releaseReference();
        item.assertOwned();
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }

    @Test
    void cyclicReplayIsRejectedWithoutOfferOrSpin() {
        var record = new ReplayRecord();
        record.setEvent(wrap(record));
        publisher.addTargetQueue(queue, "target");
        assertThrows(IllegalArgumentException.class, () -> publisher.publishReplay(record));
        assertTrue(queue.isEmpty());
    }

    @Test
    void mutatedReplayCannotStealABorrowDuringDispatchOrShutdown() {
        var second = new OneToOneConcurrentArrayQueue<Object>(4);
        publisher.addTargetQueue(queue, "first");
        publisher.addTargetQueue(second, "second");
        var record = new ReplayRecord();
        record.setEvent("safe");
        publisher.publishReplay(record);
        Item other = pool.acquire();
        record.setEvent(wrap(other));
        var firstReader = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "first");
        assertEquals("safe", assertInstanceOf(ReplayRecord.class, queue.peek()).getEvent());
        assertEquals(1, firstReader.doWork());
        new EventQueueToEventProcessorAgent(second, new EventToOnEventInvokeStrategy(), "second").onClose();
        other.assertOwned();
        other.getPoolTracker().releaseReference();
        other.assertReturned(pool);
    }

    @Test
    void senderMutationCannotRedirectConsumerRelease() {
        var outputs = Pools.SHARED.getOrCreate(Output.class, Output::new, Output::reset, 1, 1);
        Item item = pool.acquire();
        Output unrelated = outputs.acquire();
        var named = new NamedFeedEventImpl<Item>("feed").data(item);
        publisher.addTargetQueue(queue, "reader");
        publisher.publish(named);
        named.data(unrelated);
        assertSame(item.getPoolTracker(), PoolReferences.trackerOf(queue.peek()));
        new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "reader").onClose();
        item.assertReturned(pool);
        unrelated.assertOwned();
        unrelated.getPoolTracker().releaseReference();
        unrelated.assertReturned(outputs);
    }

    @Test
    void containmentFailureAfterMappingReturnsBothBorrows() {
        var outputs = Pools.SHARED.getOrCreate(Output.class, Output::new, Output::reset, 1, 1);
        Item item = pool.acquire();
        Output result = outputs.acquire();
        var failure = new IllegalStateException("fence");
        publisher.setOverload(FeedOverloadSettings.of(OverloadSettings.blockWithDeadline(java.time.Duration.ofMillis(20))));
        publisher.addTargetQueue(queue, "q");
        publisher.bindContainment("q", () -> { throw failure; }, () -> 0L);
        publisher.setDataMapper(ignored -> wrap(result));
        assertSame(failure, assertThrows(IllegalStateException.class, () -> publisher.publish(item)));
        assertTrue(queue.isEmpty());
        assertEquals(0, publisher.getSequenceNumber());
        item.assertReturned(pool);
        result.assertReturned(outputs);
    }

    @Test
    void reentrantSnapshotDoesNotStealTheOuterSequence() {
        class Copy extends Item implements RetentionCopy {
            public Object copyForRetention() {
                publisher.publish("nested");
                return value;
            }
        }
        var copies = Pools.SHARED.getOrCreate(Copy.class, Copy::new, Copy::reset, 1, 1);
        try {
            publisher.setCacheEventLog(true);
            publisher.addTargetQueue(queue, "reader");
            Copy item = copies.acquire();
            publisher.publish(item);
            var log = publisher.getEventLog();
            assertEquals(2, log.size());
            assertEquals(1, log.get(0).sequenceNumber());
            assertEquals("original", log.get(0).data());
            assertEquals(2, log.get(1).sequenceNumber());
            assertSame(item, queue.peek());
            new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "reader").onClose();
            item.assertReturned(copies);
            assertEquals("original", log.get(0).data());
        } finally {
            Pools.SHARED.remove(Copy.class);
        }
    }

    @Test
    void inputResetCannotRedirectIndependentMappedOutput() {
        var outputs = Pools.SHARED.getOrCreate(Output.class, Output::new, Output::reset, 1, 1);
        Item input = pool.acquire();
        Output output = outputs.acquire();
        var wrapper = new NamedFeedEventImpl<Object>("feed").data(output);
        input.afterReset = () -> wrapper.data("redirect");
        publisher.addTargetQueue(queue, "reader");
        publisher.setDataMapper(ignored -> wrapper);
        publisher.publish(input);
        input.assertReturned(pool);
        assertSame(output.getPoolTracker(), PoolReferences.trackerOf(queue.peek()));
        new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "reader").onClose();
        output.assertReturned(outputs);
    }

    @Test
    void mappingADeferredBorrowReservesItsPositionBeforeNestedCache() {
        var acknowledged = new java.util.ArrayList<Object>();
        var processed = new java.util.concurrent.atomic.AtomicLong();
        publisher.addTargetQueue(queue, "q");
        publisher.setPauseByDefault(true);
        publisher.setCacheEventLog(true);
        publisher.bindAcknowledgementPoint(queue, processed::get);
        publisher.acknowledgeWith((seq, position) -> acknowledged.add(position));
        Item middle = pool.acquire();
        publisher.setDataMapper(event -> {
            if ("outer".equals(event)) publisher.cache(middle, 20L);
            if (event == middle) {
                publisher.cache("last", 30L);
                return "middle";
            }
            return event;
        });
        publisher.cache("outer", 10L);
        publisher.startComplete();
        for (String expected : java.util.List.of("outer", "middle", "last")) {
            assertEquals(expected, String.valueOf(queue.poll()));
            processed.incrementAndGet();
            publisher.pollAcknowledgements();
        }
        assertEquals(java.util.List.of(10L, 20L, 30L), acknowledged);
        middle.assertReturned(pool);
    }

    @Test
    void failingDowngradeWarningDoesNotStrandDeferredBorrow() {
        Item item = pool.acquire();
        publisher.setOverload(FeedOverloadSettings.of(OverloadSettings.blockWithDeadline(java.time.Duration.ofMillis(20))));
        var target = new OneToOneConcurrentArrayQueue<Object>(2) {
            @Override public boolean offer(Object event) {
                if ("outer".equals(event)) publisher.publish(item);
                return super.offer(event);
            }
        };
        target.offer("existing");
        publisher.addTargetQueue(target, "reader");
        var failure = new IllegalStateException("warning");
        var logger = java.util.logging.Logger.getLogger(EventToQueuePublisher.class.getName());
        var previous = logger.getLevel();
        var handler = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record) {
                if (record.getMessage().contains("downgraded")) throw failure;
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try {
            logger.setLevel(java.util.logging.Level.WARNING);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> publisher.publish("outer")));
            item.assertReturned(pool);
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previous);
        }
    }

    @Test
    void resetDuringDiscardCannotDrainOtherAbortedPublishes() {
        var outputs = Pools.SHARED.getOrCreate(Output.class, Output::new, Output::reset, 1, 1);
        Item first = pool.acquire();
        Output second = outputs.acquire();
        first.afterReset = () -> publisher.publish("from-reset");
        var target = new OneToOneConcurrentArrayQueue<Object>(4) {
            @Override public boolean offer(Object event) {
                if ("outer".equals(event)) {
                    publisher.publish(first);
                    publisher.publish(second);
                    throw new IllegalStateException("abort");
                }
                return super.offer(event);
            }
        };
        publisher.acknowledgeWith((seq, pos) -> {});
        publisher.addTargetQueue(target, "reader");
        assertThrows(QueuePublishException.class, () -> publisher.publish("outer"));
        assertEquals("from-reset", target.poll());
        assertTrue(target.isEmpty(), "the second deferred publish belonged to the failed commit");
        first.assertReturned(pool);
        second.assertReturned(outputs);
    }

    @Test
    void customNamedEnvelopeWithBorrowIsNotSilentlyFlattened() {
        Item item = pool.acquire();
        var custom = new NamedFeedEventImpl<Item>("feed", item) {};
        publisher.addTargetQueue(queue, "reader");
        assertThrows(IllegalArgumentException.class, () -> publisher.publish(custom));
        assertTrue(queue.isEmpty());
        assertEquals(0, publisher.getSequenceNumber());
        item.assertOwned();
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void customCopyIsIsolatedFromSenderAndOtherReaders(boolean replay) {
        class Custom extends NamedFeedEventImpl<Object> implements RetentionCopy {
            Custom(Object value) { super("feed", value); }
            @Override public Custom copyForRetention() {
                var copy = new Custom(data());
                copy.copyFrom(this);
                copy.setEventTime(getEventTime());
                return copy;
            }
        }
        var other = new OneToOneConcurrentArrayQueue<Object>(4);
        publisher.addTargetQueue(queue, "first");
        publisher.addTargetQueue(other, "second");
        var original = new Custom("safe");
        if (replay) {
            var record = new ReplayRecord();
            record.setEvent(original);
            publisher.publishReplay(record);
        } else publisher.publish(original);
        Item unrelated = pool.acquire();
        original.data(unrelated);
        var first = assertInstanceOf(Custom.class, replay ? ((ReplayRecord) queue.peek()).getEvent() : queue.peek());
        var second = assertInstanceOf(Custom.class, replay ? ((ReplayRecord) other.peek()).getEvent() : other.peek());
        assertNotSame(first, second);
        assertEquals("safe", first.data());
        assertEquals("safe", second.data());
        assertEquals(1, new EventQueueToEventProcessorAgent(queue,
                new EventToOnEventInvokeStrategy(), "first").doWork());
        new EventQueueToEventProcessorAgent(other, new EventToOnEventInvokeStrategy(), "second").onClose();
        unrelated.assertOwned();
        unrelated.getPoolTracker().releaseReference();
        unrelated.assertReturned(pool);
    }

    @Test
    void nestedCustomCarriersPreserveTheirTypeAndMetadataForEachReader() {
        class Tagged extends BroadcastEvent implements RetentionCopy {
            final int tag;
            Tagged(int tag, Object data) { super(data); this.tag = tag; }
            public Object copyForRetention() { return new Tagged(tag, getEvent()); }
        }
        class Timed extends ReplayRecord implements RetentionCopy {
            final int version;
            Timed(int version, Object data) { this.version = version; setEvent(data); }
            public Object copyForRetention() {
                var copy = new Timed(version, getEvent());
                copy.setWallClockTime(getWallClockTime());
                return copy;
            }
        }
        var other = new OneToOneConcurrentArrayQueue<Object>(4);
        publisher.addTargetQueue(queue, "reader");
        publisher.addTargetQueue(other, "other");
        var tagged = new Tagged(37, "data");
        var timed = new Timed(19, "data");
        timed.setWallClockTime(42);
        publisher.publish(new NamedFeedEventImpl<>("feed", tagged));
        publisher.publish(new NamedFeedEventImpl<>("feed", timed));
        tagged.setEvent("changed");
        timed.setEvent("changed");
        for (var reader : java.util.List.of(queue, other)) {
            var tag = assertInstanceOf(Tagged.class, ((NamedFeedEventImpl<?>) reader.poll()).data());
            var time = assertInstanceOf(Timed.class, ((NamedFeedEventImpl<?>) reader.poll()).data());
            assertEquals(37, tag.tag);
            assertEquals(19, time.version);
            assertEquals(42, time.getWallClockTime());
            assertEquals("data", tag.getEvent());
            assertEquals("data", time.getEvent());
            tag.setEvent("reader");
            time.setEvent("reader");
        }
        timed.setEvent("replay");
        publisher.publishReplay(timed);
        timed.setEvent("changed");
        var replay = assertInstanceOf(Timed.class, queue.poll());
        assertEquals("replay", replay.getEvent());
        assertEquals(19, replay.version);
        assertEquals(42, replay.getWallClockTime());
        assertNotSame(replay, other.poll());
    }

    @Test
    void unsupportedSubclassesAreRejectedBeforeNumberingRatherThanSliced() {
        publisher.addTargetQueue(queue, "reader");
        assertThrows(IllegalArgumentException.class, () -> publisher.publish(
                new NamedFeedEventImpl<>("feed", new BroadcastEvent("payload") {})));
        assertThrows(IllegalArgumentException.class, () -> publisher.publishReplay(new ReplayRecord() {}));
        assertEquals(0, publisher.getSequenceNumber());
        assertTrue(queue.isEmpty());
    }

    @Test
    void customNamedEnvelopeCannotReuseItselfAsACopy() {
        class Alias extends NamedFeedEventImpl<Object> implements RetentionCopy {
            Alias() { super("feed"); }
            @Override public Object copyForRetention() { return this; }
        }
        publisher.addTargetQueue(queue, "reader");
        assertThrows(IllegalArgumentException.class, () -> publisher.publish(new Alias()));
        assertTrue(queue.isEmpty());
    }

    @Test
    void aPooledCustomNamedCarrierCannotOptInToCopying() {
        class PooledNamed extends NamedFeedEventImpl<Object> implements PoolAware, RetentionCopy {
            private final PoolTracker<PooledNamed> tracker = new PoolTracker<>();
            PooledNamed() { super("feed"); }
            @Override public PoolTracker<?> getPoolTracker() { return tracker; }
            @Override public Object copyForRetention() { throw new AssertionError("must reject before copying"); }
        }
        var carriers = Pools.SHARED.getOrCreate(PooledNamed.class, PooledNamed::new, event -> {}, 1, 1);
        try {
            PooledNamed event = carriers.acquire();
            publisher.addTargetQueue(queue, "reader");
            assertThrows(IllegalArgumentException.class, () -> publisher.publish(event));
            assertTrue(queue.isEmpty());
            assertEquals(1, event.tracker.currentRefCount());
            event.tracker.releaseReference();
            assertEquals(1, carriers.availableCount());
        } finally {
            Pools.SHARED.remove(PooledNamed.class);
        }
    }
}
