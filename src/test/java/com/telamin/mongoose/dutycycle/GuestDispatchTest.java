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
        boolean failStart;
        final DataFlow subscriber = new DefaultEventProcessor(new ObjectEventHandlerNode() {});
        final ComposingEventProcessorAgent owner = new ComposingEventProcessorAgent(
                "pg", this, null, new DeadWheelScheduler(), new ConcurrentHashMap<>());
        @Override public <T> EventQueueToEventProcessor getMappingAgent(EventSubscriptionKey<T> key, Agent subscriber) {
            return new EventQueueToEventProcessor() {
                public void onStart() { if (failStart) throw new IllegalStateException("reader refused"); starts++; }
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

    @Test
    void failedRequiredReaderNeverAdmitsGuest() throws Exception {
        var readers = new Readers();
        readers.failStart = true;
        var host = readers.owner;
        var guest = new Guest("waiting");
        host.onStart();
        try {
            readers.add("required");
            host.coHost(guest);
            assertThrows(IllegalStateException.class, host::doWork);
            host.doWork();
            host.doWork();
            assertEquals(0, readers.starts);
            assertEquals(0, guest.turns);
            assertFalse(host.runsCoHost("waiting"));
        } finally { host.onClose(); }
    }

    @Test
    void nestedDetachCannotCloseTheExecutingGuest() throws Exception {
        var host = new Readers().owner;
        var closed = new AtomicBoolean();
        var unsafe = new AtomicBoolean();
        var guest = new Guest("self") {
            public int doWork() {
                var reply = host.control().applyNow(new ControlRequest(ControlRequest.Kind.CO_HOST,
                        "detach self", id -> new CoHostFailedIntent(id, "self", "injected"), null)).reply().join();
                try { host.control().close(); unsafe.set(true); }
                catch (IllegalStateException expected) { unsafe.set(closed.get() || reply.applied()); }
                return super.doWork();
            }
            public void onClose() { closed.set(true); super.onClose(); }
        };
        host.onStart();
        try {
            host.coHost(guest);
            host.doWork();
            assertEquals(1, guest.turns);
            assertFalse(unsafe.get());
            assertTrue(host.runsCoHost("self"));
        } finally { host.onClose(); }
        assertTrue(closed.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void deadControlFencesLaterGuestsInSameSnapshot(boolean withSibling) throws Exception {
        var host = new Readers().owner;
        var later = new Guest("later");
        host.onStart();
        try {
            host.coHost(new Guest("first") {
                public int doWork() { host.control().markDead("injected"); return 0; }
            });
            if (withSibling) host.coHost(later);
            host.doWork();
            assertFalse(host.runsCoHost("first"));
            assertEquals(0, later.turns);
            assertFalse(host.runsCoHost("later"));
        } finally { host.onClose(); }
    }

    public static class Provider extends Worker {
        int completions, teardowns;
        boolean failCompletion;
        public void startComplete() {
            completions++;
            if (failCompletion) throw new IllegalArgumentException("completion failed");
        }
        public void tearDown() { teardowns++; }
    }

    public static class Client extends Worker {
        Provider provider;
        @com.telamin.fluxtion.runtime.annotations.runtime.ServiceRegistered
        public void bind(Provider provider) { this.provider = provider; }
    }

    @Test
    void failedManagedWorkersStayPrivateAndReleaseTheirName() throws Exception {
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var group = new ComposingServiceAgent("guest", new EventFlowManager(), server, new DeadWheelScheduler());
        var idle = new SleepingMillisIdleStrategy(1);
        group.coHostedBy("host");
        var client = new Client();
        try {
            group.onStart();
            group.startComplete();
            group.registerServer(new ServiceAgent<>("guest", idle, new Service<>(client, Client.class, "client"), client));
            group.doWork();
            var field = MongooseServer.class.getDeclaredField("registeredAgentServices");
            field.setAccessible(true);
            int before = ((java.util.Set<?>) field.get(server)).size();
            for (int i = 0; i < 8; i++) {
                var failed = new Provider() {
                    public void onStart() {
                        super.onStart();
                        if (!failCompletion) throw new IllegalArgumentException("delegate failed");
                    }
                };
                failed.failCompletion = i % 2 == 0;
                group.registerServer(new ServiceAgent<>("guest", idle,
                        new Service<Provider>(failed, Provider.class, "provider"), failed));
                assertThrows(IllegalArgumentException.class, group::doWork);
                group.doWork();
                assertNull(client.provider);
                assertFalse(server.registeredServices().containsKey("provider"));
                assertEquals(before, ((java.util.Set<?>) field.get(server)).size());
                assertEquals(failed.failCompletion ? 1 : 0, failed.completions);
                assertEquals(0, failed.ticks);
                assertEquals(1, failed.closes);
                assertEquals(1, failed.stops);
                assertEquals(1, failed.teardowns);
            }
            var good = new Provider();
            group.registerServer(new ServiceAgent<>("guest", idle, new Service<>(good, Provider.class, "provider"), good));
            group.doWork();
            assertSame(good, client.provider);
            assertEquals(1, good.ticks);
        } finally {
            group.onClose();
            server.shutdown();
        }
    }

    @Test
    void strictDelegateWaitsForGroupSignalWhileAgronaRuns() throws Exception {
        class Strict extends Provider implements com.telamin.mongoose.service.DrainingEventSource {
            public void stopAdmitting() {}
        }
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var group = new ComposingServiceAgent("workers", new EventFlowManager(), server, new DeadWheelScheduler());
        var idle = new SleepingMillisIdleStrategy(1);
        var strict = new Strict();
        var ordinary = new Worker();
        group.registerServer(new ServiceAgent<>("workers", idle, new Service<>(strict, Strict.class, "strict"), strict));
        group.registerServer(new ServiceAgent<>("workers", idle, new Service<>(ordinary, Worker.class, "ordinary"), ordinary));
        try {
            group.onStart();
            group.doWork();
            assertEquals(1, ordinary.ticks);
            assertEquals(0, strict.ticks);
            group.startComplete();
            group.doWork();
            assertEquals(1, strict.completions);
            assertEquals(1, strict.ticks);
        } finally {
            group.onClose();
            server.shutdown();
        }
    }

    @Test
    void privateReservationProtectsAnExistingAliasAndCleansFailedInit() throws Exception {
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var group = new ComposingServiceAgent("guest", new EventFlowManager(), server, new DeadWheelScheduler());
        var idle = new SleepingMillisIdleStrategy(1);
        var live = new Provider();
        server.registerService(new Service<>(live, Provider.class, "live"));
        group.coHostedBy("host");
        try {
            group.onStart();
            group.startComplete();
            group.registerServer(new ServiceAgent<>("guest", idle, new Service<>(live, Provider.class, "alias"), live));
            assertThrows(IllegalStateException.class, group::doWork);
            assertEquals(0, live.starts + live.stops + live.closes + live.teardowns);
            var broken = new Provider() {
                public void init() { throw new IllegalArgumentException("init failed"); }
            };
            group.registerServer(new ServiceAgent<>("guest", idle, new Service<Provider>(broken, Provider.class, "alias"), broken));
            assertThrows(IllegalArgumentException.class, group::doWork);
            assertEquals(1, broken.stops);
            assertEquals(1, broken.teardowns);
            assertFalse(server.registeredServices().containsKey("alias"));
        } finally {
            group.onClose();
            server.shutdown();
        }
    }
}
