/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.connector.memory;

import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.mongoose.dispatch.EventToQueuePublisher;
import com.telamin.mongoose.control.AgentThreads;
import com.telamin.mongoose.service.feedstatus.FeedState;
import com.telamin.mongoose.service.pool.impl.BasePoolAware;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

class InMemoryEventSourceTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void noSpareKeepsMappedHeadUntilLiveWithoutRemappingOrOvertaking(boolean mapToBorrow) throws Exception {
        class Message extends BasePoolAware {}
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, null, 1, 1);
        try {
            var source = new InMemoryEventSource<Object>();
            var publisher = new EventToQueuePublisher<Object>("feed");
            var queue = new OneToOneConcurrentArrayQueue<Object>(4);
            publisher.addTargetQueue(queue, "reader");
            var mapped = new ArrayList<Object>();
            publisher.setDataMapper(event -> {
                mapped.add(event);
                return "map".equals(event) ? pool.tryAcquire() : event;
            });
            source.setOutput(publisher);
            source.setCacheEventLog(true);
            source.start();
            pool.prefill(1);
            Object input = mapToBorrow ? "map" : pool.acquire();
            source.offer(input);
            source.offer("later");
            AgentThreads.enter(source);
            try {
                Assertions.assertEquals(0, source.doWork());
                Assertions.assertEquals(0, source.doWork());
                Assertions.assertEquals(0, publisher.getSequenceNumber());
                Assertions.assertTrue(queue.isEmpty());
                Assertions.assertEquals(0, pool.availableCount());
                source.startComplete();
                Assertions.assertEquals(FeedState.BEHIND, publisher.feedPosition().status().state());
                Assertions.assertEquals(2, source.doWork());
                Assertions.assertEquals(FeedState.CAUGHT_UP, publisher.feedPosition().status().state());
            } finally {
                AgentThreads.exit();
            }
            Assertions.assertEquals(List.of(input, "later"), mapped);
            var delivered = Assertions.assertInstanceOf(Message.class, queue.poll());
            Assertions.assertEquals(1, delivered.getPoolTracker().currentRefCount());
            delivered.getPoolTracker().releaseReference();
            Assertions.assertEquals(1, pool.availableCount());
            Assertions.assertEquals("later", queue.poll());
            Assertions.assertTrue(queue.isEmpty());
            Assertions.assertEquals(0, source.eventLog().length);
        } finally {
            Pools.SHARED.remove(Message.class);
        }
    }

    @Test
    void recursiveDrainCannotOvertakeOrReplaceAStartupHead() throws Exception {
        class Message extends BasePoolAware {}
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, null, 2, 1);
        try {
            var source = new InMemoryEventSource<Message>();
            var publisher = new EventToQueuePublisher<Message>("feed");
            var queue = new OneToOneConcurrentArrayQueue<Object>(4);
            publisher.addTargetQueue(queue, "reader");
            var first = pool.acquire();
            var second = pool.acquire();
            publisher.setDataMapper(event -> {
                if (event == first) {
                    try { source.doWork(); } catch (Exception ex) { throw new AssertionError(ex); }
                }
                return event;
            });
            source.setOutput(publisher);
            source.setCacheEventLog(true);
            source.start();
            source.offer(first);
            source.offer(second);
            AgentThreads.enter(source);
            try {
                Assertions.assertEquals(0, source.doWork());
                source.startComplete();
                Assertions.assertEquals(2, source.doWork());
            } finally {
                AgentThreads.exit();
            }
            Assertions.assertSame(first, queue.poll());
            Assertions.assertSame(second, queue.poll());
            first.getPoolTracker().releaseReference();
            second.getPoolTracker().releaseReference();
            Assertions.assertEquals(2, pool.availableCount());
        } finally {
            Pools.SHARED.remove(Message.class);
        }
    }

    @Test
    void resetDuringShutdownCannotPublishAnotherBorrow() {
        class Message extends BasePoolAware { Runnable reset = () -> {}; }
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, m -> m.reset.run(), 2, 1);
        try {
            var source = new InMemoryEventSource<Message>();
            var publisher = new EventToQueuePublisher<Message>("feed");
            var queue = new OneToOneConcurrentArrayQueue<Object>(2);
            publisher.addTargetQueue(queue, "reader");
            source.setOutput(publisher);
            source.start();
            source.startComplete();
            var first = pool.acquire();
            var second = pool.acquire();
            var refused = new java.util.concurrent.atomic.AtomicBoolean();
            first.reset = () -> {
                try { source.publishNow(second); }
                catch (IllegalStateException expected) { refused.set(true); }
            };
            source.offer(first);
            source.onClose();
            Assertions.assertTrue(refused.get());
            Assertions.assertTrue(queue.isEmpty());
            Assertions.assertEquals(1, second.getPoolTracker().currentRefCount());
            second.getPoolTracker().releaseReference();
            Assertions.assertEquals(2, pool.availableCount());
        } finally {
            Pools.SHARED.remove(Message.class);
        }
    }

    @Test
    void shutdownReturnsTheParkedHeadAndQueuedTailExactlyOnce() throws Exception {
        class Message extends BasePoolAware {}
        var pool = Pools.SHARED.getOrCreate(Message.class, Message::new, null, 2, 1);
        try {
            var source = new InMemoryEventSource<Message>();
            source.setOutput(new EventToQueuePublisher<Message>("feed"));
            source.setCacheEventLog(true);
            source.start();
            source.offer(pool.acquire());
            source.offer(pool.acquire());
            AgentThreads.enter(source);
            try {
                Assertions.assertEquals(0, source.doWork());
                source.onClose();
                source.onClose();
            } finally {
                AgentThreads.exit();
            }
            Assertions.assertEquals(2, pool.availableCount());
            var next = pool.tryAcquire();
            Assertions.assertNotNull(next);
            Assertions.assertThrows(IllegalStateException.class, () -> source.offer(next));
            Assertions.assertEquals(1, next.getPoolTracker().currentRefCount());
            next.getPoolTracker().releaseReference();
        } finally {
            Pools.SHARED.remove(Message.class);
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
