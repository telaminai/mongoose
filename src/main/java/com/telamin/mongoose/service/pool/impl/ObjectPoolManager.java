/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.service.pool.impl;

import com.telamin.mongoose.service.pool.ObjectPool;
import com.telamin.mongoose.service.pool.PoolAware;
import com.telamin.mongoose.service.pool.PoolStats;
import com.telamin.mongoose.service.pool.PoolConfig;
import com.telamin.mongoose.service.pool.PoolSettings;
import com.telamin.mongoose.service.pool.PoolExhaustedException;
import org.agrona.concurrent.ManyToManyConcurrentArrayQueue;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Bounded MPMC free lists. Only the tracker that wins the last release may recycle. */
final class ObjectPoolManager<T extends PoolAware> implements ObjectPool<T> {
    public static final int DEFAULT_CAPACITY = 256;
    // null = unallocated; RESERVED = creating or held; tracker = claimable.
    private static final Object RESERVED = new Object();
    private final AtomicReferenceArray<Object> spill;
    // A complete stripe per partition can be probed directly, with no queue
    // traffic or shared counter. Small pools retain the hinted layout.
    private static final int STRIPE = 8;
    private final int directSlots;
    // First word: rotation offset. In padded multi-partition histories the
    // next word holds the latest direct return (slot + 1; zero means none).
    private static final int RECENT_DIRECT = 1;
    private final AtomicIntegerArray cursors;
    // Keep miss recovery bounded per partition. Larger partitions use Agrona.
    private static final int MAX_HISTORY = 256;
    private static final int HINT_LOOKAHEAD = 7;
    private final AtomicIntegerArray history, reads, writes;
    private final int historySize;
    private final int spacing;
    // Only hinted slots need counts. Multi-partition histories use the
    // slot's fixed partition, not the thread that borrows or returns it.
    // Queues and single partitions keep one counter.
    private final AtomicInteger ready = new AtomicInteger();
    private final AtomicIntegerArray localReady;
    private final AtomicInteger nextSlot = new AtomicInteger();
    private static final Logger LOG = Logger.getLogger(ObjectPoolManager.class.getName());
    // Low 32 bits = live inventory (including free), next 31 = creation reservations.
    private static final long CREATING = 1L << 32;
    private final AtomicLong inventory = new AtomicLong(); // sign bit = closed
    private final AtomicLong factoryFailures = new AtomicLong();
    private final AtomicLong resetFailures = new AtomicLong();
    private final AtomicLong retired = new AtomicLong();
    private final AtomicLong invariantFaults = new AtomicLong();
    private final AtomicLong rejectedStale = new AtomicLong();
    private final AtomicLong lateRelease = new AtomicLong();
    private final AtomicLong rejectedDirectRelease = new AtomicLong();
    private final AtomicLong lastReport = new AtomicLong();
    private final Supplier<T> factory;
    private final Consumer<T> resetHook;
    private final ManyToManyConcurrentArrayQueue<Object>[] freePartitions;
    private final int capacity;
    private final int partitions;
    private final int mask;

    static final long DEFAULT_DIAGNOSTIC_MS = 30_000;
    private final PoolSettings settings;
    private final long diagnosticNanos;
    private final AtomicLong lastWaitReport = new AtomicLong();
    private final AtomicLong waits = new AtomicLong();
    private final AtomicLong probeMisses = new AtomicLong();
    private final AtomicLong timeouts = new AtomicLong();
    private final AtomicLong interruptions = new AtomicLong();
    private final AtomicLong configConflicts = new AtomicLong();
    private final AtomicInteger waiters = new AtomicInteger();
    private final AtomicReferenceArray<Object> spares;
    private final AtomicInteger regular = new AtomicInteger();
    private final int queueSlots;

    public ObjectPoolManager(Supplier<T> factory, Consumer<T> resetHook) {
        this(factory, resetHook, DEFAULT_CAPACITY);
    }

    public ObjectPoolManager(Supplier<T> factory, Consumer<T> resetHook, int capacity) {
        this(factory, resetHook, capacity, defaultPartitions(capacity));
    }

    public ObjectPoolManager(Supplier<T> factory, Consumer<T> resetHook, int capacity, int partitions) {
        this(new PoolConfig<>(factory, resetHook, capacity, partitions, 0, null, false, DEFAULT_DIAGNOSTIC_MS));
    }

