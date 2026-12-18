// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.impl.PoolLifecycleTest.Item;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.telamin.mongoose.service.pool.impl.PoolAcquisitionSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class PoolCheckedContract {
    @ParameterizedTest
    @ValueSource(strings = {"stampWrap", "referenceBounds", "staleAfterReborrow", "staleRace", "lateLegacy"})
    void checkedOwnership(String scenario) throws Exception {
        run(PoolCheckedContract.class, scenario, true);
    }

    // U3: seed only the specified, quiescent FREE word. No production injection API.
    static void stampWrap() throws Throwable {
        var stamp = required(PoolTracker.class, "stamp");
        var release = required(PoolTracker.class, "release", long.class);
        var created = new AtomicInteger();
        var pool = new ObjectPoolManager<>(() -> {
            created.incrementAndGet();
            return new Item();
        }, null, 1, 1);
        var original = pool.acquire();
        var tracker = original.getPoolTracker();
        long first = (long) stamp.invoke(tracker);
        assertEquals(1, first);
        assertTrue((boolean) release.invoke(tracker, first));

        var words = Arrays.stream(PoolTracker.class.getDeclaredFields())
                .filter(f -> f.getType() == AtomicLong.class && !Modifier.isStatic(f.getModifiers())).toList();
        assertEquals(1, words.size(), "U3 needs the single packed tracker word");
        var field = words.getFirst();
        field.setAccessible(true);
        var word = (AtomicLong) field.get(tracker);
        long last = (1L << 40) - 1;
        assertTrue(word.compareAndSet((first << 24) | 1, ((last - 1) << 24) | 1));
        assertSame(original, pool.acquire());
        assertEquals(last, (long) stamp.invoke(tracker));
        assertTrue((boolean) release.invoke(tracker, last));

        var replacement = pool.acquire();
        assertNotSame(original, replacement);
        assertEquals(2, created.get());
        assertEquals((last << 24) | 4, word.get(), "RETIRED without wrapping");
        var next = replacement.getPoolTracker();
        assertTrue((boolean) release.invoke(next, (long) stamp.invoke(next)));
        assertEquals(1, pool.availableCount());
        assertEquals(1, counter(pool, "retired"));
    }

    // U4: reach both edges using only public operations, including the last legal retain.
    static void referenceBounds() throws Throwable {
        var stamp = required(PoolTracker.class, "stamp");
        var retain = required(PoolTracker.class, "retain", long.class);
        var release = required(PoolTracker.class, "release", long.class);
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, i -> resets.incrementAndGet(), 1, 1);
        var tracker = pool.acquire().getPoolTracker();
        long s = (long) stamp.invoke(tracker);
        int max = (1 << 24) - 16;
        for (int i = 1; i < max; i++) retain.invoke(tracker, s);
        assertEquals(max, tracker.currentRefCount());
        assertThrows(IllegalStateException.class, () -> { retain.invoke(tracker, s); });
        assertEquals(max, tracker.currentRefCount());
        assertEquals(s, (long) stamp.invoke(tracker));
        for (int i = max; i > 1; i--) {
            if (!(boolean) release.invoke(tracker, s)) fail("rejected release at " + i);
        }
        assertEquals(1, tracker.currentRefCount());
        assertEquals(0, resets.get());
        assertEquals(0, pool.availableCount());
        assertTrue((boolean) release.invoke(tracker, s));
        assertFalse((boolean) release.invoke(tracker, s));
        assertThrows(IllegalStateException.class, () -> { retain.invoke(tracker, s); });
        assertEquals(0, tracker.currentRefCount());
        assertEquals(1, resets.get());
        assertEquals(1, pool.availableCount());
    }

    // U7: first test the dangerous single-reference case, then race against a real decrement.
    static void staleAfterReborrow() throws Throwable {
        var stamp = required(PoolTracker.class, "stamp");
        var release = required(PoolTracker.class, "release", long.class);
        var retain = required(PoolTracker.class, "retain", long.class);
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, i -> resets.incrementAndGet(), 1, 1);
        var item = pool.acquire();
        var tracker = item.getPoolTracker();
        long old = (long) stamp.invoke(tracker);
        assertTrue((boolean) release.invoke(tracker, old));
        assertSame(item, pool.acquire());
        long current = (long) stamp.invoke(tracker);
        assertEquals(old + 1, current);
        assertFalse((boolean) release.invoke(tracker, old));
        assertThrows(IllegalStateException.class, () -> { retain.invoke(tracker, old); });
        assertEquals(current, (long) stamp.invoke(tracker));
        assertEquals(1, tracker.currentRefCount());
        assertEquals(0, pool.availableCount());
        assertEquals(1, resets.get());
        assertTrue((boolean) release.invoke(tracker, current));
        assertEquals(2, resets.get());
        assertEquals(1, pool.availableCount());
        assertEquals(1, counter(pool, "rejectedStale"));
    }

    static void staleRace() throws Throwable {
        var stamp = required(PoolTracker.class, "stamp");
        var release = required(PoolTracker.class, "release", long.class);
        var retain = required(PoolTracker.class, "retain", long.class);
        var pool = new ObjectPoolManager<>(Item::new, null, 1, 1);
        var tracker = pool.acquire().getPoolTracker();
        long old = (long) stamp.invoke(tracker);
        assertTrue((boolean) release.invoke(tracker, old));
        assertSame(tracker, pool.acquire().getPoolTracker());
        long current = (long) stamp.invoke(tracker);
        retain.invoke(tracker, current);
        var start = new CyclicBarrier(2);
        var stale = new FutureTask<>(() -> {
            start.await(2, TimeUnit.SECONDS);
            try {
                return (boolean) release.invoke(tracker, old);
            } catch (Throwable failure) {
                throw new AssertionError(failure);
            }
        });
        Thread.startVirtualThread(stale);
        start.await(2, TimeUnit.SECONDS);
        assertTrue((boolean) release.invoke(tracker, current));
        assertFalse(stale.get(2, TimeUnit.SECONDS));
        assertEquals(1, tracker.currentRefCount());
        assertEquals(0, pool.availableCount());
        assertTrue((boolean) release.invoke(tracker, current));
        assertEquals(1, pool.availableCount());
    }

    static void lateLegacy() throws Exception {
        var pool = new ObjectPoolManager<>(Item::new, null, 1, 1);
        var tracker = pool.acquire().getPoolTracker();
        tracker.releaseReference();
        tracker.releaseReference();
        assertEquals(0, tracker.currentRefCount());
        assertEquals(1, pool.availableCount());
        assertEquals(1, counter(pool, "lateRelease"));
    }
}
