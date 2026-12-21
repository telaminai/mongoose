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
import java.util.Set;

import static com.telamin.mongoose.dutycycle.TestOwner.ACCESS;
import static org.junit.jupiter.api.Assertions.*;
import java.util.stream.Collectors;

class InMemoryEventSourceTest {
    @Test
    void sharedPublisherCannotBeReboundToAnotherFeed() {
        var flow = new com.telamin.mongoose.dispatch.EventFlowManager();
        var source = new InMemoryEventSource<>();
        var publisher = flow.registerEventSource("shared", source);
        flow.bindSharedOwner(ACCESS, source);
        assertThrows(IllegalStateException.class,
                () -> flow.registerEventSource("shared", new InMemoryEventSource<>()));
        assertSame(publisher, flow.registerEventSource("shared", source));
    }

    @Test
    void aSharedPipeAcceptsFromTwoOtherThreadsAndPublishesOnOwner() throws Exception {
        var pipe = com.telamin.mongoose.connector.memory.HandlerPipe.<String>of("pipe");
        var source = pipe.getSource();
        var flow = new com.telamin.mongoose.dispatch.EventFlowManager();
        var output = flow.registerEventSource("pipe", source);
        var queue = new org.agrona.concurrent.OneToOneConcurrentArrayQueue<Object>(4);
        source.setOutput(output);
        output.addTargetQueue(queue, "out");
        StagedInput.of(source).bindSharedOwner(ACCESS, Thread.currentThread());
        source.start();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> pipe.sink().accept("first"));
            var b = pool.submit(() -> pipe.sink().accept("second"));
            a.get(2, java.util.concurrent.TimeUnit.SECONDS);
            b.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(queue.isEmpty());
            source.doWork();
            assertEquals(Set.of("first", "second"), Set.of(queue.poll(), queue.poll()));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void twoSharedSourcesCanOverflowTheSameQueueEvenInOneTurn() throws Exception {
        var flow = new com.telamin.mongoose.dispatch.EventFlowManager();
        var queue = new org.agrona.concurrent.OneToOneConcurrentArrayQueue<Object>(32);
        long dropped = 0;
        for (String name : List.of("a", "b")) {
            var source = new InMemoryEventSource<Integer>();
            source.setName(name);
            var publisher = flow.registerEventSource(name, source);
            flow.bindSharedOwner(ACCESS, source);
            StagedInput.of(source).bindSharedOwner(ACCESS, Thread.currentThread());
            source.setOutput(publisher);
            publisher.addTargetQueue(queue, "shared");
            source.start();
            for (int i = 0; i < 64; i++) source.offer(i);
            source.doWork();
            assertTrue(StagedInput.of(source).empty());
            dropped += publisher.droppedCount();
        }
        assertEquals(32, queue.size());
        assertEquals(96, dropped);
    }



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

        StagedInput.of(source).bindSharedOwner(ACCESS, Thread.currentThread());
        // One shared thread: no reader can drain the queue until the feed yields.
        int received = 0;
        com.telamin.mongoose.control.AgentThreads.enter(this);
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
    void dedicatedStrictSourceYieldsForFenceThenPublishesTheRemainder() throws Exception {
        class Strict extends InMemoryEventSource<Integer> implements com.telamin.mongoose.service.DrainingEventSource {
            @Override public void stopAdmitting() {}
        }
        var source = new Strict();
        var publisher = new EventToQueuePublisher<Integer>("strict");
        var queue = new OneToOneConcurrentArrayQueue<Object>(256);
        publisher.addTargetQueue(queue, "reader");
        source.setOutput(publisher);
        source.start();
        source.startComplete();
        for (int i = 0; i < 129; i++) source.offer(i);
        Assertions.assertEquals(64, source.doWork());
        var staging = StagedInput.of(source);
        staging.fenceForDrain(com.telamin.mongoose.dutycycle.TestOwner.ACCESS, System.nanoTime());
        Assertions.assertFalse(staging.tryOffer(130));
        Assertions.assertEquals(64, source.doWork());
        Assertions.assertEquals(1, source.doWork());
        Assertions.assertTrue(staging.empty());
        Assertions.assertEquals(0, staging.discarded());
        Assertions.assertEquals(129, queue.size());
    }

    @Test
    void manuallyPumpedOnAnOrdinaryProcessorStillDrainsToEmpty() throws Exception {
        var source = new InMemoryEventSource<Integer>();
        var publisher = new EventToQueuePublisher<Integer>("ordinary");
        var queue = new OneToOneConcurrentArrayQueue<Object>(256);
        publisher.addTargetQueue(queue, "ordinary-reader");
        source.setOutput(publisher);
        source.start();
        source.startComplete();
        for (int i = 0; i < 129; i++) source.offer(i);
        com.telamin.mongoose.control.AgentThreads.enter(this);
        try {
            Assertions.assertEquals(129, source.doWork());
            Assertions.assertEquals(129, queue.size());
        } finally {
            com.telamin.mongoose.control.AgentThreads.exit();
        }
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
