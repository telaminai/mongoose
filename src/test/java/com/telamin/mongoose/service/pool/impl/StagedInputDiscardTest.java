package com.telamin.mongoose.service.pool.impl;

import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import com.telamin.mongoose.service.pool.PoolAware;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class StagedInputDiscardTest {
    private static final class Item implements PoolAware {
        final PoolTracker<Item> tracker = new PoolTracker<>();
        public PoolTracker<Item> getPoolTracker() { return tracker; }
    }

    @Test
    void discardReleasesOneReferencePerAcceptedInputEvenOnRetry() {
        var feed = new InMemoryEventSource<Object>();
        feed.bindSharedOwner(Thread.currentThread());
        var resets = new AtomicInteger();
        var late = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, item -> {
            resets.incrementAndGet();
            if (feed.tryOffer(item)) late.incrementAndGet();
        }, 3, 1);
        var first = pool.acquire();
        var second = pool.acquire();
        var refused = pool.acquire();
        first.tracker.acquireReference(); // a different holder must survive discard
        feed.offer(first);
        assertTrue(feed.tryOffer(new NamedFeedEventImpl<>("wrapped").data(second)));
        feed.fenceInput();
        assertFalse(feed.tryOffer(refused));
        assertThrows(IllegalStateException.class, () -> feed.offer(refused));
        feed.discardStaged(1);
        assertFalse(feed.inputDrained());
        assertEquals(1, first.tracker.currentRefCount());
        feed.fenceInput();
        feed.discardStaged(8);
        feed.discardStaged(8);
        assertTrue(feed.inputDrained());
        assertEquals(2, feed.discardedCount());
        assertEquals(0, feed.discardReleaseFailures());
        assertEquals(1, first.tracker.currentRefCount());
        assertEquals(0, second.tracker.currentRefCount());
        assertEquals(1, refused.tracker.currentRefCount());
        assertEquals(1, resets.get());
        assertEquals(0, late.get());
        first.tracker.releaseReference();
        refused.tracker.releaseReference();
        assertEquals(3, pool.availableCount());
    }

    @Test
    void resetCannotPumpUnstartedInputBeingDiscarded() {
        var feed = new InMemoryEventSource<Object>();
        var pool = new ObjectPoolManager<>(Item::new, ignored -> {
            try { feed.doWork(); }
            catch (Exception e) { throw new IllegalStateException(e); }
        }, 2, 1);
        feed.offer(pool.acquire());
        feed.offer(pool.acquire());
        feed.fenceInput();
        feed.discardStaged(2);
        assertEquals(2, feed.discardedCount());
        assertEquals(0, feed.publishedCount());
        assertEquals(2, pool.availableCount());
    }

    static final class FailedFeed extends InMemoryEventSource<Object>
            implements com.telamin.mongoose.service.DrainingEventSource {
        boolean attempted;
        @Override public void onStart() { attempted = true; throw new IllegalStateException("start failed"); }
        @Override public void stopAdmitting() { fail("never activated"); }
        @Override public boolean drained() { return false; }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void unactivatedStrictInputIsReclaimedExactlyOnce(boolean start) {
        var pool = new ObjectPoolManager<>(Item::new, ignored -> {}, 2, 1);
        var feed = new FailedFeed();
        feed.setName("web");
        var held = pool.acquire();
        held.tracker.acquireReference();
        feed.offer(held);
        feed.offer(new NamedFeedEventImpl<>("nested").data(
                new com.telamin.fluxtion.runtime.event.BroadcastEvent(pool.acquire())));
        var cfg = com.telamin.mongoose.config.MongooseServerConfig.builder()
                .addThread(com.telamin.mongoose.config.ThreadConfig.builder()
                        .agentName("sources").coHostProcessorGroup("pg").build()).build();
        var server = new com.telamin.mongoose.MongooseServer(cfg);
        var group = new com.telamin.mongoose.dutycycle.ComposingServiceAgent("sources",
                new com.telamin.mongoose.dispatch.EventFlowManager(), server,
                new com.telamin.mongoose.service.scheduler.DeadWheelScheduler());
        group.coHostedBy("pg");
        group.registerServer(com.telamin.mongoose.config.EventFeedConfig.builder().name("web").instance(feed)
                .agent("sources", new org.agrona.concurrent.SleepingMillisIdleStrategy(1)).build().toServiceAgent());
        try {
            if (start) assertThrows(IllegalStateException.class, group::onStart);
        } finally {
            group.onClose();
            server.shutdown();
        }
        assertEquals(start, feed.attempted);
        assertFalse(feed.tryOffer("late"));
        assertEquals(2, feed.discardedCount());
        assertEquals(0, feed.publishedCount());
        assertEquals(0, feed.discardReleaseFailures());
        assertEquals(1, held.tracker.currentRefCount());
        held.tracker.releaseReference();
        assertEquals(2, pool.availableCount());
        var warnings = new java.util.ArrayList<String>();
        group.collectCloseWarnings(warnings);
        assertTrue(warnings.contains("sources: web discarded 2 staged items"), warnings.toString());
    }

    @Test
    void failureDoesNotReplayCleanupOrSkipTheNextInput() {
        var feed = new InMemoryEventSource<Object>();
        feed.bindSharedOwner(Thread.currentThread());
        var attempts = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, ignored -> {}, 1, 1);
        feed.offer((PoolAware) () -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("tracker unavailable");
        });
        feed.offer(pool.acquire());
        feed.fenceInput();
        feed.discardStaged(10);
        feed.discardStaged(10);
        assertEquals(1, attempts.get());
        assertEquals(1, feed.discardReleaseFailures());
        assertEquals(2, feed.discardedCount());
        assertEquals(1, pool.availableCount());
    }
}
