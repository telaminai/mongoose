/*
 * SPDX-FileCopyrightText: © 2025 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose;


import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.annotations.runtime.ServiceRegistered;
import com.telamin.fluxtion.runtime.audit.LogRecordListener;
import com.telamin.fluxtion.runtime.input.NamedFeed;
import com.telamin.fluxtion.runtime.input.SubscriptionManagerNode;
import com.telamin.fluxtion.runtime.input.SubscriptionManager;
import com.telamin.fluxtion.runtime.service.Service;
import com.telamin.fluxtion.runtime.service.ServiceRegistryNode;
import com.telamin.mongoose.config.MongooseServerConfig;
import com.telamin.mongoose.connector.memory.StagedInput;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.dutycycle.ComposingEventProcessorAgent;
import com.telamin.mongoose.dutycycle.ComposingServiceAgent;
import com.telamin.mongoose.dutycycle.ManagedAccess;
import com.telamin.mongoose.dutycycle.NamedEventProcessor;
import com.telamin.mongoose.dutycycle.ProcessorRegistration;
import com.telamin.mongoose.dutycycle.ServiceAgent;
import com.telamin.mongoose.internal.*;
import com.telamin.mongoose.replay.GroupRecorder;
import com.telamin.mongoose.replay.GroupReplayer;
import com.telamin.mongoose.replay.RecordingScheduler;
import com.telamin.mongoose.replay.ReplayConfig;
import com.telamin.mongoose.replay.ReplayScheduler;
import com.telamin.mongoose.service.CallBackType;
import com.telamin.mongoose.service.EventFlowService;
import com.telamin.mongoose.service.EventSource;
import com.telamin.mongoose.service.EventToInvokeStrategy;
import com.telamin.mongoose.service.admin.AdminCommandRegistry;
import com.telamin.mongoose.service.scheduler.DeadWheelScheduler;
import com.telamin.mongoose.service.servercontrol.MongooseServerController;
import com.telamin.mongoose.service.servercontrol.PipeRegistration;
import lombok.SneakyThrows;
import lombok.extern.java.Log;
import org.agrona.ErrorHandler;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.DynamicCompositeAgent;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.AtomicCounter;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.Reader;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;


/**
 * MongooseServer is the central runtime that wires together event sources, event processors,
 * event sinks, and application services, and manages their lifecycle and threading model.
 * <p>
 * High-level architecture:
 * <ul>
 *   <li><b>Services</b>: Application components registered with the server. They may be standard
 *       services (executed in the server lifecycle) or <b>agent-hosted</b> worker services
 *       (executed on dedicated agent threads). Services can depend on each other via dependency
 *       injection. Services that participate directly in event routing can implement an event-flow
 *       contract to interact with the event flow manager.</li>
 *   <li><b>Agent-hosted services</b>: Worker services executed on their own {@code AgentRunner}.
 *       Each worker service is associated with an agent group and an {@code IdleStrategy}.
 *       Idle strategies can be provided directly or resolved from configuration using the group name.</li>
 *   <li><b>Event sources (feeds)</b>: Producers of events registered with the server. The event flow
 *       manager routes events from sources to interested processors, using mapping/dispatch strategies
 *       that can be customized.</li>
 *   <li><b>Event processors</b>: Instances grouped by a logical <i>processor group</i>. Each group runs
 *       on its own {@code AgentRunner} with a configurable {@code IdleStrategy}. Processors are registered
 *       by name within a group, and audit logging hooks can be attached. Groups provide isolation and
 *       parallelism.</li>
 *   <li><b>Event sinks</b>: Consumers of processed events. Sinks are typically modeled as services
 *       (standard or agent-hosted) and participate in the event flow by receiving output from processors
 *       or other services.</li>
 * </ul>
 * <p>
 * Lifecycle and management:
 * <ul>
 *   <li>{@link #init()} performs initialization: registers services, prepares agent groups, and wires the
 *       event flow manager and service registry.</li>
 *   <li>{@link #start()} launches agent groups (for processors and worker services) using {@code AgentRunner}
 *       with the resolved idle strategies, then starts services and marks the server as running.</li>
 *   <li>{@link #stop()} stops all agent groups and services and releases resources.</li>
 *   <li>At runtime you can query and control components (e.g., {@link #registeredProcessors()},
 *       {@link #stopProcessor(String, String)}, {@link #startService(String)}, {@link #stopService(String)}).</li>
 * </ul>
 * <p>
 * Configuration and bootstrapping:
 * <ul>
 *   <li>Servers can be bootstrapped from an {@link MongooseServerConfig}, a {@link Reader}, or from a YAML
 *       file path provided via the {@link #CONFIG_FILE_PROPERTY} system property.</li>
 *   <li>Threading policies are controlled via idle strategies that can be specified per agent group or
 *       fall back to a global default. These are resolved with helper methods in {@link MongooseServerConfig}.</li>
 *   <li>Custom event-to-callback mapping strategies can be registered to tailor routing behavior.</li>
 * </ul>
 * <p>
 * Error handling and observability:
 * <ul>
 *   <li>A default {@link org.agrona.ErrorHandler} can be supplied via {@link #setDefaultErrorHandler(ErrorHandler)}
 *       and is used by agent runners.</li>
 *   <li>Event processors can be bridged to a {@link LogRecordListener} for audit logging.</li>
 * </ul>
 * <p>
 * Typical usage pattern:
 * <ol>
 *   <li>Construct or load an {@link MongooseServerConfig}.</li>
 *   <li>Boot the server via one of the {@code bootServer(...)} overloads.</li>
 *   <li>Optionally register additional services, event sources, and event processors programmatically.</li>
 *   <li>Call {@link #init()} and {@link #start()} (when booting from config helpers, these may be invoked for you).</li>
 *   <li>Manage components at runtime and finally {@link #stop()} the server.</li>
 * </ol>
 */
@Log
public class MongooseServer implements MongooseServerController {

    static {
        // Before any Chronicle queue is opened: no usage analytics from Chronicle (see ChronicleAnalytics).
        com.telamin.mongoose.internal.ChronicleAnalytics.disableUnlessConfigured();
    }

    public static final String CONFIG_FILE_PROPERTY = "mongooseServer.config.file";
    private static LogRecordListener logRecordListener = logRecord -> {log.info(logRecord.toString());};
    private final MongooseServerConfig mongooseServerConfig;
    private final ConcurrentHashMap<String, ComposingEventProcessorAgentRunner> composingEventProcessorAgents = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ComposingWorkerServiceAgentRunner> composingServiceAgents = new ConcurrentHashMap<>();
    /**
     * Service agent groups run on a processor group's thread (ThreadConfig.coHostProcessorGroup), by group name. They
     * have no AgentRunner: the processor group starts, drives and closes them.
     */
    private final ConcurrentHashMap<String, ComposingServiceAgent> coHostedServiceAgents = new ConcurrentHashMap<>();
    /** The co-hosted groups handed to their processor group. Guarded by coHostLock. */
    private final ConcurrentHashMap<String, com.telamin.mongoose.control.ControlRequest> attachedCoHosts =
            new ConcurrentHashMap<>();
    private final Object coHostLock = new Object();
    private volatile boolean coHostStartCompleted;
    private final ConcurrentHashMap<String, Service<?>> registeredServices = new ConcurrentHashMap<>();
    private final EventFlowManager flowManager = new EventFlowManager();
    /** Audit capture service — used during processor registration to attach + auto-start. NoOp when capture is off. */
    private com.telamin.mongoose.service.audit.MongooseAuditCaptureService auditCaptureService =
            com.telamin.mongoose.internal.NoOpAuditCaptureService.INSTANCE;
    /** Audit capture config — read for autoStart at processor registration. */
    private com.telamin.mongoose.config.AuditCaptureConfig auditCaptureConfig;
    // Under serviceLock. Never visible to injection, processor joins or the global boot sweep.
    private final Map<String, Service<?>> startingAgents = new java.util.HashMap<>();
    private final Set<Service<?>> registeredAgentServices = ConcurrentHashMap.newKeySet();
    /**
     * mongoose#60: processor names taken, per group, reserved atomically when {@link #addEventProcessor} is called (the
     * group's own map only fills later, on its thread). Accepted registrations are released by the control plane's
     * ReleaseName effect after their lifecycle cleanup, or by terminal cleanup after the group has stopped.
     */
    private final ConcurrentHashMap<ProcessorName, ProcessorRegistration> reservedProcessorNames = new ConcurrentHashMap<>();

    private record ProcessorName(String group, String name) {
    }

    /** Released once the ordered shutdown has finished. */
    private final java.util.concurrent.CountDownLatch stopCompleted = new java.util.concurrent.CountDownLatch(1);
    /** Serialises admission (adds) against shutdown's snapshot: adds read-lock, the stop write-locks once. */
    private final java.util.concurrent.locks.ReentrantReadWriteLock admission = new java.util.concurrent.locks.ReentrantReadWriteLock();
    private final java.util.concurrent.locks.ReentrantLock stopAttempt = new java.util.concurrent.locks.ReentrantLock();
    private volatile Thread auditStopThread;
    private volatile Throwable auditStopFailure;
    /** Design PR 4: service lifecycle is server-owned; registry changes and their broadcasts happen in one order. */
    private final java.util.concurrent.locks.ReentrantLock serviceLock = new java.util.concurrent.locks.ReentrantLock();
    /** Identity claims held only during a retirement's physical stop; guarded by serviceLock with name admission. */
    private final Map<Object, Integer> retirementStops = new java.util.IdentityHashMap<>();
    /** Pending alias withdrawals share the physical instance's final stop; guarded by serviceLock. */
    private final Map<Object, ServiceRetirement> serviceRetirements = new java.util.IdentityHashMap<>();
    /** A handle is scoped to this server, since group generations are local counters. */
    private final Object processorHandleOwner = new Object();
    /** Reply completion runs off agent threads; late synchronous dependents run on their attaching thread. */
    private final java.util.concurrent.ExecutorService replyExecutor = com.telamin.mongoose.control.ControlReplies.newExecutor();
    private final ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> serviceVersions = new ConcurrentHashMap<>();
    /** Removed services remain owned while any processor may still reference them. */
    private final ConcurrentHashMap<Long, RemovedService> removedServices = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong serviceRemovalIds = new java.util.concurrent.atomic.AtomicLong();
    private volatile ShutdownReport lastReport;
    /** Configured pipes — tracked separately from registeredServices because
     *  a pipe is one logical config entry but two service registrations.
     *  Order-preserving so the admin surface lists pipes in declaration order. */
    private final List<PipeRegistration> registeredPipes = Collections.synchronizedList(new ArrayList<>());
    private ErrorHandler errorHandler = m -> log.severe(m.getMessage());
    private final ServiceRegistryNode serviceRegistry = new ServiceRegistryNode();
    /**
     * mongoose#60: the server's lifecycle, NEW → STARTING → STARTED → STOPPING → STOPPED. A stop can land in STARTING
     * (it also cleans up after a failed start); start then fails and the server is never marked STARTED.
     */
    private enum LifecycleState { NEW, STARTING, STARTED, STOPPING, STOPPING_BEFORE_START, STOPPED }

    private final java.util.concurrent.atomic.AtomicReference<LifecycleState> lifecycleState =
            new java.util.concurrent.atomic.AtomicReference<>(LifecycleState.NEW);
    private final LifecycleManager lifecycleManager = new LifecycleManager(this);
    /** Startup and shutdown callbacks may request stop themselves; neither may wait for its own completion. */
    private volatile Thread startupThread;
    private volatile Thread stopThread;

    /**
     * Entry point for starting a MongooseServer instance with default configuration.
     * <p>
     * This method loads server configuration from a file specified by the
     * {@value #CONFIG_FILE_PROPERTY} system property and boots the server using
     * default settings. The server configuration path must be provided via
     * the system property {@code mongooseServer.config.file}.
     *
     * @param args command line arguments (not used)
     * @see #bootServer()
     * @see #CONFIG_FILE_PROPERTY
     */
    public static void main(String[] args) {
        log.info("starting server from MongooseServer.main() with args:" + Arrays.toString(args));
        MongooseServer.bootServer();  
    }
    
    /**
     * Construct a MongooseServer bound to a specific application configuration.
     * <p>
     * The supplied {@link MongooseServerConfig} provides definitions for services, event sources,
     * event processors, sinks, and agent thread settings used during initialization and start.
     *
     * @param mongooseServerConfig application configuration used for thread, service, and event-flow setup
     */
    public MongooseServer(MongooseServerConfig mongooseServerConfig) {
        if (mongooseServerConfig != null) mongooseServerConfig.validateCoHosting();
        refuseRecordingOverARecording(mongooseServerConfig == null ? null : mongooseServerConfig.getReplay());
        flowManager.setReplayConfig(mongooseServerConfig == null ? null : mongooseServerConfig.getReplay());
        this.mongooseServerConfig = mongooseServerConfig;

        // Counters service — register FIRST, before any other service or
        // hot-path component construction. Per design-doc/mongoose-counters-
        // and-performance-monitor.md: hot-path components (publishers, agent
        // loops) receive the counter handles at construction time, not via
        // deferred @ServiceRegistered injection, so the impl must exist by
        // the time any feed / sink / processor wiring happens. Default is
        // the no-op; the Agrona-backed impl is selected via
        // performanceMonitoring.enabled in MongooseServerConfig.
        com.telamin.mongoose.config.PerformanceMonitoringConfig perfCfg =
                mongooseServerConfig == null ? null : mongooseServerConfig.getPerformanceMonitoring();
        com.telamin.mongoose.service.counters.MongooseCountersService counters =
                (perfCfg != null && perfCfg.isEnabled())
                        ? new com.telamin.mongoose.internal.AgronaCountersService(perfCfg.getCounterBufferKb())
                        : com.telamin.mongoose.internal.NoOpCountersService.INSTANCE;
        // Wire the chosen impl into EventFlowManager BEFORE any event source
        // registration happens — registerEventSource allocates the per-feed
        // counter handle at construction, and publishers cache the reference.
        // Doing the bind here keeps every publish-counter callsite monomorphic.
        flowManager.setCountersService(counters);
        registerService(new Service<>(
                counters,
                com.telamin.mongoose.service.counters.MongooseCountersService.class,
                com.telamin.mongoose.service.counters.MongooseCountersService.SERVICE_NAME));

        // Latency histograms — sibling of counters under the same YAML
        // block. Latency capture is meaningful only when the auditor is
        // bound (which is part of performanceMonitoring.enabled), so the
        // flag is gated on enabled=true too. When off, the no-op service
        // is registered so PerformanceMonitorAudit's recordNodeLatency
        // calls inline to nothing.
        com.telamin.mongoose.service.counters.MongooseLatencyService latency =
                (perfCfg != null && perfCfg.isEnabled() && perfCfg.isLatencyHistograms())
                        ? new com.telamin.mongoose.internal.HdrLatencyService()
                        : com.telamin.mongoose.internal.NoOpLatencyService.INSTANCE;
        registerService(new Service<>(
                latency,
                com.telamin.mongoose.service.counters.MongooseLatencyService.class,
                com.telamin.mongoose.service.counters.MongooseLatencyService.SERVICE_NAME));

        // Audit-log capture + introspection services — siblings of
        // counters and latency in the performanceMonitoring YAML block.
        // Phase 1 of the audit-log-viewer plugin installs the Chronicle
        // backend when auditCfg.isEnabled(); otherwise the NoOps stay so
        // downstream consumers (svc-admin-web REST + WS surfaces, admin
        // commands) can depend on the services being present.
        com.telamin.mongoose.config.AuditCaptureConfig auditCfg =
                perfCfg == null ? null : perfCfg.getAuditCapture();
        com.telamin.mongoose.service.audit.MongooseAuditCaptureService auditCapture;
        com.telamin.mongoose.service.audit.MongooseAuditIntrospectionService auditIntrospection;
        if (auditCfg != null && auditCfg.isEnabled()) {
            com.telamin.mongoose.internal.ChronicleAuditCaptureService chronicle =
                    new com.telamin.mongoose.internal.ChronicleAuditCaptureService(auditCfg, counters);
            auditCapture = chronicle;
            // design "Audit capture": start and stop become requests to the processor's group
            chronicle.routeThrough(captureRouter());
            auditIntrospection = new com.telamin.mongoose.internal.DirAuditIntrospectionService(auditCfg, chronicle);
        } else {
            auditCapture = com.telamin.mongoose.internal.NoOpAuditCaptureService.INSTANCE;
            auditIntrospection = com.telamin.mongoose.internal.NoOpAuditIntrospectionService.INSTANCE;
        }
        registerService(new Service<>(
                auditCapture,
                com.telamin.mongoose.service.audit.MongooseAuditCaptureService.class,
                com.telamin.mongoose.service.audit.MongooseAuditCaptureService.SERVICE_NAME));
        registerService(new Service<>(
                auditIntrospection,
                com.telamin.mongoose.service.audit.MongooseAuditIntrospectionService.class,
                com.telamin.mongoose.service.audit.MongooseAuditIntrospectionService.SERVICE_NAME));
        this.auditCaptureService = auditCapture;
        this.auditCaptureConfig = auditCfg;

        // Health service — sibling to counters. Verdict (UP/DEGRADED/DOWN/
        // UNKNOWN) per service that the admin UI badges + /api/health
        // surface. Phase 4.5a: skeleton (registration, silencing,
        // aggregation, error sinks). Phase 4.5b adds built-in checks +
        // counter-snapshot ring. Registered now so consumers can rely on
        // it being present even with the skeleton in place.
        com.telamin.mongoose.service.health.MongooseHealthService health =
                new com.telamin.mongoose.internal.DefaultMongooseHealth(counters);
        flowManager.setHealthService(health);
        registerService(new Service<>(
                health,
                com.telamin.mongoose.service.health.MongooseHealthService.class,
                com.telamin.mongoose.service.health.MongooseHealthService.SERVICE_NAME));

        // docs/design/feed-delivery.md: a processor whose state is durable only later holds its feeds' acknowledgements
        registerService(new Service<>(
                (com.telamin.mongoose.service.delivery.ProcessingCheckpointService) flowManager::processingCheckpoint,
                com.telamin.mongoose.service.delivery.ProcessingCheckpointService.class,
                com.telamin.mongoose.service.delivery.ProcessingCheckpointService.SERVICE_NAME));

        // docs/design/feed-delivery.md 5a: the source position of the event being handled, for consumer-side offsets
        registerService(new Service<>(com.telamin.mongoose.service.delivery.DeliveryContext.INSTANCE,
                com.telamin.mongoose.service.delivery.DeliveryContext.class,
                com.telamin.mongoose.service.delivery.DeliveryContext.SERVICE_NAME));

        // Self-register the introspection service so consumers can pick it up
        // via @ServiceRegistered regardless of how the server is constructed
        // (programmatic or YAML-driven). The impl reads the composing-agent
        // maps and flow manager by reference, so every call sees current state.
        com.telamin.mongoose.service.introspection.MongooseIntrospectionService introspection =
                new com.telamin.mongoose.internal.DefaultMongooseIntrospection(
                        composingEventProcessorAgents, composingServiceAgents, flowManager, coHostedServiceAgents);
        registerService(new Service<>(
                introspection,
                com.telamin.mongoose.service.introspection.MongooseIntrospectionService.class,
                com.telamin.mongoose.service.introspection.MongooseIntrospectionService.SERVICE_NAME));
    }

