// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.BroadcastEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.fluxtion.runtime.event.ReplayRecord;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.exception.QueuePublishException;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class PooledReplayContract extends DispatchPoolFixture {
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");

    enum Shape { DIRECT, BROADCAST, NAMED, BROADCAST_NAMED, NESTED_REPLAY }

    private static ReplayRecord replay(Item item, Shape shape) {
        Object payload = switch (shape) {
            case DIRECT -> item;
            case BROADCAST -> new BroadcastEvent(item);
            case NAMED -> new NamedFeedEventImpl<>("feed").data(item);
            case BROADCAST_NAMED -> new BroadcastEvent(new NamedFeedEventImpl<>("feed").data(item));
            case NESTED_REPLAY -> replay(item, Shape.DIRECT);
        };
        var record = new ReplayRecord();
        record.setEvent(payload);
        record.setWallClockTime(2L);
        return record;
    }

    @ParameterizedTest
    @EnumSource
    void rejectionPrecedesEvenTheFirstReader(Shape shape) {
        var first = new OneToOneConcurrentArrayQueue<Object>(2);
        var last = new OneToOneConcurrentArrayQueue<Object>(2);
        publisher.addTargetQueue(first, "first");
        publisher.addTargetQueue(last, "last");
        Item item = pool.acquire();
        var record = replay(item, shape);
        var reader = new EventQueueToEventProcessorAgent(first, new EventToOnEventInvokeStrategy(), "first");

        // Exercise the unsafe schedule even on implementations that incorrectly accept the record.
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> publisher.publishReplay(record)),
                () -> assertEquals(0, reader.doWork()),
                () -> assertTrue(last.isEmpty(), "second reader still holds a replay"),
                item::assertOwned,
                () -> new EventQueueToEventProcessorAgent(last, new EventToOnEventInvokeStrategy(), "last").onClose(),
                item::assertOwned);
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }

    enum Targets { NONE, FIRST_FULL, LAST_FULL, ALL_FULL, THROWS, SHUTDOWN }

    static final class ProbeQueue extends OneToOneConcurrentArrayQueue<Object> {
        int attempts;
        boolean fail;

        ProbeQueue(boolean full) {
            super(2);
            if (full) {
                assertTrue(super.offer("one"));
                assertTrue(super.offer("two"));
            }
        }

        @Override public boolean offer(Object event) {
            attempts++;
            if (fail) throw new IllegalStateException("offer reached");
            return super.offer(event);
        }
    }

    @ParameterizedTest
    @EnumSource
    void rejectionIsIndependentOfTargetsAndShutdown(Targets targets) {
        var first = new ProbeQueue(targets == Targets.FIRST_FULL || targets == Targets.ALL_FULL);
        var last = new ProbeQueue(targets == Targets.LAST_FULL || targets == Targets.ALL_FULL);
        last.fail = targets == Targets.THROWS;
        if (targets != Targets.NONE) {
            publisher.addTargetQueue(first, "first");
            publisher.addTargetQueue(last, "last");
        }
        if (targets == Targets.SHUTDOWN) publisher.cancelBlockedPublishes();
        Item item = pool.acquire();
        var record = replay(item, Shape.DIRECT);

        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> publisher.publishReplay(record)),
                () -> assertEquals(0, first.attempts + last.attempts),
                () -> assertEquals(0, publisher.droppedCount()),
                item::assertOwned);
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nestedReplayRejectedSynchronouslyBeforeDrainOrDiscard(boolean abort) {
        Item item = pool.acquire();
        var record = replay(item, Shape.BROADCAST_NAMED);
        publisher.acknowledgeWith((sequence, position) -> {}); // reserve the outer commit
        var failure = new IllegalStateException("outer offer");
        var queue = new OneToOneConcurrentArrayQueue<Object>(4) {
            boolean rejected;
            @Override public boolean offer(Object event) {
                if ("outer".equals(event)) {
                    try {
                        publisher.publishReplay(record);
                    } catch (IllegalArgumentException expected) {
                        rejected = true;
                    }
                    if (abort) throw failure;
                }
                return super.offer(event);
            }
        };
        publisher.addTargetQueue(queue, "nested");
        if (abort) {
            assertSame(failure, assertThrows(QueuePublishException.class, () -> publisher.publish("outer")).getCause());
        } else {
            publisher.publish("outer");
            assertEquals("outer", queue.poll());
        }
        assertAll(
                () -> assertTrue(queue.rejected, "nested call returned without rejecting the replay"),
                () -> assertTrue(queue.isEmpty(), "deferred replay reached the queue"),
                item::assertOwned);
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }
}
