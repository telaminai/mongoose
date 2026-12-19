/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.fluxtion.runtime.event.BroadcastEvent;
import com.telamin.fluxtion.runtime.event.ReplayRecord;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.replay.EventCodec;
import com.telamin.mongoose.replay.InMemoryEventJournal;
import com.telamin.mongoose.service.counters.MongooseCounter;
import com.telamin.mongoose.service.error.DefaultErrorReporter;
import com.telamin.mongoose.service.error.ErrorEvent;
import com.telamin.mongoose.service.error.ErrorReporting;
import com.telamin.mongoose.service.EventSource;
import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.PoolAware;
import com.telamin.mongoose.service.pool.impl.PoolTracker;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Validates that when cacheEventLog == true, the publisher detaches the pooled
 * instance from the pool (removeFromPool) and caches the original object while
 * replacing it in the underlying pool with a fresh instance.
 */
public class EventToQueuePublisherCacheDetachTest {

    static class PooledMsg implements PoolAware {
        private final PoolTracker<PooledMsg> tracker = new PoolTracker<>();
        int payload;

        @Override
        public PoolTracker<PooledMsg> getPoolTracker() {
            return tracker;
        }

        @Override
        public String toString() {
            return "PooledMsg{" + payload + '}';
        }
    }

    @AfterEach
    void cleanup() {
        Pools.SHARED.remove(PooledMsg.class);
    }

    @Test
    void brokenResetReporterDoesNotLoseMappedOutput() {
        var pool = Pools.SHARED.getOrCreate(PooledMsg.class, PooledMsg::new, item -> {
            if (item.payload == 7) throw new IllegalArgumentException("reset");
        }, 2);
        var publisher = new EventToQueuePublisher<PooledMsg>("map");
        var queue = new OneToOneConcurrentArrayQueue<Object>(2);
        publisher.addTargetQueue(queue, "target");
        var input = pool.acquire();
        input.payload = 7;
        var output = pool.acquire();
        publisher.setDataMapper(item -> output);
        var original = ErrorReporting.getReporter();
        try {
            ErrorReporting.setReporter(new DefaultErrorReporter() {
                @Override public void report(ErrorEvent event) { throw new IllegalStateException("report"); }
            });
            publisher.publish(input);
        } finally {
            ErrorReporting.setReporter(original);
        }
        assertSame(output, queue.poll());
        output.getPoolTracker().releaseReference();
        assertEquals(1, pool.availableCount());
        var first = pool.tryAcquire();
        var second = pool.tryAcquire();
        assertNotNull(first);
        assertNotNull(second);
        assertNull(pool.tryAcquire());
        first.getPoolTracker().releaseReference();
        second.getPoolTracker().releaseReference();
    }

    @Test
    void failedPublicationCounterCannotConsumeCapacity() {
        var pool = Pools.SHARED.getOrCreate(PooledMsg.class, PooledMsg::new, null, 1);
        var publisher = new EventToQueuePublisher<PooledMsg>("counter", new MongooseCounter() {
            public long increment() { throw new IllegalStateException("counter"); }
            public long incrementRelease() { return increment(); }
            public long get() { return 0; }
            public void setOrdered(long value) { }
        });
        assertThrows(IllegalStateException.class, () -> publisher.publish(pool.acquire()));
        assertEquals(1, pool.availableCount());
    }

    @Test
    void journalFailureDoesNotFormatThePayloadOrStrandItsPosition() {
        var pool = Pools.SHARED.getOrCreate(PooledMsg.class, () -> new PooledMsg() {
            @Override public String toString() { throw new IllegalStateException("format"); }
        }, null, 1);
        var publisher = new EventToQueuePublisher<PooledMsg>("cache");
        publisher.setCacheEventLog(true);
        publisher.journal(new InMemoryEventJournal(), new EventCodec() {
            public byte[] encode(Object item) { throw new IllegalArgumentException("codec"); }
            public Object decode(byte[] bytes) { throw new UnsupportedOperationException(); }
        });
        var queue = new OneToOneConcurrentArrayQueue<Object>(2);
        publisher.addTargetQueue(queue, "reader");
        var positions = new java.util.ArrayList<Object>();
        publisher.acknowledgeWith(new com.telamin.mongoose.service.delivery.SourceCommitter<Object>() {
            @Override public void acknowledged(long sequence, Object position) { positions.add(position); }
        });
        publisher.cache(pool.acquire(), 10L);
        assertNotNull(publisher.journalBroken());
        publisher.startComplete();
        assertEquals(0, publisher.pollAcknowledgements());
        assertNotNull(queue.poll());
        publisher.pollAcknowledgements();
        assertEquals(java.util.List.of(10L), positions);
        assertEquals(1, pool.availableCount());
    }

