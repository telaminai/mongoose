/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.config;

import lombok.Data;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.YieldingIdleStrategy;

/**
 * Configuration for an agent thread in the Fluxtion server.
 * This class encapsulates settings that control how agent threads behave, including:
 * <ul>
 *   <li>Thread naming for identification and monitoring</li>
 *   <li>Idle strategy for managing thread behavior during quiet periods</li>
 *   <li>CPU core affinity for optimizing performance</li>
 * </ul>
 */
@Data
public class ThreadConfig {
    /**
     * Name assigned to the agent thread for identification purposes
     */
    private String agentName;
    /**
     * Strategy determining thread behavior when no work is available. Defaults to yielding
     */
    private IdleStrategy idleStrategy = new YieldingIdleStrategy();
    /**
     * Optional zero-based CPU core index to pin the agent thread to for improved performance
     */
    private Integer coreId;
    /**
     * Optional: run this service agent group on the named processor group's thread instead of its own (co-hosted).
     * Its event sources then publish and are dispatched on one thread with no hand-off. The processor group must
     * exist by the time the server starts; otherwise the start fails (never a silent fallback to a thread of its own).
     * The service group shares the processor group's idle strategy and core pinning, which win over this entry's.
     * Its push feeds do not spin on full queues when publishing on this owner, including queues on another thread.
     * Drops are counted; use positioned PAUSE with retry for loss-sensitive feeds. Queue capacity is shared across
     * publishers; the 64-item turn limit per co-hosted in-memory feed does not reserve space for it.
     * Its workers may close before standalone service agents. Standalone agents must not depend on them during
     * shutdown. A processor must never synchronously wait on a worker sharing its own thread.
     */
    private String coHostProcessorGroup;

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder class for creating ThreadConfig instances with a fluent API.
     * Allows selective setting of configuration properties with method chaining.
     */
    public static final class Builder {
        private String agentName;
        private IdleStrategy idleStrategy;
        private Integer coreId;
        private String coHostProcessorGroup;

        private Builder() {
        }

        public Builder agentName(String agentName) {
            this.agentName = agentName;
            return this;
        }

        public Builder idleStrategy(IdleStrategy idleStrategy) {
            this.idleStrategy = idleStrategy;
            return this;
        }

        /**
         * Set zero-based CPU core index to pin the agent thread to.
         */
        public Builder coreId(Integer coreId) {
            this.coreId = coreId;
            return this;
        }

        /** Run this service agent group on the named processor group's thread (see {@link ThreadConfig#coHostProcessorGroup}). */
        public Builder coHostProcessorGroup(String processorGroup) {
            this.coHostProcessorGroup = processorGroup;
            return this;
        }

        public ThreadConfig build() {
            ThreadConfig cfg = new ThreadConfig();
            cfg.setAgentName(agentName);
            if (idleStrategy != null) cfg.setIdleStrategy(idleStrategy);
            if (coreId != null) cfg.setCoreId(coreId);
            cfg.setCoHostProcessorGroup(coHostProcessorGroup);
            return cfg;
        }
    }
}
