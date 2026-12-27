/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.dutycycle;

import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.input.EventFeed;
import com.telamin.fluxtion.runtime.input.NamedFeed;
import com.telamin.fluxtion.runtime.input.SubscriptionManager;
import com.telamin.fluxtion.runtime.input.SubscriptionManagerNode;
import com.telamin.fluxtion.runtime.service.Service;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * mongoose#113 on a running server: the feeds publish on their own agent threads, the two processors run in two groups,
 * and each processor changes its named-feed subscriptions on its own thread. Leaving one feed keeps the processor's
 * other feeds and the other processor's subscriptions; a stopped processor receives nothing; nothing arrives twice.
 */
class NamedFeedSubscriptionServerTest {

    /** A change of subscriptions, run by the named processor on its own thread. */
    record Command(String processor, Consumer<SubscriptionManager> change) { }

    /** A processor that keeps its subscriptions in a SubscriptionManagerNode and runs the commands addressed to it. */
    static final class Subscriber implements DataFlow {
        final String name;
        final SubscriptionManagerNode subscriptions = new SubscriptionManagerNode();
        final List<String> received = new CopyOnWriteArrayList<>();
        final AtomicInteger commandsRun = new AtomicInteger();
        volatile boolean tornDown;

        Subscriber(String name) {
            this.name = name;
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
            subscriptions.tearDown();
            tornDown = true;
        }

        @Override
        public void onEvent(Object event) {
            if (event instanceof Command command) {
                if (command.processor().equals(name)) {
                    command.change().accept(subscriptions);
                    commandsRun.incrementAndGet();
                }
            } else if (event instanceof String item) {      // the feeds' items; the server's own events are not
                received.add(item);
            }
        }

        /** What was received since the last call, in arrival order. */
        List<String> take() {
            List<String> taken = new ArrayList<>(received);
            received.removeAll(taken);
            return taken;
        }
    }

    @Test
    void subscriptionsChangedOnProcessorThreadsWhileFeedsPublishOnTheirOwn() throws Exception {
        InMemoryEventSource<Object> commands = new InMemoryEventSource<>();
        InMemoryEventSource<String> a = new InMemoryEventSource<>();
        InMemoryEventSource<String> b = new InMemoryEventSource<>();
        Subscriber p1 = new Subscriber("p1");
        Subscriber p2 = new Subscriber("p2");
        MongooseServerConfig cfg = new MongooseServerConfig();
        cfg.addProcessor("g1", p1, "p1");
        cfg.addProcessor("g2", p2, "p2");
        // broadcast: every processor reads the commands without subscribing
        cfg.addEventSourceWorker(commands, "commands", true, "commands-agent", new SleepingMillisIdleStrategy(1));
        cfg.addEventSourceWorker(a, "A", false, "feed-agent-A", new SleepingMillisIdleStrategy(1));
        cfg.addEventSourceWorker(b, "B", false, "feed-agent-B", new SleepingMillisIdleStrategy(1));
        MongooseServer server = MongooseServer.bootServer(cfg);
        try {
            run(commands, p1, s -> {
                s.subscribeToNamedFeed("A");
                s.subscribeToNamedFeed("B");
            });
            run(commands, p2, s -> s.subscribeToNamedFeed("A"));

            a.offer("A1");
            b.offer("B1");
            assertReceives(p1, "A1", "B1");
            assertReceives(p2, "A1");

            run(commands, p1, s -> s.unSubscribeToNamedFeed("A"));
            a.offer("A2");
            b.offer("B2");
            assertReceives(p2, "A2");
            assertReceives(p1, "B2");

            run(commands, p1, s -> s.subscribeToNamedFeed("B"));      // count 2 for B: delivered once
            b.offer("B3");
            assertReceives(p1, "B3");
            run(commands, p1, s -> s.unSubscribeToNamedFeed("B"));    // count 1: still subscribed
            b.offer("B4");
            assertReceives(p1, "B4");

            server.stopProcessor("g1", "p1");
            await(() -> p1.tornDown, "p1 torn down");
            a.offer("A5");
            b.offer("B5");
            assertReceives(p2, "A5");
            assertReceives(p1);
        } finally {
            server.stop();
        }
    }

    /** Sends a command to {@code processor} and waits until its thread has run it. */
    private static void run(InMemoryEventSource<Object> commands, Subscriber processor,
                            Consumer<SubscriptionManager> change) throws Exception {
        int before = processor.commandsRun.get();
        commands.offer(new Command(processor.name, change));
        await(() -> processor.commandsRun.get() > before, processor.name + " ran its command");
    }

    /**
     * Waits for the expected items, then for a quiet period, and checks the processor received exactly these: none
     * missing, none extra, none twice. Items of different feeds may arrive in either order.
     */
    private static void assertReceives(Subscriber processor, String... expected) throws Exception {
        List<String> got = new ArrayList<>();
        long end = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < end && !got.containsAll(List.of(expected))) {
            got.addAll(processor.take());
            Thread.sleep(5);
        }
        Thread.sleep(200);
        got.addAll(processor.take());
        List<String> want = new ArrayList<>(List.of(expected));
        Collections.sort(want);
        Collections.sort(got);
        assertEquals(want, got, processor.name + " received");
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < end && !condition.getAsBoolean()) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), "timed out waiting for: " + what);
    }
}
