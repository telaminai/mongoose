/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.connector.memory;

import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.mongoose.dispatch.EventToQueuePublisher;
import com.telamin.mongoose.service.DrainingEventSource;
import com.telamin.mongoose.service.extension.AbstractAgentHostedEventSourceService;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.java.Log;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An in-memory event source that allows programmatic offering of events which are
 * then published to the event flow. Supports optional caching of events before
 * startComplete, mirroring the behavior of FileEventSource for pre-start replay.
 */
@Log
@SuppressWarnings("all")
public class InMemoryEventSource<T> extends AbstractAgentHostedEventSourceService<T> {

    final StagedInput<T> staging = new StagedInput<>(this instanceof DrainingEventSource);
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
            publisher.feedStatusProbe(() -> startComplete.get() && staging.caughtUp(), false);
        }
    }

    @Override
    public void start() {
        staging.started();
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
        // Replay anything cached in the publisher and stop logging publishes; only then go live (see publishToQueue)
        output.startComplete();
        publishToQueue = true;
        startComplete.set(true);
    }

    /** A fenced shared source refuses non-null offers. Null remains a no-op. */
    public void offer(T item) {
        if (item != null && !staging.tryOffer(item)) throw new IllegalStateException("feed has stopped admitting input");
    }

    /** A processor's pipe write never throws at a shutdown fence: a refused write is counted and released. */
    void publishFromPipe(T item) {
        if (item == null) return;
        if (staging.foreignOwner()) {
            if (!staging.tryOffer(item)) staging.refuse(item);
        } else if (staging.tryBeginImmediate()) {
            publishItem(item);
        } else {
            staging.refuse(item);
        }
    }

    /** Immediate publication is restricted to the owner when sharing a processor. */
    public void publishNow(T item) {
        if (item == null) return;
        staging.beginImmediate();
        publishItem(item);
    }

    void publishItem(T item) {
        try {
            if (publishToQueue) output.publish(item);
            else output.publishOrCache(item);
        } finally {
            staging.attempted();
        }
    }

    @Override
    public int doWork() throws Exception {
        return staging.drain(this);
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
