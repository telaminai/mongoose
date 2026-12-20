/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.dutycycle;

import com.telamin.fluxtion.runtime.annotations.feature.Experimental;
import com.telamin.fluxtion.runtime.service.Service;
import com.telamin.fluxtion.runtime.service.ServiceRegistryNode;
import com.telamin.mongoose.MongooseServer;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.internal.ServiceInjector;
import com.telamin.mongoose.service.DrainingEventSource;
import com.telamin.mongoose.service.scheduler.DeadWheelScheduler;
import com.telamin.mongoose.service.scheduler.SchedulerService;
import lombok.extern.java.Log;
import org.agrona.concurrent.DynamicCompositeAgent;

import java.util.concurrent.atomic.AtomicBoolean;


/**
 * Composite agent that manages a group of worker service agents for Fluxtion Server.
 * <p>
 * Responsibilities:
 * <ul>
 *   <li>Accepts registrations of ServiceAgent instances destined to run on this agent group</li>
 *   <li>Initializes and starts their exported services, injecting server-registered services and the scheduler</li>
 *   <li>Adds their Agent delegates to the underlying DynamicCompositeAgent at the appropriate time</li>
 *   <li>Signals startComplete to services once the agent group is fully active</li>
 * </ul>
 */
@Experimental
@Log
public class ComposingServiceAgent extends DynamicCompositeAgent {

    private final EventFlowManager eventFlowManager;
    private final MongooseServer mongooseServer;
    private final DeadWheelScheduler scheduler;
    private final Service<SchedulerService> schedulerService;
    /**
     * Design PR 4: written by many threads (the config loader, admin, a service's own start), so many-to-one; a full
     * queue is waited on, bounded, never thrown at the first attempt.
     */
    private final org.agrona.concurrent.ManyToOneConcurrentArrayQueue<ServiceAgent<?>> toStartList =
            new org.agrona.concurrent.ManyToOneConcurrentArrayQueue<>(128);
    private final ServiceRegistryNode serviceRegistry = new ServiceRegistryNode();
    private final AtomicBoolean startUpComplete = new AtomicBoolean(false);
    /** Every service agent registered on this group, in registration order. */
    private final java.util.List<ServiceAgent<?>> hostedAgents = new java.util.concurrent.CopyOnWriteArrayList<>();

    public ComposingServiceAgent(String roleName,
                                 EventFlowManager eventFlowManager,
                                 MongooseServer mongooseServer,
                                 DeadWheelScheduler scheduler) {
        super(roleName, scheduler);
        this.eventFlowManager = eventFlowManager;
        this.mongooseServer = mongooseServer;
        this.scheduler = scheduler;
        this.schedulerService = new Service<>(scheduler, SchedulerService.class);
    }

    /**
     * Co-hosted: driven by a processor group on that group's own thread ({@code ThreadConfig.coHostProcessorGroup}),
     * not by an AgentRunner of its own. The thread, its agent mark and its core pinning belong to the processor group,
     * so this group neither takes nor releases them.
     */
    private volatile String coHostedBy;

    /** Mark this group as driven by processor group {@code processorGroup}; set once, before it starts. */
    public void coHostedBy(String processorGroup) {
        if (coHostedBy != null && !coHostedBy.equals(processorGroup)) {
            throw new IllegalStateException("service group " + roleName() + " is already co-hosted by " + coHostedBy);
        }
        this.coHostedBy = processorGroup;
    }

    /** The processor group driving this group on its thread, or null when the group has a thread of its own. */
    public String coHostedBy() {
        return coHostedBy;
    }

    /** The names of the services this group hosts: their health follows the group's thread (issue #77 review round 4). */
    public java.util.List<String> hostedServiceNames() {
        return hostedAgents.stream().map(a -> a.exportedService().serviceName()).toList();
    }

    public java.util.List<Service<?>> hostedServices() {
        return hostedAgents.stream().<Service<?>>map(ServiceAgent::exportedService).toList();
    }