    ObjectPoolManager(PoolConfig<T> config) {
        factory = config.factory();
        resetHook = config.reset();
        partitions = config.partitions();
        capacity = config.capacity();
        mask = partitions - 1;
        settings = new PoolSettings(capacity, partitions, resetHook != null, config.configId());
        diagnosticNanos = TimeUnit.MILLISECONDS.toNanos(config.diagnosticIntervalMs());
        spares = new AtomicReferenceArray<>(config.spares());
        spill = new AtomicReferenceArray<>(capacity);
        directSlots = capacity >= partitions * STRIPE ? partitions * STRIPE : 0;
        // Separate frequently written cursors by 128 bytes. Cap padding at
        // 32 KiB per array; a large partition count shouldn't inflate the pool.
        spacing = partitions <= 256 ? 32 : 1;
        cursors = directSlots == 0 ? null : new AtomicIntegerArray(partitions * spacing);
        boolean compact = directSlots != 0 && capacity > directSlots && capacity <= MAX_HISTORY * partitions;
        int maxSize = (capacity + partitions - 1) / partitions;
        historySize = compact ? Integer.highestOneBit(maxSize - 1) << 1 : 0;
        localReady = compact && partitions > 1 ? new AtomicIntegerArray(partitions * spacing) : null;
        history = compact ? new AtomicIntegerArray(historySize * partitions) : null;
        reads = compact ? new AtomicIntegerArray(partitions * spacing) : null;
        writes = compact ? new AtomicIntegerArray(partitions * spacing) : null;
        @SuppressWarnings("unchecked")
        ManyToManyConcurrentArrayQueue<Object>[] queues = new ManyToManyConcurrentArrayQueue[compact ? 0 : partitions];
        int slots = historySize * partitions;
        for (int i = 0; i < queues.length; i++) {
            int size = capacity / partitions + (i < capacity % partitions ? 1 : 0);
            queues[i] = new ManyToManyConcurrentArrayQueue<>(Math.max(2, size));
            slots += queues[i].capacity();
        }
        queueSlots = slots;
        freePartitions = queues;
    }

    PoolSettings settings() {
        return settings;
    }

    boolean matches(PoolConfig<T> config) {
        return capacity == config.capacity() && partitions == config.partitions()
                && settings.hasReset() == (config.reset() != null)
                && Objects.equals(settings.configId(), config.configId())
                && spares.length() == config.spares()
                && diagnosticNanos == TimeUnit.MILLISECONDS.toNanos(config.diagnosticIntervalMs());
    }

    boolean firstConflict() {
        return configConflicts.compareAndSet(0, 1);
    }

    @Override
    public T tryAcquire() {
        return probe(false);
    }

    @Override
    public T tryAcquireOrCreate() {
        return probe(true);
    }

    private T probe(boolean create) {
        T item = attempt(create);
        if (item == null) probeMisses.incrementAndGet();
        return item;
    }

    private void checkOpen() {
        if (inventory.get() < 0) throw new IllegalStateException("Pool closed");
    }

    private T attempt(boolean create) {
        checkOpen();
        int home = mask == 0 ? 0 : homePartitionForCurrentThread();
        if (directSlots != 0) {
            // A lost cursor update only changes probe order. Ownership still
            // requires both the slot CAS and the stamped FREE -> LIVE CAS.
            int index = cursors.getOpaque(home * spacing);
            int next = index + partitions;
            cursors.setOpaque(home * spacing, next == directSlots ? 0 : next);
            PoolTracker<T> hit = claim(home + index);
            if (hit != null) {
                T item = borrow(hit);
                if (item != null) return item;
            }
        }
        return slowAttempt(home, create);
    }

    private T slowAttempt(int home, boolean create) {
        PoolTracker<T> tracker = history == null ? poll(home) : pollHistory(home);
        if (tracker == null) tracker = searchRemaining(home, create);
        if (tracker != null) {
            T item = borrow(tracker);
            if (item != null) return item;
        }
        return recover(tracker != null);
    }

