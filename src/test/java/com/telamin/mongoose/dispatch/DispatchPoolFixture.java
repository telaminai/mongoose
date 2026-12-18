// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.impl.BasePoolAware;
import com.telamin.mongoose.service.pool.impl.Pools;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

// Tests share a per-class registry and some change the publisher's JUL level.
@Isolated
@Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
abstract class DispatchPoolFixture {
    static class Item extends BasePoolAware {
        String value = "original";
        final List<String> formatted = new ArrayList<>();
        boolean failFormatting;
        Runnable afterReset = () -> {};
        int resets;

        void reset() {
            resets++;
            value = "poison";
            afterReset.run();
        }

        @Override public String toString() {
            formatted.add(value);
            if (failFormatting) throw new IllegalStateException("payload formatted");
            return value;
        }

        void assertOwned() {
            assertEquals(1, getPoolTracker().currentRefCount());
            assertEquals(0, resets);
            assertEquals("original", value);
        }

        void assertReturned(ObjectPool<?> pool) {
            assertEquals(0, getPoolTracker().currentRefCount());
            assertEquals(1, resets);
            assertEquals(1, pool.availableCount());
        }
    }

    static final class Output extends Item {}

    final ObjectPool<Item> pool = Pools.SHARED.getOrCreate(Item.class, Item::new, Item::reset, 1, 1);

    @AfterEach
    void removeFixturePools() {
        Pools.SHARED.remove(Item.class);
        Pools.SHARED.remove(Output.class);
    }
}