    public <T> void registerServer(ServiceAgent<T> server) {
        // One admission, one owner. A rejected offer cannot leave an add or completion behind.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        do {
            synchronized (hostedAgents) {
                if (stopping || endedAbnormally || closed) throw new IllegalStateException("group stopping: " + roleName());
                if (hostedAgents.stream().anyMatch(a -> a.exportedService().serviceName().equals(
                        server.exportedService().serviceName()))) {
                    throw new IllegalStateException("duplicate hosted service " + server.exportedService().serviceName());
                }
                hostedAgents.add(server);
                if (toStartList.offer(server)) {
                    // Staging transfers at registration, not only after onStart:
                    // a sibling can fail, or stop can overtake this mailbox entry.
                    var exported = server.exportedService();
                    if (coHostedBy != null && exported.instance() instanceof InMemoryEventSource<?> memory) {
                        staged.add(new StagedInput(exported.serviceName(), memory));
                    }
                    return;
                }
                hostedAgents.remove(server);
                if (coHostedBy != null) break;
            }
            if (com.telamin.mongoose.control.AgentThreads.isAgentThread()) break;
            java.util.concurrent.locks.LockSupport.parkNanos(50_000);
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("service group " + roleName() + ": service start request refused: mailbox full");
    }

    /** The thread that ran onStart: only it carries this group's agent mark. */
    private volatile Thread agentThread;
    private volatile boolean startCancelled;
    private boolean activated;

    /** Cancellation is cooperative. The shared thread may own interruptible processor resources. */
    public void cancelPendingStart() {
        startCancelled = true;
    }

    @Override
    public void onStart() {
        agentThread = Thread.currentThread();
        if (coHostedBy == null) com.telamin.mongoose.control.AgentThreads.enter(mongooseServer != null ? mongooseServer : this);
        // Best-effort core pinning if configured for this agent group (guard for null during unit tests);
        // a co-hosted group runs on its processor group's thread, which that group pins
        if (mongooseServer != null && coHostedBy == null) {
            Integer coreId = mongooseServer.resolveCoreIdForAgentName(roleName());
            if (coreId != null) {
                com.telamin.mongoose.internal.CoreAffinity.pinCurrentThreadToCore(coreId);
            }
        }
        log.info("onStart toStartList size:" + toStartList.size());
        try {
            checkForAdded();
            if (startCancelled) throw new IllegalStateException("cancelled during start: " + roleName());
            super.onStart();
            activated = true;
        } catch (RuntimeException | Error failed) {
            terminated();      // a failed onStart ends the loop before any work
            throw failed;
        }
    }

    private volatile Runnable onTerminated;
    private volatile boolean endedAbnormally;

    /**
     * Run once when this group's loop ends abnormally (an Error or an agent termination escapes doWork or onStart):
     * the server marks the hosted services down at once, so no health reading depends on evaluating another check
     * first (issue #77 re-verification B).
     */
    public void onTerminated(Runnable action) {
        this.onTerminated = action;
    }

    /** Mark this group ended: its services read down at once. Idempotent. */
    public void terminated() {
        endedAbnormally = true;
        Runnable action = onTerminated;
        onTerminated = null;
        if (action == null) return;
        try {
            action.run();
        } catch (RuntimeException failed) {
            log.warning("service group termination callback failed: " + failed);
        }
    }