    @Test
    void wrappingTransfersTheReferenceButTheRetainedLogCannotKeepIt() {
        var pool = Pools.SHARED.getOrCreate(PooledMsg.class, PooledMsg::new, m -> m.payload = 0, 1);
        var publisher = new EventToQueuePublisher<PooledMsg>("wrap");
        var queue = new OneToOneConcurrentArrayQueue<Object>(8);
        publisher.addTargetQueue(queue, "reader");
        publisher.setDataMapper(m -> new NamedFeedEventImpl<PooledMsg>("wrap").data(m));
        publisher.setCacheEventLog(true);
        publisher.setRetainEventLogAfterStart(true);
        publisher.startComplete();

        PooledMsg input = pool.acquire();
        input.payload = 7;
        long before = PoolTracker.lateReleaseCount();
        assertThrows(IllegalArgumentException.class, () -> publisher.publish(input));
        assertEquals(before, PoolTracker.lateReleaseCount());
        assertTrue(queue.isEmpty());
        assertTrue(publisher.getEventLog().isEmpty());
        assertEquals(0, publisher.getSequenceNumber());
        assertSame(input, pool.tryAcquire());
        publisher.setRetainEventLogAfterStart(false);
        input.payload = 7;
        publisher.publish(input);
        var queued = assertInstanceOf(NamedFeedEvent.class, queue.poll());
        assertSame(input, queued.data());
        assertEquals(7, input.payload);
        assertNull(pool.tryAcquire());
        input.getPoolTracker().releaseReference();
        var next = pool.tryAcquire();
        assertSame(input, next);
        next.payload = 99;
        assertTrue(publisher.getEventLog().isEmpty());
        next.getPoolTracker().releaseReference();
    }

    @Test
    void mapperClearingTheEnvelopeCannotLoseTheInputReference() {
        var pool = Pools.SHARED.getOrCreate(PooledMsg.class, PooledMsg::new, null, 1);
        var publisher = new EventToQueuePublisher<NamedFeedEventImpl<PooledMsg>>("clear");
        publisher.setDataMapper(n -> {
            n.data(null);
            return null;
        });
        var wrapper = new NamedFeedEventImpl<PooledMsg>("in");
        wrapper.data(pool.acquire());
        publisher.publish(wrapper);
        assertEquals(1, pool.availableCount());
    }

    @Test
    void queueAndReaderAgreeOnNestedAndReplayOwners() {
        var pool = Pools.SHARED.getOrCreate(PooledMsg.class, PooledMsg::new, null, 1);
        var publisher = new EventToQueuePublisher<Object>("fanout");
        var a = new OneToOneConcurrentArrayQueue<Object>(2);
        var b = new OneToOneConcurrentArrayQueue<Object>(2);
        publisher.addTargetQueue(a, "a");
        publisher.addTargetQueue(b, "b");
        publisher.setEventWrapStrategy(EventSource.EventWrapStrategy.SUBSCRIPTION_NAMED_EVENT);
        publisher.publish(new NamedFeedEventImpl<PooledMsg>("in").data(pool.acquire()));
        checkHolders(pool, a, b);
        publisher.publish(new BroadcastEvent(pool.tryAcquire()));
        checkHolders(pool, a, b);
        var first = new ReplayRecord();
        first.setEvent(pool.tryAcquire());
        first.setWallClockTime(1);
        publisher.publishReplay(first);
        checkHolders(pool, a, b);

        assertTrue(a.offer("full"));
        assertTrue(a.offer("full"));
        var second = new ReplayRecord();
        second.setEvent(pool.tryAcquire());
        second.setWallClockTime(2);
        publisher.publishReplay(second);
        assertEquals(1, publisher.droppedCount("a"));
        assertNull(pool.tryAcquire());
        discard(b);
        assertEquals(1, pool.availableCount());
    }

