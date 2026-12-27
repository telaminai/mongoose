/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.service.extension;

import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.annotations.runtime.ServiceRegistered;
import com.telamin.fluxtion.runtime.input.NamedFeed;
import com.telamin.fluxtion.runtime.input.SubscriptionManager;
import com.telamin.fluxtion.runtime.node.EventSubscription;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.dispatch.EventToQueuePublisher;
import com.telamin.mongoose.service.*;
import com.telamin.mongoose.service.scheduler.SchedulerService;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.java.Log;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Base class for event source services that participate in Fluxtion's event flow.
 * <p>
 * Responsibilities:
 * <ul>
 *   <li>Register the service as an {@link EventSource} with the event flow manager</li>
 *   <li>Manage subscription keys and subscription lifecycle for processors</li>
 *   <li>Expose knobs for event wrapping, slow-consumer handling, and data mapping</li>
 * </ul>
 * <p>
 * Subclasses typically:
 * <ul>
 *   <li>Construct with a unique service name and desired callback type</li>
 *   <li>Publish data via the configured {@link EventToQueuePublisher} obtained in {@link #setEventFlowManager}</li>
 *   <li>Call {@link #subscribe()} when a processor should begin receiving events</li>
 * </ul>
 *
 * @param <T> event type emitted by this source
 */
@Log
public abstract class AbstractEventSourceService<T>
        implements
        NamedFeed<T>,
        LifeCycleEventSource<T> {

    /**
     * Unique service name for this event source.
     */
    @Getter
    @Setter
    protected String name;
    /**
     * Callback type used to map published events to subscriber invocations.
     */
    private final CallBackType eventToInvokeType;
    /**
     * Optional supplier for a custom event-to-invoke mapping strategy.
     */
    private final Supplier<EventToInvokeStrategy> eventToInokeStrategySupplier;
    /**
     * Publisher provided by the EventFlowManager used to emit events to subscribers.
     */
    protected EventToQueuePublisher<T> output;
    /**
     * Logical service name as registered with the EventFlowManager.
     */
    protected String serviceName;
    /**
     * Subscription key used by processors to subscribe to this source.
     */
    protected EventSubscriptionKey<T> subscriptionKey;
    /**
     * Scheduler service injected at runtime for time-based operations.
     */
    protected SchedulerService scheduler;
    private EventWrapStrategy eventWrapStrategy = EventWrapStrategy.SUBSCRIPTION_NOWRAP;
    /** @deprecated Stored for compatibility only; never consulted by the publisher. */
    @Deprecated
    private SlowConsumerStrategy slowConsumerStrategy = SlowConsumerStrategy.BACKOFF;
    @Getter(AccessLevel.PROTECTED)
    private Function<T, ?> dataMapper = Function.identity();
    /** Deliver feed status changes to subscribers (docs/design/feed-caught-up.md); off by default. */
    @Getter
    private boolean feedStatusEvents = false;
    /**
     * How many times this feed instance has subscribed each processor to {@link #subscriptionKey}: what
     * {@link #unSubscribe(DataFlow, EventSubscription)} and {@link #removeAllSubscriptions(DataFlow)} may take back, so
     * neither removes a subscription this instance did not make. Processors call in on their own threads. Weak keys: a
     * processor that is never detached is not retained by the feed.
     */
    private final Map<DataFlow, Integer> subscriptionsByProcessor = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Construct an event source with default ON_EVENT callback type.
     *
     * @param name unique service name
     */
    protected AbstractEventSourceService(String name) {
        this(name, CallBackType.ON_EVENT_CALL_BACK);
    }

    /**
     * Construct an event source with an explicit callback type.
     *
     * @param name              unique service name
     * @param eventToInvokeType callback type for event delivery
     */
    public AbstractEventSourceService(String name, CallBackType eventToInvokeType) {
        this(name, eventToInvokeType, null);
    }

    /**
     * Construct an event source with explicit callback and mapping strategy.
     *
     * @param name                         unique service name
     * @param eventToInvokeType            callback type for event delivery
     * @param eventToInokeStrategySupplier optional supplier for custom event mapping
     */
    public AbstractEventSourceService(
            String name,
            CallBackType eventToInvokeType,
            Supplier<EventToInvokeStrategy> eventToInokeStrategySupplier) {
        this.name = name;
        this.eventToInvokeType = eventToInvokeType;
        this.eventToInokeStrategySupplier = eventToInokeStrategySupplier;
    }

    @Override
    public void setEventFlowManager(EventFlowManager eventFlowManager, String serviceName) {
        this.serviceName = serviceName;
        output = eventFlowManager.registerEventSource(serviceName, this);
        output.setEventWrapStrategy(eventWrapStrategy);
        output.setDataMapper(dataMapper);
        output.setDeliverFeedStatus(feedStatusEvents);
        subscriptionKey = new EventSubscriptionKey<>(
                new EventSourceKey<>(serviceName),
                eventToInvokeType
        );

        if (eventToInokeStrategySupplier != null) {
            eventFlowManager.registerEventMapperFactory(eventToInokeStrategySupplier, eventToInvokeType);
        }
    }

    /**
     * Injection point for the shared scheduler service.
     *
     * @param scheduler the scheduler service instance provided by the server
     */
    @ServiceRegistered
    public void scheduler(SchedulerService scheduler) {
        this.scheduler = scheduler;
    }

    @Override
    public void init() {

    }

    @Override
    public String getFeedName() {
        return getName();
    }

    /**
     * Subscribe the current processor (from ProcessorContext) to this event source.
     * If no processor is present in context, logs a warning and does nothing.
     */
    public void subscribe() {
        var current = com.telamin.mongoose.dispatch.ProcessorContext.currentProcessor();
        log.info("adding subscription for service '" + serviceName + "' to '" + current + "'");
        if (current == null) {
            log.warning("subscribe called with no current processor in context; skipping subscription for service '" + serviceName + "'");
            return;
        }
        SubscriptionManager subscriptionManager = current.getSubscriptionManager();
        subscriptionManager.subscribe(subscriptionKey);
        subscriptionsByProcessor.merge(current, 1, Integer::sum);
    }

    @Override
    public void tearDown() {

    }

    @Override
    public void registerSubscriber(DataFlow subscriber) {
        if (eventWrapStrategy == EventWrapStrategy.BROADCAST_NOWRAP || eventWrapStrategy == EventWrapStrategy.BROADCAST_NAMED_EVENT) {
            log.info("registerSubscriber for broadcast receive " + subscriber);
            subscribe();
        }
    }

    @Override
    public void subscribe(DataFlow subscriber, EventSubscription<?> eventSubscription) {
        log.info("subscribe request for " + eventSubscription + " from " + subscriber);
        if (serviceName.equals(eventSubscription.filterString())) {
            log.info("subscribe request for " + eventSubscription + " from " + subscriber
                    + " matches service name:" + serviceName);
            subscribe();
        } else {
            log.info("ignoring subscribe request for " + eventSubscription + " from " + subscriber
                    + " does not match service name:" + serviceName);
        }
    }

    /**
     * Takes back one subscription of {@code subscriber} to this feed, made by {@link #subscribe()}, when
     * {@code eventSubscription} names this feed, as {@link #subscribe(DataFlow, EventSubscription)} acts only for this
     * feed. A request naming another feed, or with no subscription of this instance left to take back, changes nothing.
     */
    @Override
    public void unSubscribe(DataFlow subscriber, EventSubscription<?> eventSubscription) {
        if (serviceName == null || !serviceName.equals(eventSubscription.filterString())) {
            log.fine("ignoring unsubscribe request for " + eventSubscription + " from " + subscriber
                    + " does not match service name:" + serviceName);
            return;
        }
        if (release(subscriber, 1) == 0) {
            log.fine("ignoring unsubscribe request for " + eventSubscription + " from " + subscriber
                    + ": no subscription of service " + serviceName + " left to remove");
            return;
        }
        log.info("unsubscribe request for " + eventSubscription + " from " + subscriber
                + " matches service name:" + serviceName);
        subscriber.getSubscriptionManager().unSubscribe(subscriptionKey);
    }

    /**
     * Takes back every subscription of {@code subscriber} this feed instance made, and only those: the subscriber's
     * other feeds, other subscribers, and subscriptions to this feed's key made otherwise, for example by a later
     * instance registered under the same name, are left as they are. Calling it again changes nothing.
     */
    @Override
    public void removeAllSubscriptions(DataFlow subscriber) {
        int held = release(subscriber, Integer.MAX_VALUE);
        if (held == 0) {
            return;
        }
        log.info("removing " + held + " subscription(s) of service '" + serviceName + "' for " + subscriber);
        SubscriptionManager subscriptionManager = subscriber.getSubscriptionManager();
        for (int i = 0; i < held; i++) {
            subscriptionManager.unSubscribe(subscriptionKey);
        }
    }

    /** Removes up to {@code wanted} of the subscriber's recorded subscriptions; returns how many were removed. */
    private int release(DataFlow subscriber, int wanted) {
        synchronized (subscriptionsByProcessor) {
            Integer held = subscriptionsByProcessor.get(subscriber);
            if (held == null) {
                return 0;
            }
            int taken = Math.min(held, wanted);
            if (held == taken) {
                subscriptionsByProcessor.remove(subscriber);
            } else {
                subscriptionsByProcessor.put(subscriber, held - taken);
            }
            return taken;
        }
    }

    @Override
    public void setEventWrapStrategy(EventWrapStrategy eventWrapStrategy) {
        this.eventWrapStrategy = eventWrapStrategy;
        if (output != null) {
            output.setEventWrapStrategy(eventWrapStrategy);
        }
    }

    /** @deprecated Ignored compatibility setting; the overload policy is set per feed (telaminai/mongoose#79). */
    @Deprecated
    @Override
    public void setSlowConsumerStrategy(SlowConsumerStrategy slowConsumerStrategy) {
        this.slowConsumerStrategy = slowConsumerStrategy;
    }

    @Override
    public void setFeedStatusEvents(boolean feedStatusEvents) {
        this.feedStatusEvents = feedStatusEvents;
        if (output != null) {
            output.setDeliverFeedStatus(feedStatusEvents);
        }
    }

    /**
     * Report a change of this feed's state to the host and, when {@link #setFeedStatusEvents delivery} is on, to the
     * subscribers (docs/design/feed-caught-up.md). Call on a transition only; a no-op before the publisher is bound.
     */
    protected void reportFeedStatus(com.telamin.mongoose.service.feedstatus.FeedState state, boolean bounded, String detail) {
        if (output != null) {
            output.reportFeedStatus(state, bounded, detail);
        }
    }

    @Override
    public void setDataMapper(Function<T, ?> dataMapper) {
        this.dataMapper = dataMapper;
        if (output != null) {
            output.setDataMapper(dataMapper);
        }
    }
}
