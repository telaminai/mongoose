/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.dutycycle;

import com.telamin.fluxtion.runtime.node.ObjectEventHandlerNode;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.ShutdownReport;
import com.telamin.mongoose.config.*;
import com.telamin.mongoose.connector.memory.HandlerPipe;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import com.telamin.mongoose.connector.memory.StagedInput;
import org.agrona.concurrent.SleepingMillisIdleStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** A processor writing to a handler pipe during the shutdown drain: co-hosted must match dedicated. */
@Timeout(90)
class CoHostPipeShutdownTest {
    static final SleepingMillisIdleStrategy IDLE = new SleepingMillisIdleStrategy(1);
    static final List<Object> B_SEEN = new CopyOnWriteArrayList<>();
    static final List<String> A_OUT = new CopyOnWriteArrayList<>();
    static volatile boolean readerStopped;
    static volatile HandlerPipe<String> PIPE;
    static volatile CountDownLatch ENTERED;
    static volatile java.util.function.BooleanSupplier PROCEED;

    public static final class A extends ObjectEventHandlerNode {
        @Override public void start() { getContext().subscribeToNamedFeed("in"); }
        @Override protected boolean handleEvent(Object event) {
            if (!(event instanceof String s) || !s.startsWith("e")) return true;
            if (ENTERED.getCount() > 0) {
                ENTERED.countDown();
                long end = System.nanoTime() + 10_000_000_000L;
                while (!PROCEED.getAsBoolean() && System.nanoTime() < end) Thread.onSpinWait();
                A_OUT.add("proceed=" + PROCEED.getAsBoolean());
            }
            try {
                PIPE.sink().accept("p-" + s);
                if (readerStopped) {
                    // Hold the writer open until the peer pumps the pipe with no subscriber.
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (StagedInput.of(PIPE.getSource()).published() == 0 && System.nanoTime() < end) Thread.onSpinWait();
                }
                A_OUT.add("ok:" + s);
            } catch (RuntimeException e) {
                A_OUT.add("threw:" + s + ":" + e.getMessage());
                throw e;
            }
            return true;
        }
    }

    public static final class B extends ObjectEventHandlerNode {
        @Override public void start() { getContext().subscribeToNamedFeed("pipe"); }
        @Override public void stop() { readerStopped = true; }
        @Override protected boolean handleEvent(Object event) {
            if (event instanceof String s && s.startsWith("p-")) B_SEEN.add(event);
            return true;
        }
    }

    @BeforeEach void reset() {
        readerStopped = false;
        B_SEEN.clear();
        A_OUT.clear();
        ENTERED = new CountDownLatch(1);
    }