    /**
     * Boots a MongooseServer instance by loading configuration from the provided reader.
     * The configuration is parsed and converted into an {@code MongooseServerConfig} instance, which is used
     * for initializing the server along with the specified log record listener.
     *
     * @param reader            A {@code Reader} instance used to read the configuration input.
     * @param logRecordListener A {@code LogRecordListener} instance for handling log messages during server operations.
     * @return A new instance of {@code MongooseServer} configured with the supplied {@code MongooseServerConfig} and log record listener.
     */
    public static MongooseServer bootServer(Reader reader, LogRecordListener logRecordListener) {
        log.info("booting server loading config from reader");
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setTagInspector(tag -> true);
        Yaml yaml = new Yaml(loaderOptions);
        MongooseServerConfig mongooseServerConfig = yaml.loadAs(reader, MongooseServerConfig.class);
        log.info("successfully loaded config from reader");

        return bootServer(mongooseServerConfig, logRecordListener);
    }

    /**
     * Boots a MongooseServer instance using configuration from the provided reader and default log record listener.
     * <p>
     * This is a convenience method that delegates to {@link #bootServer(Reader, LogRecordListener)} using the default
     * log record listener. The configuration data is read from the supplied reader and parsed as YAML to create
     * an {@link MongooseServerConfig} instance.
     *
     * @param reader A {@code Reader} instance containing YAML-formatted server configuration
     * @return A new {@code MongooseServer} instance configured from the reader's contents
     * @see #bootServer(Reader, LogRecordListener)
     */
    public static MongooseServer bootServer(Reader reader) {
        return bootServer(reader, logRecordListener);
    }

    /**
     * Boots a MongooseServer instance using a configuration file specified by a system property
     * and a log record listener. The configuration file path must be specified using the system property
     * {@value #CONFIG_FILE_PROPERTY} ({@code mongooseServer.config.file}). The configuration file
     * should contain YAML-formatted server configuration that will be parsed into an {@link MongooseServerConfig}
     * instance.
     *
     * @param logRecordListener A {@code LogRecordListener} instance for handling log messages during server operations.
     * @return A new instance of {@code MongooseServer} configured with the loaded configuration and supplied log record listener.
     * @throws NullPointerException if the configuration file name is not specified in the system property.
     * @throws IOException          if an error occurs while reading the configuration file.
     */
    @SneakyThrows
    public static MongooseServer bootServer(LogRecordListener logRecordListener) {
        String configFileName = System.getProperty(CONFIG_FILE_PROPERTY);
        Objects.requireNonNull(configFileName, "fluxtion config file must be specified by system property: " + CONFIG_FILE_PROPERTY);
        File configFile = new File(configFileName);
        log.info("booting fluxtion server with config file:" + configFile + " specified by system property:" + CONFIG_FILE_PROPERTY);
        try (FileReader reader = new FileReader(configFileName)) {
            return bootServer(reader, logRecordListener);
        }
    }

    /**
     * Boots a MongooseServer instance using the default log record listener and configuration
     * from a file specified by the {@value #CONFIG_FILE_PROPERTY} system property.
     * <p>
     * This is a convenience method that delegates to {@link #bootServer(LogRecordListener)}
     * using the default log record listener. The configuration file path must be specified
     * using the system property {@code mongooseServer.config.file}.
     *
     * @return A new {@code MongooseServer} instance configured from the specified config file
     * @throws NullPointerException if the configuration file name is not specified in the system property
     * @throws IOException          if an error occurs while reading the configuration file
     * @see #bootServer(LogRecordListener)
     * @see #CONFIG_FILE_PROPERTY
     */
    @SneakyThrows
    public static MongooseServer bootServer() {
        return bootServer(logRecordListener);
    }

    /**
     * Boots a MongooseServer instance using the provided application configuration and log record listener.
     * The server is initialized based on the configuration data, and the log record listener
     * is used to handle log messages during its operation.
     *
     * @param mongooseServerConfig An {@code MongooseServerConfig} instance containing the server configuration.
     * @param logRecordListener    A {@code LogRecordListener} instance for handling log messages.
     * @return A new {@code MongooseServer} instance configured with the given {@code MongooseServerConfig} and {@code LogRecordListener}.
     */
    public static MongooseServer bootServer(MongooseServerConfig mongooseServerConfig, LogRecordListener logRecordListener) {
        MongooseServer.logRecordListener = logRecordListener;
        log.info("booting fluxtion server");
        log.fine("config:" + mongooseServerConfig);
        return ServerConfigurator.bootFromConfig(mongooseServerConfig, logRecordListener);
    }
    
    /**
     * Boots a MongooseServer instance using the provided application configuration and default log record listener.
     * <p>
     * This is a convenience method that delegates to {@link #bootServer(MongooseServerConfig, LogRecordListener)}
     * using the default log record listener. The server is initialized based on the configuration data
     * and prepared for starting.
     *
     * @param mongooseServerConfig An {@code MongooseServerConfig} instance containing the server configuration
     * @return A new {@code MongooseServer} instance configured with the given {@code MongooseServerConfig}
     * and default {@code LogRecordListener}
     * @see #bootServer(MongooseServerConfig, LogRecordListener)
     */
    public static MongooseServer bootServer(MongooseServerConfig mongooseServerConfig) {
        return bootServer(mongooseServerConfig, logRecordListener);
    }

    /**
     * Set the default error handler used by agent runners and internal components.
     * <p>
     * The handler receives uncaught exceptions or error signals raised by agent threads.
     *
     * @param errorHandler handler to delegate errors to; must not be {@code null}
     */
    public void setDefaultErrorHandler(ErrorHandler errorHandler) {
        this.errorHandler = errorHandler;
    }

    /**
     * Whether a processor whose {@code start()} throws while its group starts fails that start, and so the server's
     * boot (review of #66). True until the server has started, unless
     * {@link MongooseServerConfig#isIsolateProcessorStartFailuresAtBoot()} opts into isolating it; false once started,
     * when a processor that fails to start is always isolated (reported and dropped).
     */
    public boolean failsBootOnProcessorStartFailure() {
        LifecycleState state = lifecycleState.get();
        boolean booting = state == LifecycleState.NEW || state == LifecycleState.STARTING;
        return booting && (mongooseServerConfig == null || !mongooseServerConfig.isIsolateProcessorStartFailuresAtBoot());
    }

    /**
     * A processor group dropped {@code processorName} after its {@code start()} failed (mongoose#57). Called on the
     * group's thread, once the group has released what it holds for the processor; this releases what the server bound
     * to it by name ({@link #releaseProcessorBindings}). The control plane retains the name reservation until its
     * subsequent ReleaseName effect, so a callback cannot admit a replacement during Release.
     */
    public void processorDropped(String groupName, String processorName, DataFlow eventProcessor, ProcessorRegistration registration) {
        log.info("processor '" + processorName + "' dropped from group '" + groupName + "' after a failed start");
        releaseProcessorBindings(groupName, processorName, eventProcessor);
    }

    /**
     * A processor group stopped {@code processorName} ({@link #stopProcessor}, mongoose#71). Called on the group's
     * thread, once the group has stopped the processor and released what it holds for it; this releases what the server
     * bound to it: the audit capture forgets the instance and a capture still recording is ended.
     * <p>
     * It does not free a processor-name reservation (mongoose#60): the accepted stop request frees its own registration
     * when consumed on the group's thread. Freeing by name here could free a newer registration under that name.
     */
    public void processorStopped(String groupName, String processorName, DataFlow eventProcessor) {
        log.info("processor '" + processorName + "' stopped in group '" + groupName + "'");
        // the audit capture forgets the torn-down instance first (mongoose#46), so nothing is installed on it again and
        // an audit.start for it is refused; then a capture still recording is ended and its queue closed without
        // touching the instance (mongoose#71), rather than left open for a processor that has gone
        // routed capture (design "Audit capture"): the group's control processor already uninstalled the capture and
        // handed it to the closer as part of the stop; the service only forgets the instance (and, unrouted, stops)
        auditCaptureService.processorStopped(groupName, processorName, eventProcessor);
        if (!(auditCaptureService instanceof com.telamin.mongoose.service.audit.AuditCaptureResources)) {
            // a capture service no group routes: stopped here, as before (review of PR 5, finding 5)
            auditCaptureService.stop(processorName);
        }
    }

    /**
     * Release what the server bound to a processor that left its group, stopped or dropped: its audit-capture binding.
     * Anything else the server binds per processor is to be released here too, so both paths release it.
     */
    private void releaseProcessorBindings(String groupName, String processorName, DataFlow eventProcessor) {
        auditCaptureService.detach(groupName, processorName, eventProcessor);
    }

    /**
     * Register a factory to produce event-to-callback mapping strategies for a given callback type.
     * <p>
     * This allows customization of how events are mapped to processor invocation strategies,
     * e.g., per subscription type or routing policy.
     *
     * @param eventMapper supplier that creates an {@link EventToInvokeStrategy}
     * @param type        callback type this mapper applies to
     */
    public void registerEventMapperFactory(Supplier<EventToInvokeStrategy> eventMapper, CallBackType type) {
        log.info("registerEventMapperFactory:" + eventMapper);
        flowManager.registerEventMapperFactory(eventMapper, type);
    }

    /**
     * Register an event feed service with optional data mapping.
     * <p>
     * This is a convenience method that:
     * <ol>
     *   <li>Injects registered services into the data mapper function (if any)</li>
     *   <li>Registers the feed service with the server</li>
     * </ol>
     *
     * @param services   the event feed service to register
     * @param dataMapper optional function to transform event data (may be null)
     */
    public void registerEventFeed(Service<?> services, Function<?, ?> dataMapper) {
        ServiceInjector.inject(dataMapper, registeredServices.values());
        registerService(services);
    }

    /**
     * Register an agent-hosted event feed service with optional data mapping.
     * <p>
     * This is a convenience method that:
     * <ol>
     *   <li>Injects registered services into the data mapper function (if any)</li>
     *   <li>Registers the feed as a worker service with its own agent thread</li>
     * </ol>
     *
     * @param services   the event feed service to register as an agent-hosted worker
     * @param dataMapper optional function to transform event data (may be null)
     */
    public void registerEventFeedWorker(ServiceAgent<?> services, Function<?, ?> dataMapper) {
        ServiceInjector.inject(dataMapper, registeredServices.values());
        registerWorkerService(services);
    }

    /**
     * Set the overload policy of the feed named {@code feedName} (telaminai/mongoose#79): what its publisher does when a
     * subscriber's queue is full, with overrides per subscriber group. Applied when the feed registers, or at once if it
     * already has. Config-driven boot calls this for every configured feed and pipe.
     */
    public void setFeedOverload(String feedName, com.telamin.mongoose.dispatch.FeedOverloadSettings settings) {
        flowManager.setFeedOverload(feedName, settings);
    }

    /**
     * Register a named event source (feed) with the server.
     * <p>
     * The source will be made available to the event flow manager for routing to
     * interested processors and services. This is a convenience method that delegates
     * to {@link #registerEventSource(String, EventSource, Function)} with a null data
     * mapper.
     *
     * @param <T>         The type of events published by the source
     * @param sourceName  The unique name that identifies this event source within the server
     * @param eventSource The event source instance to register
     * @see #registerEventSource(String, EventSource, Function)
     * @see EventSource
     */
    @Override
    public <T> void registerEventSource(String sourceName, EventSource<T> eventSource) {
        registerEventSource(sourceName, eventSource, null);
    }

    /**
     * Register a named event source (feed) with optional data transformation.
     * <p>
     * This method:
     * <ol>
     *   <li>Creates a service wrapper around the event source</li>
     *   <li>Injects registered services into the data mapper if provided</li>
     *   <li>Registers the service with the server</li>
     * </ol>
     * <p>
     * The event source becomes available to the event flow manager for routing
     * events to interested processors and services. Events can optionally be
     * transformed by the data mapper before delivery.
     * <p>
     * Example usage:
     * <pre>{@code
     * // Register price feed that transforms raw ticks to normalized format
     * server.registerEventSource(
     *     "prices",
     *     new MarketDataFeed(),
     *     tick -> new NormalizedPrice(tick)
     * );
     * }</pre>
     *
     * @param <T>         event type published by the source
     * @param sourceName  unique name for the event source
     * @param eventSource source instance that will publish events
     * @param dataMapper  optional function to transform events before delivery (may be null)
     * @see EventSource
     * @see #registerEventSource(String, EventSource)
     */
    public <T> void registerEventSource(String sourceName, EventSource<T> eventSource, Function<T, ?> dataMapper) {
        log.info("registerEventSource name:" + sourceName + " eventSource:" + eventSource);
        Service<?> service = new Service<>(eventSource, sourceName);
        ServiceInjector.inject(dataMapper, registeredServices.values());
        registerService(service);
    }


    /**
     * Register an event sink service with optional data mapping.
     * <p>
     * This method:
     * <ol>
     *   <li>Injects registered services into the data mapper function (if provided)</li>
     *   <li>Registers the sink service with the server</li>
     * </ol>
     * <p>
     * Event sinks are typically services that consume processed events from event processors
     * or other services.
     *
     * @param services   the event sink service to register
     * @param dataMapper optional function to transform event data (may be null)
     * @see Service
     * @see #registerEventSinkWorker(ServiceAgent, Function)
     */
    public void registerEventSink(Service<?> services, Function<?, ?> dataMapper) {
        ServiceInjector.inject(dataMapper, registeredServices.values());
        registerService(services);
    }

    /**
     * Register an agent-hosted event sink service with optional data mapping.
     * <p>
     * This method:
     * <ol>
     *   <li>Injects registered services into the data mapper function (if provided)</li>
     *   <li>Registers the sink as a worker service with its own agent thread</li>
     * </ol>
     * <p>
     * Agent-hosted event sinks run on dedicated agent threads and are suitable for
     * scenarios requiring isolated processing or specific threading models.
     *
     * @param services   the event sink service to register as an agent-hosted worker
     * @param dataMapper optional function to transform event data (may be null)
     * @see ServiceAgent
     * @see #registerEventSink(Service, Function)
     */
    public void registerEventSinkWorker(ServiceAgent<?> services, Function<?, ?> dataMapper) {
        ServiceInjector.inject(dataMapper, registeredServices.values());
        registerWorkerService(services);
    }

    /** Single-service variant required by {@link MongooseServerController}: as {@link #registerService(Service[])}. */
    @Override
    public void registerService(Service<?> service) {
        registerService(new Service<?>[] { service });
    }

    /**
     * Register one or more services with the server, each in turn: reserve its name, inject (other services into it, and
     * it into existing services), connect it to the flow manager if it takes part in event flow, then publish a
     * versioned registration to every processor group. Off an agent thread, wait up to
     * {@link MongooseServerConfig#getControlWaitMillis()} for every group to apply it; on an agent thread, or for a group
     * that has not started, return without waiting. A group whose mailbox is full misses the registration, reported
     * through {@code ErrorReporting}.
     *
     * @param services services to register
     * @throws com.telamin.mongoose.exception.ServiceRegistrationException if a service name is already in use
     * @throws IllegalStateException if the server is stopping
     */
    public void registerService(Service<?>... services) {
        for (Service<?> service : services) publishService(service, false);
    }

    private void publishService(Service<?> service, boolean managed) {
        ServiceBroadcast sent;
        java.util.concurrent.locks.Lock read = admitServiceChange();
        if (read == null) {
            if (managed && bootFeeds.remove(service.serviceName()) != null) {
                // Shutdown overtook the first turn. Keep draining the bound feed
                // without exposing a new dependency during teardown.
                releaseReservation(service);
                return;
            }
            throw new IllegalStateException("server is stopping: service '" + service.serviceName() + "' was not registered");
        }
        try {
            // design PR 4, as reviewed: the service lock covers only bookkeeping and non-blocking sends; injection
            // and every other callback into user code runs outside it
            serviceLock.lock();
            try {
                if (managed) {
                    String name = service.serviceName();
                    if (startingAgents.get(name) != service) throw new IllegalStateException("lost reservation: " + name);
                    startingAgents.remove(name);
                    registeredAgentServices.add(service);
                    registeredServices.put(name, service);
                } else {
                    reserveServiceName(service);
                }
            } finally {
                serviceLock.unlock();
            }
            prepareService(service, !managed);
            serviceLock.lock();     // registry state and broadcast publication in one order
            try {
                // removed meanwhile: its deregistration was published, so publishing this would resurrect it
                sent = registeredServices.get(service.serviceName()) == service ? sendBroadcast(service, true) : new ServiceBroadcast(Map.of(), List.of());
            } finally {
                serviceLock.unlock();
            }
        } finally {
            read.unlock();
        }
        awaitBroadcast(service, true, sent);   // never under a lock
    }

