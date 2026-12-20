/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.control.effect;

/**
 * An effect a control rule requests. Requesting is not performing: effects are performed at the control processor's
 * {@code batchEnd()}, after the decision that asked for them has been recorded, and each result is fed back as an
 * {@link com.telamin.mongoose.control.event.EffectResult}.
 */
public sealed interface ControlEffect permits ControlEffect.BuildAndStart, ControlEffect.Release,
        ControlEffect.ReleaseName, ControlEffect.CancelRegistration, ControlEffect.DeliverService, ControlEffect.RunTask,
        ControlEffect.Reply, ControlEffect.FailBoot, ControlEffect.ReportFailure, ControlEffect.OpenCapture,
        ControlEffect.InstallCapture, ControlEffect.UninstallCapture, ControlEffect.CloseCapture, ControlEffect.StartCoHost,
        ControlEffect.CloseCoHost {

    String opId();

    long requestId();

    long generation();

    String name();

    /** The effect's name in the audit vocabulary. */
    default String effect() {
        return getClass().getSimpleName();
    }

    record BuildAndStart(String opId, long requestId, long generation, String name) implements ControlEffect { }

    /**
     * @param stopping the processor is stopped before it is torn down (not after a failed start)
     * @param byRequest a stop asked for this processor, rather than its group closing: a replay stream ends here
     */
    record Release(String opId, long requestId, long generation, String name, boolean stopping, boolean byRequest)
            implements ControlEffect { }

    record ReleaseName(String opId, long requestId, long generation, String name) implements ControlEffect { }

    record CancelRegistration(String opId, long requestId, long generation, String name) implements ControlEffect { }

    record DeliverService(String opId, long requestId, long generation, String name, String serviceName,
                          boolean register) implements ControlEffect { }

    record RunTask(String opId, long requestId, long generation, String name) implements ControlEffect { }

    /** Start co-hosted service agent group {@code name} on this group's thread; the group is the request's payload. */
    record StartCoHost(String opId, long requestId, long generation, String name) implements ControlEffect { }

    /**
     * Close co-hosted service agent group {@code name}.
     *
     * @param started its onStart ran on this thread (else it is the request's payload, refused before it started)
     * @param failure why it is closed abnormally (its services read down at once), or null for an ordinary close
     */
    record CloseCoHost(String opId, long requestId, long generation, String name, boolean started, String failure)
            implements ControlEffect { }

    /** A boot processor failed to start under the fail-fast policy: the group's start fails once its boot drain ends. */
    record FailBoot(String opId, long requestId, long generation, String name, String reason) implements ControlEffect { }

    /** A failure the group reports through {@code ErrorReporting} and carries on. */
    record ReportFailure(String opId, long requestId, long generation, String name, String what) implements ControlEffect { }

    /** Open a capture off the group's thread; answered pending, then by a {@code CaptureOpened} or failed completion. */
    record OpenCapture(String opId, long requestId, long generation, String name) implements ControlEffect { }

    /** Install an open capture on the processor, on the group's thread. */
    record InstallCapture(String opId, long requestId, long generation, String name, long resourceId) implements ControlEffect { }

    /** Restore the processor's configured audit listener, on the group's thread; the resource is then closed. */
    record UninstallCapture(String opId, long requestId, long generation, String name, long resourceId) implements ControlEffect { }

    /** Hand a capture resource to the closer; answered pending, then by a {@code CaptureClosed} completion. */
    record CloseCapture(String opId, long requestId, long generation, String name, long resourceId) implements ControlEffect { }

    /** @param kind the reply's structured classification; never null ({@code NONE} when applied) */
    record Reply(String opId, long requestId, long generation, String name,
                 com.telamin.mongoose.control.event.ReplyOutcome outcome, String reason,
                 com.telamin.mongoose.control.event.FailureKind kind) implements ControlEffect {
        public Reply {
            if (kind == null) kind = com.telamin.mongoose.control.event.FailureKind.defaultFor(outcome);
        }

        /** A reply whose kind is its outcome's default. */
        public Reply(String opId, long requestId, long generation, String name,
                     com.telamin.mongoose.control.event.ReplyOutcome outcome, String reason) {
            this(opId, requestId, generation, name, outcome, reason,
                    com.telamin.mongoose.control.event.FailureKind.defaultFor(outcome));
        }
    }
}
