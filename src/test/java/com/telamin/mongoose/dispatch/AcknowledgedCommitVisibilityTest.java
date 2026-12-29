package com.telamin.mongoose.dispatch;

import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import com.telamin.mongoose.service.CallBackType;
import com.telamin.mongoose.service.EventSourceKey;
import com.telamin.mongoose.service.delivery.SourceCommitter;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class AcknowledgedCommitVisibilityTest {
    private EventToQueuePublisher<String> ready(SourceCommitter<Object> committer) {
        var fm = new EventFlowManager();
        EventToQueuePublisher<String> pub = fm.registerEventSource("feed", new ProcessingCheckpointRebindTest.NoSource());
        pub.acknowledgeWith(committer);
        pub.startComplete();
        var reader = (EventQueueToEventProcessorAgent) fm.getMappingAgent(new EventSourceKey<>("feed"),
                CallBackType.ON_EVENT_CALL_BACK, new ProcessingCheckpointRebindTest.Group());
        reader.registerProcessor(new ProcessingCheckpointRebindTest.Sink());
        assertTrue(pub.tryPublish("item", 7L));
        reader.doWork();
        return pub;
    }

    @RepeatedTest(5)
    void acknowledgementWaitsForSuccessfulCommit() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pub = ready(new SourceCommitter<Object>() {
            public void acknowledged(long sequence, Object position) { assertEquals(7L, position); }
            public void commit() {
                entered.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            }
        });
        var executor = Executors.newSingleThreadExecutor();
        Future<Integer> result = executor.submit(pub::pollAcknowledgements);
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertEquals(0, pub.acknowledgedSequence(), "commit has not returned yet");
        } finally {
            release.countDown();
            try { assertEquals(1, result.get(10, TimeUnit.SECONDS)); }
            finally { executor.shutdownNow(); }
        }
        assertEquals(1, pub.acknowledgedSequence());
    }

    @Test
    void failedCommitDoesNotAdvanceAcknowledgement() {
        var failure = new IllegalStateException("commit failed");
        var pub = ready(new SourceCommitter<Object>() {
            public void acknowledged(long sequence, Object position) {}
            public void commit() { throw failure; }
        });
        assertSame(failure, assertThrows(IllegalStateException.class, pub::pollAcknowledgements));
        assertEquals(0, pub.acknowledgedSequence());
    }
}
