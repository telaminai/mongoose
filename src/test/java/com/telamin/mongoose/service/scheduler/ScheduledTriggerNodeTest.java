package com.telamin.mongoose.service.scheduler;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ScheduledTriggerNodeTest {
    static class Node extends ScheduledTriggerNode {
        int fired;
        @Override public void fireNewEventCycle(Object value) { fired++; }
    }
    static class Clock implements SchedulerService {
        long now;
        final List<Runnable> actions = new ArrayList<>();
        final List<Long> deadlines = new ArrayList<>();
        public long scheduleAtTime(long at, Runnable action) {
            deadlines.add(at); actions.add(action); return deadlines.size();
        }
        public long scheduleAfterDelay(long delay, Runnable action) { return scheduleAtTime(now + delay, action); }
        public long milliTime() { return now; }
        public long microTime() { return now * 1000; }
        public long nanoTime() { return now * 1_000_000; }
        void advance(long delta) {
            now += delta;
            for (int i = actions.size() - 1; i >= 0; i--) if (deadlines.get(i) <= now) {
                Runnable action = actions.remove(i); deadlines.remove(i); action.run();
            }
        }
    }
    @Test void absentSchedulerRefusesEveryRequestWithRemedy() {
        Node node = new Node();
        for (int i = 0; i < 2; i++) {
            IllegalStateException error = assertThrows(IllegalStateException.class, () -> node.triggerAfterDelay(10));
            assertEquals("Cannot schedule trigger: no SchedulerService registered ("
                    + SchedulerService.class.getName()
                    + "). Register the matching scheduler service under the default service name before calling triggerAfterDelay.",
                    error.getMessage());
        }
        assertEquals(0, node.fired);
    }
    @Test void lateRegistrationDoesNotReplayRefusedRequest() {
        Node node = new Node();
        assertThrows(IllegalStateException.class, () -> node.triggerAfterDelay(10));
        Clock clock = new Clock(); node.scheduler(clock);
        clock.advance(20);
        assertEquals(0, node.fired);
        node.triggerAfterDelay(10);
        clock.advance(9); assertEquals(0, node.fired);
        clock.advance(1); assertEquals(1, node.fired);
        clock.advance(100); assertEquals(1, node.fired);
    }
    @Test void registeredSchedulerPreservesDelayAndCallback() {
        Node node = new Node(); Clock clock = new Clock(); node.scheduler(clock);
        node.triggerAfterDelay(7);
        clock.advance(6); assertEquals(0, node.fired);
        clock.advance(1); assertEquals(1, node.fired);
    }
    @Test void unusedNodeDoesNotRequireSchedulerAtConstruction() {
        assertDoesNotThrow(() -> new ScheduledTriggerNode(123));
    }
}
