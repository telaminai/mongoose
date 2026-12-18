// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.impl.PoolLifecycleTest.Item;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.telamin.mongoose.service.pool.impl.PoolAcquisitionSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Checked-borrow prerequisites for a service move. The test itself is the sender and receiver;
 * the service transport will need the separate versioned-slot checks as well.
 */
class PoolServiceMoveContract {
    @ParameterizedTest
    @ValueSource(strings = {"earlyReceiver", "noOffer", "mixedChain"})
    void movePrerequisite(String scenario) throws Exception {
        run(PoolServiceMoveContract.class, scenario, true);
    }

    private record Ref(Item item, long stamp) {
        static Ref snapshot(Item item) throws Throwable {
            return new Ref(item, (long) required(PoolTracker.class, "stamp").invoke(item.getPoolTracker()));
        }

        boolean release() throws Throwable {
            return (boolean) required(PoolTracker.class, "release", long.class).invoke(item.getPoolTracker(), stamp);
        }
    }

    static void earlyReceiver() throws Throwable {
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, x -> resets.incrementAndGet(), 1, 1);
        var channel = new OneToOneConcurrentArrayQueue<Ref>(2);
        var receiver = new FutureTask<>(() -> {
            Ref job = channel.poll();
            assertNotNull(job);
            assertEquals(1, job.item.getPoolTracker().currentRefCount());
            try {
                assertTrue(job.release());
                Ref next = Ref.snapshot(pool.acquire());
                assertSame(job.item, next.item);
                assertFalse(job.release(), "duplicate cleanup affected another borrow");
                assertEquals(1, next.item.getPoolTracker().currentRefCount());
                assertTrue(next.release());
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
            return true;
        });
        assertTrue(channel.offer(Ref.snapshot(pool.acquire())));
        Thread.startVirtualThread(receiver);
        assertTrue(receiver.get(3, TimeUnit.SECONDS));
        assertEquals(2, resets.get());
        assertEquals(1, pool.availableCount());
    }

    static void noOffer() throws Throwable {
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, x -> resets.incrementAndGet(), 1, 1);
        var channel = new OneToOneConcurrentArrayQueue<Object>(2);
        Object first = new Object(), second = new Object();
        assertTrue(channel.offer(first));
        assertTrue(channel.offer(second));
        Ref local = Ref.snapshot(pool.acquire());
        assertFalse(channel.offer(local));
        assertEquals(1, local.item.getPoolTracker().currentRefCount());
        assertTrue(local.release());
        assertSame(first, channel.poll());
        assertSame(second, channel.poll());
        assertTrue(channel.isEmpty());
        assertEquals(1, resets.get());
        assertEquals(1, pool.availableCount());
    }

    static void mixedChain() throws Throwable {
        var resets = new AtomicInteger();
        var pool = new ObjectPoolManager<>(Item::new, x -> resets.incrementAndGet(), 3, 1);
        Ref first = Ref.snapshot(pool.acquire());
        Ref old = Ref.snapshot(pool.acquire());
        Ref last = Ref.snapshot(pool.acquire());
        assertNotSame(first.item, last.item);
        assertEquals(first.stamp, last.stamp);
        assertTrue(old.release());
        Ref current = Ref.snapshot(pool.acquire());
        assertSame(old.item, current.item);
        current.item.value = 42;
        assertTrue(first.release());
        assertFalse(old.release());
        assertTrue(last.release());
        assertEquals(3, resets.get());
        assertEquals(42, current.item.value);
        assertEquals(1, current.item.getPoolTracker().currentRefCount());
        assertTrue(current.release());
        assertEquals(4, resets.get());
        assertEquals(3, pool.availableCount());
    }
}
