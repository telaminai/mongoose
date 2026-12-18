// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.mongoose.control.AgentThreads;
import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.PoolStats;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class PublisherOwnershipTest extends DispatchPoolFixture {
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");

    private static void assertNoLateRelease(ObjectPool<?> pool) {
        var stats = new PoolStats();
        pool.stats(stats);
        assertEquals(0, stats.lateRelease);
    }

    private IllegalStateException assertDeferredFailure(Runnable nested) {
        publisher.setCacheEventLog(true);
        publisher.acknowledgeWith((sequence, position) -> {});
        var queue = new OneToOneConcurrentArrayQueue<Object>(2) {
            @Override public boolean offer(Object event) {
                nested.run();
                return super.offer(event);
            }
        };
        publisher.addTargetQueue(queue, "reader");

        var failure = assertThrows(IllegalStateException.class, () -> publisher.publish("outer"));
        assertEquals("outer", queue.poll());
        assertTrue(queue.isEmpty());
        assertEquals(1, publisher.getSequenceNumber());
        assertEquals(1, publisher.getEventLog().size());
        assertEquals("outer", publisher.getEventLog().getFirst().data());
        return failure;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deferredRefusalReleasesOnlyTheAcceptedReference(boolean positioned) {
        Item item = pool.acquire();
        item.getPoolTracker().acquireReference();

        assertDeferredFailure(() -> {
            if (positioned) publisher.cache(item, 42);
            else publisher.cache(item);
        });

        item.assertOwned();
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }

    @Test
    void synchronousRefusalLeavesBothReferencesWithTheirHolders() {
        publisher.setCacheEventLog(true);
        Item item = pool.acquire();
        var tracker = item.getPoolTracker();
        tracker.acquireReference();

        assertThrows(IllegalStateException.class, () -> publisher.cache(item));
        assertEquals(0, publisher.getSequenceNumber());
        assertTrue(publisher.getEventLog().isEmpty());
        assertEquals(2, tracker.currentRefCount());
        tracker.releaseReference();
        item.assertOwned();
        tracker.releaseReference();
        item.assertReturned(pool);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusalAfterRemappingReleasesTheOutputNotTheInputAgain(boolean deferred) {
        var outputs = Pools.SHARED.getOrCreate(Output.class, Output::new, Output::reset, 1, 1);
        Item input = pool.acquire();
        Output output = outputs.acquire();
        input.getPoolTracker().acquireReference();
        output.getPoolTracker().acquireReference();
        publisher.setDataMapper(value -> value == input ? output : value);

        if (deferred) {
            assertDeferredFailure(() -> publisher.publishOrCache(input));
        } else {
            publisher.setCacheEventLog(true);
            assertThrows(IllegalStateException.class, () -> publisher.cache(input));
            assertEquals(0, publisher.getSequenceNumber());
            assertTrue(publisher.getEventLog().isEmpty());
        }

        input.assertOwned();
        output.assertOwned();
        input.getPoolTracker().releaseReference();
        output.getPoolTracker().releaseReference();
        input.assertReturned(pool);
        output.assertReturned(outputs);
    }

    @Test
    void deferredReplacementFailureDoesNotReleaseAnAlreadyDetachedItem() {
        var first = new AtomicBoolean(true);
        var failure = new IllegalStateException("replacement");
        var outputs = Pools.SHARED.getOrCreate(Output.class, () -> {
            if (first.getAndSet(false)) return new Output();
            throw failure;
        }, Output::reset, 1, 1);
        Output output = outputs.acquire();

        assertSame(failure, assertDeferredFailure(() -> publisher.cache(output)));
        assertTrue(output.getPoolTracker().isDetached());
        assertNoLateRelease(outputs);
    }

    @Test
    void mappedRefusalOnAgentWithoutSpareReturnsBothIndependentBorrows() {
        var outputs = Pools.SHARED.getOrCreate(Output.class, Output::new, Output::reset, 1, 1);
        Item input = pool.acquire();
        Output output = outputs.acquire();
        publisher.setDataMapper(ignored -> output);
        publisher.setCacheEventLog(true);
        AgentThreads.enter(this);
        try {
            assertThrows(IllegalStateException.class, () -> publisher.cache(input));
        } finally {
            AgentThreads.exit();
        }
        input.assertReturned(pool);
        output.assertReturned(outputs);
        assertEquals(0, publisher.getSequenceNumber());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void fatalInputResetReleasesTheIndependentResultAndRemainsPrimary(boolean outputFails, boolean wrapped) {
        var outputs = Pools.SHARED.getOrCreate(Output.class, Output::new, Output::reset, 1, 1);
        Item input = pool.acquire();
        Output output = outputs.acquire();
        var primary = new VirtualMachineError("input") {};
        var secondary = new VirtualMachineError("output") {};
        input.afterReset = () -> { throw primary; };
        if (outputFails) output.afterReset = () -> { throw secondary; };
        publisher.setDataMapper(ignored -> wrapped ? new NamedFeedEventImpl<>("feed").data(output) : output);

        assertSame(primary, assertThrows(VirtualMachineError.class, () -> publisher.publish(input)));
        assertEquals(0, publisher.getSequenceNumber());
        assertEquals(1, input.resets);
        assertEquals(0, input.getPoolTracker().currentRefCount());
        if (outputFails) {
            assertArrayEquals(new Throwable[]{secondary}, primary.getSuppressed());
            assertEquals(1, output.resets);
            assertEquals(0, output.getPoolTracker().currentRefCount());
            assertEquals(0, outputs.availableCount());
        } else {
            assertEquals(0, primary.getSuppressed().length);
            output.assertReturned(outputs);
        }
        assertNoLateRelease(pool);
        assertNoLateRelease(outputs);
    }

    @Test
    void fatalInputResetEscapesAnOrdinaryMapperFailure() {
        Item input = pool.acquire();
        var mapping = new IllegalArgumentException("mapping");
        var fatal = new VirtualMachineError("input") {};
        publisher.setDataMapper(ignored -> { throw mapping; });
        input.afterReset = () -> { throw fatal; };

        assertSame(fatal, assertThrows(VirtualMachineError.class, () -> publisher.publish(input)));
        assertArrayEquals(new Throwable[]{mapping}, fatal.getSuppressed());
        assertEquals(0, publisher.getSequenceNumber());
        assertEquals(1, input.resets);
        assertEquals(0, input.getPoolTracker().currentRefCount());
        assertNoLateRelease(pool);
    }
}
