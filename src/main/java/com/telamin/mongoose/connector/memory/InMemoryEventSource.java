/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.connector.memory;

import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.mongoose.dispatch.EventToQueuePublisher;
import com.telamin.mongoose.dispatch.PoolReferences;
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

    private final ConcurrentLinkedQueue<T> pending = new ConcurrentLinkedQueue<>();
    // Agent-owned. The mapper may have consumed the original and returned a different borrow.
    private EventToQueuePublisher<T>.PendingPublication startupHead;
    private boolean draining;
    private volatile boolean closed;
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
            publisher.feedStatusProbe(() -> startComplete.get() && published.get() == accepted.get(), false);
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

    /**
     * Offer an event into this source. Thread-safe.
     * Items are queued and dispatched on the agent thread via doWork to
     * honor back-pressure and lifecycle semantics similar to file source.
     */
    public void offer(T item) {
        if (item == null) {
            return;
        }
        if (closed) throw new IllegalStateException("Source closed");
        accepted.incrementAndGet();
        pending.offer(item);
        // Close may have drained the queue between the check and the offer.
        if (closed) discardPending();
    }

    /**
     * Publish immediately bypassing internal queue. Respects caching state.
     */
    public void publishNow(T item) {
        if (item == null) return;
        if (closed) throw new IllegalStateException("Source closed");
        accepted.incrementAndGet();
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

    @Override
    public int doWork() throws Exception {
        // A mapper or reset callback can re-enter this agent on the same thread.
        if (draining || closed) return 0;
        draining = true;
        try {
            return drainPending();
        } finally {
            draining = false;
        }
    }

    private int drainPending() {
        int count = 0;
        if (startupHead != null) {
            if (!publishToQueue) return 0;
            var head = startupHead;
            startupHead = null;
            head.publish();
            published.incrementAndGet();
            count++;
        }
        T item;
        while ((item = pending.poll()) != null) {
            if (publishToQueue) {
                output.publish(item);
            } else {
                startupHead = output.publishOrCacheQueued(item);
                if (startupHead != null) {
                    if (closed) discardHead();
                    break;
                }
            }
            published.incrementAndGet();
            count++;
        }
        return count;
    }

    @Override
    public void onClose() {
        closed = true;
        try {
            discardHead();
        } finally {
            discardPending();
        }
    }

    private void discardHead() {
        if (startupHead != null) {
            var head = startupHead;
            startupHead = null;
            head.close();
        }
    }

    private void discardPending() {
        T item;
        while ((item = pending.poll()) != null) {
            try {
                var tracker = PoolReferences.trackerOf(item);
                if (tracker != null) tracker.releaseReference();
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                com.telamin.mongoose.service.error.ErrorReporting.report(
                        "InMemoryEventSource:" + getName(), "Failed to release discarded input", failure,
                        com.telamin.mongoose.service.error.ErrorEvent.Severity.ERROR);
            }
        }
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
