package com.telamin.mongoose.service.pool.impl;

import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import com.telamin.mongoose.service.pool.PoolAware;
import org.junit.jupiter.api.Test;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.EventFeedConfig;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.dutycycle.ComposingServiceAgent;
import com.telamin.mongoose.service.DrainingEventSource;
import com.telamin.mongoose.service.scheduler.DeadWheelScheduler;
import org.agrona.concurrent.AgentTerminationException;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import com.telamin.mongoose.connector.memory.StagedInput;

import java.util.concurrent.atomic.AtomicInteger;

import static com.telamin.mongoose.dutycycle.TestOwner.ACCESS;
import static org.junit.jupiter.api.Assertions.*;

class StagedInputDiscardTest {
    private static final class Item implements PoolAware {
        final PoolTracker<Item> tracker = new PoolTracker<>();
        public PoolTracker<Item> getPoolTracker() { return tracker; }
    }

    @Test
    void discardReleasesOneReferencePerAcceptedInputEvenOnRetry() {
        var feed = new InMemoryEventSource<Object>();
        StagedInput.of(feed).bindSharedOwner(ACCESS, Thread.currentThread());
        var resets = new AtomicInteger();
        var late = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, item -> {
            resets.incrementAndGet();
            if (StagedInput.of(feed).tryOffer(item)) late.incrementAndGet();
        }, 3, 1);
        var first = pool.acquire();
        var second = pool.acquire();
        var refused = pool.acquire();
        first.tracker.acquireReference(); // a different holder must survive discard
        feed.offer(first);
        assertTrue(StagedInput.of(feed).tryOffer(new NamedFeedEventImpl<>("wrapped").data(second)));
        StagedInput.of(feed).fenceForDrain(ACCESS, Long.MAX_VALUE);
        assertFalse(StagedInput.of(feed).tryOffer(refused));
        assertThrows(IllegalStateException.class, () -> feed.offer(refused));
        StagedInput.of(feed).discardStaged(ACCESS, 1);
        assertFalse(StagedInput.of(feed).empty());
        assertEquals(1, first.tracker.currentRefCount());
        StagedInput.of(feed).fenceForDrain(ACCESS, Long.MAX_VALUE);
        StagedInput.of(feed).discardStaged(ACCESS, 8);
        StagedInput.of(feed).discardStaged(ACCESS, 8);
        assertTrue(StagedInput.of(feed).empty());
        assertEquals(2, StagedInput.of(feed).discarded());
        assertEquals(0, StagedInput.of(feed).releaseFailures());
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
        StagedInput.of(feed).fenceForDrain(ACCESS, Long.MAX_VALUE);
        StagedInput.of(feed).discardStaged(ACCESS, 2);
        assertEquals(2, StagedInput.of(feed).discarded());
        assertEquals(0, StagedInput.of(feed).published());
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
        assertFalse(StagedInput.of(feed).tryOffer("late"));
        assertEquals(2, StagedInput.of(feed).discarded());
        assertEquals(0, StagedInput.of(feed).published());
        assertEquals(0, StagedInput.of(feed).releaseFailures());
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
        StagedInput.of(feed).bindSharedOwner(ACCESS, Thread.currentThread());
        var attempts = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, ignored -> {}, 1, 1);
        feed.offer((PoolAware) () -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("tracker unavailable");
        });
        feed.offer(pool.acquire());
        StagedInput.of(feed).fenceForDrain(ACCESS, Long.MAX_VALUE);
        StagedInput.of(feed).discardStaged(ACCESS, 10);
        StagedInput.of(feed).discardStaged(ACCESS, 10);
        assertEquals(1, attempts.get());
        assertEquals(1, StagedInput.of(feed).releaseFailures());
        assertEquals(2, StagedInput.of(feed).discarded());
        assertEquals(1, pool.availableCount());
    }

    @Test
    void preStartShutdownFencesDedicatedStrictGroupsBeforeAnyReset() {
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var feeds = java.util.List.of(new FailedFeed(), new FailedFeed());
        var resets = new AtomicInteger();
        var admitted = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, item -> {
            resets.incrementAndGet();
            for (var feed : feeds) if (StagedInput.of(feed).tryOffer("late")) admitted.incrementAndGet();
        }, 3, 1);
        var items = java.util.List.of(pool.acquire(), pool.acquire(), pool.acquire());
        for (int i = 0; i < feeds.size(); i++) {
            var feed = feeds.get(i);
            feed.setName("feed" + i);
            server.registerWorkerService(EventFeedConfig.builder().name(feed.getName()).instance(feed)
                    .agent("group" + i, new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
            feed.offer(items.get(i));
        }
        feeds.getFirst().offer(items.getLast());
        assertTrue(server.shutdown().complete());
        assertTrue(server.shutdown().complete());
        assertEquals(3, resets.get());
        assertEquals(0, admitted.get());
        for (var item : items) assertEquals(0, item.tracker.currentRefCount());
        for (var feed : feeds) {
            assertFalse(feed.attempted);
            var input = StagedInput.of(feed);
            assertFalse(input.tryOffer("late"));
            assertEquals(input.accepted(), input.discarded());
        }
        assertTrue(server.lastShutdownReport().warnings().contains("group0: feed0 discarded 2 staged items"));
    }

    enum End { TERMINATION, ERROR, STANDALONE, JOINED_OWNER }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(End.class)
    void terminalCloseReleasesActivatedStrictStaging(End end) throws Exception {
        class Strict extends InMemoryEventSource<Object> implements DrainingEventSource {
            public void stopAdmitting() { }
        }
        var strict = new Strict();
        var sibling = new Strict() {
            @Override public int doWork() {
                if (end == End.ERROR) throw new AssertionError("sibling");
                throw new AgentTerminationException();
            }
        };
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, item -> resets.incrementAndGet(), 3, 1);
        var items = java.util.List.of(pool.acquire(), pool.acquire(), pool.acquire());
        items.forEach(strict::offer);
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var group = new ComposingServiceAgent("sources", new com.telamin.mongoose.dispatch.EventFlowManager(),
                server, new DeadWheelScheduler());
        if (end != End.STANDALONE) group.coHostedBy("pg");
        for (var source : java.util.List.of(sibling, strict)) {
            source.setName(source == strict ? "strict" : "sibling");
            group.registerServer(EventFeedConfig.builder().name(source.getName()).instance(source)
                    .agent("sources", new SleepingMillisIdleStrategy(1)).build().toServiceAgent());
        }
        try {
            if (end == End.JOINED_OWNER) {
                var owner = new java.util.concurrent.FutureTask<Void>(group::onStart, null);
                var thread = new Thread(owner);
                thread.start();
                thread.join();
                owner.get();
            } else {
                group.onStart();
                group.startComplete();
                if (end == End.ERROR) assertThrows(AssertionError.class, group::doWork);
                else assertThrows(AgentTerminationException.class, group::doWork);
            }
        } finally {
            group.onClose();
            group.onClose();
            server.shutdown();
        }
        var staging = StagedInput.of(strict);
        assertFalse(staging.tryOffer("late"));
        assertEquals(3, staging.accepted());
        assertEquals(0, staging.published());
        assertEquals(3, staging.discarded());
        assertEquals(0, staging.releaseFailures());
        assertEquals(3, resets.get());
        assertEquals(3, pool.availableCount());
        for (Item item : items) assertEquals(0, item.tracker.currentRefCount());
    }
}
