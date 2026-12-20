/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.connector.memory;

import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.mongoose.dispatch.EventToQueuePublisher;
import com.telamin.mongoose.internal.QueuePayload;
import com.telamin.mongoose.service.DrainingEventSource;
import com.telamin.mongoose.service.extension.AbstractAgentHostedEventSourceService;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.java.Log;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An in-memory event source that allows programmatic offering of events which are
 * then published to the event flow. Supports optional caching of events before
 * startComplete, mirroring the behavior of FileEventSource for pre-start replay.
 */
@Log
@SuppressWarnings("all")
public class InMemoryEventSource<T> extends AbstractAgentHostedEventSourceService<T> {

    // Yield to readers and control work even when offers never stop. Match the
    // standard reader's per-turn batch; queue overload policy still applies.
    private static final int MAX_PER_TURN = 64;
    private final ConcurrentLinkedQueue<T> pending = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean startComplete = new AtomicBoolean(false);

    @Getter
    @Setter
    private boolean cacheEventLog = false;
    /**
     * Keep logging published events after startComplete. Off by default, when the log holds only what was cached
     * before start; on, it grows with every publish for the life of the source (see
     * {@link EventToQueuePublisher#setRetainEventLogAfterStart(boolean)}).
     */
    @Getter
    @Setter
    private boolean retainEventLogAfterStart = false;

    /**
     * True once the source is live: items are published, not cached. Set only AFTER the publisher's startComplete, so
     * there is no moment when the source is live but the publisher still logs publishes as pre-start (review of #64).
     * Until it is set, items go through {@link EventToQueuePublisher#publishOrCache}, which decides atomically with
     * the publisher's startComplete, so an item arriving while the source goes live is published at once, never cached
     * to wait for the next publish.
     */
    private volatile boolean publishToQueue = false;
    /**
     * Items accepted ({@link #offer}, {@link #publishNow}) and items whose publish has returned: the feed is caught up
     * when they are equal (docs/design/feed-caught-up.md). Accepted is counted before the item is queued and published
     * after its publish, so the host can only see BEHIND too long, never CAUGHT_UP with an item still on its way. The
     * host evaluates this when it asks; the source reports no transitions, so it delivers no in-band status.
     */
    private final java.util.concurrent.atomic.AtomicLong accepted = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong published = new java.util.concurrent.atomic.AtomicLong();

    private volatile Thread sharedOwner;
    private volatile long cutoff = -1;
    private volatile boolean discarding;
    private long publishUntil;
    private volatile boolean timedDrain;
    private final java.util.concurrent.atomic.AtomicLong discarded = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong discardReleaseFailures = new java.util.concurrent.atomic.AtomicLong();

    /** Bound explicitly by the hosting service, never inferred from an arbitrary caller's thread. */
    public final void bindSharedOwner(Thread owner) {
        sharedOwner = java.util.Objects.requireNonNull(owner);
    }

    /** Close admission before cleanup. Never hold the gate over mapping, reset or other user code. */
    public final void fenceInput() {
        synchronized (pending) {
            if (cutoff < 0) cutoff = accepted.getAndSet(Long.MIN_VALUE);
        }
    }

    /** Observations are independent; use after owner shutdown for final accounting. */
    public final long acceptedCount() { return admitted(); }
    public final long admissionCutoff() { return cutoff; }
    public final long publishedCount() { return published.get(); }

    /** Staged inputs discarded without dispatch. Not a count of per-subscriber drops. */
    public final long discardedCount() { return discarded.get(); }

    public final long discardReleaseFailures() { return discardReleaseFailures.get(); }

    /** Stop accepting now. Publish the fixed cutoff to a shared owner already inside a turn. */
    public final void fenceForDrain(long deadline) {
        if (!(this instanceof DrainingEventSource) && !timedDrain) {
            publishUntil = deadline;
            timedDrain = true;
        }
        fenceInput();
    }

    /** Fence the whole group before a reset hook can re-enter a sibling feed. */
    public final void fenceForShutdown() {
        if (!(this instanceof DrainingEventSource)) discarding = true;
        fenceInput();
    }

    /** Activation failure only: the delegate or its whole group failed, so there is no drain actor. */
    public final void fenceUnstarted() {
        discarding = true;
        fenceInput();
    }

    /** Owner shutdown only. Every successful poll transfers exactly one input reference to cleanup. */
    public final void discardStaged(int limit) {
        if (cutoff < 0 || (this instanceof DrainingEventSource && !discarding)) return;
        discarding = true;
        for (int i = 0; i < limit; i++) {
            T item = pending.poll();
            if (item == null) break;
            try {
                var tracker = QueuePayload.trackerOf(item);
                if (tracker != null) tracker.releaseReference();
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                // A throwing release may already have returned the object. Do not retry it.
                if (discardReleaseFailures.incrementAndGet() == 1) {
                    log.log(java.util.logging.Level.WARNING, "staged reference release failed", failure);
                }
            } finally {
                discarded.incrementAndGet();
            }
        }
    }

