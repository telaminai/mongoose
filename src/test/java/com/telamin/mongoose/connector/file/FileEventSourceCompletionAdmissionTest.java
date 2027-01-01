/*
 * SPDX-FileCopyrightText: © 2027 Gregory Higgins <greg.higgins@telamin.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.connector.file;

import com.telamin.mongoose.config.ReadStrategy;
import com.telamin.mongoose.dispatch.*;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class FileEventSourceCompletionAdmissionTest {
    @TempDir Path dir;
    static final String TARGET="reader/file/onEvent";
    record Setup(Path input, FileEventSource source, EventToQueuePublisher<String> publisher,
                 EventFlowManager flows, OneToOneConcurrentArrayQueue<Object> queue) {}
    Setup setup(ReadStrategy strategy,boolean cache)throws Exception{
        Path input=dir.resolve("input.txt");Files.writeString(input,"A\nB\n");
        var source=new FileEventSource();source.setFilename(input.toString());source.setReadStrategy(strategy);source.setCacheEventLog(cache);
        var flows=new EventFlowManager();EventToQueuePublisher<String> p=flows.registerEventSource("file",source);source.setOutput(p);
        var q=new OneToOneConcurrentArrayQueue<Object>(64);p.addTargetQueue(q,TARGET);
        source.start();source.startComplete();source.doWork();assertEquals(List.of("A","B"),FileEventSourceAdmissionEdgesTest.drain(q));
        return new Setup(input,source,p,flows,q);
    }
    void complete(Setup s){
        var status=s.flows.feedStatus(List.of("file"));
        assertAll(()->assertTrue(status.settled(),status.toJson()),()->assertTrue(status.lossless(),status.toJson()),
                ()->assertNull(status.feed("file").delivery().stalled(),status.toJson()));
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void completedOnceRemainsCompleteAfterItsLastSubscriberLeaves(boolean cache)throws Exception{
        var s=setup(ReadStrategy.ONCE_EARLIEST,cache);
        try {complete(s);s.publisher.removeTargetQueueByName(TARGET);complete(s);assertEquals(0,s.source.doWork());complete(s);}
        finally{s.source.stop();}
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void completedOnceRemainsCompleteAfterStopAndDetach(boolean cache)throws Exception{
        var s=setup(ReadStrategy.ONCE_EARLIEST,cache);complete(s);s.source.stop();s.publisher.removeTargetQueueByName(TARGET);complete(s);
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void tailAtEofStaysCompleteUntilNewInputAppears(boolean cache)throws Exception{
        var s=setup(ReadStrategy.EARLIEST,cache);
        try{
            complete(s);s.publisher.removeTargetQueueByName(TARGET);complete(s);assertEquals(0,s.source.doWork());complete(s);
            Files.writeString(s.input,"C\n",StandardOpenOption.APPEND);assertEquals(0,s.source.doWork());
            var status=s.flows.feedStatus(List.of("file"));assertEquals(com.telamin.mongoose.service.feedstatus.FeedState.BEHIND,status.feed("file").state());assertFalse(status.settled(),status.toJson());assertFalse(status.lossless(),status.toJson());
            assertEquals(2,s.publisher.getSequenceNumber());
            var q=new OneToOneConcurrentArrayQueue<Object>(64);s.publisher.addTargetQueue(q,TARGET);s.source.doWork();assertEquals(List.of("C"),FileEventSourceAdmissionEdgesTest.drain(q));complete(s);
            s.publisher.removeTargetQueueByName(TARGET);complete(s);assertEquals(0,s.source.doWork());complete(s);
        }finally{s.source.stop();}
    }
    @Test void lastLineKeptForRetryIsStillPendingEvenWhenTheStreamIsAtEof()throws Exception{
        Path input=dir.resolve("pending.txt");Files.writeString(input,"A\n");
        var p=new EventToQueuePublisher<String>("file"){
            boolean removed;
            public boolean tryPublish(String item,Object position){if(!removed){removed=true;removeTargetQueueByName(TARGET);}return super.tryPublish(item,position);}
        };
        var q=new OneToOneConcurrentArrayQueue<Object>(64);p.addTargetQueue(q,TARGET);
        var source=new FileEventSource();source.setFilename(input.toString());source.setReadStrategy(ReadStrategy.ONCE_EARLIEST);source.setOutput(p);
        source.start();source.startComplete();
        try{
            source.doWork();assertEquals(0,p.getSequenceNumber());assertNotNull(p.stallReason());
            source.doWork();assertEquals(0,p.getSequenceNumber());assertNotNull(p.stallReason());
            p.addTargetQueue(q,TARGET);source.doWork();assertEquals(List.of("A"),FileEventSourceAdmissionEdgesTest.drain(q));
        }finally{source.stop();}
    }
}
