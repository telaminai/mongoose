// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FatalPoolCleanupTest extends DispatchPoolFixture {
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");
    private final VirtualMachineError fatal = new VirtualMachineError() {};

    private Item failingOnReset() {
        Item item = pool.acquire();
        item.afterReset = () -> { throw fatal; };
        return item;
    }

    @Test
    void fatalOfferRemainsPrimaryWhenResetAlsoFails() {
        var offer = new VirtualMachineError("offer") {};
        publisher.addTargetQueue(new OneToOneConcurrentArrayQueue<Object>(2) {
            @Override public boolean offer(Object event) { throw offer; }
        }, "broken");
        Item item = failingOnReset();

        assertSame(offer, assertThrows(VirtualMachineError.class, () -> publisher.publish(item)));
        assertArrayEquals(new Throwable[]{fatal}, offer.getSuppressed());
        assertEquals(1, item.resets);
        assertEquals(0, item.getPoolTracker().currentRefCount());
    }

    @Test
    void fatalProcessorFailureRemainsPrimaryWhenResetAlsoFails() {
        var processing = new VirtualMachineError("processor") {};
        var queue = new OneToOneConcurrentArrayQueue<Object>(2);
        var agent = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy() {
            @Override public void processEvent(Object event) { throw processing; }
        }, "reader");
        publisher.addTargetQueue(queue, "reader");
        Item item = failingOnReset();
        publisher.publish(item);

        assertSame(processing, assertThrows(VirtualMachineError.class, agent::doWork));
        assertArrayEquals(new Throwable[]{fatal}, processing.getSuppressed());
        assertTrue(queue.isEmpty());
        assertEquals(1, item.resets);
        assertEquals(0, item.getPoolTracker().currentRefCount());
    }
}
