// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dispatch;

import com.telamin.fluxtion.runtime.event.BroadcastEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEventImpl;
import com.telamin.fluxtion.runtime.event.ReplayRecord;
import com.telamin.mongoose.replay.JournalledItem;
import com.telamin.mongoose.service.pool.PoolAware;
import com.telamin.mongoose.service.pool.RetentionCopy;
import com.telamin.mongoose.service.pool.impl.PoolTracker;

/** The same ownership path for publishers, queue readers and discarded events. */
public final class PoolReferences {
    private PoolReferences() {}

    /** Detached cache entries no longer participate in reference counting. */
    public static PoolTracker<?> trackerOf(Object event) {
        PoolAware pooled = payload(event);
        if (pooled == null) return null;
        PoolTracker<?> tracker = pooled.getPoolTracker();
        return tracker.isDetached() ? null : tracker;
    }

    // Walk each link once, without allocating a visited set. Check for a cycle
    // against a checkpoint refreshed after 1, 2, 4, ... more links.
    static PoolAware payload(Object event) {
        Object checkpoint = event;
        int distance = 0, span = 1;
        while (event != null) {
            if (event instanceof PoolAware pooled) return pooled;
            if (event instanceof PositionedItem positioned) event = positioned.item();
            else if (event instanceof JournalledItem journalled) event = journalled.item();
            else if (event instanceof ReplayRecord replay) event = replay.getEvent();
            else if (event instanceof BroadcastEvent broadcast) event = broadcast.getEvent();
            else if (event instanceof NamedFeedEvent<?> named) event = named.data();
            else return null;
            if (event == checkpoint) throw new IllegalArgumentException("Cyclic event wrapper");
            if (++distance == span) {
                checkpoint = event;
                distance = 0;
                span <<= 1;
            }
        }
        return null;
    }

    // Copy the mutable envelope, not the borrow. Neither later sender mutation
    // nor another reader can redirect cleanup to a different tracker.
    static Object snapshot(Object event) {
        return snapshot(event, 0);
    }

    private static Object snapshot(Object event, int depth) {
        if (depth >= 128) throw new IllegalArgumentException("Excessive event nesting");
        // Base constructors would slice custom fields. Sharing a mutable
        // envelope instead could redirect cleanup to a different borrow.
        if ((event instanceof NamedFeedEvent<?> && event.getClass() != NamedFeedEventImpl.class)
                || (event instanceof BroadcastEvent && event.getClass() != BroadcastEvent.class)
                || (event instanceof ReplayRecord && event.getClass() != ReplayRecord.class)) {
            if (payload(event) != null || !(event instanceof RetentionCopy copier)) {
                throw new IllegalArgumentException("Custom event envelopes require an unpooled RetentionCopy");
            }
            Object copy = copier.copyForRetention();
            if (copy == null || copy == event || copy.getClass() != event.getClass() || payload(copy) != null) {
                throw new IllegalArgumentException("Expected independent, type-preserving event envelope copy");
            }
            return copy;
        }
        if (event instanceof NamedFeedEvent<?> named) {
            @SuppressWarnings("unchecked")
            var copy = ((NamedFeedEventImpl<Object>) event).clone();
            copy.data(snapshot(named.data(), depth + 1));
            copy.setEventTime(named.getEventTime());
            return copy;
        }
        if (event instanceof PoolAware) return event;
        if (event instanceof BroadcastEvent broadcast) {
            return new BroadcastEvent(snapshot(broadcast.getEvent(), depth + 1));
        }
        if (event instanceof ReplayRecord replay) {
            var copy = new ReplayRecord();
            copy.setWallClockTime(replay.getWallClockTime());
            copy.setEvent(snapshot(replay.getEvent(), depth + 1));
            return copy;
        }
        if (event instanceof PositionedItem p) {
            Object nested = snapshot(p.item(), depth + 1);
            return nested == p.item() ? event : new PositionedItem(p.sequence(), p.position(), p.epoch(), nested);
        }
        if (event instanceof JournalledItem j) {
            Object nested = snapshot(j.item(), depth + 1);
            return nested == j.item() ? event : new JournalledItem(j.seq(), nested);
        }
        return event;
    }
}