    private long admitted() {
        long count = accepted.get();
        return count < 0 ? cutoff : count;
    }

    private void admit() {
        if (accepted.incrementAndGet() < 0) throw new IllegalStateException("feed has stopped admitting input");
    }

    public InMemoryEventSource() {
        super("inMemoryEventFeed");
    }

    /** Called by the flow manager as it registers this source, before {@code output} is assigned. */
    @Override
    public void setEventToQueuePublisher(EventToQueuePublisher<T> targetQueue) {
        probeFeedStatus(targetQueue);
    }

    /**
     * Unbounded: anyone may offer more at any time. Caught up once the start is complete and nothing accepted is still
     * waiting to be published.
     */
    private void probeFeedStatus(EventToQueuePublisher<?> publisher) {
        if (publisher != null) {
            publisher.feedStatusProbe(() -> startComplete.get() && published.get() == admitted(), false);
        }
    }

    @Override
    public void start() {
        // configure caching behavior on publisher
        output.setCacheEventLog(cacheEventLog);
        output.setRetainEventLogAfterStart(retainEventLogAfterStart);
        if (cacheEventLog) {
            // Pre-start: accept items but cache them without publishing
            publishToQueue = false;
        } else {
            publishToQueue = true;
        }
    }

    @Override
    public void startComplete() {
        startComplete.set(true);
        // Replay anything cached in the publisher and stop logging publishes; only then go live (see publishToQueue)
        output.startComplete();
        publishToQueue = true;
    }

    /** As {@link #tryOffer}, throwing on a fenced non-null offer. Null remains a no-op. */
    public void offer(T item) {
        if (item != null && !tryOffer(item)) throw new IllegalStateException("feed has stopped admitting input");
    }

    /**
     * Transfer one input reference on success. False for null or after the admission fence;
     * ownership stays with the caller on refusal. Acceptance is not a delivery receipt.
     */
    public final boolean tryOffer(T item) {
        if (item == null) return false;
        // Shared owners bind before going live. Serialize pre-start and shared offers with the
        // cutoff so even a terminal close cannot overlook an accepted but not yet linked item.
        if (!publishToQueue || sharedOwner != null) {
            synchronized (pending) {
                return enqueue(item);
            }
        }
        return enqueue(item);
    }

    private boolean enqueue(T item) {
        if (accepted.incrementAndGet() < 0) return false;
        return pending.offer(item);
    }

    /** A handler pipe can have many producers; a shared source has only one dispatch owner. */
    void publishFromPipe(T item) {
        if (sharedOwner != null && sharedOwner != Thread.currentThread()) offer(item);
        else publishNow(item);
    }

    /**
     * Publish immediately bypassing internal queue. Respects caching state.
     */
    public void publishNow(T item) {
        if (item == null) return;
        if (sharedOwner != null && sharedOwner != Thread.currentThread()) {
            throw new IllegalStateException("use offer from outside the co-host owner");
        }
        admit();
        try {
            if (publishToQueue) {
                output.publish(item);
            } else {
                output.publishOrCache(item);
            }
        } finally {
            published.incrementAndGet();
        }
    }

    /** For draining subclasses after they have fenced producers. Includes an offer still being enqueued. */
    public boolean inputDrained() {
        return stagingEmpty();
    }

    /** Non-overridable staging check, independent of any additional application drain. */
    public final boolean stagingEmpty() {
        return published.get() + discarded.get() == admitted();
    }

    @Override
    public int doWork() throws Exception {
        if (discarding) return 0;
        int count = 0;
        T item;
        // Standalone and manually pumped sources retain the drain-to-empty contract.
        int limit = sharedOwner == null ? Integer.MAX_VALUE : MAX_PER_TURN;
        while (count < limit && (limit == Integer.MAX_VALUE || !timedDrain || System.nanoTime() - publishUntil < 0)
                && (item = pending.poll()) != null) {
            try {
                if (publishToQueue) {
                    output.publish(item);
                } else {
                    output.publishOrCache(item);
                }
            } finally {
                published.incrementAndGet();
            }
            count++;
        }
        return count;
    }

    @Override
    public NamedFeedEvent<T>[] eventLog() {
        List<NamedFeedEvent> eventLog = (List) output.getEventLog();
        return eventLog.toArray(new NamedFeedEvent[0]);
    }

    @Override
    public String getFeedName() {
        return getName();
    }

    // for testing
    void setOutput(EventToQueuePublisher<?> output) {
        this.output = (EventToQueuePublisher<T>) output;
        probeFeedStatus(output);
    }
}
