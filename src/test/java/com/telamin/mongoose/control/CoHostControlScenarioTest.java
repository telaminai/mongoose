package com.telamin.mongoose.control;

import com.telamin.mongoose.control.validation.ControlEvidence;
import com.telamin.mongoose.control.validation.ControlInvariants;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.dutycycle.ComposingEventProcessorAgent;
import com.telamin.mongoose.dutycycle.ComposingServiceAgent;
import com.telamin.mongoose.dutycycle.NamedEventProcessor;
import com.telamin.mongoose.service.scheduler.DeadWheelScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Co-hosted service groups through the control processor, driven on the test thread: every decision is on the audit,
 * the audit keeps ControlInvariants (inputs before decisions, every request answered once, nothing after its reply),
 * and the close order is read from the decisions, not from the generated source.
 */
class CoHostControlScenarioTest {

    @AfterEach
    void clearAgentMark() {
        AgentThreads.exit();
    }

    static final class CoHost extends ComposingServiceAgent {
        final boolean failClose;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicBoolean terminated = new AtomicBoolean();

        CoHost(String name, boolean failClose) {
            super(name, new EventFlowManager(), null, new DeadWheelScheduler());
            this.failClose = failClose;
            onTerminated(() -> terminated.set(true));
        }

        @Override
        public void onClose() {
            super.onClose();
            closed.set(true);
            if (failClose) throw new IllegalStateException("co-host close fails");
        }
    }

    private static ComposingEventProcessorAgent group(String name) {
        ComposingEventProcessorAgent group = new ComposingEventProcessorAgent(name, new EventFlowManager(), null,
                new DeadWheelScheduler(), new ConcurrentHashMap<>());
        group.onStart();
        return group;
    }

    private static ControlEvidence evidence(ComposingEventProcessorAgent group) {
        ControlEvidence evidence = ControlEvidence.parse(group.control().audit().exportText(),
                group.control().audit().isComplete());
        ControlInvariants.Result result = ControlInvariants.check(evidence);
        assertTrue(result.ok(), result + "\n" + group.control().audit().exportText());
        return evidence;
    }

    private static List<String> rules(ControlEvidence evidence) {
        return evidence.ofType("Decision").stream().map(d -> d.str("rule")).toList();
    }

    @Test
    void processorsAreReleasedBeforeTheCoHostClosesAndTheCloseIsAnsweredLast() throws Exception {
        ComposingEventProcessorAgent group = group("withProcessor");
        ControlScenarioHarnessTest.Reservations reservations = new ControlScenarioHarnessTest.Reservations();
        var proc = new ControlScenarioHarnessTest.LedgerProc("p", 1, false, false);
        group.addNamedEventProcessor(() -> new NamedEventProcessor("p", proc), reservations.admit("p"));
        CoHost web = new CoHost("web", false);
        group.coHost(web);
        group.doWork();
        assertTrue(group.runsCoHost("web"));
        group.onClose();
        List<String> rules = rules(evidence(group));
        assertTrue(rules.indexOf("coHostStarted") >= 0, rules.toString());
        assertTrue(rules.indexOf("closeGroup") < rules.indexOf("coHostsClose"), "release requested first: " + rules);
        int coHostClosed = rules.contains("coHostClosed") ? rules.indexOf("coHostClosed") : rules.lastIndexOf("groupClosed");
        assertTrue(rules.indexOf("released") < coHostClosed, "processor released first: " + rules);
        assertEquals("groupClosed", rules.get(rules.size() - 1), "the close is answered after the co-host closed: " + rules);
        assertTrue(web.closed.get());
        assertEquals(1, proc.tearDowns.get());
    }

    @Test
    void aCloseWithOnlyCoHostsWaitsForThemBeforeItIsAnswered() throws Exception {
        ComposingEventProcessorAgent group = group("coHostOnly");
        CoHost web = new CoHost("web", false);
        group.coHost(web);
        group.doWork();
        group.onClose();
        List<String> rules = rules(evidence(group));
        assertEquals(List.of("coHostStart", "coHostStarted", "closeAwaitCoHosts", "coHostsClose", "groupClosed"), rules);
        assertTrue(web.closed.get());
    }

    @Test
    void aCoHostCloseFailureIsInTheCloseReply() throws Exception {
        ComposingEventProcessorAgent group = group("closeFails");
        CoHost web = new CoHost("web", true);
        group.coHost(web);
        group.doWork();
        group.onClose();
        ControlEvidence evidence = evidence(group);
        var replies = evidence.ofType("Reply");
        assertEquals("FAILED", replies.get(replies.size() - 1).str("outcome"), "the close is answered FAILED");
    }

    @Test
    void aDuplicateIsRefusedAndAnAttachAfterTheCloseBeganReadsDown() throws Exception {
        ComposingEventProcessorAgent group = group("refusals");
        CoHost web = new CoHost("web", false);
        group.coHost(web);
        var duplicate = group.coHost(web);
        group.doWork();
        assertEquals(com.telamin.mongoose.control.event.ReplyOutcome.REFUSED, duplicate.reply().get().outcome());
        assertTrue(rules(evidence(group)).contains("coHostDuplicate"));
        group.control().beginClosing();
        CoHost late = new CoHost("late", false);
        var refused = group.coHost(late);
        assertEquals(com.telamin.mongoose.control.event.ReplyOutcome.NOT_RUNNING, refused.reply().get().outcome());
        assertTrue(late.terminated.get(), "never started: its services read down");
        group.onClose();
        evidence(group);
    }
}
