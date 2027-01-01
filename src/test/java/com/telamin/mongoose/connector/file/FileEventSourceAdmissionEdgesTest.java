/*
 * SPDX-FileCopyrightText: © 2027 Gregory Higgins <greg.higgins@telamin.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.connector.file;

import com.telamin.mongoose.config.ReadStrategy;
import com.telamin.mongoose.dispatch.EventToQueuePublisher;
import org.agrona.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class FileEventSourceAdmissionEdgesTest {
    @TempDir Path dir;
    static final String TARGET = "group/feed/onEvent";
    Path data() { return dir.resolve("events.txt"); }
    FileEventSource source(ReadStrategy strategy, boolean cache, EventToQueuePublisher<String> p) throws Exception {
        Files.writeString(data(), "A\nB\nC\nD\nE\n");
        FileEventSource s = new FileEventSource(64);
        s.setFilename(data().toString()); s.setReadStrategy(strategy); s.setCacheEventLog(cache); s.setOutput(p);
        s.onStart(); s.start(); return s;
    }
    static OneToOneConcurrentArrayQueue<Object> subscribe(EventToQueuePublisher<String> p, String name) {
        var q = new OneToOneConcurrentArrayQueue<Object>(64); p.addTargetQueue(q, name); return q;
    }
    static List<String> drain(OneToOneConcurrentArrayQueue<Object> q) {
        var out = new ArrayList<Object>(); q.drainTo(out, 1024);
        return out.stream().map(Object::toString).toList();
    }
    static final List<String> FIVE = List.of("A", "B", "C", "D", "E");

    @ParameterizedTest @EnumSource(value=ReadStrategy.class, names={"EARLIEST","ONCE_EARLIEST"})
    void startupCacheStillCapturesBeforeSubscriptionAndCannotDiscardItsReplay(ReadStrategy strategy) throws Exception {
        var p = new EventToQueuePublisher<String>("feed");
        var s = source(strategy, true, p);
        try {
            assertEquals(5, p.getEventLog().size(), "explicit startup cache captures without a subscriber");
            s.startComplete();
            for (int i=0;i<10;i++) assertEquals(0, s.doWork());
            assertEquals(0, p.getCacheReadPointer(), "no replay cursor advancement without a recipient");
            var q = subscribe(p, TARGET); s.doWork();
            assertEquals(FIVE, drain(q));
            assertFalse(p.paused(), "successful cached replay clears the admission pause");
            s.doWork(); assertTrue(q.isEmpty(), "no replay twice");
        } finally { s.stop(); }
    }

    @Test void lastSubscriberLeavingHoldsLaterLinesForItsReplacement() throws Exception {
        var p = new EventToQueuePublisher<String>("feed"); var first = subscribe(p, TARGET);
        var s = source(ReadStrategy.EARLIEST, false, p);
        try {
            s.startComplete(); s.doWork(); assertEquals(FIVE, drain(first));
            p.removeTargetQueueByName(TARGET); Files.writeString(data(), "F\nG\n", StandardOpenOption.APPEND);
            for(int i=0;i<10;i++) assertEquals(0, s.doWork(), "waiting is not work");
            assertEquals(5, p.getSequenceNumber(), "nothing admitted without recipients");
            var next = subscribe(p, "new/feed/onEvent"); s.doWork();
            assertEquals(List.of("F","G"), drain(next));
        } finally { s.stop(); }
    }

    @Test void soleQuarantinedConsumerCannotAdmitFileLines() throws Exception {
        var p = new EventToQueuePublisher<String>("feed"); var q=subscribe(p,TARGET);
        AtomicBoolean quarantined = new AtomicBoolean(true);
        p.bindContainment(TARGET, quarantined::get, () -> 1L);
        var s=source(ReadStrategy.EARLIEST,false,p);
        try {
            s.startComplete(); for(int i=0;i<10;i++) assertEquals(0,s.doWork());
            assertEquals(0,p.getSequenceNumber()); assertTrue(q.isEmpty());
            quarantined.set(false); s.doWork(); assertEquals(FIVE,drain(q));
        } finally { s.stop(); }
    }

    @Test void unsubscribeBetweenReadinessAndOfferKeepsThePendingLine() throws Exception {
        var p = new EventToQueuePublisher<String>("feed") {
            boolean removed;
            public boolean tryPublish(String item,Object position) {
                if(!removed) {removed=true;removeTargetQueueByName(TARGET);}
                return super.tryPublish(item,position);
            }
        };
        subscribe(p,TARGET); var s=source(ReadStrategy.EARLIEST,false,p);
        try {
            s.startComplete(); s.doWork(); assertEquals(0,p.getSequenceNumber());
            var q=subscribe(p,"replacement/feed/onEvent"); s.doWork(); assertEquals(FIVE,drain(q));
        } finally {s.stop();}
    }

    @Test void aLaterBroadcastSubscriberStartsAtItsInstallationPoint() throws Exception {
        var p=new EventToQueuePublisher<String>("feed"); var first=subscribe(p,TARGET);
        var s=source(ReadStrategy.EARLIEST,false,p);
        try {
            s.startComplete(); s.doWork(); assertEquals(FIVE,drain(first));
            var second=subscribe(p,"second/feed/onEvent");
            Files.writeString(data(),"F\n",StandardOpenOption.APPEND);s.doWork();
            assertEquals(List.of("F"),drain(first));assertEquals(List.of("F"),drain(second));
        } finally {s.stop();}
    }

    @Test void bothInstalledBroadcastSubscribersReceiveAllInitialLines() throws Exception {
        var p=new EventToQueuePublisher<String>("feed");var a=subscribe(p,TARGET);var b=subscribe(p,"second/feed/onEvent");
        var s=source(ReadStrategy.EARLIEST,false,p);
        try {s.startComplete();s.doWork();assertEquals(FIVE,drain(a));assertEquals(FIVE,drain(b));}
        finally {s.stop();}
    }

    @Test void onceWithNoSubscriberStopsWithoutReadingOrCreatingAPointer() throws Exception {
        var p=new EventToQueuePublisher<String>("feed");var s=source(ReadStrategy.ONCE_EARLIEST,false,p);
        s.startComplete();
        try { for(int i=0;i<10;i++) assertEquals(0,s.doWork()); assertEquals(0,p.getSequenceNumber()); }
        finally { assertTimeoutPreemptively(Duration.ofSeconds(2),s::stop); }
        assertEquals(0,s.doWork());assertFalse(Files.exists(Path.of(data()+".readPointer")));
        assertEquals("A\nB\nC\nD\nE\n",Files.readString(data()));
    }

    @Test void waitingSourceDoesNotBlockItsWorkerSiblingOrPreventIdle() throws Exception {
        var p=new EventToQueuePublisher<String>("feed");var s=source(ReadStrategy.EARLIEST,false,p);s.startComplete();
        AtomicInteger idleCalls=new AtomicInteger();
        AtomicReference<Throwable> error=new AtomicReference<>();
        Path secondFile=dir.resolve("second.txt");
        List<String> expected=java.util.stream.IntStream.range(0,100).mapToObj(i->"line-"+i).toList();
        Files.writeString(secondFile,String.join("\n",expected)+"\n");
        var secondPublisher=new EventToQueuePublisher<String>("second");
        var queue=new OneToOneConcurrentArrayQueue<Object>(256);
        secondPublisher.addTargetQueue(queue,"group/second/onEvent");
        var sibling=new FileEventSource(); sibling.setFilename(secondFile.toString());
        sibling.setReadStrategy(ReadStrategy.EARLIEST);sibling.setOutput(secondPublisher);
        sibling.start();sibling.startComplete();
        var sleeping=new SleepingMillisIdleStrategy(1);
        IdleStrategy idle=new IdleStrategy(){public void idle(int work){if(work==0)idleCalls.incrementAndGet();sleeping.idle(work);}public void idle(){idle(0);}public void reset(){sleeping.reset();}};
        var runner=new AgentRunner(idle,error::set,null,new CompositeAgent(s,sibling));
        try {
            AgentRunner.startOnThread(runner);
            FileEventSourceLiveAdmissionTest.await(()->secondPublisher.getSequenceNumber()==100 && idleCalls.get()>0,"sibling and idle must progress");
            assertNull(error.get());assertEquals(expected,drain(queue));assertEquals(0,p.getSequenceNumber());
        } finally {runner.close();s.stop();sibling.stop();}
    }
}