    private void checkHolders(ObjectPool<PooledMsg> pool, OneToOneConcurrentArrayQueue<Object> a,
                              OneToOneConcurrentArrayQueue<Object> b) {
        assertEquals(1, a.size());
        assertEquals(1, b.size());
        assertEquals(0, pool.availableCount());
        discard(a);
        assertEquals(0, pool.availableCount());
        discard(b);
        assertEquals(1, pool.availableCount());
    }

    private void discard(OneToOneConcurrentArrayQueue<Object> queue) {
        new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "stopped").onClose();
    }

    @Test
    void failedEnvelopeCleanupPreservesMappingFailure() {
        var mapping = new IllegalArgumentException("mapping");
        var reset = new AssertionError("reset");
        var pool = Pools.SHARED.getOrCreate(PooledMsg.class, PooledMsg::new, item -> {
            if (item.payload == 7) throw reset;
        }, 1, 1);
        var publisher = new EventToQueuePublisher<Object>("map");
        var input = pool.acquire();
        input.payload = 7;
        var envelope = new NamedFeedEventImpl<PooledMsg>("in").data(input);
        publisher.setDataMapper(item -> {
            envelope.data(null);
            throw mapping;
        });

        assertSame(reset, assertThrows(AssertionError.class, () -> publisher.publish(envelope)));
        assertArrayEquals(new Throwable[]{mapping}, reset.getSuppressed());
        var replacement = pool.tryAcquire();
        assertNotNull(replacement);
        assertNotSame(input, replacement);
        replacement.getPoolTracker().releaseReference();
    }

    @Test
    void mappingAwayOrRejectingANamedInputReleasesItsPayload() {
        var pool = Pools.SHARED.getOrCreate(PooledMsg.class, PooledMsg::new, null, 1);
        var publisher = new EventToQueuePublisher<Object>("map");
        publisher.setDataMapper(m -> null);
        publisher.publish(new NamedFeedEventImpl<PooledMsg>("in").data(pool.acquire()));
        assertEquals(1, pool.availableCount());
        publisher.setDataMapper(m -> { throw new IllegalArgumentException("mapping"); });
        publisher.publish(new NamedFeedEventImpl<PooledMsg>("in").data(pool.acquire()));
        assertEquals(1, pool.availableCount());
    }

    @Test
    public void cache_detaches_from_pool_and_replaces_instance() {
        // Small pool
        ObjectPool<PooledMsg> pool = Pools.SHARED.getOrCreate(PooledMsg.class, PooledMsg::new, m -> m.payload = 0, 2);

        // Prepare publisher with caching enabled and one drainable queue
        EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("cacheDetachTest");
        publisher.setCacheEventLog(true);
        OneToOneConcurrentArrayQueue<Object> q = new OneToOneConcurrentArrayQueue<>(8);
        publisher.addTargetQueue(q, "q1");

        // Acquire pooled object and publish
        PooledMsg msg = pool.acquire();
        msg.payload = 7;
        publisher.cache(msg);

        // The event will have been dispatched; cached event should hold the same instance
        List<NamedFeedEvent<?>> log = publisher.getEventLog();
        assertEquals(1, log.size(), "one cached event expected");
        Object cached = log.get(0).data();
        assertSame(msg, cached, "cached data should be the original pooled instance");

        // After detach, returning the original instance should be a no-op; pool should still have a replacement available
        msg.getPoolTracker().returnToPool();
        assertTrue(pool.availableCount() >= 1, "pool should have at least one available instance from replacement");

        // A subsequent acquire should not return the detached instance
        PooledMsg next = pool.acquire();
        assertNotSame(msg, next, "pool should provide a fresh instance, not the detached one");
    }
}
