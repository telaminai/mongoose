// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dutycycle;

import com.telamin.mongoose.service.DrainingEventSource;
import com.telamin.mongoose.service.EventSource;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.function.Predicate;

/**
 * Delegates requiring synchronous activation and owner-driven progress. This also
 * covers strict reply sources on a dedicated runner. Access only on the owner,
 * or by its cleanup helper after the owner has died.
 */
final class CoHostedServiceGroup {
    private final ComposingServiceAgent owner;
    final CoHostShutdownCoordinator drain = new CoHostShutdownCoordinator();
    private final ArrayList<ServiceAgent<?>> active = new ArrayList<>();
    private final ArrayDeque<ServiceAgent<?>> bootSources = new ArrayDeque<>();
    private int next;

    CoHostedServiceGroup(ComposingServiceAgent owner) {
        this.owner = owner;
    }

    // Wait for host startup before the first scheduler or delegate turn.
    int sharedTurn() throws Exception {
        owner.startPending();
        if (!owner.startupComplete()) return 0;
        return owner.runAgrona() + doWork();
    }

    // A dedicated group can gain a strict source at runtime. Its existing
    // workers stay in Agrona and keep their normal activation order.
    int mixedTurn() throws Exception {
        owner.checkForAdded();
        int ordinary = owner.runAgrona();
        return owner.startupComplete() ? ordinary + doWork() : ordinary;
    }

    void activate(ServiceAgent<?> service) {
        boolean reserved = false;
        try {
            owner.reserve(service);
            reserved = true;
            owner.prepare(service, true);
            service.delegate().onStart();
            // Flow binding is already installed. Keep the service private until replay succeeds.
            if (service.exportedService().instance() instanceof EventSource<?> && !owner.startupComplete()) {
                owner.stageBootFeed(service);
                bootSources.addLast(service);
            } else {
                complete(service);
            }
            active.add(service);
            if (service.exportedService().instance() instanceof DrainingEventSource source) drain.started(source);
        } catch (RuntimeException | Error failed) {
            owner.activationFailed(service, failed, reserved);
            throw failed;
        }
    }

    private void complete(ServiceAgent<?> service) {
        service.exportedService().startComplete();
        owner.publish(service);
    }

    // Called only on the owner, including when shutdown overtakes the first turn.
    void completeBootSources(boolean ready) {
        RuntimeException first = null;
        while (!bootSources.isEmpty()) {
            var service = bootSources.removeFirst();
            if (!ready) {
                cancelBoot(service, new java.util.concurrent.CancellationException("stopped before processors started"));
                continue;
            }
            try {
                complete(service);
            } catch (RuntimeException | Error failure) {
                cancelBoot(service, failure);
                // Fatal failures must still terminate the owner immediately.
                if (failure instanceof Error || failure instanceof org.agrona.concurrent.AgentTerminationException) {
                    throw failure;
                }
                if (first == null) first = (RuntimeException) failure;
                else if (first != failure) first.addSuppressed(failure);
            }
        }
        if (first != null) throw first;
    }

    private void cancelBoot(ServiceAgent<?> service, Throwable failure) {
        owner.retireBootFeed(service);
        active.removeIf(candidate -> candidate == service);
        if (service.exportedService().instance() instanceof DrainingEventSource source) drain.failed(source);
        owner.activationFailed(service, failure, true);
    }

    int doWork() throws Exception {
        if (!bootSources.isEmpty()) completeBootSources(owner.startupComplete());
        int work = 0;
        while (next < active.size()) work += active.get(next++).delegate().doWork();
        next = 0;
        return work;
    }

    int flushReplies() throws Exception {
        int work = 0;
        for (var service : active) {
            if (service.exportedService().instance() instanceof DrainingEventSource) {
                work += service.delegate().doWork();
            }
        }
        return work;
    }

    boolean contains(Object instance) {
        return active.stream().anyMatch(a -> a.exportedService().instance() == instance);
    }

    void remove(Predicate<ServiceAgent<?>> which) {
        for (int i = 0; i < active.size();) {
            var service = active.get(i);
            if (!which.test(service)) {
                i++;
                continue;
            }
            if (bootSources.removeIf(candidate -> candidate == service)) owner.retireBootFeed(service);
            active.remove(i);
            if (i < next) next--;
            owner.closeDelegate(service);
        }
    }
}
