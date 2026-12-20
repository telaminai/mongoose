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
    final CoHostShutdownCoordinator drain = new CoHostShutdownCoordinator();
    private final ArrayList<ServiceAgent<?>> active = new ArrayList<>();
    private int next;
    private int completed;

    void activate(ServiceAgent<?> service) {
        service.delegate().onStart();
        active.add(service);
    }

    void completeStarts() {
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

    void remove(Predicate<ServiceAgent<?>> which, ComposingServiceAgent owner) {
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
