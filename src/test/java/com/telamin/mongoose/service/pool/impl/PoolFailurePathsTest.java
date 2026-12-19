// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class PoolFailurePathsTest {
    static class Item extends BasePoolAware {
        int value;
        void release() { getPoolTracker().releaseReference(); }
    }

    @Test
    void failedCreationDoesNotSpendTheOnlyPermit() {
        AtomicInteger calls = new AtomicInteger();
        var pool = new ObjectPoolManager<Item>(() -> switch (calls.incrementAndGet()) {
            case 1 -> throw new IllegalStateException("factory");
            case 2 -> null;
            default -> new Item();
        }, null, 1, 1);
        assertThrows(IllegalStateException.class, pool::acquire);
        assertThrows(NullPointerException.class, pool::tryAcquire);
        Item first = pool.tryAcquire();
        assertNotNull(first);
        assertNull(pool.tryAcquire());
        first.release();
        assertSame(first, pool.tryAcquire());
        first.release();
        assertEquals(3, calls.get());
    }

    @Test
    void failedResetRetiresDirtyInstanceAndRestoresCapacity() {
        var pool = new ObjectPoolManager<>(Item::new, item -> {
            if (item.value != 0) throw new IllegalArgumentException("reset");
        }, 1, 1);
        Item dirty = pool.acquire();
        dirty.value = 7;
        dirty.release();
        assertEquals(0, pool.availableCount());
        Item clean = pool.tryAcquire();
        assertNotNull(clean);
        assertNotSame(dirty, clean);
        assertEquals(0, clean.value);
        assertNull(pool.tryAcquire());
        clean.release();
    }
}
