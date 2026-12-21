// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dutycycle;

import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import com.telamin.mongoose.connector.memory.StagedInput;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.service.DrainingEventSource;
import lombok.extern.java.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Level;

/** Optional per-group input and reply barrier. No user callback runs on the shutdown caller. */
@Log
final class CoHostShutdownCoordinator {
    private static final class Input {
        final String name;
        final InMemoryEventSource<?> source;
        final StagedInput<?> staging;
        volatile long acceptedAtDrain = -1;

        Input(String name, InMemoryEventSource<?> source) {
            this.name = name;
            this.source = source;
            this.staging = StagedInput.of(source);
        }
    }
    private final List<Input> inputs = new CopyOnWriteArrayList<>();
    private record Loss(long discarded, long failures, long refused) {
        Loss plus(Loss other) {
            return new Loss(discarded + other.discarded, failures + other.failures, refused + other.refused);
        }
    }
    private final java.util.Map<String, Loss> retired = new java.util.HashMap<>();
    // A failed pipe may still have live sink references. Keep its counters, not its publisher.
    private final java.util.Map<StagedInput<?>, String> retiredPipes = new IdentityHashMap<>();
    private final List<DrainingEventSource> started = new ArrayList<>();
    private final Set<DrainingEventSource> fenced = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean admissionDrained;
    private volatile boolean flushFailed;
    private volatile long closeDeadline = Long.MAX_VALUE;
    private long publishUntil;

    void track(String name, InMemoryEventSource<?> source) {
        inputs.add(new Input(name, source));
    }

    synchronized void retireFailed(String name, InMemoryEventSource<?> source) {
        if (inputs.removeIf(input -> input.source == source && input.name.equals(name))) {
            var staging = StagedInput.of(source);
            if (staging.pipe()) retiredPipes.put(staging, name);
            else recordLoss(retired, name, staging);
        }
    }

    private static void recordLoss(java.util.Map<String, Loss> totals, String name, StagedInput<?> staging) {
        var loss = new Loss(staging.discarded(), staging.releaseFailures(), staging.refused());
        if (loss.discarded > 0 || loss.failures > 0 || loss.refused > 0) totals.merge(name, loss, Loss::plus);
    }

    boolean hasStaging() { return !inputs.isEmpty(); }

    void started(DrainingEventSource source) { started.add(source); }

    void failed(DrainingEventSource source) { started.removeIf(candidate -> candidate == source); }

    void closeDeadline(long deadline) { closeDeadline = deadline; }

    void request(long deadline) {
        publishUntil = deadline;
        for (var input : inputs) {
            if (!input.staging.strict() && !input.staging.pipe()) input.staging.fenceForDrain(ManagedAccess.OWNER, deadline);
        }
    }

    /** Pipe input accepted before the processor drain has reached its subscribers' queues. */
    boolean pipesCaughtUp() {
        for (var input : inputs) {
            if (!input.staging.pipe()) continue;
            // Snapshot on each poll before the queue check. A handler can still be
            // executing after its last dequeue and write after this observation.
            long accepted = input.staging.accepted();
            if (input.staging.published() + input.staging.discarded() != accepted) return false;
            input.acceptedAtDrain = accepted;
        }
        return true;
    }

    private boolean fenceSources() {
        boolean success = true;
        for (var source : started) {
            if (fenced.contains(source)) continue;
            try {
                source.stopAdmitting();
                fenced.add(source);
            } catch (RuntimeException failed) {
                success = false;
                log.log(Level.WARNING, "stopAdmitting failed", failed);
            }
        }
        return success;
    }

    // A failed fence is retryable. Pending work must continue on normal owner turns.
    enum Progress { RETRY, PENDING, READY }

    Progress quiesce(ComposingServiceAgent owner, CoHostedServiceGroup delegates,
                     EventFlowManager flow, boolean firstTurn) {
        if (firstTurn) {
            for (var input : inputs) {
                boolean hosted = delegates.contains(input.source);
                if (hosted && input.staging.pipe()) continue;
                if (hosted) input.staging.fenceForDrain(ManagedAccess.OWNER, publishUntil);
                else input.staging.terminate(ManagedAccess.OWNER);
            }
        }
        if (System.nanoTime() - publishUntil >= 0) {
            for (var input : inputs) {
                if (!input.staging.strict() && !input.staging.pipe()) input.staging.terminate(ManagedAccess.OWNER);
            }
            for (var input : inputs) input.staging.discardStaged(ManagedAccess.OWNER, 8192);
        }
        if (!fenceSources()) return Progress.RETRY;
        for (var source : fenced) if (!source.inputDrained()) return Progress.PENDING;
        for (var input : inputs) if (!input.staging.pipe() && !input.staging.empty()) return Progress.PENDING;
        if (!flow.flushPending(owner.hostedServices())) return Progress.PENDING;
        admissionDrained = true;
        return Progress.READY;
    }

    boolean drained() {
        for (var source : fenced) if (!source.drained()) return false;
        return true;
    }

    void fenceTerminal() {
        // Fence every sibling before a pool reset can offer to any other input.
        for (var input : inputs) input.staging.terminate(ManagedAccess.OWNER);
    }

    void allowRetry() {
        for (var input : inputs) input.staging.allowRetry(ManagedAccess.OWNER);
    }

    void discardRemaining() {
        for (var input : inputs) input.staging.discardStaged(ManagedAccess.OWNER, Integer.MAX_VALUE);
    }

    void close(CoHostedServiceGroup delegates, boolean onOwner, boolean abnormal) {
        if (started.isEmpty()) return;
        // Agrona can exit on interruption without a failure escaping doWork.
        if (!onOwner || abnormal || !admissionDrained) {
            flushFailed = true;
            if (onOwner) fenceSources();
            return;
        }
        long end = Math.min(closeDeadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                ComposingEventProcessorAgent.DRAIN_FLUSH_MILLIS));
        try {
            while (!drained()) {
                if (System.nanoTime() - end >= 0) throw new IllegalStateException("reply flush timed out");
                if (delegates.flushReplies() == 0) LockSupport.parkNanos(50_000);
            }
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failed) {
            flushFailed = true;
            log.log(Level.WARNING, "unwritten replies at close", failed);
        }
    }

    boolean flushFailed() { return flushFailed; }

    synchronized void warnings(String group, List<String> warnings) {
        var totals = new java.util.HashMap<>(retired);
        retiredPipes.forEach((staging, name) -> recordLoss(totals, name, staging));
        for (var input : inputs) {
            recordLoss(totals, input.name, input.staging);
            long baseline = input.acceptedAtDrain;
            if (baseline < 0) continue;
            long late = input.staging.accepted() - baseline;
            if (late > 0) warnings.add(group + ": " + input.name + " accepted " + late
                    + " pipe write(s) after the last drain check, delivery unconfirmed");
        }
        totals.forEach((name, loss) -> {
            if (loss.discarded > 0) warnings.add(group + ": " + name + " discarded " + loss.discarded + " staged items");
            if (loss.failures > 0) warnings.add(group + ": " + name + " unconfirmed releases: " + loss.failures);
            if (loss.refused > 0) warnings.add(group + ": " + name + " refused " + loss.refused + " pipe writes after its input closed");
        });
        if (flushFailed) warnings.add(group + ": replies not confirmed flushed");
    }
}
