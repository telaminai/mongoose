// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.BroadcastEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.fluxtion.runtime.event.ReplayRecord;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.dutycycle.ProcessorDispatchException;
import com.telamin.mongoose.exception.QueuePublishException;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class PoolBoundaryContract extends DispatchPoolFixture {
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");
    private final OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(2);

    private static Object named(Object value) {
        return new NamedFeedEventImpl<>("feed").data(value);
    }

    private static ReplayRecord replay(Object value) {
        var record = new ReplayRecord();
        record.setEvent(value);
        return record;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replayCannotHideABorrowBehindReorderedWrappers(boolean shutdown) {
        publisher.addTargetQueue(queue, "reader");
        if (shutdown) publisher.cancelBlockedPublishes();
        Item item = pool.acquire();
        var record = replay(named(new BroadcastEvent(replay(named(item)))));
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> publisher.publishReplay(record)),
                () -> assertTrue(queue.isEmpty()),
                () -> assertEquals(0, publisher.droppedCount()),
                item::assertOwned);
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nestedMapperAliasMustBeRejectedEvenIfAnotherHolderMasksPrematureRelease(boolean outerNamed) {
        publisher.addTargetQueue(queue, "reader");
        publisher.setDataMapper(input -> outerNamed
                ? named(new BroadcastEvent(input)) : new BroadcastEvent(named(input)));
        Item item = pool.acquire();
        var tracker = item.getPoolTracker();
        tracker.acquireReference();
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> publisher.publish(item)),
                () -> assertTrue(queue.isEmpty()),
                () -> assertEquals(0, publisher.getSequenceNumber()),
                () -> assertEquals(2, tracker.currentRefCount()));
        tracker.releaseReference();
        item.assertOwned();
        tracker.releaseReference();
        item.assertReturned(pool);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedOuterCommitDiscardsExactlyTheTransferredNamedReference(boolean cache) {
        publisher.acknowledgeWith((sequence, position) -> {}); // reserve the commit during offer
        Item item = pool.acquire();
        item.getPoolTracker().acquireReference();
        var failure = new IllegalStateException("outer offer failed");
        var target = new OneToOneConcurrentArrayQueue<Object>(2) {
            @Override public boolean offer(Object event) {
                if ("outer".equals(event)) {
                    if (cache) publisher.cache(named(item));
                    else publisher.publish(named(item));
                    throw failure;
                }
                return super.offer(event);
            }
        };
        publisher.addTargetQueue(target, "reader");
        var thrown = assertThrows(QueuePublishException.class, () -> publisher.publish("outer"));
        assertSame(failure, thrown.getCause());
        assertTrue(target.isEmpty());
        assertEquals(1, publisher.getSequenceNumber());
        item.assertOwned();
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }

    // An unbound tracker fails both legacy operations with ordinary exceptions (no reset involved).
    @Test
    void publisherSuppressesTheFailedReleaseOnTheOriginalQueueWriteFailure() {
        publisher.addTargetQueue(queue, "reader");
        Item unbound = new Item();
        var primary = assertThrows(QueuePublishException.class, () -> publisher.publish(unbound));
        assertInstanceOf(IllegalStateException.class, primary.getCause()); // failed queue retain
        assertEquals(1, primary.getSuppressed().length);
        assertInstanceOf(IllegalStateException.class, primary.getSuppressed()[0]);
        assertNotSame(primary.getCause(), primary.getSuppressed()[0]);
        assertTrue(queue.isEmpty());
    }

    @Test
    void agentSuppressesTheFailedReleaseOnTheOriginalProcessingException() {
        var primary = new ProcessorDispatchException(null, "dispatch", new IllegalStateException("processor"));
        var reader = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy() {
            @Override public void processEvent(Object event) { throw primary; }
        }, "reader");
        assertTrue(queue.offer(new Item())); // inject an unbound reference at the consumer boundary
        assertSame(primary, assertThrows(ProcessorDispatchException.class, reader::doWork));
        assertTrue(queue.isEmpty());
        assertEquals(1, primary.getSuppressed().length);
        assertInstanceOf(IllegalStateException.class, primary.getSuppressed()[0]);
    }

    @Test
    void formattingCannotReplaceAnOfferFailureOrStrandEitherReference() {
        var failure = new IllegalStateException("offer failed");
        publisher.addTargetQueue(new OneToOneConcurrentArrayQueue<Object>(2) {
            @Override public boolean offer(Object event) { throw failure; }
        }, "reader");
        Item item = pool.acquire();
        item.failFormatting = true;
        assertAll(
                () -> assertSame(failure, assertThrows(QueuePublishException.class, () -> publisher.publish(item)).getCause()),
                () -> assertTrue(item.formatted.isEmpty()),
                () -> item.assertReturned(pool));
    }

    @Test
    void fatalOfferLeavesTheEarlierQueueAsSoleOwner() {
        var fatal = new VirtualMachineError() {};
        publisher.addTargetQueue(queue, "first");
        publisher.addTargetQueue(new OneToOneConcurrentArrayQueue<Object>(2) {
            @Override public boolean offer(Object event) { throw fatal; }
        }, "last");
        Item item = pool.acquire();
        var reader = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "first");
        assertAll(
                () -> assertSame(fatal, assertThrows(VirtualMachineError.class, () -> publisher.publish(item))),
                () -> assertSame(item, queue.peek()),
                item::assertOwned,
                () -> assertEquals(1, reader.doWork()),
                () -> item.assertReturned(pool));
    }
}
