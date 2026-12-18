// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PoolBoundaryTest extends DispatchPoolFixture {
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");
    private final OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(2);

    @Test
    void detachedCacheEntrySurvivesStartCompleteAndConsumerRelease() {
        publisher.setCacheEventLog(true);
        Item cached = pool.acquire();
        publisher.cache(cached);
        assertEquals(1, publisher.getEventLog().size());
        assertSame(cached, publisher.getEventLog().getFirst().data());
        assertEquals(1, pool.availableCount());

        // Do not require a direct retain on a detached tracker to keep working.
        // The observable contract is that cache replay still reaches the consumer.
        var tracker = cached.getPoolTracker();
        int detachedCount = tracker.currentRefCount();

        Item replacement = pool.acquire();
        try {
            assertNotSame(cached, replacement);
            replacement.value = "replacement";
            var seen = new ArrayList<String>();
            var reader = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy() {
                @Override public void processEvent(Object event) {
                    seen.add(((Item) event).value);
                }
            }, "late");
            publisher.addTargetQueue(queue, "late");
            publisher.startComplete();
            assertSame(cached, queue.peek());
            assertEquals(detachedCount, tracker.currentRefCount());
            assertEquals(1, reader.doWork());
            assertEquals(List.of("original"), seen);
            assertTrue(queue.isEmpty());
            assertEquals(detachedCount, tracker.currentRefCount());
            assertEquals(0, cached.resets);
            assertEquals("original", cached.value);
            assertEquals(0, pool.availableCount());
        } finally {
            replacement.getPoolTracker().releaseReference();
        }
        replacement.assertReturned(pool);
    }

    @Test
    void namedMappingOfADifferentBorrowIsNotAnAliasOfTheInput() {
        var outputs = Pools.SHARED.getOrCreate(Output.class, Output::new, Output::reset, 1, 1);
        publisher.addTargetQueue(queue, "reader");
        Item input = pool.acquire();
        Output output = outputs.acquire();
        publisher.setDataMapper(ignored -> new NamedFeedEventImpl<>("feed").data(output));

        publisher.publish(input);
        input.assertReturned(pool);
        assertSame(output, assertInstanceOf(NamedFeedEvent.class, queue.peek()).data());
        output.assertOwned();
        var reader = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "reader");
        assertEquals(1, reader.doWork());
        output.assertReturned(outputs);
    }

    @Test
    void fatalProcessorFailureEscapesAfterTheQueueReleasesItsReference() {
        var fatal = new VirtualMachineError() {};
        var reader = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy() {
            @Override public void processEvent(Object event) { throw fatal; }
        }, "reader");
        publisher.addTargetQueue(queue, "reader");
        Item item = pool.acquire();
        publisher.publish(item);
        item.assertOwned();

        assertSame(fatal, assertThrows(VirtualMachineError.class, reader::doWork));
        assertTrue(queue.isEmpty());
        item.assertReturned(pool);
    }
}
