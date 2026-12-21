// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose;

import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.input.NamedFeed;
import com.telamin.fluxtion.runtime.input.SubscriptionManagerNode;
import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.fluxtion.runtime.node.EventSubscription;

/**
 * Subscription-only binding for a boot feed. Fluxtion retains the first binding
 * per name. Revoke it on startup failure so subsequent subscription callbacks
 * cannot reach the closed delegate.
 */
final class BootFeed implements NamedFeed<Object> {
    private final String name;
    private volatile NamedFeed<?> target;

    BootFeed(String name, NamedFeed<?> target) {
        this.name = name;
        this.target = target;
    }

    // Keyed-only feeds also have a pending completion, but no named subscriptions.
    void registerWith(SubscriptionManagerNode manager) {
        if (target != null) manager.registerEventFeedService(this, name);
    }

    void revoke() { target = null; }

    @Override public NamedFeedEvent<?>[] eventLog() {
        var feed = target;
        return feed == null ? EMPTY_ARRAY : feed.eventLog();
    }

    public String getFeedName() { return name; }
    public void registerSubscriber(DataFlow subscriber) {
        var feed = target;
        if (feed != null) feed.registerSubscriber(subscriber);
    }
    public void subscribe(DataFlow subscriber, EventSubscription<?> key) {
        var feed = target;
        if (feed != null) feed.subscribe(subscriber, key);
    }
    public void unSubscribe(DataFlow subscriber, EventSubscription<?> key) {
        var feed = target;
        if (feed != null) feed.unSubscribe(subscriber, key);
    }
    public void removeAllSubscriptions(DataFlow subscriber) {
        var feed = target;
        if (feed != null) feed.removeAllSubscriptions(subscriber);
    }
}
