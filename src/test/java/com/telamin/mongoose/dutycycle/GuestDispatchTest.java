// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dutycycle;

import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.DefaultEventProcessor;
import com.telamin.fluxtion.runtime.lifecycle.Lifecycle;
import com.telamin.fluxtion.runtime.node.ObjectEventHandlerNode;
import com.telamin.fluxtion.runtime.service.Service;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.control.ControlRequest;
import com.telamin.mongoose.control.event.CoHostFailedIntent;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.service.EventSubscriptionKey;
import com.telamin.mongoose.service.counters.MongooseCountersService;
import com.telamin.mongoose.service.scheduler.DeadWheelScheduler;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class GuestDispatchTest {
    private static class Guest extends ComposingServiceAgent {
        int turns;
        Guest(String name) {
            super(name, new EventFlowManager(), null, new DeadWheelScheduler());
        }
        @Override public int doWork() { return ++turns; }
    }

    // Use the real subscription queue and Agrona installation, counting only actual reader starts.
    private static class Readers extends EventFlowManager {
        int starts;
        final DataFlow subscriber = new DefaultEventProcessor(new ObjectEventHandlerNode() {});
        final ComposingEventProcessorAgent owner = new ComposingEventProcessorAgent(
                "pg", this, null, new DeadWheelScheduler(), new ConcurrentHashMap<>());
        @Override public <T> EventQueueToEventProcessor getMappingAgent(EventSubscriptionKey<T> key, Agent subscriber) {
            return new EventQueueToEventProcessor() {
                public void onStart() { starts++; }
                public int doWork() { return 0; }
                public String roleName() { return "reader"; }
                public int registerProcessor(DataFlow processor) { return 1; }
                public int deregisterProcessor(DataFlow processor) { return 0; }
                public int listenerCount() { return 1; }
            };
        }
        @Override public void subscribe(EventSubscriptionKey<?> key) {}
        @Override public void releaseReader(EventSubscriptionKey<?> key) {}
        void add(String name) { owner.subscribe(subscriber, EventSubscriptionKey.onEvent(name)); }
    }

    @Test
    void secondAttachmentWaitsForItsReadersWithoutPausingFirstGuest() throws Exception {
        var readers = new Readers();
        var host = readers.owner;
        var first = new Guest("first");
        var second = new Guest("second");
        host.onStart();
        try {
            host.coHost(first);
            host.doWork();
            assertEquals(1, first.turns);
            readers.add("one");
            readers.add("two");
            host.coHost(second);
            host.doWork();
            assertEquals(1, readers.starts);
            assertEquals(0, second.turns);
            host.doWork();
            assertEquals(2, readers.starts);
            assertEquals(0, second.turns);
            host.doWork();
            assertEquals(1, second.turns);
            assertEquals(4, first.turns);
        } finally { host.onClose(); }
    }

    @Test
    void cancelledAndLaterReadersCannotExtendTheFirstBarrier() throws Exception {
        var readers = new Readers();
        var host = readers.owner;
        var first = new Guest("first");
        host.onStart();
        try {
            readers.add("one");
            readers.add("two");
            readers.add("cancel");
            host.coHost(first);
            host.doWork();
            assertEquals(0, first.turns);
            host.unSubscribe(readers.subscriber, EventSubscriptionKey.onEvent("cancel"));
            readers.add("later");
            host.doWork();
            assertEquals(0, first.turns);
            assertEquals(2, readers.starts);
            readers.add("even-later");
            host.doWork();
            assertEquals(1, first.turns);
        } finally { host.onClose(); }
    }

    @Test
    void guestDetachedWithinTheTurnNeverRunsFromTheOldSnapshot() throws Exception {
        var host = new Readers().owner;
        var victim = new Guest("victim");
        var survivor = new Guest("survivor");
        host.onStart();
        try {
            host.coHost(new Guest("first") {
                @Override public int doWork() {
                    if (turns == 1) host.control().applyNow(new ControlRequest(ControlRequest.Kind.CO_HOST,
                            "detach victim", id -> new CoHostFailedIntent(id, "victim", "injected"), null));
                    return super.doWork();
                }
            });
            host.coHost(victim);
            host.coHost(survivor);
            host.doWork();
            assertEquals(1, victim.turns);
            host.doWork();
            assertFalse(host.runsCoHost("victim"));
            assertEquals(1, victim.turns);
            assertEquals(2, survivor.turns);
        } finally { host.onClose(); }
    }

    public static class Worker implements Agent, Lifecycle {
        int starts, stops, ticks, closes;
        public void init() {}
        public void start() {}
        public void stop() { stops++; }
        public void tearDown() {}
        public void onStart() { starts++; }
        public int doWork() { assertEquals(0, stops); return ++ticks; }
        public void onClose() { closes++; }
        public String roleName() { return "worker"; }
    }

    @Test
    void failedHealthUpdateDoesNotWithdrawAnActiveWorker() throws Exception {
        var server = MongooseServer.bootServer(MongooseServerConfig.builder().build(), rec -> {});
        var group = new ComposingServiceAgent("guest", new EventFlowManager(), server, new DeadWheelScheduler());
        group.coHostedBy("host");
        var worker = new Worker();
        var injected = new AtomicBoolean();
        try {
            String name = MongooseCountersService.SERVICE_NAME;
            var base = server.registeredServices().get(name).instance();
            var proxy = (MongooseCountersService) Proxy.newProxyInstance(base.getClass().getClassLoader(),
                    new Class<?>[]{MongooseCountersService.class}, (p, method, args) -> {
                        if (method.getName().equals("isOperational") && worker.starts == 1
                                && injected.compareAndSet(false, true)) throw new IllegalStateException("health probe");
                        return method.invoke(base, args);
                    });
            server.removeService(name);
            server.registerService(new Service<>(proxy, MongooseCountersService.class, name));
            group.onStart();
            group.startComplete();
            group.registerServer(new ServiceAgent<>("guest", new SleepingMillisIdleStrategy(1),
                    new Service<>(worker, Worker.class, "worker"), worker));
            group.doWork();
            group.doWork();
            assertTrue(injected.get());
            assertSame(worker, server.registeredServices().get("worker").instance());
            assertTrue(group.hostedServiceNames().contains("worker"));
            assertEquals(1, worker.starts);
            assertEquals(2, worker.ticks);
            assertEquals(0, worker.stops);
        } finally {
            group.onClose();
            assertTrue(server.shutdown().complete());
        }
        assertEquals(1, worker.closes);
        assertEquals(1, worker.stops);
    }
}