    /**
     * Admission for a service change, as for an add (design "Bounded shutdown"): the read lock, taken without waiting on
     * an agent thread. @return the held lock, or null when the server is stopping (the stop owns the services then)
     */
    private java.util.concurrent.locks.Lock admitServiceChange() {
        java.util.concurrent.locks.Lock read = admission.readLock();
        boolean locked = isServerAgentThread(Thread.currentThread()) ? read.tryLock() : lockUninterruptibly(read);
        if (!locked) return null;
        if (isStopRequested()) {
            read.unlock();
            return null;
        }
        return read;
    }

    private void reserveServiceName(Service<?> service) {
        StagedInput.checkOrdinaryRegistration(service.instance());
        String serviceName = service.serviceName();
        if (service.instance() instanceof EventSource<?> && flowManager.conflictsWithManagedFeed(serviceName, service.instance(), false)) {
            throw new IllegalStateException("managed feed remains bound until restart: " + serviceName);
        }
        if (retirementStops.containsKey(service.instance())
                || startingAgents.values().stream().anyMatch(s -> s.instance() == service.instance())) {
            throw new com.telamin.mongoose.exception.ServiceRegistrationException(
                    "cannot register service instance while its retirement stop is running:" + serviceName);
        }
        log.info("registerService:" + service);
        // mongoose#60: reserve the name atomically, so of two concurrent registrations exactly one wins
        if (startingAgents.containsKey(serviceName) || registeredServices.putIfAbsent(serviceName, service) != null) {
            throw new com.telamin.mongoose.exception.ServiceRegistrationException("cannot register service name is already assigned:" + serviceName);
        }
    }

    /** Inject and instrument a service whose name is reserved: user callbacks, so never under the service lock. */
    private void prepareService(Service<?> service, boolean connect) {
        {
            String serviceName = service.serviceName();
            Object instance = service.instance();
            //TODO set service name if not an EventFlow service
            if (connect && instance instanceof EventFlowService) {
                ((EventFlowService) instance).setEventFlowManager(flowManager, serviceName);
            }
            // Dependency injection: inject other registered services into this instance
            ServiceInjector.inject(instance, registeredServices.values());
            // Also inject the newly registered service into existing services (single-target injection)
            for (Service<?> existing : registeredServices.values()) {
                Object existingInstance = existing.instance();
                if (existingInstance != instance) {
                    ServiceInjector.inject(existingInstance, Collections.singleton(service));
                }
            }
            // Phase 4.5b: auto-allocate the standard per-service counters and
            // register the built-in "up" check. Guarded against bootstrap
            // order — counters + health get registered first, but this
            // method also runs for them; skip self-registration cycles.
            try {
                ensureServiceCountersAndHealth(serviceName, instance);
            } catch (RuntimeException unavailable) {
                log.log(java.util.logging.Level.WARNING, "service health unavailable: " + serviceName, unavailable);
            }
            // Dynamic-service broadcast (sent by the caller, under the lock): notify every already-running processor
            // group so processor-internal nodes carrying @ServiceRegistered receive the new service via their own agent
            // thread. No-op for the boot path because no agents are running yet — those groups pick up
            // registeredServices at processor-join time via ComposingEventProcessorAgent.checkForAdded.
        }
    }

    /**
     * Queue a service (de)registration for every processor group. All or report (review of #67): every group is
     * attempted, so one stalled group does not keep the others from the service; a group whose control queue cannot
     * take it (its thread is not draining, see {@code ComposingEventProcessorAgent.enqueue}) is skipped, and the groups
     * skipped are reported together, once, through {@code ErrorReporting}. The registry is left as the call made it -
     * the service registered (or removed) - because it is the source of truth: a processor that joins any group later
     * is given the registry's services, and the injection into other services already done cannot be undone.
     */
    /** Publish a service transition to every processor group, with its version; called under the service lock. */
    private ServiceBroadcast sendBroadcast(Service<?> service, boolean register) {
        long version = serviceVersions.computeIfAbsent(service.serviceName(), n -> new java.util.concurrent.atomic.AtomicLong())
                .incrementAndGet();
        List<String> missed = new ArrayList<>();
        Map<String, com.telamin.mongoose.control.ControlRequest> sent = new java.util.LinkedHashMap<>();
        composingEventProcessorAgents.forEach((groupName, runner) -> {
            try {
                // never waits: a full mailbox is a group that missed it, reported below, not a wait under the lock
                sent.put(groupName, runner.group().tryBroadcastService(service, register, version));
            } catch (IllegalStateException notQueued) {
                missed.add(groupName);
                // Keep a refusal in the result set: omission must never look like confirmed withdrawal.
                var refused = new com.telamin.mongoose.control.ControlRequest(
                        com.telamin.mongoose.control.ControlRequest.Kind.BROADCAST, "missed service broadcast", null, null);
                runner.group().control().markReplies(refused);   // marked like the group's own replies (review R3)
                refused.cancel("group could not accept service broadcast: " + notQueued.getMessage());
                sent.put(groupName, refused);
                log.fine("group " + groupName + " not told of service " + service.serviceName() + ": " + notQueued);
            }
        });
        return new ServiceBroadcast(sent, List.copyOf(missed));
    }

    private record ServiceBroadcast(Map<String, com.telamin.mongoose.control.ControlRequest> requests,
                                    List<String> missed) { }

    /**
     * Await every group's reply to a broadcast under one deadline, where waiting is safe; never under the lock.
     *
     * @return true when every group confirmed it
     */
    private boolean awaitBroadcast(Service<?> service, boolean register, ServiceBroadcast broadcast) {
        // Called after releasing the publication/admission locks: reporting invokes a configurable user handler.
        if (!broadcast.missed().isEmpty()) {
            com.telamin.mongoose.service.error.ErrorReporting.report("MongooseServer",
                    "service '" + service.serviceName() + "' is " + (register ? "registered" : "removed")
                            + ", but processor group(s) " + broadcast.missed() + " could not be told (control queue full, group not"
                            + " draining): their running processors were not " + (register ? "given" : "relieved of")
                            + " it", null, com.telamin.mongoose.service.error.ErrorEvent.Severity.ERROR);
        }
        Map<String, com.telamin.mongoose.control.ControlRequest> sent = broadcast.requests();
        // design PR 3: sent to every group first, then awaited together under one deadline, where waiting is safe
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(controlWaitMillis());
        boolean all = true;
        for (var entry : sent.entrySet()) {
            String groupName = entry.getKey();
            if (entry.getValue().reply().isDone()) {
                if (!entry.getValue().reply().join().applied()) all = false;
                continue;
            }
            if (!safeToWait(groupName)) {
                all = false;
                continue;
            }
            long left = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            com.telamin.mongoose.control.ControlReply reply = left <= 0 ? null
                    : com.telamin.mongoose.control.ControlReplies.await(entry.getValue(), left);
            if (reply == null) {
                all = false;
                log.warning("group " + groupName + " did not confirm service " + service.serviceName()
                        + (register ? " registered" : " removed") + " within the deadline; it still applies");
            } else if (!reply.applied()) {
                all = false;
            }
        }
        return all;
    }

    private long controlWaitMillis() {
        return mongooseServerConfig == null ? MongooseServerConfig.DEFAULT_CONTROL_WAIT_MILLIS
                : mongooseServerConfig.getControlWaitMillis();
    }


    /**
     * Deregister a previously registered service.
     * <p>
     * Removes the service from the global registry and broadcasts {@code @ServiceDeregistered} to every running
     * processor group, so processor-internal nodes (SubscriptionManagerNode, SinkPublisher, custom nodes) can unbind.
     * Off an agent thread it waits up to {@link MongooseServerConfig#getControlWaitMillis()} for every group to confirm.
     * Only once every group has confirmed the withdrawal is {@code stop()} called and the {@code service.{name}.up}
     * gauge flipped to 0, at once or, for replies that come later, on a reply thread. If any group does not confirm
     * (it missed the broadcast, or a handler failed), the service is not stopped: the server keeps it, and
     * {@link #shutdown()} stops it after every processor group has closed.
     * <p>
     * Ignored, and logged, while the server is stopping: the stop stops the service itself.
     * <p>
     * Distinct from {@link #stopService(String)}: stopService is the
     * lifecycle-pause callback (service can be restarted, stays in the
     * registry), removeService is the destructive deregistration.
     * <p>
     * No-op if {@code serviceName} isn't registered.
     */
    public void removeService(String serviceName) {
        removeService(serviceName, null);
    }

    private void removeService(String serviceName, Service<?> expected) {
        log.info("removeService:" + serviceName);
        Service<?> removed;
        RemovedService retirement;
        ServiceBroadcast sent;
        java.util.concurrent.locks.Lock read = admitServiceChange();
        if (read == null) {
            // the stop stops every registered service once; removing it here too would stop it twice, concurrently
            log.info("removeService:" + serviceName + " ignored: the server is stopping and stops it");
            return;
        }
        try {
            serviceLock.lock();     // design PR 4: registry mutation and broadcast publication in one order
            try {
                if (expected != null && registeredServices.get(serviceName) != expected) return;
                var current = registeredServices.get(serviceName);
                if (expected == null && current != null && current.instance() instanceof EventSource<?>
                        && (current.instance() instanceof com.telamin.mongoose.service.DrainingEventSource
                            && registeredAgentServices.contains(current) || coHostedServiceAgents.values().stream()
                            .flatMap(group -> group.hostedServices().stream()).anyMatch(service -> service == current))) {
                    // Registry withdrawal alone cannot take a delegate out of its owner's duty cycle.
                    throw new IllegalStateException("cannot remove an agent-hosted feed while its group owns it: " + serviceName);
                }
                removed = registeredServices.remove(serviceName);
                if (removed == null) return;
                if (expected != null) registeredAgentServices.remove(removed);
                long removalId = serviceRemovalIds.incrementAndGet();
                ServiceRetirement owner = serviceRetirements.computeIfAbsent(removed.instance(),
                        instance -> new ServiceRetirement(removed));
                if (expected != null && removed.instance() instanceof com.telamin.mongoose.service.LifeCycleEventSource
                        && flowManager.knowsEventSource(removed.instance())) {
                    owner.detachedFeed = true;
                }
                retirement = new RemovedService(removalId, removed, owner);
                owner.aliases.add(retirement);
                removedServices.put(removalId, retirement);
                sent = sendBroadcast(removed, false);
            } finally {
                serviceLock.unlock();
            }
        } finally {
            read.unlock();
        }
        // A failed or rejected withdrawal retains ownership until shutdown has stopped all processors.
        // A pending successful withdrawal may release the service sooner, on an ordinary thread.
        if (awaitBroadcast(removed, false, sent)) {
            retirement.withdrawalConfirmed();
            return;
        }
        java.util.concurrent.CompletableFuture<?>[] replies = sent.requests().values().stream()
                .map(com.telamin.mongoose.control.ControlRequest::reply).toArray(java.util.concurrent.CompletableFuture[]::new);
        java.util.concurrent.CompletableFuture.allOf(replies).whenComplete((done, failed) -> {
            if (failed == null && sent.requests().values().stream().allMatch(r -> r.reply().join().applied())) {
                com.telamin.mongoose.control.ControlReplies.executeSafely(replyExecutor, retirement::withdrawalConfirmed);
            } else {
                log.warning("service '" + serviceName + "' remains owned until shutdown: withdrawal was not confirmed");
            }
        });
    }

    /**
     * Internal startup-cancellation hook, used after shutdown has fenced service admission. Stop this exact wrapper:
     * a removed incarnation is governed by its retirement ledger, and a replacement never inherits its callback.
     */
    public void stopStartupService(Service<?> service) {
        if (registeredServices.get(service.serviceName()) == service) {
            service.stop();
            return;
        }
        for (RemovedService removed : removedServices.values()) {
            if (removed.service == service) {
                removed.stop();
                return;
            }
        }
        // No live or retired owner remains: its removal already completed the stop.
    }

    /**
     * Internal post-fence cleanup ownership. A start that returned after removal/cancellation may have reacquired
     * resources. Retain that exact incarnation for one final stop even when its earlier retirement completed.
     */
    public Map<String, Service<?>> includeFinalStartupCleanup(Map<String, Service<?>> services, Service<?> owner) {
        if (services.values().stream().anyMatch(live -> live.instance() == owner.instance())) return services;
        Map<String, Service<?>> out = new java.util.LinkedHashMap<>(services);
        RemovedService retired = null;
        for (var entry : services.entrySet()) {
            if (entry.getValue().instance() instanceof RemovedService removed && removed.service.instance() == owner.instance()) {
                retired = removed;
                out.remove(entry.getKey());
            }
        }
        RemovedService retirement = retired;
        var finalCleanup = new com.telamin.fluxtion.runtime.lifecycle.Lifecycle() {
            public void init() { }
            public void start() { }
            public void tearDown() { }
            public void stop() {
                if (retirement == null) owner.stop();
                else retirement.stopAfterStartup();
            }
        };
        String name = "startup-final:" + owner.serviceName();
        while (out.containsKey(name)) name = "startup-final:" + name;
        out.put(name, new Service<>(finalCleanup, com.telamin.fluxtion.runtime.lifecycle.Lifecycle.class, name));
        return out;
    }

    /** Shutdown includes removed resources, including a stop callback already in progress. */
    private Map<String, Service<?>> shutdownServices() {
        return shutdownServices(true);
    }

    private Map<String, Service<?>> shutdownServices(boolean includeRegistered) {
        Map<String, Service<?>> services = new java.util.LinkedHashMap<>();
        if (includeRegistered) {
            Set<Object> physical = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            registeredServices.forEach((name, service) -> {
                if (physical.add(service.instance())) services.put(name, service);
            });
        }
        for (RemovedService removed : removedServices.values()) {
            // The lifecycle manager tracks stops by name; each removed incarnation needs its own identity.
            String name = "removed[" + removed.id + "]:" + removed.service.serviceName();
            while (services.containsKey(name)) name = "removed:" + name;
            services.put(name, new Service<>(removed, com.telamin.fluxtion.runtime.lifecycle.Lifecycle.class, name));
        }
        return services;
    }

    private final class RemovedService implements com.telamin.fluxtion.runtime.lifecycle.Lifecycle {
        private final long id;
        private final Service<?> service;
        private final ServiceRetirement owner;
        /** Guarded by serviceLock; a live alias can supersede only a confirmed withdrawal. */
        private boolean confirmed;
        private volatile boolean stopped;

        private RemovedService(long id, Service<?> service, ServiceRetirement owner) {
            this.id = id;
            this.service = service;
            this.owner = owner;
        }

        @Override public void init() { }
        @Override public void start() { }
        @Override public void tearDown() { }

        private void withdrawalConfirmed() { owner.stop(this, false, false); }

        /** A separate final attempt: interrupted startup may acquire resources after its earlier stop. */
        private void stopAfterStartup() { owner.stop(this, true, true); }

        /** Called by shutdown only after the processor/service groups have released their references. */
        @Override public void stop() { owner.stop(this, true, false); }
    }

    /** One callback owner across all names of the same physical service, including delayed withdrawals. */
    private final class ServiceRetirement {
        private final Service<?> service;
        /** Membership and alias confirmation are guarded by serviceLock, including admission of another removal. */
        private final Set<RemovedService> aliases = new java.util.LinkedHashSet<>();
        private boolean stopped;
        private Throwable stopFailure;
        private volatile boolean detachedFeed;

        private ServiceRetirement(Service<?> service) { this.service = service; }

        // The shared monitor lets every shutdown alias wait for the SAME running callback. No user callback runs
        // under serviceLock, and no path obtains this monitor while holding serviceLock.
        private synchronized void stop(RemovedService request, boolean shutdown, boolean afterStartup) {
            if (afterStartup) {
                stopped = false;
                stopFailure = null;
                request.stopped = false;
            }
            if (request.stopped || stopped) return;
            if (stopFailure != null) throw new IllegalStateException("removed service stop previously failed", stopFailure);
            List<String> retiredNames = new ArrayList<>();
            boolean live;
            serviceLock.lock();
            try {
                request.confirmed = true;
                live = registeredServices.values().stream()
                        .anyMatch(binding -> binding.instance() == service.instance());
                if (live) {
                    // The registry owns this instance again. Preserve any other unconfirmed withdrawal: that alias
                    // can still be held after the live name is subsequently removed.
                    for (var iterator = aliases.iterator(); iterator.hasNext();) {
                        RemovedService alias = iterator.next();
                        if (shutdown || alias.confirmed) {
                            alias.stopped = true;
                            removedServices.remove(alias.id, alias);
                            retiredNames.add(alias.service.serviceName());
                            iterator.remove();
                        }
                    }
                    if (aliases.isEmpty()) serviceRetirements.remove(service.instance(), this);
                } else {
                    if (!shutdown && aliases.stream().anyMatch(alias -> !alias.confirmed)) return;
                    retirementStops.merge(service.instance(), 1, Integer::sum);
                }
            } finally {
                serviceLock.unlock();
            }
            if (live) {
                // The physical instance remains live under another name; the removed names are down. As with
                // final-stop metrics below, call counter implementations outside the registry lock and avoid
                // marking an already visible replacement down.
                for (String name : retiredNames) {
                    if (!registeredServices.containsKey(name)) flipServiceUp(name, 0);
                }
                return;
            }
            try {
                // The flow manager owns the final stop and teardown for live registered feeds,
                // including those withdrawn from injection after an agent failure.
                if (!detachedFeed) service.stop();
                stopped = true;
            } catch (Throwable failure) {
                stopFailure = failure;
                throw failure;
            } finally {
                serviceLock.lock();
                try {
                    if (stopped) {
                        for (RemovedService alias : aliases) {
                            alias.stopped = true;
                            removedServices.remove(alias.id, alias);
                        }
                        serviceRetirements.remove(service.instance(), this);
                    }
                    retirementStops.computeIfPresent(service.instance(), (instance, count) -> count == 1 ? null : count - 1);
                } finally {
                    serviceLock.unlock();
                }
            }
            // An old incarnation's deferred stop must not mark a replacement down.
            for (RemovedService alias : aliases) {
                if (!registeredServices.containsKey(alias.service.serviceName())) flipServiceUp(alias.service.serviceName(), 0);
            }
        }
    }

