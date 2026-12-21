/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.control.node;

import com.telamin.fluxtion.runtime.annotations.OnEventHandler;
import com.telamin.fluxtion.runtime.audit.EventLogNode;
import com.telamin.mongoose.control.effect.ControlEffect;
import com.telamin.mongoose.control.event.CloseIntent;
import com.telamin.mongoose.control.event.CoHostFailedIntent;
import com.telamin.mongoose.control.event.CoHostIntent;
import com.telamin.mongoose.control.event.EffectResult;
import com.telamin.mongoose.control.event.FailureKind;
import com.telamin.mongoose.control.event.ReplyOutcome;
import com.telamin.mongoose.control.node.ControlState.ChainKind;
import com.telamin.mongoose.control.node.ControlState.CoHostPhase;

import java.util.List;

/**
 * Service agent groups co-hosted on this group's thread (ThreadConfig.coHostProcessorGroup): when one starts, whether a
 * failed start fails the boot, when a failed one is detached, and when each is closed. Effects are only requested
 * here; the agent performs them and drives each running co-hosted group's duty cycle.
 *
 * <p><b>Order is declared, not incidental:</b> downstream of {@link LifecycleRules}, so on a {@code CloseIntent} its
 * {@code CloseCoHost} effects are requested, and performed, after that rule's {@code Release} effects. Every processor
 * is stopped before a service it may use in its {@code stop()} is closed, as the server's own stop orders groups with
 * threads of their own. A server stop removes co-hosted event sources before its drain, so they publish nothing then.
 */
public class CoHostRules extends EventLogNode {

    private final ControlInputs inputs;
    private final EffectOutcomes outcomes;
    private final ControlState state;
    private final EffectQueue effects;
    private final LifecycleRules lifecycle;

    public CoHostRules(ControlInputs inputs, EffectOutcomes outcomes, ControlState state, EffectQueue effects,
                       LifecycleRules lifecycle) {
        this.inputs = inputs;
        this.outcomes = outcomes;
        this.state = state;
        this.effects = effects;
        this.lifecycle = lifecycle;
    }

    @OnEventHandler
    public boolean onCoHost(CoHostIntent intent) {
        long req = intent.requestId();
        String name = intent.name();
        if (state.isClosing()) {
            // never started: its group is terminated, so its services read down, and the sender is told
            decide("coHostRefused", name, "Pending", "Closed",
                    new ControlEffect.CloseCoHost(state.nextOp(req), req, -1, name, false, "group closed before it started"),
                    reply(req, name, ReplyOutcome.NOT_RUNNING, FailureKind.REFUSED_STATE, "group closed"));
            return true;
        }
        CoHostPhase phase = state.coHost(name);
        if (phase != null) {
            decide("coHostDuplicate", name, capital(phase), capital(phase),
                    reply(req, name, ReplyOutcome.REFUSED, FailureKind.REFUSED_STATE, "already co-hosted: " + phase));
            return true;
        }
        state.coHost(name, CoHostPhase.STARTING);
        ControlState.Chain chain = state.openChain(req, ChainKind.CO_HOST);
        // a co-hosted service group is a service group: its failed boot start fails the boot whatever the processor
        // isolation policy, as awaiting a group with a thread of its own would
        chain.failBoot = intent.boot();
        decide("coHostStart", name, "Pending", "Starting", new ControlEffect.StartCoHost(state.nextOp(req), req, -1, name));
        return true;
    }

    /** A co-hosted group ended (an AgentTerminationException or an Error that is not the VM's): detach and close it. */
    @OnEventHandler
    public boolean onCoHostFailed(CoHostFailedIntent intent) {
        long req = intent.requestId();
        String name = intent.name();
        CoHostPhase phase = state.coHost(name);
        if (phase != CoHostPhase.RUNNING) {
            decide("coHostFailureIgnored", name, phase == null ? "Unknown" : capital(phase), phase == null ? "Unknown" : capital(phase),
                    reply(req, name, ReplyOutcome.APPLIED, "ignored: not running"));
            return true;
        }
        state.coHost(name, CoHostPhase.DETACHED);
        decide("coHostDetached", name, "Running", "Detached",
                new ControlEffect.CloseCoHost(state.nextOp(req), req, -1, name, true, intent.reason()),
                reply(req, name, ReplyOutcome.APPLIED, "detached"));
        return true;
    }

