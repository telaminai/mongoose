/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.dutycycle;

import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.fluxtion.runtime.input.EventFeed;
import com.telamin.fluxtion.runtime.input.NamedFeed;
import com.telamin.fluxtion.runtime.input.SubscriptionManager;
import com.telamin.fluxtion.runtime.input.SubscriptionManagerNode;
import com.telamin.fluxtion.runtime.node.EventSubscription;
import com.telamin.fluxtion.runtime.service.Service;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.dispatch.ProcessorContext;
import com.telamin.mongoose.service.EventSubscriptionKey;
import com.telamin.mongoose.service.extension.AbstractEventSourceService;
import com.telamin.mongoose.service.scheduler.DeadWheelScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Named-feed subscriptions of processors changing at runtime (mongoose#113). Two processor groups share one
 * {@link EventFlowManager}; each processor keeps its subscriptions in a real {@link SubscriptionManagerNode}, as a
 * generated processor does, and the feeds are real {@link AbstractEventSourceService}s publishing through their
 * publishers. The groups are driven on the test thread, so every delivery is checked exactly: what each processor
 * receives, and that nothing arrives twice.
 * <p>
 * A processor's subscription to a feed is counted by the processor's subscription manager. The feed is told of the first
 * subscription and of the unsubscribe that brings the count back to zero; it then changes only that processor's
 * subscription to that feed. Removing a feed from a processor detaches the processor from that feed instance only.
 */
class NamedFeedSubscriptionTest {

    private final EventFlowManager flowManager = new EventFlowManager();
    private final ConcurrentHashMap<String, Service<?>> registry = new ConcurrentHashMap<>();
    private final Map<Feed, Service<?>> services = new IdentityHashMap<>();
    private ComposingEventProcessorAgent g1;
    private ComposingEventProcessorAgent g2;
    private Subscriber p1;
    private Subscriber p2;

    @BeforeEach
    void startTwoGroups() throws Exception {
        g1 = new ComposingEventProcessorAgent("g1", flowManager, null, new DeadWheelScheduler(), registry);
        g2 = new ComposingEventProcessorAgent("g2", flowManager, null, new DeadWheelScheduler(), registry);
        p1 = new Subscriber();
        p2 = new Subscriber();
        g1.addNamedEventProcessor(() -> new NamedEventProcessor("p1", p1));
        g2.addNamedEventProcessor(() -> new NamedEventProcessor("p2", p2));
        g1.onStart();
        g2.onStart();
        cycle();
    }

    @AfterEach
    void closeGroups() {
        ProcessorContext.removeCurrentProcessor();
        g1.onClose();
        g2.onClose();
    }

    // ------------------------------------------------------------------------------------------------ unsubscribe

    @Test
    void unsubscribingFromOneFeedKeepsTheProcessorsOtherFeeds() throws Exception {
        Feed a = addFeed("A");
        Feed b = addFeed("B");
        as(p1, () -> {
            p1.subscriptions.subscribeToNamedFeed("A");
            p1.subscriptions.subscribeToNamedFeed("B");
        });
        as(p2, () -> p2.subscriptions.subscribeToNamedFeed("A"));

        publish(a, "A1");
        publish(b, "B1");
        assertEquals(List.of("A1", "B1"), p1.take());
        assertEquals(List.of("A1"), p2.take());

        as(p1, () -> p1.subscriptions.unSubscribeToNamedFeed("A"));
        publish(a, "A2");
        publish(b, "B2");
        assertEquals(List.of("B2"), p1.take(), "p1 left A only");
        assertEquals(List.of("A2"), p2.take(), "p2 still reads A");

        as(p2, () -> p2.subscriptions.unSubscribeToNamedFeed("A"));
        publish(a, "A3");
        publish(b, "B3");
        assertEquals(List.of("B3"), p1.take());
        assertEquals(List.of(), p2.take());
    }

    @Test
    void anUnsubscribeNamingAnotherFeedIsIgnored() throws Exception {
        Feed a = addFeed("A");
        Feed b = addFeed("B");
        as(p1, () -> {
            p1.subscriptions.subscribeToNamedFeed("A");
            p1.subscriptions.subscribeToNamedFeed("B");
        });

        as(p1, () -> a.unSubscribe(p1, subscription("B")));
        publish(a, "A1");
        publish(b, "B1");
        assertEquals(List.of("A1", "B1"), p1.take(), "feed A was asked about B: neither subscription changes");

        as(p1, () -> b.unSubscribe(p1, subscription("B")));
        publish(a, "A2");
        publish(b, "B2");
        assertEquals(List.of("A2"), p1.take(), "feed B was asked about B: only B is left");
    }

    @Test
    void anUnsubscribeTheFeedDidNotSubscribeLeavesOtherDemandForTheFeed() throws Exception {
        Feed a = addFeed("A");
        // demand for A's key that did not come through the feed: the processor subscribed the key itself
        as(p1, () -> p1.subscriptions.subscribe(a.key()));
        as(p1, () -> p1.subscriptions.subscribeToNamedFeed("A"));
        publish(a, "A1");
        assertEquals(List.of("A1"), p1.take(), "two subscriptions to one key, delivered once");

        as(p1, () -> p1.subscriptions.unSubscribeToNamedFeed("A"));
        as(p1, () -> a.unSubscribe(p1, subscription("A")));     // a repeated unsubscribe: nothing left to remove
        publish(a, "A2");
        assertEquals(List.of("A2"), p1.take(), "the processor's own subscription to the key is still live");

        as(p1, () -> p1.subscriptions.unSubscribe(a.key()));
        publish(a, "A3");
        assertEquals(List.of(), p1.take());
    }

    @Test
    void countTwoOneZero_eachFeedAndSubscriberKeepsItsOwnSubscriptions() throws Exception {
        Feed a = addFeed("A");
        Feed b = addFeed("B");
        as(p1, () -> {
            p1.subscriptions.subscribeToNamedFeed("A");
            p1.subscriptions.subscribeToNamedFeed("A");      // count 2
            p1.subscriptions.subscribeToNamedFeed("B");
        });
        as(p2, () -> p2.subscriptions.subscribeToNamedFeed("A"));

        publish(a, "A1");
        assertEquals(List.of("A1"), p1.take(), "subscribed twice, delivered once");
        assertEquals(List.of("A1"), p2.take());

        as(p1, () -> p1.subscriptions.unSubscribeToNamedFeed("A"));    // count 1
        publish(a, "A2");
        publish(b, "B2");
        assertEquals(List.of("A2", "B2"), p1.take());
        assertEquals(List.of("A2"), p2.take());

        as(p1, () -> p1.subscriptions.unSubscribeToNamedFeed("A"));    // count 0
        publish(a, "A3");
        publish(b, "B3");
        assertEquals(List.of("B3"), p1.take(), "p1 left A, and only A");
        assertEquals(List.of("A3"), p2.take(), "p2 is not affected by p1 leaving");
    }

    @Test
    void countZeroThenOne_aSubscriptionAfterTheLastUnsubscribeReachesTheFeed() throws Exception {
        assumeTrue(RuntimeBehaviour.namedSubscriptionIsForgottenAtZero(),
                "this runtime keeps a named subscription after its last unsubscribe, so subscribing again is not passed on");
        Feed a = addFeed("A");
        Feed b = addFeed("B");
        as(p1, () -> {
            p1.subscriptions.subscribeToNamedFeed("A");
            p1.subscriptions.subscribeToNamedFeed("B");
            p1.subscriptions.unSubscribeToNamedFeed("A");
        });
        publish(a, "A1");
        assertEquals(List.of(), p1.take());

        as(p1, () -> p1.subscriptions.subscribeToNamedFeed("A"));      // count 1 again
        publish(a, "A2");
        publish(b, "B2");
        assertEquals(List.of("A2", "B2"), p1.take(), "subscribed again: delivered once");

        as(p1, () -> p1.subscriptions.unSubscribeToNamedFeed("A"));
        publish(a, "A3");
        assertEquals(List.of(), p1.take(), "and the next unsubscribe reaches the feed too");
    }

    // ------------------------------------------------------------------------------------------------ late feeds

    @Test
    void aFeedAddedLateIsSubscribedForTheOpenSubscriptionsOnly() throws Exception {
        as(p1, () -> p1.subscriptions.subscribeToNamedFeed("C"));     // before any feed C exists
        Feed c = addFeed("C");
        publish(c, "C1");
        assertEquals(List.of("C1"), p1.take());
        assertEquals(List.of(), p2.take(), "p2 never subscribed to C");
    }

    @Test
    void aFeedAddedLateUnderANameTheProcessorLeftIsNotSubscribed() throws Exception {
        assumeTrue(RuntimeBehaviour.namedSubscriptionIsForgottenAtZero(),
                "this runtime keeps a named subscription after its last unsubscribe and subscribes a later feed to it");
        Feed a = addFeed("A");
        as(p1, () -> {
            p1.subscriptions.subscribeToNamedFeed("A");
            p1.subscriptions.unSubscribeToNamedFeed("A");
        });
        removeFeed(a);
        Feed again = addFeed("A");
        publish(again, "A1");
        assertEquals(List.of(), p1.take());
    }

    // ------------------------------------------------------------------------------------------------ removal

    @Test
    void aRemovedFeedNoLongerDeliversAndTheOtherFeedsDo() throws Exception {
        Feed a = addFeed("A");
        Feed b = addFeed("B");
        as(p1, () -> {
            p1.subscriptions.subscribeToNamedFeed("A");
            p1.subscriptions.subscribeToNamedFeed("B");
        });
        as(p2, () -> p2.subscriptions.subscribeToNamedFeed("B"));
        publish(b, "B1");
        assertEquals(List.of("B1"), p1.take());
        assertEquals(List.of("B1"), p2.take());

        removeFeed(b);
        publish(b, "B2");
        publish(a, "A2");
        assertEquals(List.of("A2"), p1.take(), "the removed feed reaches no processor; A is untouched");
        assertEquals(List.of(), p2.take());
    }

    @Test
    void removingAnOldFeedInstanceAfterANewOneTookItsNameKeepsTheNewOne() throws Exception {
        Feed old = addFeed("B");
        as(p1, () -> p1.subscriptions.subscribeToNamedFeed("B"));
        as(p2, () -> p2.subscriptions.subscribeToNamedFeed("B"));
        publish(old, "old-1");
        assertEquals(List.of("old-1"), p1.take());
        assertEquals(List.of("old-1"), p2.take());

        removeFeed(old);
        Feed replacement = addFeed("B");
        publish(replacement, "new-1");
        assertEquals(List.of("new-1"), p1.take(), "the replacement serves the open subscription, once");
        assertEquals(List.of("new-1"), p2.take());

        // the old instance is detached from p1 again, late, as a runtime may do on a delayed deregistration
        as(p1, () -> old.removeAllSubscriptions(p1));
        publish(replacement, "new-2");
        assertEquals(List.of("new-2"), p1.take(), "the old instance's removal does not detach the replacement");
        assertEquals(List.of("new-2"), p2.take());
    }

    /**
     * The processor's subscription manager is told, late, that the old instance is deregistered, after a new instance
     * took its name. The manager must ignore it: the name stays bound to the new instance and the processor stays
     * attached to it. Mongoose itself delivers a deregistration only once, so this exercises the runtime contract
     * Mongoose relies on now that removing a feed really detaches it.
     */
    @Test
    void aLateDeregistrationOfAnOldFeedInstanceKeepsTheNewOne() throws Exception {
        Feed old = addFeed("B");
        as(p1, () -> p1.subscriptions.subscribeToNamedFeed("B"));
        as(p2, () -> p2.subscriptions.subscribeToNamedFeed("B"));
        removeFeed(old);
        Feed replacement = addFeed("B");
        publish(replacement, "new-1");
        assertEquals(List.of("new-1"), p1.take());
        assertEquals(List.of("new-1"), p2.take());

        as(p1, () -> p1.subscriptions.deRegisterEventFeedService(old, "B"));
        publish(replacement, "new-2");
        assertEquals(List.of("new-2"), p1.take(), "a deregistration naming the old instance does not detach the new one");
        assertEquals(List.of("new-2"), p2.take());
    }

    @Test
    void removeAllSubscriptionsDetachesOnlyThatProcessorAndOnlyOnce() throws Exception {
        Feed a = addFeed("A");
        Feed b = addFeed("B");
        as(p1, () -> {
            p1.subscriptions.subscribeToNamedFeed("A");
            p1.subscriptions.subscribeToNamedFeed("B");
        });
        as(p2, () -> p2.subscriptions.subscribeToNamedFeed("A"));

        as(p1, () -> a.removeAllSubscriptions(p1));
        as(p1, () -> a.removeAllSubscriptions(p1));              // again: nothing left to remove
        publish(a, "A1");
        publish(b, "B1");
        assertEquals(List.of("B1"), p1.take(), "p1 detached from A only");
        assertEquals(List.of("A1"), p2.take(), "p2 still reads A");
    }

    // ------------------------------------------------------------------------------------------------ teardown

    @Test
    void aProcessorTornDownReceivesNothingAndTheOtherKeepsItsFeeds() throws Exception {
        Feed a = addFeed("A");
        Feed b = addFeed("B");
        as(p1, () -> {
            p1.subscriptions.subscribeToNamedFeed("A");
            p1.subscriptions.subscribeToNamedFeed("B");
        });
        as(p2, () -> {
            p2.subscriptions.subscribeToNamedFeed("A");
            p2.subscriptions.subscribeToNamedFeed("B");
        });

        g1.removeEventProcessorByName("p1");
        cycle();
        assertEquals(1, p1.tearDowns);
        publish(a, "A1");
        publish(b, "B1");
        assertEquals(List.of(), p1.take());
        assertEquals(List.of("A1", "B1"), p2.take());

        Subscriber p3 = new Subscriber();
        g1.addNamedEventProcessor(() -> new NamedEventProcessor("p3", p3));
        cycle();
        as(p3, () -> p3.subscriptions.subscribeToNamedFeed("A"));
        publish(a, "A2");
        assertEquals(List.of("A2"), p3.take(), "a new processor in the same group subscribes afresh");
        assertEquals(List.of("A2"), p2.take());
        assertEquals(List.of(), p1.take());
    }

    // ------------------------------------------------------------------------------------------------ fixture

    /** A named feed that publishes on the caller's thread through its real publisher. */
    static final class Feed extends AbstractEventSourceService<String> {
        Feed(String name) {
            super(name);
        }

        void publish(String item) {
            output.publish(item);
        }

        EventSubscriptionKey<String> key() {
            return subscriptionKey;
        }
    }

    /** A processor that keeps its subscriptions in a SubscriptionManagerNode and records what it receives. */
    static final class Subscriber implements DataFlow {
        final SubscriptionManagerNode subscriptions = new SubscriptionManagerNode();
        private final List<String> received = new ArrayList<>();
        int tearDowns;

        Subscriber() {
            subscriptions.setSubscribingEventProcessor(this);
        }

        @Override public SubscriptionManager getSubscriptionManager() { return subscriptions; }
        @Override public void addEventFeed(EventFeed feed) { subscriptions.addEventProcessorFeed(feed); }

        @Override
        public void registerService(Service<?> service) {
            if (service.instance() instanceof NamedFeed<?> feed) {
                subscriptions.registerEventFeedService(feed, service.serviceName());
            }
        }

        @Override
        public void deRegisterService(Service<?> service) {
            if (service.instance() instanceof NamedFeed<?> feed) {
                subscriptions.deRegisterEventFeedService(feed, service.serviceName());
            }
        }

        @Override public void init() { }
        @Override public void start() { }
        @Override public void stop() { }

        @Override
        public void tearDown() {
            tearDowns++;
            subscriptions.tearDown();
        }

        @Override public void onEvent(Object event) { received.add(String.valueOf(event)); }

        List<String> take() {
            List<String> taken = new ArrayList<>(received);
            received.clear();
            return taken;
        }
    }

    interface Action {
        void run() throws Exception;
    }

    /** Runs {@code action} as the processor's own code does: on its group's thread, with it as the current processor. */
    private void as(Subscriber processor, Action action) throws Exception {
        ProcessorContext.setCurrentProcessor(processor);
        try {
            action.run();
        } finally {
            ProcessorContext.removeCurrentProcessor();
        }
        cycle();
    }

    private Feed addFeed(String name) throws Exception {
        Feed feed = new Feed(name);
        feed.setEventFlowManager(flowManager, name);
        Service<?> service = new Service<>(feed, name);
        services.put(feed, service);
        registry.put(name, service);
        g1.broadcastServiceRegistered(service);
        g2.broadcastServiceRegistered(service);
        cycle();
        return feed;
    }

    private void removeFeed(Feed feed) throws Exception {
        Service<?> service = services.remove(feed);
        registry.remove(service.serviceName(), service);
        g1.broadcastServiceDeregistered(service);
        g2.broadcastServiceDeregistered(service);
        cycle();
    }

    private void publish(Feed feed, String item) throws Exception {
        feed.publish(item);
        cycle();
    }

    private void cycle() throws Exception {
        for (int i = 0; i < 8; i++) {
            g1.doWork();
            g2.doWork();
        }
    }

    private static EventSubscription<?> subscription(String feedName) {
        return new EventSubscription<>(feedName, Integer.MAX_VALUE, feedName, NamedFeedEvent.class);
    }

    /** What the Fluxtion runtime on the class path does with named subscriptions, probed with a stub feed. */
    static final class RuntimeBehaviour {
        private RuntimeBehaviour() { }

        /** True when a named subscription whose count reached zero is forgotten, so subscribing again tells the feed. */
        static boolean namedSubscriptionIsForgottenAtZero() {
            List<String> calls = new ArrayList<>();
            SubscriptionManagerNode node = new SubscriptionManagerNode();
            node.registerEventFeedService(new NamedFeed<Object>() {
                @Override public String getFeedName() { return "probe"; }
                @Override public void registerSubscriber(DataFlow subscriber) { }
                @Override public void subscribe(DataFlow subscriber, EventSubscription<?> id) { calls.add("sub"); }
                @Override public void unSubscribe(DataFlow subscriber, EventSubscription<?> id) { calls.add("unsub"); }
                @Override public void removeAllSubscriptions(DataFlow subscriber) { }
            }, "probe");
            node.subscribeToNamedFeed("probe");
            node.unSubscribeToNamedFeed("probe");
            node.subscribeToNamedFeed("probe");
            return calls.equals(List.of("sub", "unsub", "sub"));
        }
    }
}