    /**
     * Allocate the per-service {@code service.{name}.up} gauge (and the
     * {@code lastTickEpoch / eventsProcessed / errors} write convention
     * counters) on the counters service, and register the built-in "up"
     * health check via the health service. Both services live in
     * {@code registeredServices} — looked up dynamically so this works
     * regardless of registration order during bootstrap.
     *
     * <p>Skips when:
     * <ul>
     *     <li>the service being registered IS the counters or health service
     *         (bootstrap cycle);</li>
     *     <li>counters or health service isn't registered yet (won't happen
     *         in normal boot, but defensive against alternative orderings).</li>
     * </ul>
     */
    private void ensureServiceCountersAndHealth(String serviceName, Object instance) {
        if (instance instanceof com.telamin.mongoose.service.counters.MongooseCountersService
                || instance instanceof com.telamin.mongoose.service.health.MongooseHealthService) {
            return; // bootstrap services don't get their own auto-counters
        }
        Service<?> countersSvc = registeredServices.get(
                com.telamin.mongoose.service.counters.MongooseCountersService.SERVICE_NAME);
        Service<?> healthSvc = registeredServices.get(
                com.telamin.mongoose.service.health.MongooseHealthService.SERVICE_NAME);
        if (countersSvc == null || healthSvc == null) return;
        var counters = (com.telamin.mongoose.service.counters.MongooseCountersService) countersSvc.instance();
        var health = (com.telamin.mongoose.service.health.MongooseHealthService) healthSvc.instance();

        // Allocate all four standard counter handles. Even with the no-op
        // service this is cheap — the no-op returns the shared sentinel
        // counter. .up starts at 0 (service hasn't started yet).
        counters.counter(com.telamin.mongoose.internal.DefaultMongooseHealth.upGaugeLabel(serviceName));
        counters.counter(com.telamin.mongoose.internal.DefaultMongooseHealth.lastTickEpochLabel(serviceName));
        counters.counter(com.telamin.mongoose.internal.DefaultMongooseHealth.eventsProcessedLabel(serviceName));
        counters.counter(com.telamin.mongoose.internal.DefaultMongooseHealth.errorsLabel(serviceName));

        // Register the built-in checks. Currently just "up"; liveness +
        // error-spike + connected land in a follow-up.
        if (health instanceof com.telamin.mongoose.internal.DefaultMongooseHealth dh) {
            dh.registerBuiltinChecks(serviceName);
        }
    }

    /** Reject aliases before invoking any managed lifecycle callback. Guarded by serviceLock. */
    private void checkManagedIdentity(Service<?> service) {
        Object instance = service.instance();
        if (serviceRetirements.containsKey(instance) || retirementStops.containsKey(instance)
                || registeredServices.values().stream().anyMatch(s -> s.instance() == instance)
                || startingAgents.values().stream().anyMatch(s -> s.instance() == instance)
                || instance instanceof EventSource<?> && flowManager.conflictsWithManagedFeed(service.serviceName(), instance, true)) {
            throw new IllegalStateException("managed service or publisher already owned: " + service.serviceName());
        }
    }

    /** Serialize the mailbox claim with ordinary name reservation, before the owner can activate. */
    public void claimManagedInput(ManagedAccess access, Service<?> service, StagedInput<?> input) {
        Objects.requireNonNull(access);
        serviceLock.lock();
        try {
            checkManagedIdentity(service);
            input.claim(access);
        } finally {
            serviceLock.unlock();
        }
    }

    public void reserveManaged(ManagedAccess access, Service<?> service) {
        Objects.requireNonNull(access);
        String name = service.serviceName();
        serviceLock.lock();
        try {
            checkManagedIdentity(service);
            if (registeredServices.containsKey(name) || startingAgents.putIfAbsent(name, service) != null) {
                throw new IllegalStateException("service already registered: " + name);
            }
        } finally {
            serviceLock.unlock();
        }
    }

    public void connectManaged(ManagedAccess access, Service<?> service, boolean shared) {
        Objects.requireNonNull(access);
        if (service.instance() instanceof EventFlowService<?> source) {
            try {
                source.setEventFlowManager(flowManager, service.serviceName());
            } finally {
                // A custom connector can fail after installing its publisher.
                if (shared) flowManager.bindSharedOwner(access, source);
            }
        }
    }

    // Only the subscription manager needs a feed before replay. Do not expose
    // unfinished instances to processors, service injection or health checks.
    private final ConcurrentHashMap<String, BootFeed> bootFeeds = new ConcurrentHashMap<>();

    public void stageBootFeed(ManagedAccess access, Service<?> service) {
        Objects.requireNonNull(access);
        // Shutdown must recognize all deferred feeds, including keyed-only sources.
        var named = service.instance() instanceof NamedFeed<?> feed ? feed : null;
        bootFeeds.put(service.serviceName(), new BootFeed(service.serviceName(), named));
    }

    public void subscribeBootFeeds(ManagedAccess access, DataFlow processor) {
        Objects.requireNonNull(access);
        if (bootFeeds.isEmpty()) return;
        SubscriptionManager subscriptions;
        try {
            subscriptions = processor.getSubscriptionManager();
        } catch (UnsupportedOperationException keyedOnly) {
            // DataFlow's default implementation. Keyed readers subscribe directly.
            return;
        }
        if (subscriptions instanceof SubscriptionManagerNode manager) {
            bootFeeds.values().forEach(feed -> feed.registerWith(manager));
        }
    }

    public void retireBootFeed(ManagedAccess access, Service<?> service) {
        Objects.requireNonNull(access);
        var feed = bootFeeds.remove(service.serviceName());
        if (feed != null) feed.revoke();
        releaseReservation(service);
    }

    /** Publish a managed service only after its completion callback succeeds. */
    public void publishManaged(ManagedAccess access, Service<?> service) {
        java.util.Objects.requireNonNull(access);
        String name = service.serviceName();
        publishService(service, true);
        bootFeeds.remove(name);
        // A deferred feed may publish after the boot gauge sweep but before STARTED.
        var state = lifecycleState.get();
        if ((state == LifecycleState.STARTING || state == LifecycleState.STARTED)
                && registeredServices.get(name) == service) flipServiceUp(name, 1);
    }

    public void cancelManaged(ManagedAccess access, Service<?> service) {
        Objects.requireNonNull(access);
        try {
            if (registeredServices.get(service.serviceName()) == service) {
                // Publication itself can fail after registry insertion.
                flipServiceUp(service.serviceName(), 0);
                removeService(service.serviceName(), service);
                return;
            }
            // Bound feeds retain their publisher and final lifecycle owner until shutdown.
            if (!flowManager.knowsEventSource(service.instance())) {
                try { service.stop(); }
                finally { service.tearDown(); }
            }
        } finally {
            releaseReservation(service);
        }
    }

    private void releaseReservation(Service<?> service) {
        serviceLock.lock();
        try { startingAgents.remove(service.serviceName(), service); }
        finally { serviceLock.unlock(); }
    }

    /**
     * Register services and mark them as agent-hosted for lifecycle management.
     * <p>
     * This is a convenience that first registers the services, then flags them as
     * agent-backed so they are managed in the worker-service lifecycle.
     *
     * @param services services to register as agent-hosted
     */
    public void registerAgentService(Service<?>... services) {
        registerService(services);
        registeredAgentServices.addAll(Arrays.asList(services));
    }

    /**
     * Register an agent-hosted (worker) service that runs on a dedicated agent thread.
     * <p>
     * The supplied {@link ServiceAgent} advertises an agent group name and may provide an
     * {@link IdleStrategy}. If the service's idle strategy is {@code null}, an appropriate
     * strategy is resolved from configuration using the agent group via
     * {@link MongooseServerConfig#lookupIdleStrategyWhenNull(IdleStrategy, String)}.
     * <p>
     * Services registered under the same agent group are executed within a shared
     * {@code AgentRunner}. If no runner exists for the group, it is created on demand.
     * The service is then registered with the group's composite agent.
     *
     * @param service the worker service to register and host on its agent group
     */
    public void registerWorkerService(ServiceAgent<?> service) {
        java.util.concurrent.locks.Lock read = admitServiceChange();
        if (read == null) {
            // a group created after the stop's snapshot would never be closed
            throw new IllegalStateException("server is stopping: worker service " + service + " was not registered");
        }
        try {
            registerWorkerServiceAdmitted(service);
        } finally {
            read.unlock();
        }
    }

    private void registerWorkerServiceAdmitted(ServiceAgent<?> service) {
        String agentGroup = service.agentGroup();
        String coHost = mongooseServerConfig == null ? null : mongooseServerConfig.coHostProcessorGroupFor(agentGroup);
        if (coHost != null || service.exportedService().instance() instanceof com.telamin.mongoose.service.DrainingEventSource) {
            serviceLock.lock();
            try { checkManagedIdentity(service.exportedService()); }
            finally { serviceLock.unlock(); }
        }
        if (coHost != null) {
            registerCoHostedWorkerService(service, coHost);
            return;
        }
        if (service.exportedService().instance() instanceof com.telamin.mongoose.service.DrainingEventSource) {
            var dedicated = composingServiceAgents.get(agentGroup);
            if (isStarted() && (dedicated == null || !lifecycleManager.isLaunched(dedicated.groupRunner())
                    || dedicated.group().status() != DynamicCompositeAgent.Status.ACTIVE)) {
                throw new IllegalStateException("strict source needs a running dedicated group: " + agentGroup);
            }
        } else {
            StagedInput.checkOrdinaryRegistration(service.exportedService().instance());
        }
        IdleStrategy idleStrategy = mongooseServerConfig.lookupIdleStrategyWhenNull(service.idleStrategy(), service.agentGroup());
        log.info("registerWorkerService:" + service + " agentGroup:" + agentGroup + " idleStrategy:" + idleStrategy);
        ComposingWorkerServiceAgentRunner composingAgentRunner = composingServiceAgents.computeIfAbsent(
                agentGroup,
                ket -> {
                    //build a subscriber group
                    ComposingServiceAgent group = new ComposingServiceAgent(agentGroup, flowManager, this, new DeadWheelScheduler());
                    //threading to be configured by file
                    AtomicCounter errorCounter = new AtomicCounter(new UnsafeBuffer(new byte[4096]), 0);
                    //run subscriber group
                    AgentRunner groupRunner = new AgentRunner(
                            idleStrategy,
                            errorHandler,
                            errorCounter,
                            group);
                    registerServiceGroupHealth(agentGroup, group, groupRunner);
                    // the services' up gauges drop when the loop ends, not when some health check happens to be read
                    group.onTerminated(() -> {
                        for (String hosted : group.hostedServiceNames()) flipServiceUp(hosted, 0);
                    });
                    return new ComposingWorkerServiceAgentRunner(group, groupRunner, idleStrategy);
                });

        composingAgentRunner.group().registerServer(service);
    }

    /**
     * RECORD mode needs an empty journal and store: a run numbers its items from 1 again, so a second recording into
     * the same files would overwrite the first one's items and append after its entries, and replay one as the other.
     */
    private static void refuseRecordingOverARecording(ReplayConfig replay) {
        if (replay == null || replay.mode() != ReplayConfig.Mode.RECORD) return;
        if (replay.journal() != null && replay.journal().holdsRecording()) {
            throw new IllegalStateException("replay RECORD: the journal already holds a recording (or a torn one); record into an empty one");
        }
        if (replay.store().holdsRecording()) {
            throw new IllegalStateException("replay RECORD: the store already holds a recording (or a torn one, or one in an earlier format); record into an empty one");
        }
    }

    /** REPLAY mode: each group's replay driver, by group name (for status and tests). */
    public java.util.Map<String, GroupReplayer> replayers() {
        java.util.Map<String, GroupReplayer> out = new java.util.HashMap<>();
        composingEventProcessorAgents.forEach((name, runner) -> {
            if (runner.group().replayer() != null) out.put(name, runner.group().replayer());
        });
        return out;
    }

    /**
     * Add a named event processor to a processor group, creating the group on demand.
     * <p>
     * Each processor group executes on its own {@code AgentRunner} with a configurable
     * {@link IdleStrategy}. If a specific strategy is not supplied, a suitable strategy
     * is resolved from configuration via {@link MongooseServerConfig#getIdleStrategyOrDefault(String, IdleStrategy)}.
     * <p>
     * The processor name must be unique within its group; attempting to register a duplicate
     * name results in an {@link IllegalArgumentException}. When added, the processor is wrapped
     * as a {@link NamedEventProcessor} and configured with the current {@link LogRecordListener}
     * for audit logging. If the server is already started and the group's thread is not yet
     * running, the group is started.
     *
     * <p>
     * Off an agent thread, on a running group, the call waits up to {@link MongooseServerConfig#getControlWaitMillis()}
     * for the processor to start; after a timeout it logs and returns, and the add still applies. On an agent thread, or
     * when the group has not started, it returns once the add is queued. When the add does not apply,
     * {@link MongooseServerConfig#getAddFailurePolicy()} decides: {@code REPORT} (default) logs and returns, {@code THROW}
     * throws. {@link #addProcessor} returns the outcome instead.
     *
     * @param processorName unique name of the processor within the group
     * @param groupName     the logical processor group to host the processor
     * @param idleStrategy  optional idle strategy override for the group (may be {@code null})
     * @param feedConsumer  supplier creating the {@link DataFlow} instance
     * @throws IllegalArgumentException if a processor with {@code processorName} already exists in the group
     * @throws IllegalStateException    if the server is stopping, the group's mailbox stays full, or, under
     *                                  {@code THROW}, the add was refused
     * @throws com.telamin.mongoose.dutycycle.ProcessorStartException under {@code THROW}, when the processor's start failed
     */
    public void addEventProcessor(
            String processorName,
            String groupName,
            IdleStrategy idleStrategy,
            Supplier<DataFlow> feedConsumer) throws IllegalArgumentException {
        long deadline = controlDeadline(controlWaitMillis());
        // admission against shutdown (design "Bounded shutdown"): agent threads never wait for the lock
        java.util.concurrent.locks.Lock read = admission.readLock();
        boolean locked = lockControlAdmission(read, deadline);
        if (!locked || isStopRequested()) {
            if (locked) read.unlock();
            throw new IllegalStateException("server is stopping: event processor '" + processorName + "' was not added to group '"
                    + groupName + "'");
        }
        com.telamin.mongoose.control.ControlRequest request;
        try {
            request = admitEventProcessor(processorName, groupName, idleStrategy, feedConsumer, deadline).request();
        } finally {
            read.unlock();
        }
        refuseIfNotAdmitted(request, "event processor '" + processorName + "' was not added to group '" + groupName + "'");
        // design PR 3: wait for the outcome where waiting is safe; a timeout detaches, the add still applies
        com.telamin.mongoose.control.ControlReply reply = awaitWhereSafe(groupName, request, deadline);
        if (reply == null || reply.applied()) {
            return;
        }
        // REPORT (default, as since mongoose#57): a failed start is isolated and reported, and the void add returns;
        // THROW (the design's table) makes the outcome an exception. addProcessor's reply carries it either way
        log.warning("event processor '" + processorName + "' in group '" + groupName + "' was not added: " + reply);
        if (mongooseServerConfig != null
                && mongooseServerConfig.getAddFailurePolicy() == MongooseServerConfig.AddFailurePolicy.THROW) {
            if (reply.outcome() == com.telamin.mongoose.control.event.ReplyOutcome.FAILED) {
                throw new com.telamin.mongoose.dutycycle.ProcessorStartException(groupName, processorName,
                        new IllegalStateException(reply.reason()));
            }
            throw new IllegalStateException("event processor '" + processorName + "' was not added to group '" + groupName
                    + "': " + reply.outcome() + " (" + reply.reason() + ")");
        }
    }

    /**
     * Add a processor and return its outcome without waiting for it (design "Agent threads and replies"). Never throws
     * for a duplicate name, a stopping server or a full mailbox: the reply says {@code REFUSED} or {@code NOT_RUNNING}.
     * Admission never backs off for mailbox capacity; a full mailbox is refused at once. Admitted requests'
     * stages complete off agent threads; refusals may already be completed. Use asynchronous continuations for
     * blocking work: a synchronous dependent attached after
     * completion executes on the attaching thread, as specified by CompletionStage.
     */
    public AddedProcessor addProcessor(
            String processorName, String groupName, IdleStrategy idleStrategy, Supplier<DataFlow> feedConsumer) {
        java.util.concurrent.locks.Lock read = admission.readLock();
        boolean locked = read.tryLock();
        try {
            if (!locked || isStopRequested()) {
                return markedFor(groupName, refusedAdd(processorName, com.telamin.mongoose.control.event.ReplyOutcome.NOT_RUNNING, "server is stopping"));
            }
            Admission admission;
            try {
                admission = admitEventProcessor(processorName, groupName, idleStrategy, feedConsumer, System.nanoTime());
            } catch (IllegalArgumentException duplicate) {
                return markedFor(groupName, refusedAdd(processorName, com.telamin.mongoose.control.event.ReplyOutcome.REFUSED, "name in use"));
            } catch (IllegalStateException notQueued) {
                // a full mailbox or an ended group: refused, the name released by the admission
                return markedFor(groupName, refusedAdd(processorName, com.telamin.mongoose.control.event.ReplyOutcome.REFUSED,
                        com.telamin.mongoose.control.event.FailureKind.REFUSED_ADMISSION, String.valueOf(notQueued.getMessage())));
            }
            // the handle of exactly this add's registration, not whatever answers to the name by the time it is asked for
            var immediate = admission.request().reply().getNow(null);
            boolean refused = immediate != null && (immediate.outcome() == com.telamin.mongoose.control.event.ReplyOutcome.REFUSED
                    || immediate.outcome() == com.telamin.mongoose.control.event.ReplyOutcome.NOT_RUNNING);
            return new AddedProcessor(refused ? null : new ProcessorHandle(processorHandleOwner, groupName, admission.registration()),
                    com.telamin.mongoose.control.ControlReplies.isolated(admission.request(), replyExecutor));
        } finally {
            if (locked) read.unlock();
        }
    }