    /** After LifecycleRules has requested every processor's release: close each running co-hosted group, in attach order. */
    @OnEventHandler
    public boolean onClose(CloseIntent intent) {
        long req = intent.requestId();
        List<String> running = state.coHostsIn(CoHostPhase.RUNNING);
        if (running.isEmpty()) return false;
        // the close is answered once these have closed too, with their close failures: they join the close chain
        ControlState.Chain chain = state.chain(req);
        if (chain != null && chain.kind == ChainKind.CLOSE) chain.outstanding += running.size();
        ControlEffect[] closes = new ControlEffect[running.size()];
        for (int i = 0; i < closes.length; i++) {
            state.coHost(running.get(i), CoHostPhase.CLOSING);
            closes[i] = new ControlEffect.CloseCoHost(state.nextOp(req), req, -1, running.get(i), true, null);
        }
        decide("coHostsClose", String.join(",", running), "Running", "Closing", closes);
        return true;
    }

    @OnEventHandler
    public boolean onResult(EffectResult result) {
        switch (result.effect()) {
            case "StartCoHost" -> started(result);
            case "CloseCoHost" -> {
                CoHostPhase phase = state.coHost(result.name());
                String from = phase == null ? "Pending" : capital(phase);
                if (phase != null) state.coHost(result.name(), CoHostPhase.CLOSED);
                boolean clean = result.succeeded() && result.reason() == null;
                ControlState.Chain chain = state.chain(result.requestId());
                if (chain != null && chain.kind == ChainKind.CLOSE) {
                    if (!clean && chain.failure == null) {
                        chain.failure = "co-hosted group " + result.name() + ": " + result.reason();
                        chain.failureKind = FailureKind.FAILED_EFFECT;
                    }
                    if (--chain.outstanding <= 0) {
                        // one record per rule per cycle: the last close and the group's close are one decision
                        long req = result.requestId();
                        decide("groupClosed", result.name(), from, "Closed", reply(req, null,
                                chain.failure == null ? ReplyOutcome.APPLIED : ReplyOutcome.FAILED,
                                chain.failureKind == null ? FailureKind.FAILED_EFFECT : chain.failureKind,
                                chain.failure == null ? "closed" : chain.failure));
                        return true;
                    }
                }
                decide(clean ? "coHostClosed" : "coHostClosedWithErrors", result.name(), from, "Closed");
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void started(EffectResult result) {
        long req = result.requestId();
        String name = result.name();
        if (result.succeeded()) {
            state.coHost(name, CoHostPhase.RUNNING);
            decide("coHostStarted", name, "Starting", "Running", reply(req, name, ReplyOutcome.APPLIED, "started"));
            return;
        }
        // what its onStart did start is closed; at boot under the fail-fast policy the group's start fails, as for a
        // processor, so the server never boots without a feed it was configured to host
        state.coHost(name, CoHostPhase.FAILED);
        ControlState.Chain chain = state.chain(req);
        boolean failBoot = chain != null && chain.failBoot;
        ControlEffect close = new ControlEffect.CloseCoHost(state.nextOp(req), req, -1, name, true, result.reason());
        ControlEffect consequence = failBoot
                ? new ControlEffect.FailBoot(state.nextOp(req), req, -1, name, result.reason())
                : new ControlEffect.ReportFailure(state.nextOp(req), req, -1, name, "co-hosted service group failed to start");
        decide(failBoot ? "coHostBootStartFailed" : "coHostStartFailed", name, "Starting", "Failed", close, consequence,
                reply(req, name, ReplyOutcome.FAILED, result.kind() == null ? FailureKind.FAILED_EFFECT : result.kind(),
                        result.reason() == null ? "start failed" : result.reason()));
    }

    private ControlEffect reply(long req, String name, ReplyOutcome outcome, String reason) {
        return reply(req, name, outcome, FailureKind.defaultFor(outcome), reason);
    }

    private ControlEffect reply(long req, String name, ReplyOutcome outcome, FailureKind kind, String reason) {
        return new ControlEffect.Reply(state.nextOp(req), req, -1, name, outcome, reason,
                outcome == ReplyOutcome.APPLIED ? FailureKind.NONE : kind);
    }

    private void decide(String rule, String name, String from, String to, ControlEffect... requested) {
        StringBuilder list = new StringBuilder();
        for (ControlEffect e : requested) {
            if (list.length() > 0) list.append(';');
            list.append(e.opId()).append(' ').append(e.effect()).append('(').append(e.generation()).append(')');
        }
        ControlAudit.record(auditLog, state, "Decision", "rule", rule, "generation", -1L, "name", name,
                "from", from, "to", to, "effects", list.toString());
        for (ControlEffect e : requested) {
            effects.request(e);
        }
    }

    private static String capital(CoHostPhase phase) {
        String upper = phase.name();
        return upper.charAt(0) + upper.substring(1).toLowerCase();
    }
}
