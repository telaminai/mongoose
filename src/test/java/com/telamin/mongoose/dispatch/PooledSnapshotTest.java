// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.replay.EventCodec;
import com.telamin.mongoose.replay.InMemoryEventJournal;
import com.telamin.mongoose.service.delivery.SourceCommitter;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PooledSnapshotTest extends DispatchPoolFixture {
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");
    private final OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(2);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nestedPushCannotTakeTheLastSlotOrAcknowledgeAnUndeliveredPosition(boolean resetHook) {
        publisher.setPauseByDefault(true);
        publisher.addTargetQueue(queue, "reader");
        publisher.bindAcknowledgementPoint(queue, queue::removedCount);
        var positions = new ArrayList<Long>();
        publisher.acknowledgeWith((SourceCommitter<Long>) (seq, position) -> positions.add(position));
        publisher.startComplete();
        publisher.publish("first");
        publisher.setDataMapper(value -> {
            if ("input".equals(value)) publisher.publish("nested");
            return "nested".equals(value) ? value : "outer";
        });
        Item item = resetHook ? pool.acquire() : null;
        if (resetHook) item.afterReset = () -> publisher.publish("nested");
        assertTrue(publisher.tryPublish(resetHook ? item : "input", 42L));
        if (resetHook) item.assertReturned(pool);
        assertEquals("first", queue.poll());
        assertEquals(0, publisher.pollAcknowledgements());
        var delivered = assertInstanceOf(PositionedItem.class, queue.poll());
        assertEquals("outer", delivered.item());
        assertEquals(42L, delivered.position());
        assertEquals(1, publisher.pollAcknowledgements());
        assertEquals(List.of(42L), positions);
        assertEquals(1, publisher.droppedCount(), "only the nested push may fall back to drop");
    }

    @Test
    void subscriptionChangesInMapperApplyAfterTheReservedDeliveryAndItsAckSnapshot() {
        publisher.setPauseByDefault(true);
        publisher.addTargetQueue(queue, "reader");
        var next = new OneToOneConcurrentArrayQueue<Object>(2);
        var positions = new ArrayList<Long>();
        publisher.acknowledgeWith((SourceCommitter<Long>) (seq, position) -> positions.add(position));
        publisher.startComplete();
        publisher.setDataMapper(value -> {
            if ("outer".equals(value)) {
                publisher.removeTargetQueueByName("reader");
                publisher.addTargetQueue(next, "new");
                publisher.bindAcknowledgementPoint(next, () -> 0);
            }
            return value;
        });
        assertTrue(publisher.tryPublish("outer", 42L));
        assertEquals(0, publisher.pollAcknowledgements());
        assertTrue(next.isEmpty());
        assertEquals("outer", assertInstanceOf(PositionedItem.class, queue.poll()).item());
        assertEquals(1, publisher.pollAcknowledgements());
        assertTrue(publisher.tryPublish("later", 43L));
        assertEquals("later", assertInstanceOf(PositionedItem.class, next.poll()).item());
        assertTrue(queue.isEmpty());
        assertEquals(0, publisher.pollAcknowledgements(), "new reader's checkpoint must apply");
        assertEquals(List.of(42L), positions);
    }

    @Test
    void closingReaderDuringUnsubscribeDiscardsTheReservedOfferWithoutAcknowledgingIt() {
        publisher.addTargetQueue(queue, "reader");
        var positions = new ArrayList<Long>();
        publisher.acknowledgeWith((SourceCommitter<Long>) (seq, position) -> positions.add(position));
        var reader = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "reader");
        publisher.startComplete();
        publisher.setDataMapper(value -> {
            publisher.removeTargetQueueByName("reader");
            reader.onClose();
            return value;
        });
        Item input = pool.acquire();
        assertTrue(publisher.tryPublish(input, 42L));
        input.assertReturned(pool);
        assertTrue(queue.isEmpty());
        assertEquals(0, publisher.pollAcknowledgements());
        assertTrue(positions.isEmpty());
    }

    @Test
    void removingOnlySubscriberFromMapperCannotAcknowledgeAnEmptyDispatch() {
        publisher.addTargetQueue(queue, "reader");
        var positions = new ArrayList<Long>();
        publisher.acknowledgeWith((SourceCommitter<Long>) (seq, position) -> positions.add(position));
        publisher.startComplete();
        publisher.setDataMapper(value -> {
            publisher.removeTargetQueueByName("reader");
            return value;
        });
        assertTrue(publisher.tryPublish("outer", 42L));
        assertEquals(0, publisher.pollAcknowledgements());
        assertEquals("outer", assertInstanceOf(PositionedItem.class, queue.poll()).item());
        assertEquals(1, publisher.pollAcknowledgements());
        assertEquals(List.of(42L), positions);
        assertFalse(publisher.tryPublish("later", 43L));
    }

    @Test
    void unpositionedTryPublishAlsoDefersPushesUntilAfterMapping() {
        publisher.setPauseByDefault(true);
        publisher.addTargetQueue(queue, "reader");
        publisher.startComplete();
        publisher.setDataMapper(value -> {
            if ("outer".equals(value)) publisher.publish("nested");
            return value;
        });
        assertTrue(publisher.tryPublish("outer", null));
        assertEquals("outer", queue.poll());
        assertEquals("nested", queue.poll());
    }

    @Test
    void lateSubscriberGetsTheMappedSnapshotAfterTheSourceSlotIsOverwritten() {
        publisher.setCacheEventLog(true);
        publisher.setDataMapper(event -> ((Item) event).value);
        Item item = pool.acquire();
        publisher.cache(item);
        item.assertReturned(pool);
        Item next = pool.acquire();
        try {
            assertSame(item, next);
            next.value = "overwritten";
            publisher.addTargetQueue(queue, "late");
            publisher.startComplete();
            assertEquals(1, publisher.getEventLog().size());
            assertEquals("original", publisher.getEventLog().getFirst().data());
            assertEquals("original", queue.poll());
            assertTrue(queue.isEmpty());
        } finally {
            next.getPoolTracker().releaseReference();
        }
    }

    @Test
    void callbackAndJournalCopiesSurviveReuseButAnEscapedReferenceIsNotASnapshot() {
        var journal = new InMemoryEventJournal();
        var codec = new EventCodec() {
            @Override public byte[] encode(Object event) {
                return ((Item) event).value.getBytes(StandardCharsets.UTF_8);
            }
            @Override public String decode(byte[] bytes) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        };
        publisher.journal(journal, codec);
        publisher.addTargetQueue(queue, "reader");
        var escaped = new ArrayList<Item>();
        var copies = new ArrayList<String>();
        var agent = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy() {
            @Override public void processEvent(Object event) {
                Item received = (Item) event;
                escaped.add(received);
                copies.add(received.value);
            }
        }, "reader");
        Item item = pool.acquire();
        publisher.publish(item);
        assertEquals(1, agent.doWork());
        item.assertReturned(pool);
        Item next = pool.acquire();
        try {
            next.value = "overwritten";
            assertEquals(1, escaped.size());
            assertSame(next, escaped.getFirst(), "the callback alias now belongs to the next borrower");
            assertEquals(List.of("original"), copies);
            assertEquals("original", codec.decode(journal.get("feed", 1L)));
        } finally {
            next.getPoolTracker().releaseReference();
        }
    }
}