    private PoolTracker<T> searchRemaining(int home, boolean create) {
        PoolTracker<T> tracker = null;
        // At capacity a lone free object can be several busy stripes away.
        // Look ahead only at nearby return histories. Below capacity preserve
        // the home search and creation policy before borrowing remotely.
        int checked = 1; // already polled the home hint
        if (localReady != null && (int) inventory.get() == capacity) {
            checked = Math.min(partitions, 1 + HINT_LOOKAHEAD);
            for (int i = 1; i < checked; i++) {
                int part = (home + i) & mask;
                if (readyIn(part) == 0) continue;
                tracker = pollHistory(part);
                if (tracker != null) break;
            }
        }
        // Direct slots have no history entries. Check one recent return per
        // nearby stripe before walking all its cells. A stale hint can cost
        // a probe, but never replaces a scan or transfers ownership.
        if (tracker == null && checked > 1 && spacing > RECENT_DIRECT) {
            for (int i = 0; i < checked; i++) {
                int slot = cursors.getOpaque(((home + i) & mask) * spacing + RECENT_DIRECT) - 1;
                if (slot < 0) continue;
                tracker = claim(slot);
                if (tracker != null) break;
            }
        }
        if (tracker == null) tracker = probeStripe(home);
        if (tracker == null && create) {
            // Don't grow on a stale home hint. Retain create-before-steal policy.
            if (history != null && (int) inventory.get() < capacity && readyIn(home) > 0) {
                for (int i = directSlots + home; i < capacity; i += partitions) {
                    tracker = claim(i);
                    if (tracker != null) break;
                }
            }
            if (tracker == null) tracker = createRegular();
        }
        for (int i = 1; tracker == null && i < partitions; i++) {
            int part = (home + i) & mask;
            tracker = i < checked ? probeStripe(part) : probeRest(part);
        }
        return tracker;
    }

    private T recover(boolean rejected) {
        // A rejected tracker may have short-circuited the direct probes.
        if (!rejected && !hasReady()) return null;
        for (int i = rejected ? 0 : directSlots; i < capacity; i++) {
            PoolTracker<T> tracker = claim(i);
            if (tracker == null) continue;
            T item = borrow(tracker);
            if (item != null) return item;
        }
        return null;
    }

    private int readyIn(int partition) {
        return localReady == null ? ready.get() : localReady.get(partition * spacing);
    }

    // A count only selects whether to scan. A racing publication may be
    // counted before its slot is visible; only a slot CAS can lend it.
    private boolean hasReady() {
        if (localReady == null) return ready.get() != 0;
        for (int i = 0; i < partitions; i++) {
            if (localReady.get(i * spacing) != 0) return true;
        }
        return false;
    }

    private void countReady(int slot, int delta) {
        if (localReady == null) ready.getAndAdd(delta);
        else localReady.getAndAdd((slot & mask) * spacing, delta);
    }

    private PoolTracker<T> probeRest(int partition) {
        PoolTracker<T> tracker = history == null ? poll(partition) : pollHistory(partition);
        if (tracker != null) return tracker;
        return probeStripe(partition);
    }

    private PoolTracker<T> probeStripe(int partition) {
        for (int i = partition; i < directSlots; i += partitions) {
            PoolTracker<T> tracker = claim(i);
            if (tracker != null) return tracker;
        }
        return null;
    }

    // Best-effort slot numbers, not an ownership queue. Racing publishers or
    // readers can overwrite a hint or lose a cursor update. The slot CAS and
    // final scan of ready stock handle stale, duplicate and missing hints.
    private void remember(int slot) {
        int part = slot & mask;
        int end = writes.getOpaque(part * spacing);
        history.setOpaque(part * historySize + (end & (historySize - 1)), slot);
        writes.setOpaque(part * spacing, end + 1);
    }

    private PoolTracker<T> pollHistory(int part) {
        int cursor = reads.getOpaque(part * spacing);
        int end = writes.getOpaque(part * spacing);
        // A racing writer may expose an older end. Don't rewind a reader
        // or replay an entire window for an empty/negative distance.
        if (end - cursor <= 0) return null;
        // Clamp even a stale or wrapped cursor to one snapshot of the ring.
        if (end - cursor > historySize) cursor = end - historySize;
        while (cursor != end) {
            int slot = history.getOpaque(part * historySize + (cursor & (historySize - 1)));
            cursor++;
            if (slot < directSlots) continue; // not yet written
            PoolTracker<T> hit = claim(slot);
            if (hit != null) {
                reads.setOpaque(part * spacing, cursor);
                return hit;
            }
        }
        reads.setOpaque(part * spacing, end);
        return null;
    }

