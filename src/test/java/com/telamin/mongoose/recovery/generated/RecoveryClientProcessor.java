/*
 * SPDX-FileCopyrightText: © 2026 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 * GENERATED from src/test/fluxtion/recovery-processor.xml.
 * Regenerate with: mvn -o -Pregen process-test-classes
 */
package com.telamin.mongoose.recovery.generated;

import com.telamin.fluxtion.runtime.CloneableDataFlow;
import com.telamin.fluxtion.runtime.DataFlow;
import com.telamin.fluxtion.runtime.annotations.ExportService;
import com.telamin.fluxtion.runtime.annotations.OnEventHandler;
import com.telamin.fluxtion.runtime.audit.Auditor;
import com.telamin.fluxtion.runtime.audit.EventLogControlEvent;
import com.telamin.fluxtion.runtime.audit.EventLogControlEvent.LogLevel;
import com.telamin.fluxtion.runtime.audit.EventLogManager;
import com.telamin.fluxtion.runtime.audit.NodeNameAuditor;
import com.telamin.fluxtion.runtime.callback.CallbackDispatcherImpl;
import com.telamin.fluxtion.runtime.callback.ExportFunctionAuditEvent;
import com.telamin.fluxtion.runtime.callback.InternalEventProcessor;
import com.telamin.fluxtion.runtime.context.DataFlowContext;
import com.telamin.fluxtion.runtime.describe.DescriptorSupport;
import com.telamin.fluxtion.runtime.describe.ProcessorDescriptor;
import com.telamin.fluxtion.runtime.event.Event;
import com.telamin.fluxtion.runtime.input.EventFeed;
import com.telamin.fluxtion.runtime.input.SubscriptionManager;
import com.telamin.fluxtion.runtime.input.SubscriptionManagerNode;
import com.telamin.fluxtion.runtime.lifecycle.BatchHandler;
import com.telamin.fluxtion.runtime.lifecycle.Lifecycle;
import com.telamin.fluxtion.runtime.node.ForkedTriggerTask;
import com.telamin.fluxtion.runtime.node.MutableDataFlowContext;
import com.telamin.fluxtion.runtime.service.ServiceListener;
import com.telamin.fluxtion.runtime.service.ServiceRegistryNode;
import com.telamin.fluxtion.runtime.time.Clock;
import com.telamin.fluxtion.runtime.time.ClockStrategy.ClockStrategyEvent;
import com.telamin.mongoose.recovery.RecoveryProbeNode;
import com.telamin.mongoose.recovery.RecoveryProbeNode.Input;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 *
 *
 * <pre>
 * generation time           : Not available
 * api version               : 1.2.0
 * analyser version          : 1.1.0
 * target generator version  : 1.1.0
 * </pre>
 *
 * Event classes supported:
 *
 * <ul>
 *   <li>com.telamin.fluxtion.runtime.audit.EventLogControlEvent
 *   <li>com.telamin.fluxtion.runtime.time.ClockStrategy.ClockStrategyEvent
 *   <li>com.telamin.mongoose.recovery.RecoveryProbeNode.Input
 * </ul>
 *
 * @author Greg Higgins
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public class RecoveryClientProcessor
    implements CloneableDataFlow<RecoveryClientProcessor>,
        /*--- @ExportService start ---*/
        @ExportService ServiceListener,
        /*--- @ExportService end ---*/
        DataFlow,
        InternalEventProcessor,
        BatchHandler,
        com.telamin.fluxtion.runtime.node.NodeNameLookup {

  //Node declarations
  private final transient CallbackDispatcherImpl callbackDispatcher = new CallbackDispatcherImpl();
  public final transient Clock clock = new Clock();
  public final transient EventLogManager eventLogger = new EventLogManager();
  public final transient NodeNameAuditor nodeNameLookup = new NodeNameAuditor();
  private final transient SubscriptionManagerNode subscriptionManager =
      new SubscriptionManagerNode();
  private final transient MutableDataFlowContext context =
      new com.telamin.fluxtion.runtime.node.MutableDataFlowContext(
          nodeNameLookup, callbackDispatcher, subscriptionManager, callbackDispatcher);;
  public final transient RecoveryProbeNode handler = new RecoveryProbeNode();
  public final transient ServiceRegistryNode serviceRegistry = new ServiceRegistryNode();
  private final transient ExportFunctionAuditEvent functionAudit = new ExportFunctionAuditEvent();
  //Dirty flags
  private boolean initCalled = false;
  private boolean processing = false;
  private boolean buffering = false;
  //set while a failed call is closed: raised events are queued and discarded, the other entry points refuse
  private boolean closing = false;
  //the stop() calls nodes asked for in an event that have not run yet: each still runs, in turn, if the event fails
  private int stopsAsked = 0;
  //change report: whether anything changed in the most recent call, read by changedOnLastRun()
  private boolean changedAcc = true;
  //M50/W1 - written by CallbackDispatcherImpl when it queues, cleared when it drains empty. Read on
  //the event path instead of walking processor->dispatcher->ArrayDeque to be told the queue is empty.
  //Measured saving on a 3-event-type graph: 0.098ns of a 5.61ns event on a JIT; nothing on native+PGO.
  private boolean callbacksPending = false;

  //Filter constants

  //Self-description of the embeddable surface — see ProcessorDescriptor
  private static final ProcessorDescriptor DESCRIPTOR =
      DescriptorSupport.of(
          RecoveryClientProcessor.class,
          RecoveryClientProcessor::new,
          new ProcessorDescriptor.Input[] {
            new ProcessorDescriptor.Input(
                "Input", "com.telamin.mongoose.recovery.RecoveryProbeNode.Input", false)
          },
          new ProcessorDescriptor.Sink[] {},
          new ProcessorDescriptor.Service[] {},
          new DescriptorSupport.Meta(
              null,
              "1.1.0",
              "508ffe3cb1af34f5603d624be72b5d219ea9ab4f0a983084f7e398d45e9fc3d8",
              null));

  @Override
  public ProcessorDescriptor getDescriptor() {
    return DESCRIPTOR;
  }

  //unknown event handler
  private Consumer unKnownEventHandler = (e) -> {};

  public RecoveryClientProcessor(Map<Object, Object> contextMap) {
    if (context != null) {
      context.replaceMappings(contextMap);
    }
    eventLogger.setClearAfterPublish(false);
    eventLogger.trace = true;
    eventLogger.printEventToString = true;
    eventLogger.printThreadName = true;
    eventLogger.traceLevel = LogLevel.INFO;
    eventLogger.clock = clock;
    eventLogger.binaryRecord = false;
    eventLogger.recordEndTime = true;
    context.setClock(clock);
    serviceRegistry.setDataFlowContext(context);
    handler.setContext(context);
    //node auditors
    initialiseAuditor(clock);
    initialiseAuditor(eventLogger);
    initialiseAuditor(nodeNameLookup);
    initialiseAuditor(serviceRegistry);
    if (subscriptionManager != null) {
      subscriptionManager.setSubscribingEventProcessor(this);
    }
    if (context != null) {
      context.setEventProcessorCallback(this);
    }
  }

  public RecoveryClientProcessor() {
    this(null);
  }

  @Override
  @com.telamin.fluxtion.runtime.annotations.Initialise
  public void init() {
    initCalled = true;
    auditEvent(Lifecycle.LifecycleEvent.Init);
    //initialise dirty lookup map
    isDirty("test");
    clock.init();
    afterEvent();
  }

  @Override
  @com.telamin.fluxtion.runtime.annotations.Start
  public void start() {
    if (!initCalled) {
      throw new RuntimeException("init() must be called before start()");
    }
    if (queuedInCycle("start", this::startQueued)) {
      return;
    }
    beforeLifecycle("start");
    processing = true;
    changedAcc = true;
    try {
      startCall();
      callbackDispatcher.dispatchQueuedCallbacks();
    } catch (Throwable t) {
      failedCycle(t);
      throw t;
    } finally {
      processing = false;
    }
  }

  @Override
  @com.telamin.fluxtion.runtime.annotations.StartComplete
  public void startComplete() {
    if (!initCalled) {
      throw new RuntimeException("init() must be called before startComplete()");
    }
    if (queuedInCycle("startComplete", this::startCompleteQueued)) {
      return;
    }
    beforeLifecycle("startComplete");
    processing = true;
    changedAcc = true;
    try {
      startCompleteCall();
      callbackDispatcher.dispatchQueuedCallbacks();
    } catch (Throwable t) {
      failedCycle(t);
      throw t;
    } finally {
      processing = false;
    }
  }

  @Override
  @com.telamin.fluxtion.runtime.annotations.Stop
  public void stop() {
    if (!initCalled) {
      throw new RuntimeException("init() must be called before stop()");
    }
    if (queuedInCycle("stop", this::stopQueued)) {
      stopsAsked++;
      return;
    }
    beforeLifecycle("stop");
    processing = true;
    changedAcc = true;
    try {
      stopCall();
      callbackDispatcher.dispatchQueuedCallbacks();
    } catch (Throwable t) {
      failedCycle(t);
      throw t;
    } finally {
      processing = false;
    }
  }

  @Override
  @com.telamin.fluxtion.runtime.annotations.TearDown
  public void tearDown() {
    if (queuedInCycle("tearDown", this::tearDownCall)) {
      return;
    }
    tearDownCall();
  }

  private void tearDownCall() {
    initCalled = false;
    auditEvent(Lifecycle.LifecycleEvent.TearDown);
    serviceRegistry.tearDown();
    nodeNameLookup.tearDown();
    eventLogger.tearDown();
    clock.tearDown();
    subscriptionManager.tearDown();
    afterEvent();
  }

  private void startCall() {
    auditEvent(Lifecycle.LifecycleEvent.Start);

    afterEvent();
  }

  /**
   * start() as a node of this processor asked for it in an event, run in turn once that event is
   * complete.
   */
  private void startQueued() {
    if (!initCalled) {
      throw new RuntimeException("init() must be called before start()");
    }
    changedAcc = true;
    startCall();
  }

  private void startCompleteCall() {
    auditEvent(Lifecycle.LifecycleEvent.StartComplete);

    afterEvent();
  }

  /**
   * startComplete() as a node of this processor asked for it in an event, run in turn once that
   * event is complete.
   */
  private void startCompleteQueued() {
    if (!initCalled) {
      throw new RuntimeException("init() must be called before startComplete()");
    }
    changedAcc = true;
    startCompleteCall();
  }

  private void stopCall() {
    auditEvent(Lifecycle.LifecycleEvent.Stop);

    afterEvent();
  }

  /**
   * stop() as a node of this processor asked for it in an event, run in turn once that event is
   * complete.
   */
  private void stopQueued() {
    if (stopsAsked > 0) {
      stopsAsked--;
    }
    if (!initCalled) {
      throw new RuntimeException("init() must be called before stop()");
    }
    changedAcc = true;
    stopCall();
  }

  @Override
  public void setContextParameterMap(Map<Object, Object> newContextMapping) {
    context.replaceMappings(newContextMapping);
  }

  @Override
  public void addContextParameter(Object key, Object value) {
    context.addMapping(key, value);
  }

  //EVENT DISPATCH - START
  @Override
  public void onEvent(Object event) {
    processEvent(event);
  }

  private void processEvent(Object event) {
    if (processing) {
      callbackDispatcher.queueReentrantEvent(event);
    } else {
      if (buffering) {
        triggerCalculation();
      }
      processing = true;
      changedAcc = false;
      try {
        onEventInternal(event);
        if (callbacksPending) {
          final boolean sharedBefore = clock.shareReading(true);
          try {
            callbackDispatcher.dispatchQueuedCallbacks();
          } finally {
            clock.shareReading(sharedBefore);
          }
        }
      } catch (Throwable t) {
        failedCycle(t);
        throw t;
      } finally {
        processing = false;
      }
    }
  }

  /**
   * M50/W1 - the dispatcher tells this processor when it has queued work, and when the queue has
   * drained empty. Keeping the answer in a field this processor owns is what lets the event path
   * skip walking into the dispatcher and its ArrayDeque on every event to be told there is nothing
   * to do. The dispatcher owns the WRITE because it sees every queueing path - a node holding the
   * dispatcher directly can queue without this processor ever seeing the call.
   */
  @Override
  public void callbacksPending(boolean pending) {
    callbacksPending = pending;
  }

  @Override
  public void onEventInternal(Object event) {
    if (event instanceof EventLogControlEvent) {
      EventLogControlEvent typedEvent = (EventLogControlEvent) event;
      handleEvent(typedEvent);
    } else if (event instanceof ClockStrategyEvent) {
      ClockStrategyEvent typedEvent = (ClockStrategyEvent) event;
      handleEvent(typedEvent);
    } else if (event instanceof Input) {
      Input typedEvent = (Input) event;
      handleEvent(typedEvent);
    } else {
      unKnownEventHandler(event);
    }
  }

  @OnEventHandler(failBuildIfMissingBooleanReturn = false)
  public void onEvent(EventLogControlEvent event) {
    processEvent(event);
  }

  @OnEventHandler(failBuildIfMissingBooleanReturn = false)
  public void onEvent(ClockStrategyEvent event) {
    processEvent(event);
  }

  @OnEventHandler(failBuildIfMissingBooleanReturn = false)
  public void onEvent(Input event) {
    processEvent(event);
  }

  public void handleEvent(EventLogControlEvent typedEvent) {
    auditEvent(typedEvent);
    //Default, no filter methods
    auditInvocation(
        eventLogger, "eventLogger", "calculationLogConfig", "OnEventHandler", typedEvent);
    eventLogger.calculationLogConfig(typedEvent);
    afterEvent();
  }

  public void handleEvent(ClockStrategyEvent typedEvent) {
    auditEvent(typedEvent);
    //Default, no filter methods
    auditInvocation(clock, "clock", "setClockStrategy", "OnEventHandler", typedEvent);
    clock.setClockStrategy(typedEvent);
    afterEvent();
  }

  public void handleEvent(Input typedEvent) {
    auditEvent(typedEvent);
    //Default, no filter methods
    auditInvocation(handler, "handler", "onInput", "OnEventHandler", typedEvent);
    changedAcc |= handler.onInput(typedEvent);
    afterEvent();
  }
  //EVENT DISPATCH - END

  //EXPORTED SERVICE FUNCTIONS - START
  @Override
  public void deRegisterService(com.telamin.fluxtion.runtime.service.Service<?> arg0) {
    beforeServiceCall(
        "ServiceListener.deRegisterService(Service)", "ServiceListener.deRegisterService(Service)");
    try {
      auditEvent(functionAudit);
      ExportFunctionAuditEvent typedEvent = functionAudit;
      auditInvocation(
          serviceRegistry, "serviceRegistry", "deRegisterService", "ExportService", typedEvent);
      serviceRegistry.deRegisterService(arg0);
      afterServiceCall();
    } catch (Throwable t) {
      failedCycle(t);
      throw t;
    } finally {
      processing = false;
    }
  }

  @Override
  public void registerService(com.telamin.fluxtion.runtime.service.Service<?> arg0) {
    beforeServiceCall(
        "ServiceListener.registerService(Service)", "ServiceListener.registerService(Service)");
    try {
      auditEvent(functionAudit);
      ExportFunctionAuditEvent typedEvent = functionAudit;
      auditInvocation(
          serviceRegistry, "serviceRegistry", "registerService", "ExportService", typedEvent);
      serviceRegistry.registerService(arg0);
      afterServiceCall();
    } catch (Throwable t) {
      failedCycle(t);
      throw t;
    } finally {
      processing = false;
    }
  }
  //EXPORTED SERVICE FUNCTIONS - END

  //EVENT BUFFERING - START
  public void bufferEvent(Object event) {
    if (processing) {
      throw new IllegalStateException(
          closing
              ? "bufferEvent" + " called from an @AfterFailedEvent method"
              : "bufferEvent" + " called inside an event cycle of this processor");
    }
    if (!buffering) {
      changedAcc = false;
    }
    buffering = true;
    processing = true;
    try {
      if (event instanceof EventLogControlEvent) {
        EventLogControlEvent typedEvent = (EventLogControlEvent) event;
        auditEvent(typedEvent);
        auditInvocation(
            eventLogger, "eventLogger", "calculationLogConfig", "OnEventHandler", typedEvent);
        eventLogger.calculationLogConfig(typedEvent);
      } else if (event instanceof ClockStrategyEvent) {
        ClockStrategyEvent typedEvent = (ClockStrategyEvent) event;
        auditEvent(typedEvent);
        auditInvocation(clock, "clock", "setClockStrategy", "OnEventHandler", typedEvent);
        clock.setClockStrategy(typedEvent);
      } else if (event instanceof Input) {
        Input typedEvent = (Input) event;
        auditEvent(typedEvent);
        auditInvocation(handler, "handler", "onInput", "OnEventHandler", typedEvent);
        changedAcc |= handler.onInput(typedEvent);
      }
    } catch (Throwable t) {
      buffering = false;
      failedCycle(t);
      throw t;
    } finally {
      processing = false;
    }
  }

  public void triggerCalculation() {
    if (processing) {
      throw new IllegalStateException(
          closing
              ? "triggerCalculation" + " called from an @AfterFailedEvent method"
              : "triggerCalculation" + " called inside an event cycle of this processor");
    }
    if (!buffering) {
      changedAcc = false;
    }
    buffering = false;
    processing = true;
    try {
      String typedEvent = "No event information - buffered dispatch";
      afterEvent();
      callbackDispatcher.dispatchQueuedCallbacks();
    } catch (Throwable t) {
      failedCycle(t);
      throw t;
    } finally {
      processing = false;
    }
  }
  //EVENT BUFFERING - END

  private void auditEvent(Object typedEvent) {
    clock.eventReceived(typedEvent);
    eventLogger.eventReceived(typedEvent);
  }

  private void auditEvent(Event typedEvent) {
    clock.eventReceived(typedEvent);
    eventLogger.eventReceived(typedEvent);
  }

  private void auditInvocation(
      Object node, String nodeName, String methodName, String annotation, Object typedEvent) {
    eventLogger.nodeInvoked(node, nodeName, methodName, annotation, typedEvent);
  }

  private void initialiseAuditor(Auditor auditor) {
    auditor.init();
    auditor.nodeRegistered(callbackDispatcher, "callbackDispatcher");
    auditor.nodeRegistered(subscriptionManager, "subscriptionManager");
    auditor.nodeRegistered(context, "context");
    auditor.nodeRegistered(handler, "handler");
  }

  /**
   * The head of an exported service call: refused inside a call of this processor (a service
   * returns a value, so it cannot be queued) and while a failed call is closed, naming the method
   * by its signature on one line; then a buffered batch is calculated, a call of its own, and the
   * call starts. The call opens its audit record inside its try.
   */
  private void beforeServiceCall(String functionDescription, String method) {
    if (processing) {
      throw new IllegalStateException(
          closing
              ? method + " called from an @AfterFailedEvent method"
              : method
                  + " called inside an event cycle of this processor"
                  + "; queue an event from the node instead, which runs after the current one, or call the other node directly if you hold a reference to it (an ordinary Java call, which does not trigger that node's dependants)");
    }
    if (buffering) {
      triggerCalculation();
    }
    functionAudit.setFunctionDescription(functionDescription);
    processing = true;
    changedAcc = false;
  }

  private void afterServiceCall() {
    afterEvent();
    callbackDispatcher.dispatchQueuedCallbacks();
    processing = false;
  }

  /**
   * DataFlow.runInEventCycle: run a host's action as an event cycle, with auditEvent as its audit
   * context. A buffered calculation runs first (a call of its own), then the cycle opens with the
   * caller's event and the action runs; then the cycle is closed and what the action queued is
   * dispatched. A throw from the action, the close or the drain fails the cycle: it is closed once
   * by failedCycle (failure hooks, no @AfterEvent), what it queued is discarded, and the exception
   * reaches the caller. auditEvent is dispatched to no node and marks nothing dirty. An auditEvent
   * that is an Event supplies its own event time, as on the event path; any other object takes the
   * process time. Not re-entrant. To disable the path in a generated processor, make this throw.
   *
   * <p>No @Override, deliberately: generated source must also compile against a runtime that
   * predates DataFlow.runInEventCycle (1.0.16), where this is an ordinary public method a host
   * finds on the class. From the runtime that declares it, it overrides the interface default by
   * signature.
   */
  public void runInEventCycle(Object auditEvent, Runnable action) {
    if (closing) {
      throw new IllegalStateException("runInEventCycle called from an @AfterFailedEvent method");
    }
    if (processing) {
      throw new IllegalStateException(
          "runInEventCycle is not re-entrant: it was called inside an event cycle");
    }
    if (buffering) {
      triggerCalculation();
    }
    processing = true;
    changedAcc = true;
    boolean hostFailed = false;
    try {
      // an Event supplies its own event time, as on the event path: the static type selects the auditors'
      // overload, eventReceived(Event) or eventReceived(Object)
      if (auditEvent instanceof com.telamin.fluxtion.runtime.event.Event) {
        auditEvent((com.telamin.fluxtion.runtime.event.Event) auditEvent);
      } else {
        auditEvent(auditEvent);
      }
      try {
        action.run();
      } catch (Throwable t) {
        // the host's own code failed, not a node: the cycle closes as a completed one, @AfterEvent included,
        // and what the action queued is discarded, never dispatched. A throw from the close is a node's: it
        // fails the cycle and is kept as suppressed; the action's exception reaches the caller
        hostFailed = true;
        callbackDispatcher.discardQueuedCallbacks();
        try {
          afterEvent();
        } catch (Throwable closeFailure) {
          if (closeFailure != t) {
            t.addSuppressed(closeFailure);
          }
          failedCycle(t);
        }
        // the close runs @AfterEvent code, which can queue work: discarded too
        callbackDispatcher.discardQueuedCallbacks();
        throw t;
      }
      afterEvent();
      callbackDispatcher.dispatchQueuedCallbacks();
    } catch (Throwable t) {
      if (!hostFailed) {
        failedCycle(t);
      }
      throw t;
    } finally {
      processing = false;
    }
  }

  private void afterEvent() {
    clock.processingComplete();
    eventLogger.processingComplete();
  }

  /**
   * The close of a call that failed, its only close. While it runs, processing and closing are set:
   * an event a hook raises on this processor is queued and discarded, and the other entry points
   * refuse. The @AfterFailedEvent methods run first, dependants first, and see the dirty flags the
   * call left; then the flags are reset, each auditor closes the record as failed, and what was
   * queued is discarded. A throw from a hook, a trace, an auditor or the discard is added to the
   * cause as suppressed and the next step runs.
   */
  private void failedCycle(Throwable cause) {
    closeFailedCall(cause);
    stopAfterFailure(cause);
  }

  private void closeFailedCall(Throwable cause) {
    final boolean processingBefore = processing;
    processing = true;
    closing = true;
    try {
      changedAcc = true;

      try {
        clock.processingFailed(cause);
      } catch (Throwable t) {
        suppress(cause, t);
      }
      try {
        eventLogger.processingFailed(cause);
      } catch (Throwable t) {
        suppress(cause, t);
      }
    } finally {
      try {
        callbackDispatcher.discardQueuedCallbacks();
      } catch (Throwable d) {
        suppress(cause, d);
      }
      closing = false;
      processing = processingBefore;
    }
  }

  /**
   * A stop() a node asked for in the call that failed, or in an event raised before the stop's
   * turn, still happens, just as it would without the failure: after the failed call is closed and
   * its raised events are dropped, the queue holds the stops still waiting, in their turn, and
   * nothing else. It is then run as any queue is: every request gets its turn, each as its own call
   * (its audit record, its @AfterEvent), and an event a stop raises joins the queue as it would
   * without the failure, at the back behind the stops still waiting, or at the front. All of it
   * runs before the caller is given the original error. A throw from a stop, or from an event it
   * raised, is closed as a failed call and added to the original error as suppressed; the stops
   * left still run, in turn. start(), startComplete() and tearDown() are dropped.
   */
  private void stopAfterFailure(Throwable cause) {
    while (stopsAsked > 0) {
      final boolean processingBefore = processing;
      processing = true;
      try {
        // the stops are alike, so the queue the failed call left, without its other work, is this many stops
        for (int i = 0; i < stopsAsked; i++) {
          callbackDispatcher.queueCall(this::stopQueued);
        }
        callbackDispatcher.dispatchQueuedCallbacks();
      } catch (Throwable stopFailure) {
        closeFailedCall(stopFailure);
        suppress(cause, stopFailure);
      } finally {
        processing = processingBefore;
      }
    }
  }

  private static void suppress(Throwable cause, Throwable t) {
    if (t != cause) {
      try {
        cause.addSuppressed(t);
      } catch (Throwable ignored) {
      }
    }
  }

  private void refuseWhileClosing(String entry) {
    if (closing) {
      throw new IllegalStateException(entry + " called from an @AfterFailedEvent method");
    }
  }

  /**
   * A lifecycle call made inside a call of this processor, by one of its nodes: it waits in turn
   * with the events raised so far, at the back, and runs once the call is complete, its clean-up
   * included, as a raised event does. The caller returns normally. Not while a failed call is
   * closed: the call is refused there.
   */
  private boolean queuedInCycle(String entry, Runnable call) {
    if (!processing || closing) {
      return false;
    }
    callbackDispatcher.queueCall(call);
    return true;
  }

  /**
   * The head of a lifecycle call: refused while a failed call is closed, and inside a call of this
   * processor, whose state it would otherwise end early (a start, startComplete, stop or tearDown
   * is queued there instead); then a buffered batch is calculated, a call of its own, so the batch,
   * and what it raised, runs before the lifecycle methods and is not reset by them.
   */
  private void beforeLifecycle(String entry) {
    refuseWhileClosing(entry);
    if (processing) {
      throw new IllegalStateException(entry + " called inside an event cycle of this processor");
    }
    if (buffering) {
      triggerCalculation();
    }
  }

  @Override
  @com.telamin.fluxtion.runtime.annotations.OnBatchPause
  public void batchPause() {
    beforeLifecycle("batchPause");
    processing = true;
    changedAcc = true;
    try {
      auditEvent(Lifecycle.LifecycleEvent.BatchPause);

      afterEvent();
      callbackDispatcher.dispatchQueuedCallbacks();
    } catch (Throwable t) {
      failedCycle(t);
      throw t;
    } finally {
      processing = false;
    }
  }

  @Override
  @com.telamin.fluxtion.runtime.annotations.OnBatchEnd
  public void batchEnd() {
    beforeLifecycle("batchEnd");
    processing = true;
    changedAcc = true;
    try {
      auditEvent(Lifecycle.LifecycleEvent.BatchEnd);

      afterEvent();
      callbackDispatcher.dispatchQueuedCallbacks();
    } catch (Throwable t) {
      failedCycle(t);
      throw t;
    } finally {
      processing = false;
    }
  }

  //change report: whether a counted call of the most recent call into this processor answered true or returned nothing
  public boolean changedOnLastRun() {
    return changedAcc;
  }

  @Override
  public boolean isDirty(Object node) {
    return dirtySupplier(node).getAsBoolean();
  }

  @Override
  public BooleanSupplier dirtySupplier(Object node) {
    return DataFlow.ALWAYS_FALSE;
  }

  @Override
  public void setDirty(Object node, boolean dirtyFlag) {
    //dirty filtering disabled - no flags to set
  }

  /**
   * M50/W4 — nodes resolved by a generated switch, not by a populated map: registering them would
   * publish every node into the auditor's HashMaps and stop the graph being dissolved.
   */
  @SuppressWarnings("unchecked")
  @Override
  public <T> T getInstanceById(String id) throws NoSuchFieldException {
    switch (id) {
      case "eventLogger":
        return (T) eventLogger;
      case "nodeNameLookup":
        return (T) nodeNameLookup;
      case "callbackDispatcher":
        return (T) callbackDispatcher;
      case "subscriptionManager":
        return (T) subscriptionManager;
      case "context":
        return (T) context;
      case "serviceRegistry":
        return (T) serviceRegistry;
      case "clock":
        return (T) clock;
      case "handler":
        return (T) handler;
      default:
        throw new NoSuchFieldException(id);
    }
  }

  /** M50/W4 — the reverse direction, also generated. */
  @Override
  public String lookupInstanceName(Object node) {
    if (node == eventLogger) {
      return "eventLogger";
    }
    if (node == nodeNameLookup) {
      return "nodeNameLookup";
    }
    if (node == callbackDispatcher) {
      return "callbackDispatcher";
    }
    if (node == subscriptionManager) {
      return "subscriptionManager";
    }
    if (node == context) {
      return "context";
    }
    if (node == serviceRegistry) {
      return "serviceRegistry";
    }
    if (node == clock) {
      return "clock";
    }
    if (node == handler) {
      return "handler";
    }
    return null;
  }

  @Override
  public <T> T getNodeById(String id) throws NoSuchFieldException {
    try {
      return getInstanceById(id);
    } catch (NoSuchFieldException miss) {
      // Auditors live on the SEP as fields rather than in nodeNameLookup, so callers
      // (especially DataFlow.getServiceById) get one unified lookup path. The auditor
      // half is a generated switch, not a reflective probe: reflection here would
      // require native-image reflection configuration from every user, and would fail
      // at runtime rather than at build time.
      try {
        @SuppressWarnings("unchecked")
        T t = (T) getAuditorById(id);
        return t;
      } catch (NoSuchFieldException stillMissing) {
        throw miss;
      }
    }
  }

  @Override
  @SuppressWarnings("unchecked")
  public <A extends Auditor> A getAuditorById(String id) throws NoSuchFieldException {
    switch (id) {
      case "clock":
        return (A) clock;
      case "eventLogger":
        return (A) eventLogger;
      case "nodeNameLookup":
        return (A) nodeNameLookup;
      case "serviceRegistry":
        return (A) serviceRegistry;
      default:
        throw new NoSuchFieldException(id);
    }
  }

  @Override
  public void addEventFeed(EventFeed eventProcessorFeed) {
    subscriptionManager.addEventProcessorFeed(eventProcessorFeed);
  }

  @Override
  public void removeEventFeed(EventFeed eventProcessorFeed) {
    subscriptionManager.removeEventProcessorFeed(eventProcessorFeed);
  }

  @Override
  public RecoveryClientProcessor newInstance() {
    return new RecoveryClientProcessor();
  }

  @Override
  public RecoveryClientProcessor newInstance(Map<Object, Object> contextMap) {
    return new RecoveryClientProcessor();
  }

  @Override
  public String getLastAuditLogRecord() {
    try {
      EventLogManager eventLogManager = getAuditorById(EventLogManager.NODE_NAME);
      return eventLogManager.lastRecordAsString();
    } catch (Throwable e) {
      return "";
    }
  }

  public void unKnownEventHandler(Object object) {
    unKnownEventHandler.accept(object);
  }

  @Override
  public <T> void setUnKnownEventHandler(Consumer<T> consumer) {
    unKnownEventHandler = consumer;
  }

  @Override
  public SubscriptionManager getSubscriptionManager() {
    return subscriptionManager;
  }
}
