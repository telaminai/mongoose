// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.exception.PublishRefusedException;
import com.telamin.mongoose.service.pool.AutoCloseablPoolAware;
import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Framework queue ownership: close a local borrow, never one handed to the publisher. */
@Isolated
@Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PoolExampleTest {
    private static final class Message extends DispatchPoolFixture.Item implements AutoCloseablPoolAware {}

    private final ObjectPool<Message> messages =
            Pools.SHARED.getOrCreate(Message.class, Message::new, Message::reset, 1, 1);
    private final EventToQueuePublisher<Message> publisher = new EventToQueuePublisher<>("feed");
    private final OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(2);
    private final List<String> received = new ArrayList<>();
    private final EventQueueToEventProcessorAgent reader = new EventQueueToEventProcessorAgent(
            queue, new EventToOnEventInvokeStrategy() {
                @Override public void processEvent(Object event) {
                    received.add(((Message) event).value);
                }
            }, "reader");

    @AfterEach
    void removeMessages() {
        Pools.SHARED.remove(Message.class);
    }

    private void startWithFullQueue(OverloadSettings settings) {
        publisher.setOverload(FeedOverloadSettings.of(settings));
        publisher.addTargetQueue(queue, "reader");
        publisher.startComplete();
        assertTrue(queue.offer("one"));
        assertTrue(queue.offer("two"));
    }

    private void makeRoom() {
        assertEquals("one", queue.poll());
        assertEquals("two", queue.poll());
        assertTrue(queue.isEmpty());
    }

    private void consumeOnce() {
        assertEquals(1, publisher.getSequenceNumber());
        assertEquals(0, messages.availableCount());
        assertEquals(1, reader.doWork());
        assertEquals(List.of("original"), received);
        assertTrue(queue.isEmpty());
        assertEquals(1, messages.availableCount());
    }

    @Test
    void delayedConsumerOwnsTheMessageAfterTheSenderReturns() {
        publisher.addTargetQueue(queue, "reader");
        publisher.startComplete();
        send();
        Message pending = assertInstanceOf(Message.class, queue.peek());
        pending.assertOwned();
        consumeOnce();
        pending.assertReturned(messages);
    }

    private void send() {
        Message message = messages.acquire();
        message.value = "original";
        publisher.publish(message); // no close here, even on scope exit
    }

    @Test
    void pauseKeepsTheSameBorrowForRetry() {
        startWithFullQueue(OverloadSettings.pause());
        Message pending = messages.acquire();
        assertFalse(publisher.tryPublish(pending, 42L));
        pending.assertOwned();
        assertEquals(0, publisher.getSequenceNumber());
        makeRoom();
        assertTrue(publisher.tryPublish(pending, 42L));
        assertSame(pending, queue.peek());
        consumeOnce();
        pending.assertReturned(messages);
    }

    @Test
    void abandoningAPausedAttemptClosesTheStillLocalBorrow() throws Exception {
        startWithFullQueue(OverloadSettings.pause());
        Message local = messages.acquire();
        try (local) {
            assertFalse(publisher.tryPublish(local, 42L));
            local.assertOwned();
        }
        local.assertReturned(messages);
        assertEquals(0, publisher.getSequenceNumber());
        makeRoom();
    }

    @Test
    void refusalConsumesTheBorrowSoRetryRebuildsFromASavedValue() {
        startWithFullQueue(OverloadSettings.blockWithDeadline(Duration.ofMillis(1)));
        Message first = messages.acquire();
        String saved = first.value;
        var refusal = assertThrows(PublishRefusedException.class, () -> publisher.publish(first));
        assertEquals(PublishRefusedException.Reason.DEADLINE, refusal.reason());
        assertEquals(0, publisher.getSequenceNumber());
        first.assertReturned(messages);

        makeRoom();
        Message retry = messages.acquire(); // fresh borrow, possibly the very same Java object
        assertEquals("poison", retry.value);
        retry.value = saved;
        publisher.publish(retry);
        consumeOnce();
        assertEquals(2, retry.resets);
    }

    @Test
    void abandonedQueueOfferIsStillAConsumedSubmission() {
        startWithFullQueue(OverloadSettings.dropAfterSpin(Duration.ZERO));
        Message message = messages.acquire();
        assertTrue(publisher.tryPublish(message, 42L));
        assertEquals(1, publisher.droppedCount("reader"));
        assertEquals(1, publisher.getSequenceNumber());
        message.assertReturned(messages);
        makeRoom();
    }
}
