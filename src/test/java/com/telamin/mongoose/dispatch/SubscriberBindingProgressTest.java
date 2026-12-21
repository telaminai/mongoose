package com.telamin.mongoose.dispatch;

import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

import static com.telamin.mongoose.dispatch.OverloadExternalReviewRegressionTest.field;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class SubscriberBindingProgressTest {
    @Test void allStartupBindsAdvertiseTheirWaitToBusyPublishers() throws Exception {
        var p = new EventToQueuePublisher<Object>("busy");
        var q = new OneToOneConcurrentArrayQueue<Object>(2);
        p.addTargetQueue(q, "reader");
        while (q.offer("full")) { }
        var waiting = (AtomicInteger) field(p, "subscriberChangesWaiting");
        for (Runnable bind : new Runnable[]{
                () -> p.bindOverloadExtras("reader", null, null, null, null, null),
                () -> p.bindContainment("reader", () -> false, () -> 0),
                () -> p.bindAcknowledgementPoint(q, () -> 0)}) {
            var action = new FutureTask<Void>(bind, null);
            var binder = new Thread(action);
            int advertised;
            synchronized (field(p, "publishLock")) {
                binder.start();
                long end = System.nanoTime() + 2_000_000_000L;
                while (binder.getState() != Thread.State.BLOCKED && !action.isDone()
                        && System.nanoTime() < end) Thread.sleep(1);
                assertEquals(Thread.State.BLOCKED, binder.getState());
                advertised = waiting.get();
            }
            action.get();
            assertEquals(1, advertised, "a publisher must yield during every reader binding");
            assertEquals(0, waiting.get());
        }
    }
}
