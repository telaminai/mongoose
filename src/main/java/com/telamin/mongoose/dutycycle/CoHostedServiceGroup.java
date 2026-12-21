// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.dutycycle;

import com.telamin.mongoose.service.DrainingEventSource;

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
    private int next;
    private int completed;

    CoHostedServiceGroup(ComposingServiceAgent owner) {
        this.owner = owner;
    }

    // Wait for host startup before the first scheduler or delegate turn.
    int sharedTurn() throws Exception {
        owner.startPending();
        if (!owner.startupComplete()) return 0;
        completeStarts();
        return owner.runAgrona() + doWork();
    }

    // A dedicated group can gain a strict source at runtime. Its existing
    // workers stay in Agrona and keep their normal activation order.
    int mixedTurn() throws Exception {
        owner.checkForAdded();
        if (owner.startupComplete()) completeStarts();
        return owner.runAgrona() + doWork();
    }

    void activate(ServiceAgent<?> service) {
        try {
            owner.prepare(service);
            service.delegate().onStart();
            active.add(service);
            if (service.exportedService().instance() instanceof DrainingEventSource source) drain.started(source);
        } catch (RuntimeException | Error failed) {
            owner.activationFailed(service, failed);
            throw failed;
        }
        // The delegate is now scheduled. A gauge failure cannot roll back activation.
        owner.activated(service);
    }

    private void completeStarts() {
        while (completed < active.size()) active.get(completed++).exportedService().startComplete();
    }

    int doWork() throws Exception {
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
            active.remove(i);
            if (i < next) next--;
            if (i < completed) completed--;
            owner.closeDelegate(service);
        }
    }
}