    private T borrow(PoolTracker<T> tracker) {
        T item = tracker.owner();
        if (inventory.get() < 0) {
            discard(tracker, false);
            throw new IllegalStateException("Pool closed");
        }
        try {
            verify(item, tracker);
        } catch (Throwable failure) {
            discard(tracker, false);
            invalidEntry();
            throw failure;
        }
        return tracker.borrow(this, item) ? item : null;
    }

    @Override
    public T acquire() {
        T item = attempt(true);
        return item != null ? item : await(true, System.nanoTime(), 0);
    }

    @Override
    public T acquire(long timeout, TimeUnit unit) {
        if (timeout < 0) throw new IllegalArgumentException("negative timeout");
        long budget = unit.toNanos(timeout);
        long start = System.nanoTime();
        checkInterrupt();
        T item = attempt(false);
        return item != null ? item : await(false, start, budget);
    }

    private void checkInterrupt() {
        if (Thread.currentThread().isInterrupted()) {
            interruptions.incrementAndGet();
            throw new PoolExhaustedException(true);
        }
    }

    private T await(boolean legacy, long start, long budget) {
        waiters.incrementAndGet();
        waits.incrementAndGet();
        try {
            long spinStart = start;
            for (;;) {
                long now = System.nanoTime();
                if (!legacy) {
                    checkInterrupt();
                    if (now - start >= budget) {
                        timeouts.incrementAndGet();
                        throw new PoolExhaustedException(false);
                    }
                } else if (diagnosticNanos > 0 && now - start >= diagnosticNanos) {
                    long previous = lastWaitReport.get();
                    if ((previous == 0 || now - previous >= diagnosticNanos)
                            && lastWaitReport.compareAndSet(previous, now)) {
                        LOG.warning("Waiting for pooled object: capacity=" + capacity + ", waiters=" + waiters.get());
                    }
                }
                T item = attempt(legacy);
                if (item != null) return item;
                if (now - spinStart >= TimeUnit.MICROSECONDS.toNanos(200)) {
                    Thread.yield();
                    spinStart = now;
                } else {
                    Thread.onSpinWait();
                }
            }
        } finally {
            waiters.decrementAndGet();
        }
    }

    @Override
    public int replenish() {
        return prefill(capacity);
    }

    @Override
    public int prefill(int n) {
        if (n < 0) throw new IllegalArgumentException("negative prefill");
        checkOpen();
        int made = 0;
        for (int i = 0; i < spares.length() && made < n; i++) {
            if (!spares.compareAndSet(i, null, RESERVED)) continue;
            PoolTracker<T> spare = null;
            try {
                if (!reserve()) break;
                spare = create(claimSlot());
                made++;
            } finally {
                publishSpare(i, spare);
            }
        }
        while (made < n) {
            PoolTracker<T> tracker = createRegular();
            if (tracker == null) break;
            enqueue(tracker);
            made++;
        }
        return made;
    }

    // Even before prefill, ordinary callers cannot consume reserved spare capacity.
    private PoolTracker<T> createRegular() {
        if (spares.length() != 0) {
            int count;
            do {
                count = regular.get();
                if (count >= capacity - spares.length()) return null;
            } while (!regular.compareAndSet(count, count + 1));
        }
        PoolTracker<T> tracker = null;
        try {
            if (!reserve()) return null;
            tracker = create(claimSlot());
            return tracker;
        } finally {
            if (tracker == null) releaseRegular();
        }
    }

    private void releaseRegular() {
        if (spares.length() != 0) regular.decrementAndGet();
    }

    private void publishSpare(int i, PoolTracker<T> tracker) {
        spares.set(i, tracker);
        if (inventory.get() < 0 && tracker != null && spares.compareAndSet(i, tracker, null)) {
            discard(tracker, true);
        }
    }

    boolean detachWithSpare(PoolTracker<T> current, long word) {
        if (inventory.get() < 0) return false;
        for (int i = 0; i < spares.length(); i++) {
            PoolTracker<T> spare = entry(spares.get(i));
            if (spare == null || !spares.compareAndSet(i, spare, RESERVED)) continue;
            if (!current.markDetached(word)) {
                publishSpare(i, spare);
                return false;
            }
            // The spare inherits the regular quota; replenish may now refill this vacancy.
            spill.set(current.slot(), null);
            inventory.decrementAndGet();
            spares.set(i, null);
            enqueue(spare);
            return true;
        }
        return false;
    }