    /** Explicit delegate removals run on the owner, before its next duty turn. */
    private final java.util.Queue<Runnable> onAgentThread = new java.util.concurrent.ConcurrentLinkedQueue<>();
    // Owner-thread only. A registered delegate is not ready for lifecycle messages
    // until its own onStart has returned successfully.
    // Stop diagnostics may read this list while an owner's activation is still in progress.
    private record StagedInput(String name, InMemoryEventSource<?> memory) {}
    private final java.util.List<StagedInput> staged = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.List<DrainingEventSource> startedDrains = new java.util.ArrayList<>();
    private final java.util.Set<DrainingEventSource> fenced = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<>());
    private volatile boolean stopping;
    private volatile RuntimeException closeFailure;
    private volatile boolean flushFailed;
    private volatile long closeDeadline = Long.MAX_VALUE;

    public void closeDeadline(long deadline) { closeDeadline = deadline; }

    public void collectCloseWarnings(java.util.List<String> warnings) {
        if (endedAbnormally) warnings.add(roleName() + ": owner ended abnormally");
        for (var input : staged) {
            var memory = input.memory();
            long lost = memory.discardedCount();
            if (lost > 0) warnings.add(roleName() + ": " + input.name() + " discarded " + lost + " staged items");
            long failed = memory.discardReleaseFailures();
            if (failed > 0) warnings.add(roleName() + ": " + input.name() + " unconfirmed releases: " + failed);
        }
        if (flushFailed) warnings.add(roleName() + ": replies not confirmed flushed");
        if (closeFailure != null) warnings.add(roleName() + ": agent close failed");
    }

    // Server registrations have a single owner-thread list. Agrona still drives the scheduler.
    // Its remove slot is released *before* onClose, so it is not a lifecycle acknowledgement.
    private final java.util.ArrayList<ServiceAgent<?>> active = new java.util.ArrayList<>();
    private int next;
    private int completed;
    private volatile boolean closed;
    private volatile boolean contained;

    /** Called by a dead control plane on the owner, after removing this group from dispatch. */
    void contained() {
        terminated();
        contained = true;
    }

    public boolean inactiveBeforeRemoval() {
        return closed || contained || agentThread == null;
    }

    private void closeDelegate(ServiceAgent<?> service) {
        try {
            service.delegate().onClose();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failed) {
            closeFailure = new IllegalStateException("delegate close failed: " + roleName(), failed);
            log.log(java.util.logging.Level.WARNING, "agent close failed: " + roleName(), failed);
        }
    }

    private int runDelegates() throws Exception {
        int work = super.doWork();
        // Resume at the following agent after a recoverable exception, as Agrona does.
        while (next < active.size()) work += active.get(next++).delegate().doWork();
        next = 0;
        return work;
    }

    /** True when a hosted service answers during the shutdown drain ({@link com.telamin.mongoose.service.DrainingEventSource}). */
    public boolean hostsDrainingSource() {
        return hostedAgents.stream().anyMatch(a -> a.exportedService().instance() instanceof DrainingEventSource
                || coHostedBy != null && a.exportedService().instance() instanceof InMemoryEventSource<?>);
    }

    /** At most one outstanding shutdown command, retained across caller timeouts. */
    private volatile java.util.concurrent.CompletableFuture<Boolean> removal;

    private long publishUntil;

    public void requestSourceRemoval() {
        requestSourceRemoval(System.nanoTime());
    }

    public void requestSourceRemoval(long deadline) {
        // The first request owns the publication budget, even after a failed strict fence.
        if (removal == null) {
            publishUntil = deadline;
            // The owner might still be in a 64-item turn. Only it polls or releases items.
            for (var input : staged) {
                if (!(input.memory() instanceof DrainingEventSource)) input.memory().fenceForDrain(deadline);
            }
        }
        if (removal == null || Boolean.FALSE.equals(removal.getNow(null))) {
            removal = new java.util.concurrent.CompletableFuture<>();
        }
    }

    public boolean quiesceSources(long timeoutMillis, java.util.function.BooleanSupplier alive) throws InterruptedException {
        if (closed) return true;
        var request = removal;
        if (request == null) throw new IllegalStateException("removal not requested");
        try {
            return request.get(Math.max(0, timeoutMillis), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException expired) {
            return closed || (!alive.getAsBoolean() && agentThread != null && !agentThread.isAlive());
        } catch (java.util.concurrent.ExecutionException failed) {
            throw new IllegalStateException("source barrier failed", failed.getCause());
        }
    }

    // Only the owner mutates the active list. A false reply retries failed fences,
    // never completed fences. No acknowledgement until the last onClose returns.
    private void quiesce(java.util.concurrent.CompletableFuture<Boolean> request) {
        if (!stopping) fenceStaging(true);
        if (System.nanoTime() - publishUntil >= 0) {
            // Disable publication on all siblings before the first reentrant pool reset.
            for (var input : staged) input.memory().fenceForShutdown();
            for (var input : staged) input.memory().discardStaged(8192);
        }
        boolean success = true;
        for (var source : startedDrains) {
            if (fenced.contains(source)) continue;
            try {
                source.stopAdmitting();
                fenced.add(source);
            } catch (RuntimeException failed) {
                success = false;
                log.log(java.util.logging.Level.WARNING, "stopAdmitting failed: " + roleName(), failed);
            }
        }
        if (!success) {
            request.complete(false);
            return;
        }
        for (var source : fenced) if (!source.inputDrained()) return;
        for (var input : staged) if (!input.memory().stagingEmpty()) return;
        if ((!fenced.isEmpty() || !staged.isEmpty()) && !eventFlowManager.flushPending(hostedServices())) return;
        removeOnOwner(s -> s.exportedService().instance() instanceof com.telamin.mongoose.service.EventSource
                && !(s.exportedService().instance() instanceof DrainingEventSource));
        request.complete(true);
    }

    /** On this group's thread: true when every hosted {@link com.telamin.mongoose.service.DrainingEventSource} reports drained. */
    public boolean drainingSourcesDrained() {
        for (var source : fenced) if (!source.drained()) return false;
        return true;
    }

    @Override
    public int doWork() throws Exception {
        try {
            if (!stopping && startUpComplete.get()) completeStarts();
            for (Runnable action; (action = onAgentThread.poll()) != null; ) action.run();
            var request = removal;
            if (request != null && !request.isDone()) quiesce(request);
            if (!stopping && !toStartList.isEmpty()) checkForAdded();
            if (coHostedBy != null && !startUpComplete.get() && !stopping) return 0;
            return runDelegates();
        } catch (Error | org.agrona.concurrent.AgentTerminationException ending) {
            terminated();      // Agrona ends this loop for these: the thread will not do more work
            throw ending;
        }
    }

    public void startComplete() {
        startUpComplete.set(true);
    }

    /**
     * mongoose#56: take the hosted agents matching {@code which} out of this group while it keeps running the others.
     * Each removal is handed to the group's own thread, which closes the agent in its next duty cycle; this waits for
     * each, at most {@code timeoutMillis} in all. A group that is not active runs nothing, so there is nothing to remove.
     *
     * @return false when the wait ran out before every matching agent was removed
     */
    public boolean removeHostedAgents(java.util.function.Predicate<ServiceAgent<?>> which, long timeoutMillis)
            throws InterruptedException {
        if (closed) return true;
        var done = new java.util.concurrent.CountDownLatch(1);
        onAgentThread.add(() -> {
            removeOnOwner(which);
            done.countDown();
        });
        return done.await(Math.max(0, timeoutMillis), java.util.concurrent.TimeUnit.MILLISECONDS) || closed;
    }

    private void removeOnOwner(java.util.function.Predicate<ServiceAgent<?>> which) {
        for (int i = 0; i < active.size();) {
            var service = active.get(i);
            if (!which.test(service)) {
                i++;
                continue;
            }
            active.remove(i);
            if (i < next) next--;
            if (i < completed) completed--;
            closeDelegate(service);
        }
    }

    /** Only after cancellation/terminal refusal proves the owner cannot claim this group. */
    public boolean unstartedStaging() {
        return agentThread == null && !staged.isEmpty();
    }

    public void discardUnstartedStaging() {
        if (agentThread != null) throw new IllegalStateException("group started: " + roleName());
        fenceStaging();
        for (var input : staged) input.memory().discardStaged(Integer.MAX_VALUE);
    }

    private void fenceStaging() {
        fenceStaging(false);
    }

    private void fenceStaging(boolean graceful) {
        synchronized (hostedAgents) {
            stopping = true;
        }
        for (var input : staged) {
            var memory = input.memory();
            if (memory instanceof DrainingEventSource && (!activated || startedDrains.stream().noneMatch(d -> d == memory))) {
                memory.fenceUnstarted();
            } else if (graceful && active.stream().anyMatch(a -> a.exportedService().instance() == memory)) {
                memory.fenceForDrain(publishUntil);
            } else {
                memory.fenceForShutdown();
            }
        }
    }

    @Override
    public void onClose() {
        log.info("onClose");
        try {
            if ((Thread.currentThread() != agentThread || endedAbnormally) && !startedDrains.isEmpty()) {
                flushFailed = true;
            }
            if (Thread.currentThread() == agentThread && !fenced.isEmpty() && !endedAbnormally) {
                long end = Math.min(closeDeadline, System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                        ComposingEventProcessorAgent.DRAIN_FLUSH_MILLIS));
                try {
                    while (!drainingSourcesDrained()) {
                        if (System.nanoTime() - end >= 0) throw new IllegalStateException("flush timed out: " + roleName());
                        int work = 0;
                        for (var service : active) {
                            if (service.exportedService().instance() instanceof DrainingEventSource) {
                                work += service.delegate().doWork();
                            }
                        }
                        if (work == 0) java.util.concurrent.locks.LockSupport.parkNanos(50_000);
                    }
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (Throwable e) {
                    flushFailed = true;
                    log.log(java.util.logging.Level.WARNING, "unwritten replies at close: " + roleName(), e);
                }
            }
        } finally {
            fenceStaging();
            for (var input : staged) input.memory().discardStaged(Integer.MAX_VALUE);
            for (var service : active) closeDelegate(service);
            active.clear();
            try {
                super.onClose();
            } catch (RuntimeException e) {
                closeFailure = e;
            } finally {
                closed = true;
                var waiting = removal;
                if (waiting != null) waiting.complete(true);
            }
            // a group that never started is closed on the closing thread, which may be another agent: keep its mark
            if (coHostedBy == null && Thread.currentThread() == agentThread) com.telamin.mongoose.control.AgentThreads.exit();
        }
        if (closeFailure != null) throw closeFailure;
    }

    boolean flushFailed() { return flushFailed; }

    public RuntimeException closeFailure() { return closeFailure; }

    int progressDuringStop() throws Exception {
        return runDelegates();
    }

    private void prepare(ServiceAgent<?> service) {
        var exported = service.exportedService();
        exported.init();
        serviceRegistry.init();
        serviceRegistry.nodeRegistered(exported.instance(), exported.serviceName());
        serviceRegistry.registerService(schedulerService);
        mongooseServer.servicesRegistered().forEach(serviceRegistry::registerService);
        var injection = new java.util.ArrayList<>(mongooseServer.servicesRegistered());
        injection.add(schedulerService);
        ServiceInjector.inject(exported.instance(), injection);
        mongooseServer.registerAgentService(exported);
        Object instance = exported.instance();
        if (coHostedBy != null) {
            eventFlowManager.bindSharedOwner(instance);
            if (instance instanceof InMemoryEventSource<?> memory) memory.bindSharedOwner(agentThread);
        }
        exported.start();
        if (startCancelled) throw new IllegalStateException("cancelled during start: " + roleName());
    }

    private void checkForAdded() {
        // Own-thread groups historically registered the whole batch before the first
        // delegate's onStart. In particular later siblings may inject earlier workers.
        var ready = new java.util.ArrayDeque<ServiceAgent<?>>();
        while (!stopping && !startCancelled) {
            ServiceAgent<?> service = toStartList.poll();
            boolean prepared = service == null;
            if (prepared) service = ready.poll();
            if (service == null) break;
            var exported = service.exportedService();
            boolean startingDelegate = false;
            try {
                if (!prepared) {
                    prepare(service);
                    // At runtime a later preparation can fail without terminating the group.
                    // Activate each addition before attempting the next one.
                    if (coHostedBy == null && !activated) {
                        ready.add(service);
                        continue;
                    }
                }
                Object instance = exported.instance();
                startingDelegate = true;
                service.delegate().onStart();
                startingDelegate = false;
                mongooseServer.agentServiceActivated(exported);
                active.add(service);
                if (coHostedBy == null && instance instanceof DrainingEventSource
                        && instance instanceof InMemoryEventSource<?> memory) {
                    staged.add(new StagedInput(exported.serviceName(), memory));
                }
                if (exported.instance() instanceof DrainingEventSource source) startedDrains.add(source);
            } catch (RuntimeException | Error failed) {
                if (coHostedBy != null && !activated) fenceStaging();
                if (exported.instance() instanceof InMemoryEventSource<?> memory && coHostedBy != null) {
                    memory.fenceUnstarted();
                    memory.discardStaged(Integer.MAX_VALUE);
                }
                // Stop discovers ownership from hostedAgents, including during a failed activation.
                closeDelegate(service);
                try {
                    mongooseServer.agentServiceFailed(exported);
                } catch (RuntimeException retirementFailure) {
                    if (failed != retirementFailure) failed.addSuppressed(retirementFailure);
                } finally {
                    hostedAgents.remove(service);
                }
                // Standalone delegates used to be added to Agrona after group start.
                // A recoverable onStart failure must not abort the whole group.
                if (coHostedBy == null && startingDelegate && failed instanceof RuntimeException
                        && !(failed instanceof org.agrona.concurrent.AgentTerminationException)) {
                    log.log(java.util.logging.Level.WARNING, "delegate start failed: " + exported.serviceName(), failed);
                    continue;
                }
                throw failed;
            }
        }
        if (startUpComplete.get()) completeStarts();
    }

    private void completeStarts() {
        while (completed < active.size()) active.get(completed++).exportedService().startComplete();
    }
}
