// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.BroadcastEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.replay.EventCodec;
import com.telamin.mongoose.replay.InMemoryEventJournal;
import com.telamin.mongoose.service.error.DefaultErrorReporter;
import com.telamin.mongoose.service.error.ErrorReporting;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class PooledMappingContract extends DispatchPoolFixture {
    private final Logger logger = Logger.getLogger(EventToQueuePublisher.class.getName());
    private final Level previousLevel = logger.getLevel();
    private final EventToQueuePublisher<Object> publisher = new EventToQueuePublisher<>("feed");
    private final OneToOneConcurrentArrayQueue<Object> queue = new OneToOneConcurrentArrayQueue<>(2);

    @AfterEach
    void restoreLogging() {
        logger.setLevel(previousLevel);
    }

    private void submit(Item item, boolean cache) {
        if (cache) publisher.cache(item);
        else publisher.publish(item);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mapperFailureReportsTheCauseWithoutFormattingTheReturnedInput(boolean cache) {
        var failure = new IllegalStateException("mapper failed");
        var previous = ErrorReporting.getReporter();
        var errors = new DefaultErrorReporter();
        publisher.setDataMapper(input -> { throw failure; });
        publisher.addTargetQueue(queue, "reader");
        Item item = pool.acquire();
        try {
            ErrorReporting.setReporter(errors);
            submit(item, cache);
        } finally {
            ErrorReporting.setReporter(previous);
        }
        assertTrue(errors.recent(10).stream().anyMatch(error -> error.getError() == failure));
        assertTrue(queue.isEmpty());
        assertEquals(0, publisher.getSequenceNumber());
        item.assertReturned(pool);
        assertTrue(item.formatted.isEmpty(), () -> "formatted input: " + item.formatted);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void distinctMappedPoolHasAnIndependentLifetimeEvenWithFineLogging(boolean cache) {
        logger.setLevel(Level.FINE);
        var outputs = Pools.SHARED.getOrCreate(Output.class, Output::new, Output::reset, 1, 1);
        Item input = pool.acquire();
        Output output = outputs.acquire();
        publisher.setDataMapper(ignored -> output);
        publisher.addTargetQueue(queue, "reader");
        submit(input, cache); // cache disabled: a cache-only submission must release both
        input.assertReturned(pool);
        if (!cache) {
            assertSame(output, queue.peek());
            output.assertOwned();
            assertEquals(1, new EventQueueToEventProcessorAgent(queue,
                    new EventToOnEventInvokeStrategy(), "reader").doWork());
        }
        assertTrue(queue.isEmpty());
        output.assertReturned(outputs);
        assertTrue(input.formatted.isEmpty(), () -> "formatted input: " + input.formatted);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void undeclaredWrapperAliasCannotConsumeTheInput(boolean broadcast) {
        publisher.addTargetQueue(queue, "reader");
        publisher.setDataMapper(input -> broadcast
                ? new BroadcastEvent(input) : new NamedFeedEventImpl<>("feed").data(input));
        Item item = pool.acquire();
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> publisher.publish(item)),
                () -> assertTrue(queue.isEmpty()),
                () -> assertEquals(0, publisher.getSequenceNumber()),
                item::assertOwned);
        item.getPoolTracker().releaseReference();
        item.assertReturned(pool);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fineLoggingCannotStrandAnUnformattablePayload(boolean cache) {
        logger.setLevel(Level.FINE);
        Item item = pool.acquire();
        item.failFormatting = true;
        assertAll(
                () -> submit(item, cache),
                () -> assertTrue(item.formatted.isEmpty()),
                () -> item.assertReturned(pool));
    }

    @Test
    void publishedNamedEventCannotLeaveABorrowedAliasInTheCache() {
        publisher.setCacheEventLog(true);
        var previous = ErrorReporting.getReporter();
        var errors = new DefaultErrorReporter();
        Item item = pool.acquire();
        try {
            ErrorReporting.setReporter(errors);
            publisher.publish(new NamedFeedEventImpl<>("feed").data(item));
        } catch (IllegalArgumentException refused) {
            assertTrue(publisher.getEventLog().isEmpty());
            item.assertOwned();
            item.getPoolTracker().releaseReference();
            item.assertReturned(pool);
            return;
        } finally {
            ErrorReporting.setReporter(previous);
        }
        item.assertReturned(pool);
        Item next = pool.acquire();
        try {
            assertSame(item, next);
            next.value = "overwritten";
            var log = publisher.getEventLog();
            if (log.isEmpty()) {
                assertFalse(errors.recent(1).isEmpty(), "refusing retention must be observable");
            } else {
                assertEquals(1, log.size());
                Object cached = log.getFirst().data();
                Object value = cached instanceof NamedFeedEvent<?> named ? named.data() : cached;
                assertNotSame(next, value, "the log still refers to the next borrow");
                assertEquals("original", value instanceof Item copy ? copy.value : value);
            }
        } finally {
            next.getPoolTracker().releaseReference();
        }
    }

    @Test
    void failedCodecCannotStrandAnUnformattablePayloadOrPreventDispatch() {
        logger.setLevel(Level.INFO);
        publisher.addTargetQueue(queue, "reader");
        publisher.journal(new InMemoryEventJournal(), new EventCodec() {
            @Override public byte[] encode(Object item) { throw new IllegalStateException("encode failed"); }
            @Override public Object decode(byte[] bytes) { throw new UnsupportedOperationException(); }
        });
        Item item = pool.acquire();
        item.failFormatting = true;
        var agent = new EventQueueToEventProcessorAgent(queue, new EventToOnEventInvokeStrategy(), "reader");
        assertAll(
                () -> publisher.publish(item),
                () -> assertNotNull(publisher.journalBroken()),
                () -> assertEquals(1, agent.doWork()),
                () -> assertTrue(item.formatted.isEmpty()),
                () -> item.assertReturned(pool));
    }
}
