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
import com.telamin.mongoose.service.EventSource;
import com.telamin.mongoose.service.scheduler.DeadWheelScheduler;
import com.telamin.mongoose.service.scheduler.SchedulerService;
import lombok.extern.java.Log;
import org.agrona.concurrent.DynamicCompositeAgent;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;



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
    private final Service<SchedulerService> schedulerService;
    /**
     * Design PR 4: written by many threads (the config loader, admin, a service's own start), so many-to-one; a full
     * queue is waited on, bounded, never thrown at the first attempt.
     */
    private final org.agrona.concurrent.ManyToOneConcurrentArrayQueue<Runnable> toStartList =
            new org.agrona.concurrent.ManyToOneConcurrentArrayQueue<>(128);
    private final OneToOneConcurrentArrayQueue<ServiceAgent<?>> toAddList = new OneToOneConcurrentArrayQueue<>(128);
    private final org.agrona.concurrent.ManyToOneConcurrentArrayQueue<ServiceAgent<?>> toCallStartupCompleteList =
            new org.agrona.concurrent.ManyToOneConcurrentArrayQueue<>(128);
    private final ServiceRegistryNode serviceRegistry = new ServiceRegistryNode();
    private volatile boolean startUpComplete;
    /** Every service agent registered on this group, in registration order. */
    private final java.util.List<ServiceAgent<?>> hostedAgents = new java.util.concurrent.CopyOnWriteArrayList<>();

    public ComposingServiceAgent(String roleName,
                                 EventFlowManager eventFlowManager,
                                 MongooseServer mongooseServer,
                                 DeadWheelScheduler scheduler) {
        super(roleName, scheduler);
        this.eventFlowManager = eventFlowManager;
        this.mongooseServer = mongooseServer;
        this.schedulerService = new Service<>(scheduler, SchedulerService.class);
    }

    /**
     * Co-hosted: driven by a processor group on that group's own thread ({@code ThreadConfig.coHostProcessorGroup}),
     * not by an AgentRunner of its own. The thread, its agent mark and its core pinning belong to the processor group,
     * so this group neither takes nor releases them.
     */
    private volatile String coHostedBy;

    @FunctionalInterface
    private interface Turn { int run() throws Exception; }

    // One dispatch per turn. Only registration and shutdown change the strategy.
    private volatile Turn turn = this::ordinaryTurn;

    /** Bind placement before the first registration. Repeated attachment to the same host is idempotent. */
    public void coHostedBy(String processorGroup) {
        java.util.Objects.requireNonNull(processorGroup);
        synchronized (hostedAgents) {
            if (processorGroup.equals(coHostedBy)) return;
            if (coHostedBy != null || agentThread != null || !hostedAgents.isEmpty()) {
                throw new IllegalStateException("service group placement already bound: " + roleName());
            }
            coHostedBy = processorGroup;
            managed = new CoHostedServiceGroup(this);
            turn = managed::sharedTurn;
        }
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

    public <T> void registerServer(ServiceAgent<T> service) {
        StagedInput<?> input;
        synchronized (hostedAgents) {
            if (coHostedBy != null || service.exportedService().instance() instanceof DrainingEventSource) {
                registerManaged(service);
                return;
            }
            input = service.exportedService().instance() instanceof InMemoryEventSource<?> memory
                    ? StagedInput.of(memory) : null;
            if (input != null) input.claimOrdinary(ManagedAccess.OWNER);
            hostedAgents.add(service);
        }
        // Preserve Agrona's two mailboxes. Never wait under the group lock.
        try {
            offerBounded(toStartList, () -> {
                toAddList.add(service);
                prepare(service, false);
            }, "service start");
        } catch (RuntimeException refused) {
            hostedAgents.remove(service);
            if (input != null) input.ordinaryOfferRefused(ManagedAccess.OWNER);
            throw refused;
        }
        offerBounded(toCallStartupCompleteList, service, "service start-complete");
    }

    private void registerManaged(ServiceAgent<?> service) {
        if (stopping || endedAbnormally || closed || removal != null) {
            throw new IllegalStateException("group stopping: " + roleName());
        }
        var exported = service.exportedService();
        if (hostedAgents.stream().anyMatch(a -> a.exportedService().serviceName().equals(exported.serviceName()))) {
            throw new IllegalStateException("duplicate hosted service " + exported.serviceName());
        }
        var input = exported.instance() instanceof InMemoryEventSource<?> memory ? StagedInput.of(memory) : null;
        if (input != null) {
            if (mongooseServer == null) input.claim(ManagedAccess.OWNER);
            else mongooseServer.claimManagedInput(ManagedAccess.OWNER, exported, input);
        }
        boolean firstStrict = managed == null;
        if (firstStrict) managed = new CoHostedServiceGroup(this);
        var delegates = managed;
        hostedAgents.add(service);
        if (!toStartList.offer(() -> delegates.activate(service))) {
            hostedAgents.remove(service);
            if (firstStrict) managed = null;
            if (input != null) input.allowRetry(ManagedAccess.OWNER);
            throw new IllegalStateException("service group " + roleName() + ": service start request refused: mailbox full");
        }
        if (exported.instance() instanceof InMemoryEventSource<?> memory) delegates.drain.track(exported.serviceName(), memory);
        if (firstStrict) turn = delegates::mixedTurn;
    }

    /** Offer with a bounded back-off (10 s); never on an agent thread, which is refused at once. */
    private <T> void offerBounded(org.agrona.concurrent.ManyToOneConcurrentArrayQueue<T> queue, T item,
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
            startPending();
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
    void terminated() {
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
    private volatile Throwable closeFailure;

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

    int runAgrona() throws Exception { return super.doWork(); }

    boolean startupComplete() { return startUpComplete; }

    public boolean hostsEventSource() {
        return hostedAgents.stream().anyMatch(a -> a.exportedService().instance() instanceof EventSource<?>);
    }

    public boolean hostsOnlyEventSources() {
        return !hostedAgents.isEmpty() && !hostsDrainingSource()
                && hostedAgents.stream().allMatch(a -> a.exportedService().instance() instanceof EventSource<?>);
    }

    /** Whether shutdown must use the managed removal protocol. */
    public boolean hostsDrainingSource() {
        // Retain the coordinator for diagnostics after a failed strict registration.
        // Only a shared host, an actual strict source or an outstanding request needs its barrier.
        return coHostedBy != null || removal != null || managed != null && hostedAgents.stream()
                .anyMatch(a -> a.exportedService().instance() instanceof DrainingEventSource);
    }

    /** At most one outstanding shutdown command, retained across caller timeouts. */
    private volatile java.util.concurrent.CompletableFuture<Boolean> removal;

    public void requestSourceRemoval(long deadline) {
        requestSourceRemoval(deadline, false);
    }

    public void requestSourceRemoval(long deadline, boolean processorsReady) {
        synchronized (hostedAgents) {
            if (removal == null && managed != null) managed.drain.request(deadline);
            if (removal == null || Boolean.FALSE.equals(removal.getNow(null))) {
                removal = new java.util.concurrent.CompletableFuture<>();
                turn = () -> shutdownTurn(processorsReady);
            }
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

    private void quiesce(java.util.concurrent.CompletableFuture<Boolean> request, boolean processorsReady) {
        if (managed != null) managed.completeBootSources(startupComplete() || processorsReady);
        boolean first = !stopping;
        stopRegistrations();
        if (managed != null) {
            switch (managed.drain.quiesce(this, managed, eventFlowManager, first)) {
                case RETRY -> { request.complete(false); return; }
                case PENDING -> { return; }
                case READY -> { }
            }
        }
        // Pipe sources stay with the owner until it closes: their producers are drained after source removal.
        if (removeOnOwner(s -> s.exportedService().instance() instanceof com.telamin.mongoose.service.EventSource
                && !(s.exportedService().instance() instanceof DrainingEventSource)
                && !(s.exportedService().instance() instanceof InMemoryEventSource<?> memory
                     && com.telamin.mongoose.connector.memory.StagedInput.of(memory).pipe()))) request.complete(true);
    }

    @Override
    public int doWork() throws Exception {
        try {
            return turn.run();
        } catch (Error | org.agrona.concurrent.AgentTerminationException ending) {
            terminated();      // Agrona ends this loop for these: the thread will not do more work
            throw ending;
        }
    }

    private int ordinaryTurn() throws Exception {
        checkForAdded();
        return super.doWork();
    }

    private int shutdownTurn(boolean processorsReady) throws Exception {
        var request = removal;
        if (!request.isDone()) quiesce(request, processorsReady);
        return progressDuringStop();
    }

    public void startComplete() {
        startUpComplete = true;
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
        if (hostsDrainingSource()) throw new IllegalStateException("managed delegates require owner shutdown");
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
        if (managed != null) managed.remove(which);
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

    /** Initial control mailbox refusal. No owner has seen the group. */
    public void refusedBeforeStart() {
        if (!endedAbnormally || agentThread != null) throw new IllegalStateException("group not refused");
        discardUnstartedStaging();
        managed.drain.allowRetry();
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
                managed.remove(service -> true);
            }
            try {
                super.onClose();
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                closeFailure = managed == null ? failure :
                        new IllegalStateException("agent close failed: " + roleName(), failure);
            } finally {
                closed = true;
                var waiting = removal;
                if (waiting != null) waiting.complete(true);
            }
            // a group that never started is closed on the closing thread, which may be another agent: keep its mark
            if (coHostedBy == null && Thread.currentThread() == agentThread) com.telamin.mongoose.control.AgentThreads.exit();
        }
        if (closeFailure != null) org.agrona.LangUtil.rethrowUnchecked(closeFailure);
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

    public boolean pipeInputCaughtUp() {
        Thread owner = agentThread;
        return closed || managed == null || endedAbnormally || contained
                || (owner != null && !owner.isAlive()) || managed.drain.pipesCaughtUp();
    }

    int progressDuringStop() throws Exception {
        int work = super.doWork();
        return managed == null ? work : work + managed.doWork();
    }

    void prepare(ServiceAgent<?> service, boolean managedStart) {
        var exported = service.exportedService();
        exported.init();
        var serviceRegistry = managedStart ? new ServiceRegistryNode() : this.serviceRegistry;
        serviceRegistry.init();
        serviceRegistry.nodeRegistered(exported.instance(), exported.serviceName());
        serviceRegistry.registerService(schedulerService);
        mongooseServer.servicesRegistered().forEach(serviceRegistry::registerService);
        var injection = new java.util.ArrayList<>(mongooseServer.servicesRegistered());
        injection.add(schedulerService);
        ServiceInjector.inject(exported.instance(), injection);
        if (managedStart) mongooseServer.connectManaged(ManagedAccess.OWNER, exported, coHostedBy != null);
        else mongooseServer.registerAgentService(exported);
        Object instance = exported.instance();
        if (coHostedBy != null && instance instanceof InMemoryEventSource<?> memory) {
            StagedInput.of(memory).bindSharedOwner(ManagedAccess.OWNER, agentThread);
        }
        exported.start();
        if (startCancelled) throw new IllegalStateException("cancelled during start: " + roleName());
    }

    void startPending() {
        if (!toStartList.isEmpty()) toStartList.drain(Runnable::run);
    }

    void checkForAdded() {
        startPending();
        if (!toAddList.isEmpty() && status() == Status.ACTIVE && tryAdd(toAddList.peek().delegate())) {
            toAddList.poll();
        }

        if (startUpComplete && !toCallStartupCompleteList.isEmpty()) {
            toCallStartupCompleteList.drain(s -> s.exportedService().startComplete());
        }
    }

    void reserve(ServiceAgent<?> service) {
        mongooseServer.reserveManaged(ManagedAccess.OWNER, service.exportedService());
    }

    void stageBootFeed(ServiceAgent<?> service) {
        mongooseServer.stageBootFeed(ManagedAccess.OWNER, service.exportedService());
    }

    void retireBootFeed(ServiceAgent<?> service) {
        mongooseServer.retireBootFeed(ManagedAccess.OWNER, service.exportedService());
    }

    void publish(ServiceAgent<?> service) {
        mongooseServer.publishManaged(ManagedAccess.OWNER, service.exportedService());
    }

    void activationFailed(ServiceAgent<?> service, Throwable failed, boolean reserved) {
        var exported = service.exportedService();
        Object instance = exported.instance();
        if (!activated) {
            stopRegistrations();
            managed.drain.fenceTerminal();
        }
        if (instance instanceof InMemoryEventSource<?> memory) {
            StagedInput.of(memory).terminate(ManagedAccess.OWNER);
            StagedInput.of(memory).discardStaged(ManagedAccess.OWNER, Integer.MAX_VALUE);
        }
        boolean active = managed.contains(instance);
        if (reserved && !active) closeDelegate(service);
        try {
            if (reserved) mongooseServer.cancelManaged(ManagedAccess.OWNER, exported);
        } catch (RuntimeException retirementFailure) {
            if (failed != retirementFailure) failed.addSuppressed(retirementFailure);
        } finally {
            // Registration publishes to the mailbox before it tracks the input.
            // Join that critical section before retiring this failed incarnation.
            synchronized (hostedAgents) {
                if (instance instanceof InMemoryEventSource<?> memory && !active) {
                    managed.drain.retireFailed(exported.serviceName(), memory);
                }
                hostedAgents.remove(service);
            }
        }
    }
}
