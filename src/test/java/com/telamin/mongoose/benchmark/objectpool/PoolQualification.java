// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.benchmark.objectpool;

import com.sun.management.ThreadMXBean;
import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.PoolAware;
import com.telamin.mongoose.service.pool.impl.PoolTracker;
import com.telamin.mongoose.service.pool.impl.Pools;
import com.telamin.mongoose.service.pool.impl.ServiceJobRing;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;

/**
 * Run one path per fresh JVM. Put the selected production jar before target/classes.
 * Normal, rolling and burst use the API shared with 1.1.4. The released pool
 * assigns partitions by object identity, so a priming index is not a matched
 * partition across versions. All runs are single-threaded. Move excludes I/O
 * and hashing. Batch percentiles describe 1024-cycle means; coarse timers
 * quantise individual samples. Use -Dpool.cpuWindows=true in a separate
 * diagnostic run to pair slow wall windows with approximate thread CPU time.
 * Arguments: normal|rolling|checked|move|burst capacity partitions [held] [burstSize|freeIndex].
 * Normal keeps the first held objects out of circulation.
 * With capacity - 1 held, normal accepts an optional zero-based index of the
 * sole free object in priming order. Rolling returns the oldest held object after each successful acquisition. Burst holds
 * a whole batch before releasing; use window means, not individual samples.
 */
public final class PoolQualification {
    private static final int WINDOW = 1024;
    private static final int WINDOWS = 1024;
    private static final int SAMPLES = 262144;
    private static int resets;
    private static long sum;

    private static final class Item implements PoolAware {
        private final PoolTracker<Item> tracker = new PoolTracker<>();
        private long value;
        @Override public PoolTracker<Item> getPoolTracker() { return tracker; }
        void reset() {
            sum += value;
            value = 0;
            resets++;
        }
    }

    private interface Cycle {
        void run(ObjectPool<Item> pool, int id);
    }

    private static void normal(ObjectPool<Item> pool, int id) {
        Item item = pool.acquire();
        item.value = id;
        item.tracker.releaseReference();
    }

    private static final class Burst implements Cycle {
        private final Item[] batch;

        Burst(int size) {
            batch = new Item[size];
        }

        @Override public void run(ObjectPool<Item> pool, int id) {
            int index = (id - 1) & (batch.length - 1);
            if (index == 0) {
                for (int i = 0; i < batch.length; i++) batch[i] = pool.acquire();
            }
            Item item = batch[index];
            item.value = id;
            item.tracker.releaseReference();
        }
    }

    private static final class Rolling implements Cycle {
        private final Item[] outstanding;
        private int head;

        Rolling(Item[] outstanding) {
            this.outstanding = outstanding;
        }

        @Override public void run(ObjectPool<Item> pool, int id) {
            Item next = pool.acquire();
            next.value = id;
            Item oldest = outstanding[head];
            outstanding[head] = next;
            if (++head == outstanding.length) head = 0;
            oldest.tracker.releaseReference();
        }
    }

    private static void checked(ObjectPool<Item> pool, int id) {
        Item item = pool.tryAcquire();
        long stamp = item.tracker.stamp();
        item.value = id;
        item.tracker.retain(stamp);
        if (!item.tracker.release(stamp) || !item.tracker.release(stamp)) throw new AssertionError();
    }

    private static final class Move implements Cycle {
        private static final byte[] DIGEST = new byte[32];
        private static final byte[] ACTUAL = DIGEST.clone();
        private final ServiceJobRing<Item> ring = new ServiceJobRing<>(8, 1, 8);
        private final ServiceJobRing.Writer<Item> writer = (batch, ordinal, chunks) -> {
            if (chunks.get(0).value != batch) throw new AssertionError();
            return ACTUAL;
        };

        @Override public void run(ObjectPool<Item> pool, int id) {
            Item item = pool.tryAcquire();
            item.value = id;
            ring.begin(id, 1);
            ring.stage(id, 1, item, item.tracker.stamp());
            if (ring.trySend(id, 1, DIGEST) < 0 || ring.receive(writer) != ServiceJobRing.Result.ACCEPTED
                    || !ring.tryComplete(id)) throw new AssertionError();
        }
    }

    private static long window(Cycle cycle, ObjectPool<Item> pool, int base) {
        long start = System.nanoTime();
        for (int i = 1; i <= WINDOW; i++) cycle.run(pool, base + i);
        return System.nanoTime() - start;
    }

    private static void sample(Cycle cycle, ObjectPool<Item> pool, int base, long[] samples) {
        for (int i = 0; i < samples.length; i++) {
            long start = System.nanoTime();
            cycle.run(pool, base + i + 1);
            samples[i] = System.nanoTime() - start;
        }
    }

