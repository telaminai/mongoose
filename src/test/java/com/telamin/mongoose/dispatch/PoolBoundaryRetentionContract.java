// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.service.error.DefaultErrorReporter;
import com.telamin.mongoose.service.error.ErrorReporting;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class PoolBoundaryRetentionContract extends DispatchPoolFixture {
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");
    private final OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(2);
    private final DefaultErrorReporter errors = new DefaultErrorReporter();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitCacheCannotDetachAnotherHoldersBorrow(boolean named) {
        publisher.setCacheEventLog(true);
        Item item = pool.acquire();
        var tracker = item.getPoolTracker();
        tracker.acquireReference(); // the independent holder outlives the cache call
        var previous = ErrorReporting.getReporter();
        try {
            ErrorReporting.setReporter(errors);
            publisher.cache(named ? new NamedFeedEventImpl<>("feed").data(item) : item);
        } catch (IllegalArgumentException | IllegalStateException refused) {
            assertTrue(publisher.getEventLog().isEmpty());
            // A synchronous rejection before transfer leaves the caller's reference too.
            assertEquals(2, tracker.currentRefCount());
            tracker.releaseReference();
            assertOtherHolderCanReturn(item);
            publisher.addTargetQueue(queue, "late");
            publisher.startComplete();
            assertTrue(queue.isEmpty());
            return;
        } finally {
            ErrorReporting.setReporter(previous);
        }

        assertOtherHolderCanReturn(item);
        Item next = pool.acquire();
        try {
            assertSame(item, next);
            next.value = "overwritten";
            publisher.addTargetQueue(queue, "late");
            publisher.startComplete();
            if (publisher.getEventLog().isEmpty()) {
                assertFalse(errors.recent(1).isEmpty(), "refusal must be reported");
                assertTrue(queue.isEmpty());
            } else {
                assertSnapshot(publisher.getEventLog().getFirst().data(), next);
                assertSnapshot(queue.peek(), next);
                var reader = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "late");
                assertEquals(1, reader.doWork());
                assertTrue(queue.isEmpty());
            }
            assertEquals("overwritten", next.value);
            assertEquals(1, next.getPoolTracker().currentRefCount());
        } finally {
            next.getPoolTracker().releaseReference();
        }
        assertEquals(2, item.resets);
        assertEquals(1, pool.availableCount());
    }

    private void assertOtherHolderCanReturn(Item item) {
        item.assertOwned();
        assertEquals(0, pool.availableCount(), "no replacement while another holder is live");
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }

    @Test
    void aLateReaderOfThePostStartLogCannotObserveTheNextBorrow() {
        publisher.setCacheEventLog(true);
        publisher.setRetainEventLogAfterStart(true);
        publisher.addTargetQueue(queue, "live");
        publisher.startComplete();
        Item item = pool.acquire();
        var previous = ErrorReporting.getReporter();
        try {
            ErrorReporting.setReporter(errors);
            publisher.publish(new NamedFeedEventImpl<>("feed").data(item));
        } catch (IllegalArgumentException refused) {
            assertTrue(queue.isEmpty());
            assertTrue(publisher.getEventLog().isEmpty());
            assertOtherHolderCanReturn(item);
            return;
        } finally {
            ErrorReporting.setReporter(previous);
        }
        item.assertOwned();
        var reader = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "live");
        assertEquals(1, reader.doWork());
        item.assertReturned(pool);
        Item next = pool.acquire();
        try {
            assertSame(item, next);
            next.value = "overwritten";
            if (publisher.getEventLog().isEmpty()) {
                assertFalse(errors.recent(1).isEmpty(), "refusal must be reported");
            } else {
                assertSnapshot(publisher.getEventLog().getFirst().data(), next);
            }
        } finally {
            next.getPoolTracker().releaseReference();
        }
    }

    private void assertSnapshot(Object event, Item next) {
        assertEquals(1, publisher.getEventLog().size());
        Object payload = event instanceof NamedFeedEvent<?> named ? named.data() : event;
        assertNotSame(next, payload, "retained an alias into the next borrow");
        assertEquals("original", payload instanceof Item copy ? copy.value : payload);
    }
}
