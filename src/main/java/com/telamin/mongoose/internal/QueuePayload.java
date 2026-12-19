// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.internal;

import com.telamin.fluxtion.runtime.event.BroadcastEvent;
import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.fluxtion.runtime.event.ReplayRecord;
import com.telamin.mongoose.dispatch.PositionedItem;
import com.telamin.mongoose.replay.JournalledItem;
import com.telamin.mongoose.service.pool.PoolAware;
import com.telamin.mongoose.service.pool.impl.PoolTracker;

/** Publisher, queue and reader must agree about the single owner through nested envelopes. */
public final class QueuePayload {
    private static final int MAX_INPUT_DEPTH = 64;

    private QueuePayload() {}

    public static PoolTracker<?> trackerOf(Object event) {
        if (event instanceof PoolAware owner) return owner.getPoolTracker();
        return wrappedTracker(event, MAX_INPUT_DEPTH);
    }

    /** After input validation the publisher may add a position and one named or journal envelope. */
    public static PoolTracker<?> queuedTrackerOf(Object event) {
        if (event instanceof PoolAware owner) return owner.getPoolTracker();
        return wrappedTracker(event, MAX_INPUT_DEPTH + 2);
    }

    private static PoolTracker<?> wrappedTracker(Object event, int limit) {
        for (int depth = 0; ; depth++) {
            if (event instanceof PoolAware owner) return owner.getPoolTracker();
            if (event instanceof NamedFeedEvent<?> named) event = named.data();
            else if (event instanceof PositionedItem positioned) event = positioned.item();
            else if (event instanceof JournalledItem journalled) event = journalled.item();
            else if (event instanceof ReplayRecord replay) event = replay.getEvent();
            else if (event instanceof BroadcastEvent broadcast) event = broadcast.getEvent();
            else return null;
            if (depth == limit) throw new IllegalArgumentException("Cyclic or excessively nested event envelope");
        }
    }
}
