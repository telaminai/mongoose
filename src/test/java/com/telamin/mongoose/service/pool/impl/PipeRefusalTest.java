/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.connector.memory.HandlerPipe;
import com.telamin.mongoose.connector.memory.StagedInput;
import com.telamin.mongoose.service.pool.PoolAware;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static com.telamin.mongoose.dutycycle.TestOwner.ACCESS;
import static org.junit.jupiter.api.Assertions.*;

/** A pipe write after its input closed is refused without throwing, counted, and its pooled reference returned once. */
class PipeRefusalTest {
    private static final class Item implements PoolAware {
        final PoolTracker<Item> tracker = new PoolTracker<>();
        public PoolTracker<Item> getPoolTracker() { return tracker; }
    }

    @Test
    void foreignWriterAfterTerminalFence() throws Exception {
        var pipe = HandlerPipe.<Object>of("p");
        var staging = StagedInput.of(pipe.getSource());
        var owner = new Thread(() -> {});
        staging.bindSharedOwner(ACCESS, owner);
        staging.terminate(ACCESS);
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, item -> resets.incrementAndGet(), 2, 1);
        var item = pool.acquire();
        assertDoesNotThrow(() -> pipe.sink().accept(item));
        assertEquals(1, staging.refused());
        assertEquals(0, staging.accepted());
        assertEquals(0, item.tracker.currentRefCount());
        assertEquals(1, resets.get());
        assertTrue(staging.empty());
    }

    @Test
    void ownerWriterAfterTerminalFence() {
        var pipe = HandlerPipe.<Object>of("p");
        var staging = StagedInput.of(pipe.getSource());
        staging.bindSharedOwner(ACCESS, Thread.currentThread());
        staging.terminate(ACCESS);
        assertDoesNotThrow(() -> pipe.sink().accept("late"));
        assertEquals(1, staging.refused());
        assertTrue(staging.empty());
    }

    @Test
    void plainInMemoryOfferStillThrowsWhenFenced() {
        var feed = new com.telamin.mongoose.connector.memory.InMemoryEventSource<Object>();
        StagedInput.of(feed).bindSharedOwner(ACCESS, new Thread(() -> {}));
        StagedInput.of(feed).terminate(ACCESS);
        assertThrows(IllegalStateException.class, () -> feed.offer("x"));
        assertFalse(StagedInput.of(feed).pipe());
    }
}