    @Test
    void outsideOffersStayOpenUntilOwnerClosureAndLateSinkWritesAreReported() {
        var pipe = HandlerPipe.<String>of("pipe");
        var input = StagedInput.of(pipe.getSource());
        input.bindSharedOwner(TestOwner.ACCESS, new Thread());
        var drain = new CoHostShutdownCoordinator();
        drain.track("pipe", pipe.getSource());
        drain.request(System.nanoTime());
        pipe.getSource().offer("outside");
        assertFalse(drain.pipesCaughtUp());
        drain.fenceTerminal();
        drain.discardRemaining();
        assertThrows(IllegalStateException.class, () -> pipe.getSource().offer("closed"));
        pipe.sink().accept("late");
        var warnings = new java.util.ArrayList<String>();
        drain.warnings("pa", warnings);
        assertEquals(1, input.discarded());
        assertEquals(1, input.refused());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("pipe refused 1")), warnings::toString);
    }

    @Test
    void retiredPipeIncludesRefusalsOnBothSidesOfRetirementExactlyOnce() {
        var pipe = HandlerPipe.<String>of("pipe");
        var input = StagedInput.of(pipe.getSource());
        input.bindSharedOwner(TestOwner.ACCESS, new Thread());
        var drain = new CoHostShutdownCoordinator();
        drain.track("pipe", pipe.getSource());
        input.terminate(TestOwner.ACCESS);
        pipe.sink().accept("before");
        drain.retireFailed("pipe", pipe.getSource());
        pipe.sink().accept("after");
        assertEquals(2, input.refused());
        for (int attempt = 0; attempt < 2; attempt++) {
            var warnings = new java.util.ArrayList<String>();
            drain.warnings("pa", warnings);
            assertEquals(1, warnings.size());
            assertTrue(warnings.get(0).contains("pipe refused 2"), warnings::toString);
        }
    }

    @Test
    void lastHandlerWritesAfterReaderStops() throws Exception {
        var in = new InMemoryEventSource<String>();
        var server = boot(in, true, true);
        PROCEED = () -> readerStopped;
        in.offer("e1");
        assertTrue(ENTERED.await(10, TimeUnit.SECONDS));
        var report = server.shutdownReport();
        assertTrue(report.result().complete(), report::toString);
        assertEquals(List.of("proceed=true", "ok:e1"), A_OUT);
        assertTrue(B_SEEN.isEmpty());
        var staging = StagedInput.of(PIPE.getSource());
        assertEquals(1, staging.accepted());
        assertEquals(1, staging.published());
        assertEquals(0, staging.refused());
        assertEquals(0, staging.discarded());
        assertTrue(report.warnings().stream().anyMatch(w -> w.contains("pipe") && w.contains("1") &&
                w.contains("delivery unconfirmed")), report::toString);
        assertEquals(report, server.shutdownReport());
    }

    private MongooseServer boot(InMemoryEventSource<String> in, boolean coHost, boolean peer) {
        PIPE = HandlerPipe.of("pipe");
        in.setName("in");
        var cfg = MongooseServerConfig.builder()
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg").idleStrategy(IDLE)
                        .put("b", new EventProcessorConfig(new B())).build())
                .addProcessorGroup(EventProcessorGroupConfig.builder().agentName("pg2").idleStrategy(IDLE)
                        .put("a", new EventProcessorConfig(new A())).build())
                .addEventFeed(EventFeedConfig.builder().instance(in).name("in").broadcast(true).agent("ing", IDLE).build())
                .addEventFeed(EventFeedConfig.builder().instance(PIPE.getSource()).name("pipe").broadcast(true).agent("pa", IDLE).build());
        // A plain co-hosted feed on the same owner: its fence marks the moment source removal is requested.
        var marker = new InMemoryEventSource<String>();
        marker.setName("marker");
        if (coHost) {
            cfg.addEventFeed(EventFeedConfig.builder().instance(marker).name("marker").broadcast(true).agent("pa", IDLE).build());
            cfg.addThread(ThreadConfig.builder().agentName("pa").coHostProcessorGroup("pg").build());
        }
        if (peer) {
            cfg.addService(ServiceConfig.builder().service(new CoHostedServiceGroupTest.Worker())
                    .name("worker").agent("workers", IDLE).build());
            cfg.addThread(ThreadConfig.builder().agentName("workers").coHostProcessorGroup("pg2").build());
        }
        var server = MongooseServer.bootServer(cfg.build(), r -> {});
        PROCEED = coHost ? () -> StagedInput.of(marker).cutoff() >= 0 : () -> !server.isStarted();
        return server;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void processorWritesToPipeDuringShutdownDrain(boolean coHost) throws Exception {
        var in = new InMemoryEventSource<String>();
        var server = boot(in, coHost, false);
        var staging = StagedInput.of(PIPE.getSource());
        in.offer("e1");
        in.offer("e2");
        in.offer("e3");
        assertTrue(ENTERED.await(10, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (StagedInput.of(in).published() < 3 && System.nanoTime() < deadline) Thread.onSpinWait();
        assertEquals(3, StagedInput.of(in).published());
        ShutdownReport report = server.shutdownReport();
        assertTrue(report.result().complete(), report::toString);
        assertTrue(report.warnings().isEmpty(), report::toString);
        assertEquals(List.of("proceed=true", "ok:e1", "ok:e2", "ok:e3"), A_OUT);
        assertEquals(List.of("p-e1", "p-e2", "p-e3"), B_SEEN);
        assertEquals(3, staging.accepted());
        assertEquals(3, staging.published());
        assertEquals(0, staging.refused());
        assertEquals(0, staging.discarded());
    }
}
