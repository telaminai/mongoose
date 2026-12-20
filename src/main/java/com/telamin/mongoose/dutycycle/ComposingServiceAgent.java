/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.dutycycle;

import com.telamin.fluxtion.runtime.annotations.feature.Experimental;
import com.telamin.fluxtion.runtime.service.Service;
import com.telamin.fluxtion.runtime.service.ServiceRegistryNode;
import com.telamin.mongoose.MongooseServer;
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
        if (coHostedBy != null || server.exportedService().instance() instanceof DrainingEventSource) {
            server = new ServiceAgent<>(server.agentGroup(), server.idleStrategy(), server.exportedService(), delegate(server));
        }
        hostedAgents.add(server);
        offerBounded(toStartList, server, "service start");
        offerBounded(toCallStartupCompleteList, server, "service start-complete");
        log.info("registerServer toCallStartupCompleteList size:" + toCallStartupCompleteList.size());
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
    private final Object startupFence = new Object();
    private boolean starting;
    private boolean startCancelled;

    /** The stop helper never runs lifecycle code on a source that is still starting. */
    public void cancelPendingStart() {
        synchronized (startupFence) {
            startCancelled = true;
            if (starting) agentThread.interrupt();
        }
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
            synchronized (startupFence) {
                if (startCancelled) throw new IllegalStateException("cancelled before start: " + roleName());
                starting = true;
            }
            checkForAdded();
            super.onStart();
            synchronized (startupFence) {
                if (startCancelled) throw new IllegalStateException("cancelled during start: " + roleName());
                starting = false;
            }
        } catch (RuntimeException | Error failed) {
            synchronized (startupFence) {
                // A cancellation interrupt belongs to the start, never to the host's
                // subsequent journal, processor stop or teardown. No late interrupt
                // can race this clear: cancelPendingStart checks starting under this lock.
                if (starting && startCancelled && coHostedBy != null) Thread.interrupted();
                starting = false;
            }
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

    /** Actions handed to this group's own thread (stopAdmitting at stop): run at the start of its next duty cycle. */
    private final java.util.Queue<Runnable> onAgentThread = new java.util.concurrent.ConcurrentLinkedQueue<>();
    // Owner-thread only. A registered delegate is not ready for lifecycle messages
    // until Agrona has actually called its onStart, potentially several turns later.
    private final java.util.List<DrainingEventSource> startedDrains = new java.util.ArrayList<>();
    private final java.util.Set<DrainingEventSource> fenced = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<>());
    private boolean stopping;
    private volatile boolean inputPending;
    private volatile RuntimeException closeFailure;
    private volatile boolean flushFailed;

    public void collectCloseWarnings(java.util.List<String> warnings) {
        if (flushFailed) warnings.add(roleName() + ": replies not confirmed flushed");
        if (closeFailure != null) warnings.add(roleName() + ": agent close failed");
    }

    private org.agrona.concurrent.Agent delegate(ServiceAgent<?> service) {
        var agent = service.delegate();
        return new org.agrona.concurrent.Agent() {
            public String roleName() { return agent.roleName(); }
            public void onStart() {
                agent.onStart();
                if (service.exportedService().instance() instanceof DrainingEventSource source) startedDrains.add(source);
            }
            public int doWork() throws Exception { return agent.doWork(); }
            public void onClose() {
                try {
                    agent.onClose();
                } catch (RuntimeException failed) {
                    // Agrona removes the delegate before calling onClose. Remember failures
                    // on the removal turn, not just those from the eventual group close.
                    closeFailure = failed;
                    throw failed;
                }
            }
        };
    }

    /** True when a hosted service answers during the shutdown drain ({@link com.telamin.mongoose.service.DrainingEventSource}). */
    public boolean hostsDrainingSource() {
        return hostedAgents.stream().anyMatch(a -> a.exportedService().instance()
                instanceof com.telamin.mongoose.service.DrainingEventSource);
    }

    /**
     * Tell every hosted {@link com.telamin.mongoose.service.DrainingEventSource} to stop admitting new work, on this
     * group's own thread; waits at most {@code timeoutMillis}. A failure is reported and the others are still told.
     *
     * @return false when the wait ran out
     */
    public boolean stopAdmitting(long timeoutMillis, java.util.function.BooleanSupplier stillRun) throws InterruptedException {
        var done = new java.util.concurrent.CountDownLatch(1);
        var success = new AtomicBoolean();
        onAgentThread.add(() -> {
            try {
                stopping = true;
                for (var s : startedDrains) {
                    if (!fenced.contains(s)) {
                        try {
                            s.stopAdmitting();
                            fenced.add(s);
                        } catch (RuntimeException failed) {
                            log.warning("stopAdmitting failed for " + roleName() + ": " + failed);
                        }
                    }
                }
                inputPending = !fenced.isEmpty();
                success.set(fenced.containsAll(startedDrains));
            } finally {
                done.countDown();
            }
        });
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMillis));
        while (!done.await(10, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            if (!stillRun.getAsBoolean()) return true;      // nothing runs it any more: its close or cleanup closes it
            if (System.nanoTime() - end >= 0) return false;
        }
        if (!success.get()) return false;
        // A temporarily empty reader queue is not a drain barrier while a source is still staging work.
        while (inputPending) {
            if (System.nanoTime() - end >= 0 || !stillRun.getAsBoolean()) return false;
            Thread.sleep(1);
        }
        return true;
    }

    /** On this group's thread: true when every hosted {@link com.telamin.mongoose.service.DrainingEventSource} reports drained. */
    public boolean drainingSourcesDrained() {
        for (var source : fenced) if (!source.drained()) return false;
        return true;
    }

    @Override
    public int doWork() throws Exception {
        try {
            for (Runnable action; (action = onAgentThread.poll()) != null; ) action.run();
            if (!stopping) checkForAdded();
            int work = super.doWork();
            if (stopping && inputPending) {
                for (var source : fenced) if (!source.inputDrained()) return work;
                inputPending = false;
            }
            return work;
        } catch (Error | org.agrona.concurrent.AgentTerminationException ending) {
            terminated();      // Agrona ends this loop for these: the thread will not do more work
            throw ending;
        }
    }

    public void startComplete() {
        log.info("startComplete toCallStartupCompleteList size:" + toCallStartupCompleteList.size());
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

    @Override
    public void onClose() {
        log.info("onClose");
        try {
            if (Thread.currentThread() == agentThread && !fenced.isEmpty() && !endedAbnormally) {
                long end = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                        ComposingEventProcessorAgent.DRAIN_FLUSH_MILLIS);
                try {
                    while (!drainingSourcesDrained()) {
                        if (System.nanoTime() - end >= 0) throw new IllegalStateException("flush timed out: " + roleName());
                        if (super.doWork() == 0) Thread.onSpinWait();
                    }
                } catch (Exception e) {
                    flushFailed = true;
                    log.log(java.util.logging.Level.WARNING, "unwritten replies at close: " + roleName(), e);
                }
            }
        } finally {
            // These delegates acquired service resources but never transferred to Agrona.
            for (ServiceAgent<?> pending; (pending = toAddList.poll()) != null; ) {
                if (coHostedBy == null && !(pending.exportedService().instance() instanceof DrainingEventSource)) continue;
                try { pending.delegate().onClose(); }
                catch (RuntimeException e) { closeFailure = e; }
            }
            try {
                super.onClose();
            } catch (RuntimeException e) {
                closeFailure = e;
            }
            // a group that never started is closed on the closing thread, which may be another agent: keep its mark
            if (coHostedBy == null && Thread.currentThread() == agentThread) com.telamin.mongoose.control.AgentThreads.exit();
        }
        if (closeFailure != null) throw closeFailure;
    }

    public RuntimeException closeFailure() { return closeFailure; }

    int progressDuringStop() throws Exception {
        return super.doWork();
    }

    private void checkForAdded() {
        if (!toStartList.isEmpty()) {
            toStartList.drain(serviceAgent -> {
                toAddList.add(serviceAgent);
                Service<?> exportedService = serviceAgent.exportedService();
                exportedService.init();
                serviceRegistry.init();
                serviceRegistry.nodeRegistered(exportedService.instance(), exportedService.serviceName());
                serviceRegistry.registerService(schedulerService);
                mongooseServer.servicesRegistered().forEach(serviceRegistry::registerService);
                // Inject dependencies into the agent-hosted service instance (scheduler + server services)
                java.util.List<com.telamin.fluxtion.runtime.service.Service<?>> inj = new java.util.ArrayList<>(mongooseServer.servicesRegistered());
                inj.add(schedulerService);
                ServiceInjector.inject(exportedService.instance(), inj);
                mongooseServer.registerAgentService(exportedService);
                exportedService.start();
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
}