    private static AddedProcessor refusedAdd(String processorName, com.telamin.mongoose.control.event.ReplyOutcome outcome,
                                             String reason) {
        return refusedAdd(processorName, outcome, com.telamin.mongoose.control.event.FailureKind.REFUSED_STATE, reason);
    }

    private static AddedProcessor refusedAdd(String processorName, com.telamin.mongoose.control.event.ReplyOutcome outcome,
                                             com.telamin.mongoose.control.event.FailureKind kind, String reason) {
        return new AddedProcessor(null, java.util.concurrent.CompletableFuture.completedFuture(
                new com.telamin.mongoose.control.ControlReply(-1, outcome, reason, -1, processorName, kind)));
    }

    /**
     * Issue #77 review R3: a reply the server authors about an existing group is marked UNVERIFIED while that group's
     * control audit is degraded, as the group's own replies are. A reply about no group has no audit to consult.
     */
    private com.telamin.mongoose.control.ControlReply markedFor(String groupName, com.telamin.mongoose.control.ControlReply reply) {
        var runner = groupName == null ? null : composingEventProcessorAgents.get(groupName);
        return runner != null && runner.group().control().audit().evidenceDegraded() ? reply.unverified() : reply;
    }

    private AddedProcessor markedFor(String groupName, AddedProcessor refused) {
        var reply = refused.reply().toCompletableFuture().getNow(null);
        if (reply == null) return refused;
        var marked = markedFor(groupName, reply);
        return marked == reply ? refused
                : new AddedProcessor(refused.handle(), java.util.concurrent.CompletableFuture.completedFuture(marked));
    }

    /** An admitted add: the request sent, and the registration it was admitted under. */
    private record Admission(com.telamin.mongoose.control.ControlRequest request, ProcessorRegistration registration) { }

    /** The handle of the processor currently admitted as {@code processorName} in {@code groupName}, or null. */
    public ProcessorHandle processorHandle(String groupName, String processorName) {
        ProcessorRegistration registration = reservedProcessorNames.get(new ProcessorName(groupName, processorName));
        return registration == null ? null : new ProcessorHandle(processorHandleOwner, groupName, registration);
    }

    /**
     * Stop exactly the processor a handle names, never a later one under the same name, and return the outcome without
     * waiting. A handle whose processor has gone is answered {@code APPLIED} ("alreadyStopped"); a handle from another
     * server, or for a group that does not exist, {@code REFUSED}.
     *
     * A full mailbox is answered {@code REFUSED} immediately; the processor keeps running.
     */
    public java.util.concurrent.CompletionStage<com.telamin.mongoose.control.ControlReply> stopProcessor(ProcessorHandle handle) {
        if (!handle.belongsTo(processorHandleOwner)) {
            return java.util.concurrent.CompletableFuture.completedFuture(new com.telamin.mongoose.control.ControlReply(
                    -1, com.telamin.mongoose.control.event.ReplyOutcome.REFUSED, "handle belongs to another server",
                    handle.generation(), handle.name(), com.telamin.mongoose.control.event.FailureKind.REFUSED_INVALID));
        }
        var processorAgent = composingEventProcessorAgents.get(handle.group());
        if (processorAgent == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(new com.telamin.mongoose.control.ControlReply(
                    -1, com.telamin.mongoose.control.event.ReplyOutcome.REFUSED, "no such group", -1, handle.name()));
        }
        ProcessorRegistration registration = handle.registration();
        // the name is freed by the control processor's ReleaseName effect once the stop is applied; never by the reply,
        // which a stop refused for a full mailbox also completes (final review, finding 4)
        return com.telamin.mongoose.control.ControlReplies.isolated(processorAgent.group().removeEventProcessorByName(
                handle.name(), registration, null, System.nanoTime()), replyExecutor);
    }

    /**
     * Stop the processor admitted as {@code processorName}, waiting at most {@code waitMillis} for the outcome (admin
     * commands use 1 s). Returns the reply, or null if it did not come in time (the stop still applies). A group or
     * name with nothing admitted is answered {@code REFUSED} with kind {@code REFUSED_STATE} at once (issue #77).
     */
    public com.telamin.mongoose.control.ControlReply stopProcessor(String groupName, String processorName, long waitMillis) {
        long deadline = controlDeadline(waitMillis);
        com.telamin.mongoose.control.ControlRequest request;
        try {
            request = sendStop(groupName, processorName, deadline);
        } catch (IllegalStateException notQueued) {
            // The group's full-mailbox timeout can expire before this call's deadline. This reply API answers a
            // refused admission; the void overload retains its exception contract.
            return markedFor(groupName, new com.telamin.mongoose.control.ControlReply(-1,
                    com.telamin.mongoose.control.event.ReplyOutcome.REFUSED,
                    String.valueOf(notQueued.getMessage()), -1, processorName, com.telamin.mongoose.control.event.FailureKind.REFUSED_ADMISSION));
        }
        if (request == null) {
            return markedFor(groupName, new com.telamin.mongoose.control.ControlReply(-1,
                    com.telamin.mongoose.control.event.ReplyOutcome.REFUSED,
                    composingEventProcessorAgents.containsKey(groupName) ? "no such processor" : "no such group",
                    -1, processorName, com.telamin.mongoose.control.event.FailureKind.REFUSED_STATE));
        }
        return awaitWhereSafe(groupName, request, deadline);
    }

    /** How long a void control method waits for its outcome before detaching (the request still applies). */
    static final long CONTROL_WAIT_MILLIS = 10_000;

    /** A void call whose request missed its deadline at admission throws, as one refused for a full mailbox does. */
    private static void refuseIfNotAdmitted(com.telamin.mongoose.control.ControlRequest request, String what) {
        if (request == null) return;
        com.telamin.mongoose.control.ControlReply reply = request.reply().getNow(null);
        if (reply != null && reply.kind() == com.telamin.mongoose.control.event.FailureKind.REFUSED_DEADLINE) {
            throw new IllegalStateException(what + ": " + reply.reason());
        }
    }

    private com.telamin.mongoose.control.ControlReply awaitWhereSafe(String groupName,
                                                                     com.telamin.mongoose.control.ControlRequest request,
                                                                     long deadline) {
        if (request == null) return null;
        var immediate = request.reply().getNow(null);
        if (immediate != null) return immediate;
        if (!safeToWait(groupName)) return null;
        long remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(Math.max(0, deadline - System.nanoTime()));
        com.telamin.mongoose.control.ControlReply reply = com.telamin.mongoose.control.ControlReplies.await(request, remaining);
        if (reply == null) {
            log.warning("control request " + request.description() + " in group '" + groupName + "' not answered within "
                    + controlWaitMillis() + " ms; it still applies");
        }
        return reply;
    }

    /**
     * Export a bounded control-audit snapshot and the deployed control graph to a new directory. The parent must
     * exist; existing destinations are refused. Filesystem I/O runs on the caller, which must not be an agent or
     * lifecycle callback thread. This does not wait for pending control requests or pause the group. An I/O failure
     * can leave partial files: callers must verify the manifest and treat the operation as failed.
     *
     * @return the audit YAML; its completeness sidecar is beside it
     */
    public java.nio.file.Path exportControlAudit(String groupName, java.nio.file.Path directory) throws IOException {
        if (!controlCallerMayWait()) {
            throw new IllegalStateException("control audit export must run off agent and lifecycle callback threads");
        }
        var runner = composingEventProcessorAgents.get(Objects.requireNonNull(groupName, "groupName"));
        if (runner == null) throw new IllegalArgumentException("unknown processor group: " + groupName);
        java.nio.file.Path destination = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        // A new directory prevents overwriting an earlier investigation or racing two exports into the same files.
        java.nio.file.Files.createDirectory(destination);
        java.nio.file.Path audit = runner.group().control().audit().export(destination.resolve("control-audit.yaml"));
        String graph = "com/telamin/mongoose/control/generated/GroupControlProcessor.graphml";
        try (var resource = MongooseServer.class.getClassLoader().getResourceAsStream(graph)) {
            if (resource == null) throw new IOException("missing control processor graph: " + graph);
            java.nio.file.Files.copy(resource, destination.resolve("GroupControlProcessor.graphml"));
        }
        return audit;
    }