    private boolean reserve() {
        for (;;) {
            long value = inventory.get();
            if (value < 0 || (int) value + (value >>> 32) >= capacity) return false;
            if (inventory.compareAndSet(value, value + CREATING)) return true;
        }
    }

    @SuppressWarnings("unchecked")
    private PoolTracker<T> tracker(T item) {
        return (PoolTracker<T>) Objects.requireNonNull(item.getPoolTracker(), "factory tracker");
    }

    // Reserve before binding. Slots are released before permits, so at least one
    // is available; only racing creators can force another pass.
    private int claimSlot() {
        int index = Math.floorMod(nextSlot.getAndIncrement(), capacity);
        while (!spill.compareAndSet(index, null, RESERVED)) {
            if (++index == capacity) index = 0;
        }
        return index;
    }

    private void verify(T item, PoolTracker<T> tracker) {
        if (tracker(item) != tracker) throw new IllegalStateException("Tracker identity changed");
    }

    private PoolTracker<T> create(int slot) {
        try {
            T item = Objects.requireNonNull(factory.get(), "factory returned null");
            PoolTracker<T> tracker = tracker(item);
            tracker.bind(this, item, slot);
            inventory.addAndGet(1 - CREATING);
            return tracker;
        } catch (Throwable failure) {
            spill.set(slot, null);
            inventory.addAndGet(-CREATING);
            factoryFailures.incrementAndGet();
            throw failure;
        }
    }

    void replaceDetached(int slot) {
        // Exchange the live permit for a reservation in one step; a concurrent
        // borrower must not spend it before we can stage the replacement.
        for (;;) {
            long value = inventory.get();
            if (value < 0) {
                releaseRegular();
                spill.set(slot, null);
                inventory.decrementAndGet();
                return;
            }
            if (inventory.compareAndSet(value, value - 1 + CREATING)) break;
        }
        PoolTracker<T> replacement;
        try {
            replacement = create(slot);
        } catch (Throwable failure) {
            releaseRegular();
            throw failure;
        }
        enqueue(replacement);
    }

    boolean recycle(T item, PoolTracker<T> tracker) {
        try {
            verify(item, tracker);
            if (resetHook != null) {
                resetHook.accept(item);
                verify(item, tracker);
            }
        } catch (Throwable failure) {
            tracker.finishReturn(this, item, true);
            retired(tracker.slot());
            resetFailures.incrementAndGet();
            if (failure instanceof VirtualMachineError fatal) throw fatal;
            reportResetFailure(failure);
            return false;
        }
        tracker.finishReturn(this, item, false);
        return enqueue(tracker);
    }

    private void reportResetFailure(Throwable failure) {
        long now = System.nanoTime();
        long previous = lastReport.get();
        if ((previous == 0 || now - previous >= TimeUnit.SECONDS.toNanos(30))
                && lastReport.compareAndSet(previous, now)) {
            LOG.warning("Retired pooled object after reset failure: " + failure.getClass().getName());
        }
    }

    // Only a slot CAS transfers ownership. The queues carry pre-boxed slot numbers,
    // never payloads. A paused ring offer or poll can strand hints but not objects.
    private boolean enqueue(PoolTracker<T> tracker) {
        int slot = tracker.slot();
        boolean hinted = slot >= directSlots;
        boolean queued = hinted && history == null;
        int home = queued ? partitionForObject(tracker.owner()) : 0;
        Integer hint = queued ? tracker.hint() : null;
        if (inventory.get() >= 0) {
            if (hinted) countReady(slot, 1);
            if (spill.compareAndSet(slot, RESERVED, tracker)) {
                if (queued) freePartitions[home].offer(hint);
                else if (hinted) remember(slot);
                else if (localReady != null && spacing > RECENT_DIRECT) {
                    cursors.setOpaque((slot & mask) * spacing + RECENT_DIRECT, slot + 1);
                }
                // Both cell publication and close use volatile CAS. A racing close
                // either sees the cell or this thread observes the closed bit.
                if (inventory.get() < 0) {
                    drain();
                    return false;
                }
                return true;
            }
            if (hinted) countReady(slot, -1);
            invalidEntry();
        }
        discard(tracker, false);
        return false;
    }

