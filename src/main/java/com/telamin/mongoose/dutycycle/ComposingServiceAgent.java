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
import com.telamin.mongoose.connector.memory.StagedInput;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.internal.ServiceInjector;
import com.telamin.mongoose.service.DrainingEventSource;
import com.telamin.mongoose.service.scheduler.DeadWheelScheduler;
import com.telamin.mongoose.service.scheduler.SchedulerService;
import lombok.extern.java.Log;
import org.agrona.concurrent.DynamicCompositeAgent;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;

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
    private final OneToOneConcurrentArrayQueue<ServiceAgent<?>> toAddList = new OneToOneConcurrentArrayQueue<>(128);
    private final org.agrona.concurrent.ManyToOneConcurrentArrayQueue<ServiceAgent<?>> toCallStartupCompleteList =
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
        if (managed == null) managed = new CoHostedServiceGroup();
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
        var exported = server.exportedService();
        if (coHostedBy == null && !(exported.instance() instanceof DrainingEventSource)) {
            hostedAgents.add(server);
            offerBounded(toStartList, server, "service start");
            offerBounded(toCallStartupCompleteList, server, "service start-complete");
            return;
        }
        synchronized (hostedAgents) {
            if (stopping || endedAbnormally || closed) throw new IllegalStateException("group stopping: " + roleName());
            if (hostedAgents.stream().anyMatch(a -> a.exportedService().serviceName().equals(exported.serviceName()))) {
                throw new IllegalStateException("duplicate hosted service " + exported.serviceName());
            }
            if (managed == null) managed = new CoHostedServiceGroup();
            hostedAgents.add(server);
            if (!toStartList.offer(server)) {
                hostedAgents.remove(server);
                throw new IllegalStateException("service group " + roleName() + ": service start request refused: mailbox full");
            }
            if (exported.instance() instanceof InMemoryEventSource<?> memory) managed.drain.track(exported.serviceName(), memory);
        }
    }

    /** Offer with a bounded back-off (10 s); never on an agent thread, which is refused at once. */
    private void offerBounded(org.agrona.concurrent.ManyToOneConcurrentArrayQueue<ServiceAgent<?>> queue, ServiceAgent<?> item,
                              String what) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!queue.offer(item)) {
            if (com.telamin.mongoose.control.AgentThreads.isAgentThread() || System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("service group " + roleName() + ": " + what + " request refused: mailbox full (capacity "
                        + queue.capacity() + ")");
            }
            java.util.concurrent.locks.LockSupport.parkNanos(50_000);
        }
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

    private volatile CoHostedServiceGroup managed;
    private volatile boolean stopping;
    private volatile RuntimeException closeFailure;

    public void closeDeadline(long deadline) {
        if (managed != null) managed.drain.closeDeadline(deadline);
    }

    public void collectCloseWarnings(java.util.List<String> warnings) {
        if (endedAbnormally) warnings.add(roleName() + ": owner ended abnormally");
        if (managed != null) managed.drain.warnings(roleName(), warnings);
        if (closeFailure != null) warnings.add(roleName() + ": agent close failed");
    }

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

    void closeDelegate(ServiceAgent<?> service) {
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
        return managed == null ? work : work + managed.doWork();
    }

    /** True when a hosted service answers during the shutdown drain ({@link com.telamin.mongoose.service.DrainingEventSource}). */
    public boolean hostsDrainingSource() {
        return hostedAgents.stream().anyMatch(a -> a.exportedService().instance() instanceof DrainingEventSource
                || coHostedBy != null && a.exportedService().instance() instanceof InMemoryEventSource<?>);
    }

    /** At most one outstanding shutdown command, retained across caller timeouts. */
    private volatile java.util.concurrent.CompletableFuture<Boolean> removal;

    public void requestSourceRemoval(long deadline) {
        if (removal == null && managed != null) managed.drain.request(deadline);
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

    private void quiesce(java.util.concurrent.CompletableFuture<Boolean> request) {
        boolean first = !stopping;
        stopRegistrations();
        if (managed != null) {
            switch (managed.drain.quiesce(this, managed, eventFlowManager, first)) {
                case RETRY -> { request.complete(false); return; }
                case PENDING -> { return; }
                case READY -> { }
            }
        }
        if (removeOnOwner(s -> s.exportedService().instance() instanceof com.telamin.mongoose.service.EventSource
                && !(s.exportedService().instance() instanceof DrainingEventSource))) request.complete(true);
    }

    @Override
    public int doWork() throws Exception {
        try {
            if (managed == null && removal == null) {
                checkForAdded();
                return super.doWork();
            }
            var request = removal;
            if (request != null && !request.isDone()) quiesce(request);
            if (!stopping) {
                checkForAdded();
                if (managed != null && startUpComplete.get()) managed.completeStarts();
                else if (coHostedBy != null) return 0;
            }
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
        if (managed != null) throw new IllegalStateException("managed delegates require owner shutdown");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMillis));
        for (ServiceAgent<?> serviceAgent : hostedAgents) {
            if (!which.test(serviceAgent)) {
                continue;
            }
            try {
                while (!tryRemove(serviceAgent.delegate())) {   // another removal is still pending
                    if (System.nanoTime() - deadline >= 0) return false;
                    Thread.sleep(1);
                }
                while (!hasRemoveAgentCompleted()) {
                    if (System.nanoTime() - deadline >= 0) return false;
                    Thread.sleep(1);
                }
            } catch (IllegalStateException notActive) {
                return true;   // the group is not (or no longer) running: none of its agents run
            }
        }
        return true;
    }

    // Agrona releases its removal slot before onClose returns. Only advance the
    // iterator on a subsequent owner turn, never on a shutdown helper.
    private java.util.Iterator<ServiceAgent<?>> removing;

    private boolean removeOnOwner(java.util.function.Predicate<ServiceAgent<?>> which) {
        if (managed != null) managed.remove(which, this);
        if (coHostedBy != null) return true;
        if (removing == null) removing = hostedAgents.iterator();
        while (removing.hasNext()) {
            ServiceAgent<?> service = removing.next();
            if (!(service.exportedService().instance() instanceof DrainingEventSource) && which.test(service)) {
                if (!tryRemove(service.delegate())) removing = null;
                return false;
            }
        }
        removing = null;
        return true;
    }

    public boolean unstartedStaging() {
        return agentThread == null && managed != null && managed.drain.hasStaging();
    }

    private void stopRegistrations() {
        synchronized (hostedAgents) {
            stopping = true;
        }
    }

    public void fenceUnstartedStaging() {
        if (!unstartedStaging()) return;
        stopRegistrations();
        managed.drain.fenceTerminal();
    }

    public void discardUnstartedStaging() {
        if (agentThread != null) throw new IllegalStateException("group started: " + roleName());
        fenceUnstartedStaging();
        managed.drain.discardRemaining();
    }

    @Override
    public void onClose() {
        if (closed) return;
        stopRegistrations();
        try {
            if (managed != null) {
                managed.drain.fenceTerminal();
                managed.drain.close(managed, Thread.currentThread() == agentThread, endedAbnormally);
            }
        } finally {
            if (managed != null) {
                managed.drain.discardRemaining();
                managed.remove(service -> true, this);
            }
            try {
                super.onClose();
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                closeFailure = new IllegalStateException("agent close failed: " + roleName(), failure);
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

    /** A dead standalone owner can skip Agrona close entirely. Never re-run a live owner's callbacks. */
    public void cleanupAfterDeath() {
        Thread owner = agentThread;
        if (managed != null && !closed && owner != null && !owner.isAlive()) {
            terminated();
            onClose();
        }
    }

    boolean flushFailed() { return managed != null && managed.drain.flushFailed(); }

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
            if (instance instanceof InMemoryEventSource<?> memory) StagedInput.of(memory).bindSharedOwner(agentThread);
        }
        exported.start();
        if (startCancelled) throw new IllegalStateException("cancelled during start: " + roleName());
    }

    private void checkForAdded() {
        if (!toStartList.isEmpty()) {
            toStartList.drain(service -> {
                if (coHostedBy == null && !(service.exportedService().instance() instanceof DrainingEventSource)) {
                    toAddList.add(service);
                    prepare(service);
                } else {
                    activateManaged(service);
                }
            });
        }

        if (!toAddList.isEmpty() && status() == Status.ACTIVE && tryAdd(toAddList.peek().delegate())) {
            toAddList.poll();
        }

        if (startUpComplete.get() & !toCallStartupCompleteList.isEmpty()) {
            toCallStartupCompleteList.drain(s -> {
                s.exportedService().startComplete();
            });
        }
    }

    private void activateManaged(ServiceAgent<?> service) {
        var exported = service.exportedService();
        Object instance = exported.instance();
        try {
            prepare(service);
            managed.activate(service);
            if (instance instanceof DrainingEventSource source) managed.drain.started(source);
            mongooseServer.agentServiceActivated(exported);
        } catch (RuntimeException | Error failed) {
            if (!activated) {
                stopRegistrations();
                managed.drain.fenceTerminal();
            }
            if (instance instanceof InMemoryEventSource<?> memory) {
                StagedInput.of(memory).terminate();
                StagedInput.of(memory).discardStaged(Integer.MAX_VALUE);
            }
            if (!managed.contains(instance)) closeDelegate(service);
            try {
                mongooseServer.agentServiceFailed(exported);
            } catch (RuntimeException retirementFailure) {
                if (failed != retirementFailure) failed.addSuppressed(retirementFailure);
            } finally {
                // Registration publishes to the mailbox before it tracks the input.
                // Join that critical section before retiring this failed incarnation.
                synchronized (hostedAgents) {
                    if (instance instanceof InMemoryEventSource<?> memory && !managed.contains(instance)) {
                        managed.drain.retireFailed(exported.serviceName(), memory);
                    }
                    hostedAgents.remove(service);
                }
            }
            throw failed;
        }
    }
}
