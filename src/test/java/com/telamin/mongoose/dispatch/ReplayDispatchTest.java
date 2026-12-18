// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.BroadcastEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.fluxtion.runtime.event.ReplayRecord;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
class ReplayDispatchTest {
    @Test
    void unpooledReplayKeepsTimeAndPayloadForBothReaders() {
        var publisher = new EventToQueuePublisher<Object>("feed");
        var first = new OneToOneConcurrentArrayQueue<Object>(2);
        var last = new OneToOneConcurrentArrayQueue<Object>(2);
        publisher.addTargetQueue(first, "first");
        publisher.addTargetQueue(last, "last");
        var payload = new BroadcastEvent(new NamedFeedEventImpl<>("feed").data("value"));
        var record = new ReplayRecord();
        record.setEvent(payload);
        record.setWallClockTime(42L);
        var seen = new ArrayList<Object>();
        var times = new ArrayList<Long>();
        var strategy = new EventToOnEventInvokeStrategy() {
            @Override public void processEvent(Object event, long time) {
                seen.add(event);
                times.add(time);
            }
        };

        publisher.publishReplay(record);
        assertEquals(1, new EventQueueToEventProcessorAgent(first, strategy, "first").doWork());
        assertNotSame(record, last.peek());
        payload.setEvent("changed");
        assertEquals(1, new EventQueueToEventProcessorAgent(last, strategy, "last").doWork());
        assertEquals(2, seen.size());
        assertNotSame(seen.getFirst(), seen.getLast());
        for (Object event : seen) {
            var named = assertInstanceOf(NamedFeedEventImpl.class, assertInstanceOf(BroadcastEvent.class, event).getEvent());
            assertEquals("feed", named.eventFeedName());
            assertEquals("value", named.data());
        }
        assertEquals(List.of(42L, 42L), times);
        assertEquals(0, publisher.droppedCount());
    }

    @Test
    void unpooledReplayDropsOnlyTheFullBinding() {
        var publisher = new EventToQueuePublisher<Object>("feed");
        var full = new OneToOneConcurrentArrayQueue<Object>(2);
        var open = new OneToOneConcurrentArrayQueue<Object>(2);
        publisher.addTargetQueue(full, "full");
        publisher.addTargetQueue(open, "open");
        assertTrue(full.offer("one"));
        assertTrue(full.offer("two"));
        var record = new ReplayRecord();
        record.setEvent("value");
        record.setWallClockTime(42L);

        publisher.publishReplay(record);
        assertEquals(1, publisher.droppedCount());
        assertEquals(1, publisher.droppedCount("full"));
        assertEquals("one", full.poll());
        assertEquals("two", full.poll());
        var copy = assertInstanceOf(ReplayRecord.class, open.poll());
        assertEquals("value", copy.getEvent());
        assertEquals(42L, copy.getWallClockTime());
        assertTrue(open.isEmpty());
    }
}