    private PoolTracker<T> poll(int partition) {
        Object hint = freePartitions[partition].poll();
        if (hint == null) return null;
        if (hint instanceof Integer slot && slot >= 0 && slot < capacity) return claim(slot);
        invalidEntry();
        return null;
    }

    @SuppressWarnings("unchecked")
    private PoolTracker<T> entry(Object value) {
        return value instanceof PoolTracker<?> ? (PoolTracker<T>) value : null;
    }

    private PoolTracker<T> claim(int i) {
        PoolTracker<T> tracker = entry(spill.get(i));
        if (tracker == null || !spill.compareAndSet(i, tracker, RESERVED)) return null;
        if (i >= directSlots) countReady(i, -1);
        return tracker;
    }

    private void discard(PoolTracker<T> tracker, boolean spare) {
        if (tracker.retireFree(this, tracker.owner())) {
            if (!spare) releaseRegular();
            removeSlot(tracker.slot());
        }
    }

    void retired(int slot) {
        releaseRegular();
        removeSlot(slot);
    }

    private void removeSlot(int slot) {
        spill.set(slot, null);
        inventory.decrementAndGet();
        retired.incrementAndGet();
    }

    void invalidEntry() {
        invariantFaults.incrementAndGet();
    }

    void rejectedRelease(boolean checked) {
        (checked ? rejectedStale : lateRelease).incrementAndGet();
    }

    void close() {
        inventory.getAndUpdate(value -> value | Long.MIN_VALUE);
        drain();
    }

    private void drain() {
        for (int i = 0; i < capacity; i++) {
            PoolTracker<T> tracker = claim(i);
            if (tracker != null) discard(tracker, false);
        }
        for (int i = 0; i < spares.length(); i++) {
            PoolTracker<T> tracker = entry(spares.get(i));
            if (tracker != null && spares.compareAndSet(i, tracker, null)) discard(tracker, true);
        }
    }

    @Override
    public int availableCount() {
        int count = ready.get();
        if (localReady != null) {
            for (int i = 0; i < partitions; i++) count += localReady.get(i * spacing);
        }
        for (int i = 0; i < directSlots; i++) {
            if (spill.get(i) instanceof PoolTracker<?>) count++;
        }
        return count;
    }

    @Override
    public void stats(PoolStats into) {
        long value = inventory.get();
        into.live = (int) value;
        into.creating = (int) ((value & Long.MAX_VALUE) >>> 32);
        into.capacity = capacity;
        into.partitions = partitions;
        into.queueSlots = queueSlots;
        into.spillSlots = spill.length();
        into.available = availableCount();
        into.waiters = waiters.get();
        into.waits = waits.get();
        into.probeMisses = probeMisses.get();
        into.timeouts = timeouts.get();
        into.interruptions = interruptions.get();
        into.configConflicts = configConflicts.get();
        into.spares = 0;
        for (int i = 0; i < spares.length(); i++) {
            if (entry(spares.get(i)) != null) into.spares++;
        }
        into.retired = retired.get();
        into.factoryFailures = factoryFailures.get();
        into.resetFailures = resetFailures.get();
        into.invariantFaults = invariantFaults.get();
        into.rejectedStale = rejectedStale.get();
        into.lateRelease = lateRelease.get();
        into.rejectedDirectRelease = rejectedDirectRelease.get();
    }

    @Override
    @Deprecated
    public void release(T item, Consumer<T> reset) {
        rejectedDirectRelease.incrementAndGet();
        throw new IllegalStateException("Use PoolTracker.releaseReference()");
    }

    @Override
    @Deprecated
    public void removeFromPool(T item) {
        rejectedDirectRelease.incrementAndGet();
        throw new IllegalStateException("Use PoolTracker.detach(stamp)");
    }

    private int homePartitionForCurrentThread() {
        long tid = Thread.currentThread().getId();
        int h = (int) (tid ^ (tid >>> 21) ^ (tid >>> 7));
        return h & mask;
    }

    private int partitionForObject(Object o) {
        int h = System.identityHashCode(o);
        // spread bits
        h ^= (h >>> 16);
        return h & mask;
    }

    static int defaultPartitions(int capacity) {
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        // limit to 8 by default to balance memory and contention
        int target = Math.min(8, cores);
        // normalize to power of two
        int p2 = 1;
        while (p2 < target) p2 <<= 1;
        return Math.min(p2, Integer.highestOneBit(Math.max(1, capacity)));
    }
}
