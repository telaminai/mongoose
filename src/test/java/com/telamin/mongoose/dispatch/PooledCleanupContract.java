// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.dutycycle.ProcessorDispatchException;
import com.telamin.mongoose.exception.QueuePublishException;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PooledCleanupContract extends DispatchPoolFixture {
    private static final class Fatal extends VirtualMachineError {}

    private final Fatal cleanupFailure = new Fatal();
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");

    private Item failingOnReset() {
        Item item = pool.acquire();
        item.afterReset = () -> { throw cleanupFailure; };
        return item;
    }

    private void assertRetired(Item item) {
        assertEquals(1, item.resets);
        assertEquals(0, item.getPoolTracker().currentRefCount());
        assertEquals(0, pool.availableCount(), "failed reset must not recycle the dirty item");
    }

    @Test
    void publisherPreservesOfferFailureWhenFinalReleaseAlsoFails() {
        var offerFailure = new IllegalStateException("offer failed");
        publisher.addTargetQueue(new OneToOneConcurrentArrayQueue<Object>(2) {
            @Override public boolean offer(Object event) { throw offerFailure; }
        }, "broken");
        Item item = failingOnReset();

        var thrown = assertThrows(QueuePublishException.class, () -> publisher.publish(item));
        assertSame(offerFailure, thrown.getCause());
        assertArrayEquals(new Throwable[]{cleanupFailure}, thrown.getSuppressed());
        assertRetired(item);
    }

    @Test
    void agentPreservesProcessorFailureWhenFinalReleaseAlsoFails() {
        var processing = new ProcessorDispatchException(null, "dispatch", new IllegalStateException("processor"));
        var queue = new OneToOneConcurrentArrayQueue<Object>(2);
        var agent = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy() {
            @Override public void processEvent(Object event) { throw processing; }
        }, "reader");
        publisher.addTargetQueue(queue, "reader");
        Item item = failingOnReset();
        publisher.publish(item);
        item.assertOwned();

        assertSame(processing, assertThrows(ProcessorDispatchException.class, agent::doWork));
        assertArrayEquals(new Throwable[]{cleanupFailure}, processing.getSuppressed());
        assertTrue(queue.isEmpty());
        assertRetired(item);
    }

    @Test
    void fatalOfferEscapesUnwrappedAfterBothReferencesAreReleased() {
        var fatal = new Fatal();
        publisher.addTargetQueue(new OneToOneConcurrentArrayQueue<Object>(2) {
            @Override public boolean offer(Object event) { throw fatal; }
        }, "broken");
        Item item = pool.acquire();
        assertAll(
                () -> assertSame(fatal, assertThrows(Fatal.class, () -> publisher.publish(item))),
                () -> item.assertReturned(pool));
    }

    @Test
    void agentCannotSwallowFatalResetAfterSuccessfulDispatch() {
        var queue = new OneToOneConcurrentArrayQueue<Object>(2);
        var agent = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "reader");
        publisher.addTargetQueue(queue, "reader");
        Item item = failingOnReset();
        publisher.publish(item);

        assertSame(cleanupFailure, assertThrows(Fatal.class, agent::doWork));
        assertTrue(queue.isEmpty());
        assertRetired(item);
    }

    @Test
    void publisherCannotSwallowFatalResetAfterMappingToNothing() {
        publisher.setDataMapper(ignored -> null);
        Item item = failingOnReset();

        assertSame(cleanupFailure, assertThrows(Fatal.class, () -> publisher.publish(item)));
        assertEquals(0, publisher.getSequenceNumber());
        assertRetired(item);
    }
}