    public static void main(String[] args) {
        int capacity = Integer.parseInt(args[1]);
        int partitions = Integer.parseInt(args[2]);
        int held = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        boolean rolling = args[0].equals("rolling");
        if (held < 0 || held >= capacity || (rolling && held == 0)) {
            throw new IllegalArgumentException("Need free stock and a positive window for rolling");
        }
        ObjectPool<Item> pool = Pools.SHARED.getOrCreate(Item.class, Item::new, Item::reset, capacity, partitions);
        // Prime one inventory, using only the API shared by both releases.
        Item[] stock = new Item[capacity];
        for (int i = 0; i < capacity; i++) stock[i] = pool.acquire();
        if (args[0].equals("normal") && args.length > 4) {
            int freeIndex = Integer.parseInt(args[4]);
            if (held != capacity - 1 || freeIndex < 0 || freeIndex >= capacity) {
                throw new IllegalArgumentException("freeIndex requires one free object and an in-range index");
            }
            Item free = stock[freeIndex];
            stock[freeIndex] = stock[held];
            stock[held] = free;
            System.out.println("freeIndex=" + freeIndex);
        }
        for (int i = held; i < capacity; i++) stock[i].tracker.releaseReference();
        Item[] outstanding = Arrays.copyOf(stock, held);
        int burst = args[0].equals("burst") ? Integer.parseInt(args[4]) : 1;
        if (burst <= 0 || Integer.bitCount(burst) != 1 || burst > WINDOW || burst > capacity - held) {
            throw new IllegalArgumentException("Burst must be a power of two within the window and free stock");
        }
        Cycle cycle = switch (args[0]) {
            case "burst" -> new Burst(burst);
            case "normal" -> PoolQualification::normal;
            case "rolling" -> new Rolling(outstanding);
            case "checked" -> PoolQualification::checked;
            case "move" -> new Move();
            default -> throw new IllegalArgumentException("normal | rolling | checked | move | burst");
        };
        System.out.println("held=" + held + " burst=" + burst);
        resets = 0;
        sum = 0;
        ThreadMXBean bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        if (bean == null || !bean.isThreadAllocatedMemorySupported()) throw new AssertionError("No byte counter");
        bean.setThreadAllocatedMemoryEnabled(true);
        boolean cpu = Boolean.getBoolean("pool.cpuWindows");
        if (cpu && (!bean.isCurrentThreadCpuTimeSupported() || !bean.isThreadCpuTimeEnabled())) {
            throw new IllegalStateException("Thread CPU timing unavailable");
        }
        long[] cpuWindows = cpu ? new long[WINDOWS] : null;
        long[] byTime = cpu ? new long[WINDOWS] : null;
        long[] windows = new long[WINDOWS];
        long[] samples = new long[SAMPLES];
        System.out.printf("path=%s capacity=%d partitions=%d runtime=%s jar=%s%n",
                args[0], capacity, partitions, Runtime.version(),
                ObjectPool.class.getProtectionDomain().getCodeSource().getLocation());
        for (int i = 0; i < samples.length; i++) {
            long start = System.nanoTime();
            samples[i] = System.nanoTime() - start;
        }
        Arrays.sort(samples);
        int tick = 0;
        while (tick < samples.length && samples[tick] == 0) tick++;
        if (tick == samples.length) throw new AssertionError("Clock did not advance");
        System.out.printf("timerMinPositiveNs=%d timerP50Ns=%d timerP99Ns=%d%n",
                samples[tick], samples[SAMPLES / 2], samples[SAMPLES * 99 / 100]);
        int base = 0;
        boolean allocated = false;
        for (int round = -4; round < 5; round++) {
            long before = bean.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < WINDOWS; i++) {
                long cpuStart = cpu ? bean.getCurrentThreadCpuTime() : 0;
                windows[i] = window(cycle, pool, base);
                if (cpu) cpuWindows[i] = bean.getCurrentThreadCpuTime() - cpuStart;
                base += WINDOW;
            }
            long middle = bean.getCurrentThreadAllocatedBytes();
            sample(cycle, pool, base, samples);
            base += SAMPLES;
            long after = bean.getCurrentThreadAllocatedBytes();
            long released = rolling ? Math.max(0, base - held) : base;
            if (resets != base || sum != released * (released + 1) / 2 || pool.availableCount() != capacity - held) {
                throw new AssertionError("Incorrect reset count, checksum or inventory");
            }
            if (before < 0 || middle < before || after < middle) throw new AssertionError("Invalid byte counter");
            if (round >= 0 && before != after) allocated = true;
            Arrays.sort(samples);
            if (cpu) {
                System.arraycopy(windows, 0, byTime, 0, WINDOWS);
                Arrays.sort(byTime);
                long cut = byTime[WINDOWS * 99 / 100];
                int tail = 0;
                long wallTotal = 0, cpuTotal = 0;
                for (int i = 0; i < WINDOWS; i++) {
                    if (windows[i] < cut) continue;
                    tail++;
                    wallTotal += windows[i];
                    cpuTotal += cpuWindows[i];
                }
                System.out.printf(Locale.ROOT, "paired=%d tailWindows=%d wallTotalNs=%d cpuTotalNs=%d%n",
                        round, tail, wallTotal, cpuTotal);
                Arrays.sort(cpuWindows);
            }
            Arrays.sort(windows);
            System.out.printf(Locale.ROOT,
                    "round=%d windowBytes=%d sampleBytes=%d medianNs=%.3f batchP99Ns=%.3f sampleP99Ns=%d"
                            + " sampleP999Ns=%d batchP95Ns=%.3f cpuP99Ns=%.3f%n",
                    round, middle - before, after - middle, (double) windows[WINDOWS / 2] / WINDOW,
                    (double) windows[WINDOWS * 99 / 100] / WINDOW, samples[SAMPLES * 99 / 100],
                    samples[SAMPLES * 999 / 1000], (double) windows[WINDOWS * 95 / 100] / WINDOW,
                    cpu ? (double) cpuWindows[WINDOWS * 99 / 100] / WINDOW : -1.0);
        }
        for (Item item : outstanding) item.tracker.releaseReference();
        if (pool.availableCount() != capacity || resets != base + held || sum != (long) base * (base + 1) / 2) {
            throw new AssertionError("Incorrect final inventory or checksum");
        }
        if (allocated) throw new AssertionError("Nonzero measured allocation");
    }
}
