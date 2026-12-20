/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.connector.memory;

import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.mongoose.dispatch.EventToQueuePublisher;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

class InMemoryEventSourceTest {

    @Test
    void aBackloggedFeedYieldsToItsReaderBeforeFillingTheSameQueueTwice() throws Exception {
        var source = new InMemoryEventSource<Integer>();
        var publisher = new EventToQueuePublisher<Integer>("shared");
        var queue = new OneToOneConcurrentArrayQueue<Object>(64);
        publisher.addTargetQueue(queue, "same-thread-reader");
        source.setOutput(publisher);
        source.start();
        source.startComplete();
        for (int i = 0; i < 129; i++) source.offer(i);

        // One shared thread: no reader can drain the queue until the feed yields.
        int received = 0;
        com.telamin.mongoose.control.AgentThreads.enterProcessor(this);
        try {
            for (int n; (n = source.doWork()) != 0; ) {
                Assertions.assertTrue(n > 0 && n <= queue.capacity(), "one turn must be bounded: " + n);
                for (int i = 0; i < n; i++) Assertions.assertEquals(received++, queue.poll());
            }
        } finally {
            com.telamin.mongoose.control.AgentThreads.exit();
        }
        Assertions.assertEquals(129, received);
        Assertions.assertEquals(0, publisher.droppedCount());
    }

    @Test
    void testOffer_cacheThenPublish_andEventLog() throws Exception {
        // Arrange
        InMemoryEventSource<String> src = new InMemoryEventSource<>();
        src.setCacheEventLog(true);

        // Inject target queue via publisher
        EventToQueuePublisher<String> eventToQueue = new EventToQueuePublisher<>("inMemoryEventFeed");
        OneToOneConcurrentArrayQueue<Object> targetQueue = new OneToOneConcurrentArrayQueue<>(128);
        eventToQueue.addTargetQueue(targetQueue, "outputQueue");
        src.setOutput(eventToQueue);

        // Pre-start: offer items to be cached
        src.offer("item 1");
        src.offer("item 2");

        // Start lifecycle - before startComplete, doWork should cache items
        src.start();
        int cached = src.doWork();
        Assertions.assertEquals(2, cached);

        // startComplete should replay cached eventLog to queues
        src.startComplete();

        ArrayList<Object> drained = new ArrayList<>();
        targetQueue.drainTo(drained, 100);
        Assertions.assertIterableEquals(List.of("item 1", "item 2"), drained.stream().map(Object::toString).collect(Collectors.toList()));

        // Append more and publish via doWork
        src.offer("item 3");
        src.offer("item 4");

        // No new items until doWork
        drained.clear();
        targetQueue.drainTo(drained, 100);
        Assertions.assertTrue(drained.isEmpty());

        int published = src.doWork();
        Assertions.assertEquals(2, published);
        targetQueue.drainTo(drained, 100);
        Assertions.assertIterableEquals(List.of("item 3", "item 4"), drained.stream().map(Object::toString).collect(Collectors.toList()));

        // The event log holds what was cached before startComplete, and stops growing after it (#59)
        List<String> eventLogData = eventToQueue.getEventLog()
                .stream().map(NamedFeedEvent::data).map(Object::toString).collect(Collectors.toList());
        Assertions.assertIterableEquals(List.of("item 1", "item 2"), eventLogData);
    }
}