    /** A weakly consistent diagnostic view: fields can advance independently while a group runs. */
    public record ControlGroupStatus(String group, com.telamin.mongoose.control.ControlDriver.GroupState state,
                                     int outstandingRequests, int captureResourcesHeld, int captureResourceSlotsInUse,
                                     Map<Long, String> captureCloseFailures, Map<Long, String> captureCleanupFailures,
                                     Map<String, String> quarantinedProcessors, boolean controlAuditDegraded,
                                     long captureWriteFailures, long captureUnobservable,
                                     String unacknowledgedCaptureFailures,
                                     Map<String, Map<String, String>> overloadStates) {
        /** The pre-integration failure-model shape, without overload diagnostics. */
        public ControlGroupStatus(String group, com.telamin.mongoose.control.ControlDriver.GroupState state,
                                  int outstandingRequests, int captureResourcesHeld, int captureResourceSlotsInUse,
                                  Map<Long, String> captureCloseFailures, Map<Long, String> captureCleanupFailures,
                                  Map<String, String> quarantinedProcessors, boolean controlAuditDegraded,
                                  long captureWriteFailures, long captureUnobservable, String unacknowledgedCaptureFailures) {
            this(group, state, outstandingRequests, captureResourcesHeld, captureResourceSlotsInUse, captureCloseFailures,
                    captureCleanupFailures, quarantinedProcessors, controlAuditDegraded, captureWriteFailures,
                    captureUnobservable, unacknowledgedCaptureFailures, Map.of());
        }
        /** Without the capture-observability fields (round-2 shape of this branch). */
        public ControlGroupStatus(String group, com.telamin.mongoose.control.ControlDriver.GroupState state,
                                  int outstandingRequests, int captureResourcesHeld, int captureResourceSlotsInUse,
                                  Map<Long, String> captureCloseFailures, Map<Long, String> captureCleanupFailures,
                                  Map<String, String> quarantinedProcessors, boolean controlAuditDegraded,
                                  long captureWriteFailures) {
            this(group, state, outstandingRequests, captureResourcesHeld, captureResourceSlotsInUse, captureCloseFailures,
                    captureCleanupFailures, quarantinedProcessors, controlAuditDegraded, captureWriteFailures, 0, null);
        }

        /** The 1.0.33-rc1 shape (review R6): not degraded, no write failures. */
        public ControlGroupStatus(String group, com.telamin.mongoose.control.ControlDriver.GroupState state,
                                  int outstandingRequests, int captureResourcesHeld, int captureResourceSlotsInUse,
                                  Map<Long, String> captureCloseFailures, Map<Long, String> captureCleanupFailures,
                                  Map<String, String> quarantinedProcessors) {
            this(group, state, outstandingRequests, captureResourcesHeld, captureResourceSlotsInUse, captureCloseFailures,
                    captureCleanupFailures, quarantinedProcessors, false, 0);
        }

        /** A JSON object of every field, for the admin web console (issue #77, M4). Map keys are strings. */
        public String toJson() {
            StringBuilder b = new StringBuilder("{");
            json(b, "group", group).append(',');
            json(b, "state", String.valueOf(state)).append(',');
            b.append("\"outstandingRequests\":").append(outstandingRequests).append(',');
            b.append("\"captureResourcesHeld\":").append(captureResourcesHeld).append(',');
            b.append("\"captureResourceSlotsInUse\":").append(captureResourceSlotsInUse).append(',');
            jsonMap(b, "captureCloseFailures", captureCloseFailures).append(',');
            jsonMap(b, "captureCleanupFailures", captureCleanupFailures).append(',');
            jsonMap(b, "quarantinedProcessors", quarantinedProcessors).append(',');
            b.append("\"controlAuditDegraded\":").append(controlAuditDegraded).append(',');
            b.append("\"captureWriteFailures\":").append(captureWriteFailures).append(',');
            b.append("\"captureUnobservable\":").append(captureUnobservable).append(',');
            json(b, "unacknowledgedCaptureFailures", unacknowledgedCaptureFailures).append(',');
            b.append("\"overloadStates\":{");
            boolean first = true;
            for (var entry : new java.util.TreeMap<>(overloadStates).entrySet()) {
                if (!first) b.append(',');
                first = false;
                jsonMap(b, entry.getKey(), entry.getValue());
            }
            return b.append("}}").toString();
        }

        private static StringBuilder json(StringBuilder b, String key, String value) {
            return b.append(quote(key)).append(':').append(value == null ? "null" : quote(value));
        }

        private static StringBuilder jsonMap(StringBuilder b, String key, Map<?, String> map) {
            b.append(quote(key)).append(":{");
            boolean first = true;
            for (var e : new java.util.TreeMap<>(map.entrySet().stream().collect(java.util.stream.Collectors.toMap(
                    x -> String.valueOf(x.getKey()), x -> String.valueOf(x.getValue())))).entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append(quote(e.getKey())).append(':').append(quote(e.getValue()));
            }
            return b.append('}');
        }

        private static String quote(String raw) {
            StringBuilder q = new StringBuilder(raw.length() + 2).append('"');
            for (char c : raw.toCharArray()) {
                switch (c) {
                    case '"' -> q.append("\\\"");
                    case '\\' -> q.append("\\\\");
                    case '\n' -> q.append("\\n");
                    case '\r' -> q.append("\\r");
                    case '\t' -> q.append("\\t");
                    default -> {
                        if (c < 0x20) q.append(String.format("\\u%04x", (int) c));
                        else q.append(c);
                    }
                }
            }
            return q.append('"').toString();
        }

        public ControlGroupStatus {
            captureCloseFailures = Map.copyOf(captureCloseFailures);
            captureCleanupFailures = Map.copyOf(captureCleanupFailures);
            quarantinedProcessors = Map.copyOf(quarantinedProcessors);
            overloadStates = overloadStates.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                    Map.Entry::getKey, entry -> Map.copyOf(entry.getValue())));
        }
    }

    /**
     * Issue #77, M3: two health checks per processor group, under service {@code group:<name>}. {@code control-audit} is
     * DEGRADED while the control audit has an unacknowledged write failure (replies are then marked UNVERIFIED);
     * {@code audit-capture} is DEGRADED once a capture failed to write, close or detach (the processor keeps running).
     */
    private void registerEvidenceHealth(String groupName, ComposingEventProcessorAgent group) {
        Service<?> healthSvc = registeredServices.get(com.telamin.mongoose.service.health.MongooseHealthService.SERVICE_NAME);
        if (healthSvc == null) return;
        var health = (com.telamin.mongoose.service.health.MongooseHealthService) healthSvc.instance();
        health.registerCheck("group:" + groupName, "control-audit", ctx -> group.control().audit().evidenceDegraded()
                ? com.telamin.mongoose.service.health.HealthStatus.degraded("control audit write failed ("
                + group.control().audit().firstSinkFailure() + "); replies are UNVERIFIED until the evidence is exported")
                : com.telamin.mongoose.service.health.HealthStatus.up());
        health.registerCheck("group:" + groupName, "audit-capture", ctx -> {
            String unacknowledged = group.unacknowledgedCaptureFailures();
            return unacknowledged == null ? com.telamin.mongoose.service.health.HealthStatus.up()
                    : com.telamin.mongoose.service.health.HealthStatus.degraded(unacknowledged);
        });
        health.registerCheck("group:" + groupName, "overload", ctx -> {
            var states = flowManager.groupOverloadStates(groupName);
            boolean loss = states.values().stream().flatMap(m -> m.values().stream()).anyMatch(s -> !"UP".equals(s));
            return loss ? com.telamin.mongoose.service.health.HealthStatus.degraded(states.toString())
                    : com.telamin.mongoose.service.health.HealthStatus.up();
        });
        // review R5: a DEAD control plane is DOWN, even while the group's thread lives
        health.registerCheck("group:" + groupName, "control", ctx -> group.control().state()
                == com.telamin.mongoose.control.ControlDriver.GroupState.DEAD
                ? com.telamin.mongoose.service.health.HealthStatus.down("group control plane is DEAD; its processors"
                + " receive no events. Remedy: close the group or stop the server")
                : com.telamin.mongoose.service.health.HealthStatus.up());
    }

    /**
     * Acknowledge a group's control-audit write failure without exporting (exporting acknowledges what it exported).
     * Later replies are no longer marked UNVERIFIED; the gap stays recorded and the export stays incomplete.
     */
    public void acknowledgeControlAuditGap(String groupName) {
        var runner = composingEventProcessorAgents.get(Objects.requireNonNull(groupName, "groupName"));
        if (runner == null) throw new IllegalArgumentException("unknown processor group: " + groupName);
        runner.group().control().audit().acknowledgeEvidenceGap();
    }

    /** A worker service whose agent group runs on processor group {@code processorGroup}'s thread. */
    private void registerCoHostedWorkerService(ServiceAgent<?> service, String processorGroup) {
        String agentGroup = service.agentGroup();
        if (isStarted() && !composingEventProcessorAgents.containsKey(processorGroup)) {
            throw new IllegalStateException("co-host target does not exist: " + processorGroup);
        }
        if (composingServiceAgents.containsKey(agentGroup)) {
            throw new IllegalStateException("service agent group " + agentGroup + " already runs on a thread of its own;"
                    + " it cannot also be co-hosted by processor group " + processorGroup);
        }
        log.info("registerWorkerService:" + service + " agentGroup:" + agentGroup + " co-hosted by processor group:"
                + processorGroup);
        ComposingServiceAgent group = coHostedServiceAgents.computeIfAbsent(agentGroup, k -> {
            ComposingServiceAgent created = new ComposingServiceAgent(agentGroup, flowManager, this, new DeadWheelScheduler());
            created.coHostedBy(processorGroup);
            created.onTerminated(() -> {
                for (Service<?> exported : created.hostedServices()) {
                    String hosted = exported.serviceName();
                    if (registeredServices.get(hosted) != exported) continue;
                    flipServiceUp(hosted, 0);
                    try {
                        removeService(hosted, exported);
                    } catch (RuntimeException failure) {
                        log.log(java.util.logging.Level.WARNING, "could not retire " + hosted, failure);
                    }
                }
            });
            return created;
        });
        if (coHostStartCompleted) group.startComplete();
        if (group.status() == DynamicCompositeAgent.Status.CLOSED) {
            throw new IllegalStateException("co-hosted service agent group " + agentGroup + " has ended (detached or"
                    + " closed); service " + service + " cannot be added to it");
        }
        attachGroup(agentGroup, group, service);
    }

    private void attachGroup(String name, ComposingServiceAgent group, ServiceAgent<?> registration) {
        ComposingEventProcessorAgentRunner runner;
        String refusal = null;
        boolean releaseRefusal = false;
        synchronized (coHostLock) {
            if (coHostedServiceAgents.get(name) != group) {
                if (registration != null) throw new IllegalStateException("stale group " + name);
                return;
            }
            // No other caller can lose this registration by detaching a refused group
            // between enqueue and the initial processor mailbox offer.
            if (registration != null) {
                String serviceName = registration.exportedService().serviceName();
                if (registeredServices.containsKey(serviceName)) {
                    throw new IllegalStateException("service already registered: " + serviceName);
                }
                group.registerServer(registration);
            }
            runner = composingEventProcessorAgents.get(group.coHostedBy());
            if (runner == null || attachedCoHosts.containsKey(name)) return;
            // One immediate mailbox offer. No user health/report callbacks or waiting under this lock.
            var request = runner.group().coHost(group);
            var reply = request.reply().getNow(null);
            if (reply != null && !reply.applied()) {
                releaseRefusal = registration != null && isStarted()
                        && reply.kind() == com.telamin.mongoose.control.event.FailureKind.REFUSED_DEADLINE;
                if (!releaseRefusal) attachedCoHosts.put(name, request);
                refusal = "co-host refused: " + name + ": " + reply.reason();
            } else {
                attachedCoHosts.put(name, request);
            }
        }
        if (refusal != null) {
            // Never run pool reset callbacks under the attachment lock.
            if (releaseRefusal) {
                try { group.refusedBeforeStart(); }
                finally { coHostedServiceAgents.remove(name, group); }
            }
            throw new IllegalStateException(refusal);
        }
        try {
            registerCoHostedGroupHealth(name, group, runner.group().roleName(), runner.groupRunner());
        } catch (RuntimeException error) {
            log.log(java.util.logging.Level.WARNING, "unable to register co-host health for " + name, error);
        }
    }

    private void attachCoHostedGroups() {
        coHostedServiceAgents.forEach((name, group) -> {
            try {
                attachGroup(name, group, null);
            } catch (RuntimeException failure) {
                log.log(java.util.logging.Level.WARNING, "co-host attachment failed: " + name, failure);
            }
        });
    }

    /** Validate loader-created hosts as well as the initial snapshot, before publishing STARTED. */
    private void awaitCoHosts(long timeoutMillis) throws InterruptedException {
        if (coHostedServiceAgents.isEmpty()) return;
        attachCoHostedGroups();
        var hosts = processorGroups();
        hosts.entrySet().removeIf(e -> !e.getValue().hostsCoHosts());
        for (var host : hosts.values()) lifecycleManager.startAgent(host.getGroupRunner());
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        lifecycleManager.awaitActive("co-hosting processor", hosts, timeoutMillis);
        for (var entry : coHostedServiceAgents.entrySet()) {
            String name = entry.getKey();
            var request = attachedCoHosts.get(name);
            if (request == null) throw new IllegalStateException("server start failed: co-hosted group "
                    + name + " has no attachment to " + entry.getValue().coHostedBy());
            while (!request.reply().isDone()) {
                if (isStopRequested()) throw new IllegalStateException(LifecycleManager.STOPPED_DURING_START);
                if (System.nanoTime() - end >= 0) throw new IllegalStateException("co-hosted group timed out: " + name);
                Thread.sleep(1);
            }
            var reply = request.reply().join();
            if (!reply.applied()) throw new IllegalStateException("co-hosted group " + name + ": " + reply.reason());
        }
    }

    private void registerCoHostedGroupHealth(String agentGroup, ComposingServiceAgent group, String processorGroup,
                                             AgentRunner processorRunner) {
        Service<?> healthSvc = registeredServices.get(com.telamin.mongoose.service.health.MongooseHealthService.SERVICE_NAME);
        if (healthSvc == null) return;
        var health = (com.telamin.mongoose.service.health.MongooseHealthService) healthSvc.instance();
        health.registerCheck("agent-group:" + agentGroup, "agent", ctx -> {
            if (!isStarted() || isStopRequested()) {
                return com.telamin.mongoose.service.health.HealthStatus.unknown("server not running");
            }
            Thread thread = processorRunner.thread();
            boolean hostEnded = processorRunner.isClosed() || thread == AgentRunner.TOMBSTONE || (thread != null && !thread.isAlive());
            // not active once started: refused, failed to start, detached or closed
            var runner = composingEventProcessorAgents.get(processorGroup);
            boolean closed = group.status() != DynamicCompositeAgent.Status.ACTIVE || runner == null
                    || !runner.group().runsCoHost(agentGroup);
            if (!hostEnded && !closed) return com.telamin.mongoose.service.health.HealthStatus.up();
            return com.telamin.mongoose.service.health.HealthStatus.down("agent group " + agentGroup + ", co-hosted by processor group "
                    + processorGroup + ", is not running (" + (hostEnded ? "the processor group's thread ended" : "it was detached or closed")
                    + "); its services " + group.hostedServiceNames() + " are down");
        });
    }

    /** Typed snapshots keep the startup cohort stable while runtime registrations continue. */
    private ConcurrentHashMap<String, LifecycleManager.GroupRunner> processorGroups() {
        var groups = new ConcurrentHashMap<String, LifecycleManager.GroupRunner>();
        var hosts = new HashSet<String>();
        coHostedServiceAgents.values().forEach(group -> hosts.add(group.coHostedBy()));
        composingEventProcessorAgents.forEach((name, runner) ->
                groups.put(name, new ProcessorLifecycle(runner, hosts.contains(name))));
        return groups;
    }

    private record ProcessorLifecycle(ComposingEventProcessorAgentRunner runner, boolean hostsCoHosts)
            implements LifecycleManager.GroupRunner {
        public AgentRunner getGroupRunner() { return runner.groupRunner(); }
        public ComposingEventProcessorAgent getGroup() { return runner.group(); }
    }

    private ConcurrentHashMap<String, LifecycleManager.GroupRunner> dedicatedWorkers() {
        var groups = new ConcurrentHashMap<String, LifecycleManager.GroupRunner>();
        composingServiceAgents.forEach((name, runner) ->
                groups.put(name, new DedicatedLifecycle(runner, lifecycleManager)));
        return groups;
    }

    private record DedicatedLifecycle(ComposingWorkerServiceAgentRunner runner, LifecycleManager lifecycle)
            implements LifecycleManager.GroupRunner {
        public AgentRunner getGroupRunner() { return runner.groupRunner(); }
        public ComposingServiceAgent getGroup() { return runner.group(); }
        public void startCompleteIfSupported() { getGroup().startComplete(); }
        public boolean hostsEventSource() { return getGroup().hostsEventSource(); }
        public boolean hostsOnlyEventSources() { return getGroup().hostsOnlyEventSources(); }

        public boolean removeEventSources(long timeoutMillis) throws InterruptedException {
            if (!lifecycle.isLaunched(getGroupRunner())) return true;
            if (!hasDrainingSource()) {
                // Ordinary blocking readers may depend on stop() to release doWork().
                if (!getGroup().removeHostedAgents(a -> a.exportedService().instance() instanceof EventSource<?>, timeoutMillis)) {
                    log.warning("event sources in " + getGroup().roleName() + " still running, stopping them anyway");
                }
                return true;
            }
            return getGroup().quiesceSources(timeoutMillis, () -> {
                Thread thread = getGroupRunner().thread();
                return thread != null && thread != AgentRunner.TOMBSTONE && thread.isAlive();
            });
        }
    }

    private ConcurrentHashMap<String, LifecycleManager.GroupRunner> serviceGroupsForStop() {
        var groups = dedicatedWorkers();
        coHostedServiceAgents.forEach((name, group) -> groups.put(name, new SharedLifecycle(group,
                composingEventProcessorAgents.get(group.coHostedBy()), attachedCoHosts.get(name))));
        return groups;
    }

    /** A guest never closes its host's runner. Cancel pending attachment or await owner removal. */
    private record SharedLifecycle(ComposingServiceAgent group, ComposingEventProcessorAgentRunner host,
                                   com.telamin.mongoose.control.ControlRequest attachment)
            implements LifecycleManager.GroupRunner {
        public AgentRunner getGroupRunner() { return host == null ? null : host.groupRunner(); }
        public ComposingServiceAgent getGroup() { return group; }
        public boolean coHosted() { return true; }
        public boolean hostsEventSource() { return group.hostsEventSource(); }
        public boolean hostsOnlyEventSources() { return false; }

        public boolean removeEventSources(long timeoutMillis) throws InterruptedException {
            if (host == null) return true;
            Thread thread = host.groupRunner().thread();
            if (thread == null || thread == AgentRunner.TOMBSTONE || !thread.isAlive()) return true;
            String name = group.roleName();
            if (!host.group().runsCoHost(name)) {
                if (attachment != null && !attachment.reply().isDone()) {
                    if (attachment.cancel("server stopping before co-host activation")) return true;
                    group.cancelPendingStart();
                    timeoutMillis /= 2;
                    try {
                        attachment.reply().get(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException pending) {
                        return false;
                    }
                }
                // A detached service can still be executing its close callback.
                if (!host.group().runsCoHost(name) && group.inactiveBeforeRemoval()) return true;
            }
            return group.quiesceSources(timeoutMillis,
                    () -> thread.isAlive() && host.group().runsCoHost(name));
        }
    }

    /**
     * Issue #77 review round 4: an agent-hosted service group (feeds, workers, pipes on their own agent) whose thread
     * ended or whose runner closed while the server runs is DOWN under {@code agent-group:<name>/agent}, and the
     * {@code up} gauges of the services it hosts drop to 0. Under the default fatalErrorPolicy CONTAIN this is the
     * signal that replaced the process exit.
     */
    private void registerServiceGroupHealth(String agentGroup, ComposingServiceAgent group, AgentRunner runner) {
        Service<?> healthSvc = registeredServices.get(com.telamin.mongoose.service.health.MongooseHealthService.SERVICE_NAME);
        if (healthSvc == null) return;
        var health = (com.telamin.mongoose.service.health.MongooseHealthService) healthSvc.instance();
        health.registerCheck("agent-group:" + agentGroup, "agent", ctx -> {
            if (!isStarted() || isStopRequested()) {
                return com.telamin.mongoose.service.health.HealthStatus.unknown("server not running");
            }
            Thread thread = runner.thread();
            boolean ended = runner.isClosed() || thread == AgentRunner.TOMBSTONE || (thread != null && !thread.isAlive());
            if (!ended) return com.telamin.mongoose.service.health.HealthStatus.up();
            for (String service : group.hostedServiceNames()) flipServiceUp(service, 0);
            return com.telamin.mongoose.service.health.HealthStatus.down("agent group " + agentGroup
                    + " is not running (its thread ended); its services " + group.hostedServiceNames() + " are down");
        });
    }

    /** Acknowledge a group's capture failures: its audit-capture health clears; the failures stay listed. */
    public void acknowledgeCaptureFailures(String groupName) {
        var runner = composingEventProcessorAgents.get(Objects.requireNonNull(groupName, "groupName"));
        if (runner == null) throw new IllegalArgumentException("unknown processor group: " + groupName);
        runner.group().acknowledgeCaptureFailures();
    }

    /** Non-blocking counters and failure snapshots; does not enter the group's mailbox or wait for its thread. */
    public ControlGroupStatus controlGroupStatus(String groupName) {
        var runner = composingEventProcessorAgents.get(Objects.requireNonNull(groupName, "groupName"));
        if (runner == null) throw new IllegalArgumentException("unknown processor group: " + groupName);
        var group = runner.group();
        return new ControlGroupStatus(groupName, group.control().state(), group.control().outstanding(),
                group.captureResourcesHeld(), group.captureResourceSlotsInUse(),
                group.captureCloseFailures(), group.captureCleanupFailures(), group.quarantinedProcessors(),
                group.control().audit().evidenceDegraded(), group.captureWriteFailures(), group.captureUnobservable(),
                group.unacknowledgedCaptureFailures(), flowManager.groupOverloadStates(groupName));
    }

    /** Waiting is safe only off agent/lifecycle threads, on a group whose thread is running. */
    private boolean safeToWait(String groupName) {
        if (!controlCallerMayWait()) return false;
        var runner = composingEventProcessorAgents.get(groupName);
        if (runner == null) return false;
        Thread agent = runner.groupRunner().thread();
        // a thread launched but not yet running (its runner shows no thread) will answer once it runs
        if (agent == null) return lifecycleManager.isLaunched(runner.groupRunner());
        return agent != AgentRunner.TOMBSTONE && agent.isAlive();
    }

    private boolean controlCallerMayWait() {
        Thread current = Thread.currentThread();
        if (com.telamin.mongoose.control.AgentThreads.isAgentThread() || isServerAgentThread(current)
                || current == startupThread || current == stopThread || lifecycleManager.isStopHelper(current)) {
            return false;
        }
        return true;
    }

    private static long controlDeadline(long millis) {
        return System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0, millis));
    }

    private boolean lockControlAdmission(java.util.concurrent.locks.Lock lock, long deadline) {
        if (!controlCallerMayWait()) return lock.tryLock();
        try {
            return lock.tryLock(Math.max(0, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean lockUninterruptibly(java.util.concurrent.locks.Lock lock) {
        lock.lock();
        return true;
    }

    private Admission admitEventProcessor(String processorName, String groupName,
                                                                         IdleStrategy idleStrategy, Supplier<DataFlow> feedConsumer,
                                                                         long deadline) {
        if (mongooseServerConfig.coHostProcessorGroupFor(groupName) != null) {
            throw new IllegalArgumentException("co-host placement names a processor group, not a service: " + groupName);
        }
        IdleStrategy idleStrategyOverride = mongooseServerConfig.getIdleStrategyOrDefault(groupName, idleStrategy);
        ComposingEventProcessorAgentRunner composingEventProcessorAgentRunner = composingEventProcessorAgents.computeIfAbsent(
                groupName,
                ket -> {
                    //build a subscriber group
                    // replay (spec-replay-recording R4): the group's scheduler follows the replay mode
                    ReplayConfig replayCfg = flowManager.getReplayConfig();
                    ComposingEventProcessorAgent group;
                    switch (replayCfg.mode()) {
                        case RECORD -> {
                            var recorder = new GroupRecorder(replayCfg, replayCfg.clock());
                            group = new ComposingEventProcessorAgent(groupName, flowManager, this,
                                    new RecordingScheduler(recorder), registeredServices, recorder, null);
                        }
                        case REPLAY -> {
                            var scheduler = new ReplayScheduler();
                            group = new ComposingEventProcessorAgent(groupName, flowManager, this, scheduler, registeredServices,
                                    null, routing -> new GroupReplayer(replayCfg, routing, scheduler));
                        }
                        default -> group = new ComposingEventProcessorAgent(groupName, flowManager, this, new DeadWheelScheduler(), registeredServices);
                    }
                    //threading to be configured by file
                    AtomicCounter errorCounter = new AtomicCounter(new UnsafeBuffer(new byte[4096]), 0);
                    //run subscriber group
                    AgentRunner groupRunner = new AgentRunner(
                            idleStrategyOverride,
                            errorHandler,
                            errorCounter,
                            group);
                    if (auditCaptureService instanceof com.telamin.mongoose.service.audit.AuditCaptureResources resources) {
                        group.setAuditCaptureResources(resources);
                    }
                    // a sender waiting on this group's full mailbox leaves as soon as the server stops (FM-2)
                    group.control().abandonWhen(this::isStopRequested);
                    registerEvidenceHealth(groupName, group);
                    return new ComposingEventProcessorAgentRunner(group, groupRunner, idleStrategyOverride);
                });
        attachCoHostedGroups();

        ProcessorName reservation = new ProcessorName(groupName, processorName);
        ProcessorRegistration registration = new ProcessorRegistration(processorName);
        // the control processor's ReleaseName effect frees the reservation, once its stop or failed start is complete
        registration.nameReleaser(() -> reservedProcessorNames.remove(new ProcessorName(groupName, processorName), registration));
        if (reservedProcessorNames.putIfAbsent(reservation, registration) != null) {
            log.warning("refusing to add event processor '" + processorName + "' to group '" + groupName
                    + "': the name is already assigned in that group");
            throw new IllegalArgumentException("cannot add event processor name is already assigned:" + processorName
                    + " in group:" + groupName);
        }

        com.telamin.mongoose.control.ControlRequest request;
        try {
            request = composingEventProcessorAgentRunner.group().addNamedEventProcessor(
                    () -> buildNamedEventProcessor(processorName, feedConsumer, composingEventProcessorAgentRunner, registration),
                    registration, controlCallerMayWait() && (isStarted() || safeToWait(groupName)) ? deadline : System.nanoTime());
        } catch (RuntimeException | Error e) {
            // Rejected before admission: no control-plane ReleaseName effect owns this reservation.
            reservedProcessorNames.remove(reservation, registration);
            throw e;
        }

        if (isStarted() && composingEventProcessorAgentRunner.groupRunner().thread() == null) {
            log.info("staring event processor group:'" + groupName + "' for running server");
            if (isStopRequested()) {
                // a stop began after the admission check: the group is closed by the stop without its thread starting,
                // and its queued add is refused without running its supplier
                return new Admission(request, registration);
            }
            // two adds racing to a new group both get here; only one may start its thread
            lifecycleManager.startOnce(composingEventProcessorAgentRunner.groupRunner());
        }
        return new Admission(request, registration);
    }

    /**
     * Routes the capture service's start and stop to the group holding the processor, bound to the generation admitted
     * under the name, so a request can never reach a later processor under the same name.
     */
    private com.telamin.mongoose.internal.ChronicleAuditCaptureService.CaptureRouter captureRouter() {
        return new com.telamin.mongoose.internal.ChronicleAuditCaptureService.CaptureRouter() {
            @Override
            public com.telamin.mongoose.control.ControlRequest send(String processorName, boolean start) {
                var entry = admitted(processorName);
                if (entry == null) return null;
                var runner = composingEventProcessorAgents.get(entry.getKey().group());
                if (runner == null) return null;
                String name = entry.getKey().name();
                return start ? runner.group().auditStart(name, entry.getValue())
                        : runner.group().auditStop(name, entry.getValue());
            }

            @Override
            public com.telamin.mongoose.control.ControlRequest sendScoped(
                    com.telamin.mongoose.service.audit.AuditCaptureIdentity identity, boolean start) {
                var entry = admitted(identity.selector());
                if (entry == null || entry.getValue().generation() != identity.generation()) return null;
                var runner = composingEventProcessorAgents.get(entry.getKey().group());
                if (runner == null) return null;
                return start ? runner.group().auditStart(identity.name(), entry.getValue())
                        : runner.group().auditStop(identity.name(), entry.getValue());
            }

            @Override
            public boolean safeToWait(String processorName) {
                var entry = admitted(processorName);
                return entry != null && MongooseServer.this.safeToWait(entry.getKey().group());
            }
        };
    }

    /**
     * The admission a capture request names: {@code group/name} exactly, or a bare name admitted in one group only. A
     * bare name admitted in several groups is ambiguous and refused, never resolved to whichever is found first (FM-7).
     */
    private java.util.Map.Entry<ProcessorName, ProcessorRegistration> admitted(String processorName) {
        int slash = processorName.indexOf('/');
        String group = slash >= 0 ? com.telamin.mongoose.service.audit.AuditCaptureIdentity.decode(processorName.substring(0, slash)) : null;
        String name = slash >= 0 ? com.telamin.mongoose.service.audit.AuditCaptureIdentity.decode(processorName.substring(slash + 1)) : processorName;
        java.util.Map.Entry<ProcessorName, ProcessorRegistration> found = null;
        java.util.List<String> groups = new java.util.ArrayList<>();
        for (var entry : reservedProcessorNames.entrySet()) {
            if (!entry.getKey().name().equals(name)) continue;
            if (group != null && !entry.getKey().group().equals(group)) continue;
            found = entry;
            groups.add(entry.getKey().group());
        }
        if (groups.size() > 1) {
            throw new IllegalArgumentException("processor '" + name + "' is ambiguous: use one of " + groups.stream()
                    .map(groupName -> com.telamin.mongoose.service.audit.AuditCaptureIdentity.selector(groupName, name))
                    .sorted().toList());
        }
        return found;
    }

    /** Build a processor from its supplier and wire it into the server (audit, perf monitor, capture). */
    private NamedEventProcessor buildNamedEventProcessor(String processorName, Supplier<DataFlow> feedConsumer,
                                                         ComposingEventProcessorAgentRunner composingEventProcessorAgentRunner, ProcessorRegistration registration) {
        DataFlow eventProcessor = feedConsumer.get();
        eventProcessor.setAuditLogProcessor(logRecordListener);
        // Auto-bind the PerformanceMonitorAudit (if present) to the YAML
        // processor name. Without this the audit's counter labels use
        // whatever string the SEP author passed to the ctor — which is
        // usually a different namespace from the YAML processorName and
        // breaks any UI / metric that joins the two by name.
        applyProcessorNameToPerfMonAuditor(eventProcessor, processorName);

        // Attach the audit-capture service to this processor. NoOp when
        // capture is disabled; the Chronicle impl remembers the DataFlow
        // so a later start(name) call can install a LogRecordListener
        // without the runtime needing to hand the DataFlow over again.
        // Hand the capture service the listener this server configured, so it can fan out to it
        // and restore it on stop. Taken here, at attach: logRecordListener is a static that each
        // bootServer call overwrites, so reading it later would restore another server's listener.
        // mongoose#46: the capture service changes this processor's audit sink on the group's own thread
        var captureIdentity = new com.telamin.mongoose.service.audit.AuditCaptureIdentity(
                composingEventProcessorAgentRunner.group().roleName(), processorName, registration.generation());
        try {
            auditCaptureService.attachScoped(eventProcessor, captureIdentity, logRecordListener,
                    composingEventProcessorAgentRunner.group()::runOnAgentThread);
            if (auditCaptureConfig != null && auditCaptureConfig.getAutoStart() != null
                    && (auditCaptureConfig.getAutoStart().contains(processorName)
                        || auditCaptureConfig.getAutoStart().contains(captureIdentity.selector()))) {
                try {
                    auditCaptureService.startScoped(captureIdentity);     // on the group's thread: sent, applied after the add
                } catch (RuntimeException notSent) {
                    // a capture that cannot be started is not a reason to fail the processor's add (review of PR 5, finding 6)
                    log.warning("audit-capture autoStart for '" + processorName + "' was not sent: " + notSent);
                }
            }
            if (isStarted()) {
                log.info("init event processor in already started server processor:'" + eventProcessor + "'");
    //                eventProcessor.setAuditLogLevel(EventLogControlEvent.LogLevel.INFO);
            }
            return new NamedEventProcessor(processorName, eventProcessor);
        } catch (RuntimeException | Error failed) {
            // Until the wrapper is returned the group cannot own/release this attachment (e.g. user toString throws).
            try {
                auditCaptureService.detach(captureIdentity.group(), processorName, eventProcessor);
            } catch (RuntimeException | Error cleanupFailed) {
                if (cleanupFailed != failed) failed.addSuppressed(cleanupFailed);
            }
            throw failed;
        }
    }

    /**
     * Look up the conventional {@code perfMon} auditor on the processor and,
     * if it's a {@link com.telamin.mongoose.service.counters.PerformanceMonitorAudit},
     * (a) align its counter-label prefix with the YAML processor name and
     * (b) bind it to the processor's own {@code clock} auditor as the
     * latency time source — so latency samples use the same replay-safe,
     * data-driven clock that the rest of the SEP uses, rather than the
     * static {@code Clock.DEFAULT_CLOCK} fallback.
     *
     * <p>Silent no-op when the auditor is absent (the user simply didn't
     * enable performance monitoring on this processor) or is some other
     * type.
     */
    private static void applyProcessorNameToPerfMonAuditor(DataFlow eventProcessor, String processorName) {
        try {
            Object auditor = eventProcessor.getAuditorById("perfMon");
            if (auditor instanceof com.telamin.mongoose.service.counters.PerformanceMonitorAudit pm) {
                pm.setProcessorName(processorName);
                // Bind the processor's clock as the latency time source.
                // Each generated SEP has a "clock" auditor; using it (rather
                // than Clock.DEFAULT_CLOCK) keeps latency samples coherent
                // with the processor's replay/data-driven clock policy.
                try {
                    Object clockAuditor = eventProcessor.getAuditorById("clock");
                    if (clockAuditor instanceof com.telamin.fluxtion.runtime.time.Clock clock) {
                        pm.setTimeSource(clock::getWallClockTime);
                    }
                } catch (NoSuchFieldException | IllegalAccessException ignored) {
                    // No "clock" on this processor — leave the auditor with
                    // its default time source (Clock.DEFAULT_CLOCK).
                }
            }
        } catch (NoSuchFieldException | IllegalAccessException ignored) {
            // No "perfMon" auditor — performance monitoring not wired on this
            // processor. Counter writes go to the no-op service and stay
            // silent, which is the documented zero-overhead default.
        }
    }

    /**
     * Get a snapshot of registered event processors grouped by processor group name.
     *
     * @return map of group name to the collection of named event processors in that group
     */
    @Override
    public Map<String, Collection<NamedEventProcessor>> registeredProcessors() {
        HashMap<String, Collection<NamedEventProcessor>> result = new HashMap<>();
        composingEventProcessorAgents.entrySet().forEach(entry -> {
            result.put(entry.getKey(), entry.getValue().group().registeredEventProcessors());
        });
        return result;
    }


    /**
     * Stop and remove the event processor admitted as {@code processorName} in the group when this is called; a
     * processor that replaces it later is not stopped. Off an agent thread, on a running group, waits up to
     * {@link MongooseServerConfig#getControlWaitMillis()} for the stop to apply; after a timeout it returns, and the stop
     * still applies. On an agent thread, or when the group has not started, returns once the stop is queued. Does
     * nothing when no such group exists or nothing is admitted under the name.
     *
     * @param groupName     the processor group containing the processor
     * @param processorName the unique name of the processor to stop
     * @throws IllegalStateException if the stop cannot enter a full mailbox before its admission deadline or the
     *                               group's full-mailbox timeout. Nothing is stopped.
     */
    @Override
    public void stopProcessor(String groupName, String processorName) {
        long deadline = controlDeadline(controlWaitMillis());
        log.info("stopProcessor:" + processorName + " in group:" + groupName);
        // design PR 3: wait for the outcome where waiting is safe; a timeout detaches, the stop still applies
        com.telamin.mongoose.control.ControlRequest request = sendStop(groupName, processorName, deadline);
        refuseIfNotAdmitted(request, "processor '" + processorName + "' in group '" + groupName + "' was not stopped");
        awaitWhereSafe(groupName, request, deadline);
    }

    /** Send a stop bound, now, to the registration admitted under the name; null when nothing is admitted. */
    private com.telamin.mongoose.control.ControlRequest sendStop(String groupName, String processorName, long deadline) {
        var processorAgent = composingEventProcessorAgents.get(groupName);
        if (processorAgent == null) return null;
        ProcessorName reservation = new ProcessorName(groupName, processorName);
        ProcessorRegistration registration = reservedProcessorNames.get(reservation);
        if (registration == null) return null;
        // A stop belongs to this accepted add, including before its supplier runs. The name is released by the control
        // processor's ReleaseName effect when the stop is applied (the registration's own releaser), never by the reply:
        // a stop refused for a full mailbox is replied too, and its processor keeps running (final review, finding 4)
        return processorAgent.group().removeEventProcessorByName(processorName, registration, null,
                safeToWait(groupName) ? deadline : System.nanoTime());
    }

    /**
     * Start a previously registered service by name.
     * <p>
     * If the service is not registered, this is a no-op.
     *
     * @param serviceName the unique service name to start
     */
    @Override
    public void startService(String serviceName) {
        log.info("start service:" + serviceName);
        java.util.concurrent.locks.Lock read = admitServiceChange();
        if (read == null) throw new IllegalStateException("server is stopping: service '" + serviceName + "' was not started");
        try {
            // The admission barrier owns this in-progress callback when shutdown starts.
            Service<?> service = registeredServices.get(serviceName);
            if (service == null) return;
            service.start();
            flipServiceUp(serviceName, 1);
        } finally {
            read.unlock();
        }
    }

    /**
     * Stop a previously registered service by name.
     * <p>
     * If the service is not registered, this is a no-op.
     *
     * @param serviceName the unique service name to stop
     */
    @Override
    public void stopService(String serviceName) {
        log.info("stop service:" + serviceName);
        java.util.concurrent.locks.Lock read = admitServiceChange();
        if (read == null) throw new IllegalStateException("server is stopping: service '" + serviceName + "' was not stopped");
        try {
            Service<?> service = registeredServices.get(serviceName);
            if (service == null) return;
            service.stop();
            flipServiceUp(serviceName, 0);
        } finally {
            read.unlock();
        }
    }

    /**
     * Set the {@code service.{name}.up} gauge. No-op when the counters
     * service isn't operational — keeps this method cheap on the cold path
     * of start/stopService regardless of the performance-monitoring flag.
     */
    private void flipServiceUp(String serviceName, long value) {
        try {
            updateServiceGauge(serviceName, value);
        } catch (RuntimeException unavailable) {
            log.log(java.util.logging.Level.WARNING, "service gauge unavailable: " + serviceName, unavailable);
        }
    }

    private void updateServiceGauge(String serviceName, long value) {
        Service<?> countersSvc = registeredServices.get(
                com.telamin.mongoose.service.counters.MongooseCountersService.SERVICE_NAME);
        if (countersSvc == null) return;
        var counters = (com.telamin.mongoose.service.counters.MongooseCountersService) countersSvc.instance();
        if (!counters.isOperational()) return;
        counters.counter(com.telamin.mongoose.internal.DefaultMongooseHealth.upGaugeLabel(serviceName))
                .setOrdered(value);
    }

    /**
     * Get the registry of services by name.
     *
     * @return a read-only view of service name to service instance (design D4: the registry is changed only through
     *         registerService/removeService, under the service lock)
     */
    @Override
    public Map<String, Service<?>> registeredServices() {
        return Collections.unmodifiableMap(registeredServices);
    }

    /** Records a configured pipe so {@link #registeredPipes()} can
     *  return it. Called by {@code ServerConfigurator} after both
     *  underlying service registrations succeed. */
    public void recordPipeRegistration(PipeRegistration registration) {
        registeredPipes.add(registration);
    }

    @Override
    public List<PipeRegistration> registeredPipes() {
        return Collections.unmodifiableList(new ArrayList<>(registeredPipes));
    }

    /**
     * Initialize the server components and wire dependencies.
     * <p>
     * Prepares services, agent groups, the event flow manager, and the service registry.
     * Safe to call once before {@link #start()}.
     */
    public void init() {
        lifecycleManager.init(registeredServices, registeredAgentServices, flowManager, serviceRegistry);
    }

    /**
     * Start all configured components and agent groups.
     * <p>
     * Launches agent-hosted services and processor groups, then starts services and marks the server as running.
     *
     * @throws RuntimeException if startup fails
     */
    @SneakyThrows
    public void start() {
        if (!lifecycleState.compareAndSet(LifecycleState.NEW, LifecycleState.STARTING)) {
            throw new IllegalStateException("server cannot start: it is " + lifecycleState.get()
                    + " (a server starts once and is not restarted after stop)");
        }
        var serviceGroups = dedicatedWorkers();
        var processorGroups = processorGroups();
        long startupTimeoutMillis = mongooseServerConfig == null
                ? MongooseServerConfig.DEFAULT_STARTUP_TIMEOUT_MILLIS
                : mongooseServerConfig.getStartupTimeoutMillis();
        try {
            startupThread = Thread.currentThread();
            if (!coHostedServiceAgents.isEmpty() && processorGroups.size() > 1) {
                // Only the initial boot cohort participates, after its leading CoHost intents.
                // No control reply, service lock or runner launch depends on crossing this fence.
                var ready = new java.util.concurrent.CountDownLatch(processorGroups.size());
                processorGroups.values().forEach(runner -> {
                    var owner = (ComposingEventProcessorAgent) runner.getGroup();
                    owner.beforeProcessorStart(() -> {
                        ready.countDown();
                        long end = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(startupTimeoutMillis);
                        try {
                            while (!ready.await(5, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                                if (isStopRequested() || System.nanoTime() - end >= 0) {
                                    throw new IllegalStateException("configured feed startup incomplete: " + owner.roleName());
                                }
                            }
                        } catch (InterruptedException cancelled) {
                            throw new IllegalStateException("configured feed startup cancelled", cancelled);
                        }
                    });
                });
            }
            lifecycleManager.start(registeredServices, serviceGroups, processorGroups, flowManager, registeredAgentServices,
                    startupTimeoutMillis);
            awaitCoHosts(startupTimeoutMillis);
            lifecycleManager.completeHostStartup(() -> {
                coHostStartCompleted = true;
                coHostedServiceAgents.values().forEach(ComposingServiceAgent::startComplete);
            });
        } catch (Throwable t) {
            if (isStopRequested() && !(t.getMessage() != null && t.getMessage().startsWith(LifecycleManager.STOPPED_DURING_START))) {
                throw new IllegalStateException(LifecycleManager.STOPPED_DURING_START, t);
            }
            throw t;   // the state stays STARTING: stop() still cleans up what a failed start left running
        } finally {
            startupThread = null;
        }
        // Flip the per-service "up" gauge to 1 for every service that's been
        // started via the lifecycle manager. The startService() entry point
        // handles per-call flips; this covers the global start() path that
        // the lifecycle uses on boot.
        for (String name : registeredServices.keySet()) {
            flipServiceUp(name, 1);
        }
        // a stop that landed while starting has already shut everything down: never mark that server started
        if (!lifecycleState.compareAndSet(LifecycleState.STARTING, LifecycleState.STARTED)) {
            throw new IllegalStateException(LifecycleManager.STOPPED_DURING_START);
        }

        // Pick up any event processor groups registered DURING service.start() — e.g. by
        // svc-loader-yaml's EventHandlerLoader, which calls addEventProcessor() from inside
        // its own start() hook. Those groups land in composingEventProcessorAgents after
        // the processorGroups snapshot above has already been passed to LifecycleManager,
        // so without this pass their agent thread would never be started and the loaded
        // processor would receive no events.
        for (var entry : composingEventProcessorAgents.entrySet()) {
            String groupName = entry.getKey();
            var runner = entry.getValue();
            if (!isStarted()) {
                log.info("server stopped after startup; skipping remaining late processor groups");
                return;
            }
            if (runner.groupRunner().thread() == null) {
                log.info("late-starting event processor agent registered during boot: " + groupName);
                try {
                    lifecycleManager.startAgent(runner.groupRunner());
                } catch (IllegalStateException refused) {
                    if (!isStopRequested()) throw refused;
                    log.info("server stopped after startup; skipping late processor group " + groupName);
                    return;
                }
            }
        }
        warnUnknownOverloadGroups();
    }

    /**
     * Set the hook called when a never-drop queue latches on a feed whose overload settings turn the kill switch on
     * (telaminai/mongoose#79, D5). Off by default. Each feed runs its hooks on its own daemon thread, so a hook that
     * blocks never holds up another feed's; a hook set after a queue latched is called for that latch. Null removes it.
     */
    public void setOverloadKillSwitch(com.telamin.mongoose.dispatch.OverloadKillSwitch killSwitch) {
        flowManager.setOverloadKillSwitch(killSwitch);
    }

    /**
     * Operator clear of feed {@code feedName}'s overload health (#79, D4): its DEGRADED and LATCHED queues return to UP.
     * Returns how many queues were cleared, or -1 when there is no such feed. Admin command {@code overload.clear}.
     */
    public int clearOverloadState(String feedName) {
        return flowManager.clearOverloadState(feedName);
    }

    /**
     * Whether the named feeds, or every feed when none is named, have settled (docs/design/feed-caught-up.md): each
     * reporting feed {@code CAUGHT_UP} or {@code END_OF_STREAM} and every subscriber queue dispatched up to the position
     * it was reported at. Feeds whose source cannot tell are listed as fallback feeds, for the caller's own heuristic.
     * Admin command {@code feed.status [--json] [feed ...]}.
     *
     * @throws IllegalArgumentException naming a feed that is not registered
     */
    public com.telamin.mongoose.service.feedstatus.FeedStatusReport feedStatus(String... feedNames) {
        return flowManager.feedStatus(java.util.Arrays.asList(feedNames));
    }

    /**
     * Hold acknowledgement of {@code feedName}'s items on {@code processorGroup}'s queue until the processor's state is
     * durable (docs/design/feed-delivery.md, section 5); also the {@code ProcessingCheckpointService} service.
     */
    public com.telamin.mongoose.service.delivery.ProcessingCheckpoint processingCheckpoint(String feedName,
                                                                                           String processorGroup) {
        return flowManager.processingCheckpoint(feedName, processorGroup);
    }

    /** Per feed and queue, the overload state (#79). Admin command {@code overload.status}. */
    public java.util.Map<String, java.util.Map<String, com.telamin.mongoose.dispatch.OverloadState>> overloadStates() {
        return flowManager.overloadStates();
    }

    /**
     * #79 review finding 6: an overload override keyed by a group that has bound no queue and is not a processor group
     * of this server is almost certainly a misspelt or renamed group; its queues would silently get the feed default.
     * Warned once per (feed, group), after start. Also warns when a feed turns the kill switch on and no
     * hook is set.
     */
    private void warnUnknownOverloadGroups() {
        if (flowManager.overloadKillSwitch() == null && !flowManager.killSwitchFeeds().isEmpty()) {
            log.warning("overload kill switch enabled for feeds " + flowManager.killSwitchFeeds()
                    + " but no hook is set (MongooseServer.setOverloadKillSwitch): it will not fire");
        }
        flowManager.unboundOverloadOverrides().forEach((feed, groups) -> groups.forEach(group -> {
            if (!composingEventProcessorAgents.containsKey(group)) {
                log.warning("feed '" + feed + "': overload override for subscriber group '" + group + "' matches no "
                        + "processor group of this server and has bound no queue; check the group name");
            }
        }));
    }

    /**
     * Get an unmodifiable view of all services currently registered.
     *
     * @return unmodifiable collection of registered services
     */
    public Collection<Service<?>> servicesRegistered() {
        return Collections.unmodifiableCollection(registeredServices.values());
    }

    /**
     * Resolve the configured CPU core id for a given agent group name, if any.
     * Returns null when no core pinning is configured for the agent.
     */
    public Integer resolveCoreIdForAgentName(String agentName) {
        if (mongooseServerConfig == null || mongooseServerConfig.getAgentThreads() == null) return null;
        return mongooseServerConfig.getAgentThreads().stream()
                .filter(t -> agentName != null && agentName.equals(t.getAgentName()))
                .map(com.telamin.mongoose.config.ThreadConfig::getCoreId)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /**
     * Stops the server and all its components, in order (mongoose#56): the feeds stop (agent groups hosting only feeds
     * close, feeds sharing a group with other services are taken off it, then every event source is stopped and torn
     * down); events already queued to processors drain, bounded by
     * {@link MongooseServerConfig#getShutdownDrainTimeoutMillis()}; each processor group stops and tears down its
     * processors on its own thread; then the remaining agent hosted services and registered services stop.
     * <p>
     * As {@link #shutdown()}, discarding its {@link StopResult}. Called from an ordinary thread, it returns when the
     * server has stopped or when {@link MongooseServerConfig#getShutdownTimeoutMillis()} runs out, whichever is first; a
     * stop that ran out leaves the server STOPPING, and calling stop again resumes it. A call that races an in-progress
     * stop waits for it, within its own deadline. Called from one of the server's own agent threads (a processor's event
     * handler, an admin command, an agent hosted service), or from a synchronous startup callback, it cannot wait for
     * itself: it hands the stop to a new
     * {@code mongoose-server-stop} thread and returns at once. Use {@link #awaitStopped(long, java.util.concurrent.TimeUnit)} from another
     * thread to wait for it to finish.
     */
    public void stop() {
        shutdown();
    }

    /**
     * Stop the server, as {@link #stop()}, and say what the stop achieved (design "Bounded shutdown"). The whole stop
     * is bounded by {@link MongooseServerConfig#getShutdownTimeoutMillis()}. A stop that runs out returns an incomplete
     * result naming what is still running, leaves the services a running processor group may use running, and the server
     * stays STOPPING; calling stop again resumes it. Called on one of the server's own threads, the stop is handed to a
     * {@code mongoose-server-stop} thread and the result says so.
     */
    public StopResult shutdown() {
        return shutdownReport().result();
    }

    /** Same shutdown, returning warnings paired with this attempt's result. */
    public ShutdownReport shutdownReport() {
        // a thread that cannot wait for the stop: an agent thread, a startup or stop callback, or one inside an add
        // holding the admission lock (the stop's barrier needs the write lock, and a read lock cannot be upgraded)
        boolean onAgentThread = isServerAgentThread(Thread.currentThread()) || Thread.currentThread() == startupThread
                || Thread.currentThread() == stopThread || Thread.currentThread() == auditStopThread
                || lifecycleManager.isStopHelper(Thread.currentThread())
                || admission.getReadHoldCount() > 0;
        while (true) {
            LifecycleState state = lifecycleState.get();
            if (state == LifecycleState.NEW) {
                if (!lifecycleState.compareAndSet(LifecycleState.NEW, LifecycleState.STOPPING_BEFORE_START)) continue;
                break;
            }
            if (state == LifecycleState.STOPPED) {
                return lastReport;
            }
            if (state == LifecycleState.STOPPING || state == LifecycleState.STOPPING_BEFORE_START) {
                log.info("server stop already in progress, or incomplete and resumed");
                // on an ordinary thread: wait for the attempt in progress, then resume it if it ran out
                if (!onAgentThread) return runOrderedStop();
                // an incomplete attempt is resumed by nobody unless this hands it on (review of PR 2, finding 1)
                return handOffStop();
            }
            // STARTING (a start in progress, or one that failed) or STARTED
            if (lifecycleState.compareAndSet(state, LifecycleState.STOPPING)) {
                break;
            }
        }
        if (onAgentThread) {
            log.info("stop called on lifecycle or agent thread " + Thread.currentThread().getName()
                    + ", running the ordered shutdown on a separate thread");
            return handOffStop();
        }
        return runOrderedStop();
    }

    /** True while a handed-off stop thread is running or about to: one is enough, as attempts are serialised. */
    private final java.util.concurrent.atomic.AtomicBoolean handedOffStopRunning = new java.util.concurrent.atomic.AtomicBoolean();

    private ShutdownReport handOffStop() {
        if (handedOffStopRunning.compareAndSet(false, true)) {
            Thread stopper = new Thread(() -> {
                try {
                    runOrderedStop();
                } finally {
                    handedOffStopRunning.set(false);
                }
            }, "mongoose-server-stop");
            stopper.setDaemon(false);
            stopper.start();
        }
        return new ShutdownReport(StopResult.handedOffToStopThread(), java.util.List.of());
    }

    /** The result of the last stop attempt, or null if none has run. */
    public StopResult lastStopResult() {
        var report = lastReport;
        return report == null ? null : report.result();
    }

    /** Last published attempt, or null before the first attempt finishes. */
    public ShutdownReport lastShutdownReport() {
        return lastReport;
    }

    /** True once {@link #start()} has completed and until {@link #stop()} begins. */
    public boolean isStarted() {
        return lifecycleState.get() == LifecycleState.STARTED;
    }

    private boolean isStopRequested() {
        LifecycleState state = lifecycleState.get();
        return state == LifecycleState.STOPPING || state == LifecycleState.STOPPING_BEFORE_START
                || state == LifecycleState.STOPPED;
    }

    /**
     * Wait, at most {@code timeout}, for a stop to finish: useful after a {@link #stop()} that was called on an agent
     * thread and so returned before the server had stopped.
     *
     * @return true once the ordered shutdown has completed, false if it has not (or no stop was requested) in time;
     *         an incomplete stop leaves this false until a later stop completes
     */
    public boolean awaitStopped(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
        return stopCompleted.await(timeout, unit);
    }

    /** One stop attempt at a time; a concurrent caller waits for it, then resumes it if it ran out. */
    private ShutdownReport runOrderedStop() {
        long timeoutMillis = mongooseServerConfig == null
                ? MongooseServerConfig.DEFAULT_SHUTDOWN_TIMEOUT_MILLIS
                : mongooseServerConfig.getShutdownTimeoutMillis();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMillis));
        boolean interrupted = Thread.interrupted();
        boolean acquired = false;
        try {
            acquired = stopAttempt.tryLock(remainingStopNanos(deadline), java.util.concurrent.TimeUnit.NANOSECONDS);
            if (!acquired) return blockedStop("another shutdown attempt is still running");
            if (lifecycleState.get() == LifecycleState.STOPPED) {
                return lastReport;
            }
            // admission barrier: an add that passed its STOPPING check before the flip has finished creating its group
            // once this returns, so the snapshot below includes it; every later add sees STOPPING and is refused
            if (!admission.writeLock().tryLock(remainingStopNanos(deadline), java.util.concurrent.TimeUnit.NANOSECONDS)) {
                return lastReport = blockedStop("an admitted operation has not returned");
            }
            admission.writeLock().unlock();
            stopThread = Thread.currentThread();
            coHostedServiceAgents.values().forEach(g -> g.closeDeadline(deadline));
            composingServiceAgents.values().forEach(r -> r.group().closeDeadline(deadline));
            StopResult result;
            try {
                long drainTimeoutMillis = mongooseServerConfig == null
                        ? MongooseServerConfig.DEFAULT_SHUTDOWN_DRAIN_TIMEOUT_MILLIS
                        : mongooseServerConfig.getShutdownDrainTimeoutMillis();
                if (lifecycleState.get() == LifecycleState.STOPPING_BEFORE_START) {
                    var owners = new HashMap<>(coHostedServiceAgents);
                    composingServiceAgents.forEach((name, runner) -> {
                        if (runner.group().unstartedStaging()) owners.put(name, runner.group());
                    });
                    result = lifecycleManager.closeBeforeStart(processorGroups(),
                            shutdownServices(false), deadline, owners);
                } else {
                    result = lifecycleManager.stop(true, processorGroups(),
                            serviceGroupsForStop(), shutdownServices(), flowManager, drainTimeoutMillis,
                            java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remainingStopNanos(deadline)));
                }
            } catch (RuntimeException | Error e) {
                log.log(java.util.logging.Level.WARNING, "server stop failed; it stays STOPPING and may be resumed", e);
                result = StopResult.incomplete(null, java.util.List.of("<stop failed: " + e + ">"), java.util.List.of());
            } finally {
                stopThread = null;
            }
            // A failed callback on a joined agent is not a live thread. Preserve the outcome,
            // but do not strand unrelated sinks, audit capture or other services on every retry.
            var warnings = shutdownWarnings();
            if (result.complete()) {
                // the processors have stopped: close every audit capture still recording, so its queue is flushed and
                // closed rather than left open until the JVM exits
                if (auditStopThread == null) {
                    auditStopThread = new Thread(() -> {
                        try {
                            auditCaptureService.stopAll();
                        } catch (Throwable e) {
                            auditStopFailure = e;
                            log.log(java.util.logging.Level.WARNING, "audit capture could not be stopped at server stop", e);
                        }
                    }, "mongoose-stop-audit-capture");
                    auditStopThread.setDaemon(true);
                    auditStopThread.start();
                }
                long left = remainingStopNanos(deadline);
                if (auditStopThread.isAlive() && left > 0) {
                    java.util.concurrent.TimeUnit.NANOSECONDS.timedJoin(auditStopThread, left);
                }
                if (auditStopThread.isAlive()) {
                    return lastReport = new ShutdownReport(StopResult.incomplete(null, java.util.List.of("<audit capture stopping>"),
                            java.util.List.of()), warnings);
                }
                if (auditStopFailure != null) {
                    return lastReport = new ShutdownReport(StopResult.incomplete(null,
                            java.util.List.of("<audit capture stop failed: " + auditStopFailure + ">"),
                            java.util.List.of()), warnings);
                }
                lastReport = new ShutdownReport(result, warnings);            // before the latch: a woken awaitStopped reads this attempt
                lifecycleState.set(LifecycleState.STOPPED);
                stopCompleted.countDown();
                replyExecutor.shutdown();           // queued completions still run; later ones get a thread of their own
            } else {
                result = result.withHeldNames(heldNames());
                log.warning("server stop incomplete: " + result);
                lastReport = new ShutdownReport(result, warnings);
            }
            return lastReport;
        } catch (InterruptedException e) {
            interrupted = true;
            var blocked = blockedStop("shutdown wait was interrupted");
            if (acquired) lastReport = blocked;
            return blocked;
        } finally {
            if (acquired) stopAttempt.unlock();
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Names still reserved by a dead group or a quarantined processor (issue #77, M4): reported, never released. */
    private java.util.List<StopResult.HeldName> heldNames() {
        java.util.List<StopResult.HeldName> held = new java.util.ArrayList<>();
        reservedProcessorNames.forEach((reservation, registration) -> {
            var runner = composingEventProcessorAgents.get(reservation.group());
            if (runner == null) return;
            var group = runner.group();
            String quarantine = group.quarantinedProcessors().get(reservation.name());
            if (quarantine != null) {
                held.add(new StopResult.HeldName(reservation.group(), reservation.name(), registration.generation(),
                        "quarantined: " + quarantine));
            } else if (group.control().state() == com.telamin.mongoose.control.ControlDriver.GroupState.DEAD) {
                held.add(new StopResult.HeldName(reservation.group(), reservation.name(), registration.generation(),
                        "group dead"));
            }
        });
        held.sort(java.util.Comparator.comparing(StopResult.HeldName::group).thenComparing(StopResult.HeldName::name));
        return held;
    }

    private static long remainingStopNanos(long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }

    private java.util.List<String> shutdownWarnings() {
        var warnings = new java.util.ArrayList<String>();
        composingServiceAgents.values().forEach(r -> r.group().collectCloseWarnings(warnings));
        coHostedServiceAgents.values().forEach(g -> g.collectCloseWarnings(warnings));
        composingEventProcessorAgents.forEach((name, runner) -> {
            if (runner.group().peerWaitFailed()) warnings.add(name + ": peer release not confirmed");
        });
        lifecycleManager.collectWarnings(warnings);
        flowManager.collectStopWarnings(warnings);
        warnings.sort(String::compareTo);
        return warnings;
    }

    private ShutdownReport blockedStop(String reason) {
        java.util.List<String> groups = new java.util.ArrayList<>(composingEventProcessorAgents.keySet());
        groups.addAll(composingServiceAgents.keySet());
        groups.addAll(coHostedServiceAgents.keySet());
        return new ShutdownReport(StopResult.incomplete(reason, groups,
                new java.util.ArrayList<>(registeredServices.keySet())), shutdownWarnings());
    }

    private void awaitStopCompletedUninterruptibly() {
        boolean interrupted = false;
        while (true) {
            try {
                stopCompleted.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** True when {@code thread} runs one of this server's agent groups, including while that group closes. */
    private boolean isServerAgentThread(Thread thread) {
        if (thread == Thread.currentThread() && com.telamin.mongoose.control.AgentThreads.isAgentOf(this)) return true;
        for (ComposingEventProcessorAgentRunner runner : composingEventProcessorAgents.values()) {
            if (runner.groupRunner().thread() == thread) return true;
        }
        for (ComposingWorkerServiceAgentRunner runner : composingServiceAgents.values()) {
            if (runner.groupRunner().thread() == thread) return true;
        }
        return false;
    }

    /**
     * Callback invoked when the AdminCommandRegistry service is registered.
     * <p>
     * This method can be used to perform any server-side initialization or wiring
     * related to administrative command handling once the admin registry becomes available.
     *
     * @param adminCommandRegistry the admin command registry service instance
     * @param name                 the registered service name
     */
    @ServiceRegistered
    public void adminClient(AdminCommandRegistry adminCommandRegistry, String name) {
        log.info("adminCommandRegistry registered:" + name);
    }
}
