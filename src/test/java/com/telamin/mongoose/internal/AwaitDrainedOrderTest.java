/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.internal;

import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.dutycycle.ComposingServiceAgent;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.DynamicCompositeAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** The owner publishes a staged pipe item between the queue read and the pipe read of one loop test. */
@Timeout(30)
class AwaitDrainedOrderTest {
    @Test
    void itemMovedFromStagingToQueueBetweenReads() throws Exception {
        var queued = new AtomicLong(0);
        var flow = new EventFlowManager() {
            @Override public long pendingQueuedEvents() { return queued.get(); }
        };
        var server = new MongooseServer(MongooseServerConfig.builder().build());
        var owner = new ComposingServiceAgent("pa", new EventFlowManager(), server,
                new com.telamin.mongoose.service.scheduler.DeadWheelScheduler()) {
            // First read: staging still held an item, the owner publishes it into a reader queue now.
            @Override public boolean pipeInputCaughtUp() { queued.set(1); return true; }
        };
        LifecycleManager.GroupRunner runner = new LifecycleManager.GroupRunner() {
            public AgentRunner getGroupRunner() { return null; }
            public boolean coHosted() { return true; }
            public DynamicCompositeAgent getGroup() { return owner; }
        };
        assertFalse(LifecycleManager.awaitDrained(flow, Map.of("pa", runner), 0));
        assertEquals(1, queued.get());
    }

    @Test
    void dedicatedGroupsKeepCustomQueueDrain() throws Exception {
        var flow = new EventFlowManager() {
            @Override public boolean awaitQueuesDrained(long timeoutMillis) {
                assertEquals(123, timeoutMillis);
                return false;
            }
        };
        assertFalse(LifecycleManager.awaitDrained(flow, Map.of(), 123));
    }
}
