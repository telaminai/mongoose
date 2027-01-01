/*
 * SPDX-FileCopyrightText: © 2027 Gregory Higgins <greg.higgins@telamin.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.connector.file;

import com.telamin.mongoose.config.ReadStrategy;
import com.telamin.mongoose.dispatch.EventFlowManager;
import com.telamin.mongoose.dispatch.EventToQueuePublisher;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class FileEventSourceMixedConsumersTest {
    @TempDir Path dir;
    @ParameterizedTest @EnumSource(value=ReadStrategy.class,names={"EARLIEST","ONCE_EARLIEST"})
    void healthySubscriberReceivesEverythingWhenOtherWasAlreadyQuarantined(ReadStrategy strategy) throws Exception {
        run(strategy,true,false);
    }
    @Test void healthySubscriberContinuesAfterAnotherIsQuarantinedMidFile() throws Exception {
        run(ReadStrategy.EARLIEST,false,false);
    }
    @Test void lastHealthySubscriberLeavingHoldsLinesUntilAReplacementArrives() throws Exception {
        run(ReadStrategy.EARLIEST,false,true);
    }
    void run(ReadStrategy strategy,boolean fencedInitially,boolean replace) throws Exception {
        Path data=dir.resolve("events.txt");Files.writeString(data,fencedInitially?"A\nB\nC\nD\nE\n":"A\nB\n");
        var source=new FileEventSource();source.setFilename(data.toString());source.setReadStrategy(strategy);
        var flows=new EventFlowManager();EventToQueuePublisher<String> p=flows.registerEventSource("file",source);source.setOutput(p);
        var healthy=new OneToOneConcurrentArrayQueue<Object>(64);p.addTargetQueue(healthy,"healthy/file/onEvent");
        var sick=new OneToOneConcurrentArrayQueue<Object>(64);p.addTargetQueue(sick,"sick/file/onEvent");
        AtomicBoolean fenced=new AtomicBoolean(fencedInitially);
        p.bindContainment("sick/file/onEvent",fenced::get,()->fenced.get()?1:0);
        source.start();source.startComplete();
        try {
            source.doWork();var seen=new ArrayList<>(FileEventSourceAdmissionEdgesTest.drain(healthy));
            if(!fencedInitially) FileEventSourceAdmissionEdgesTest.drain(sick);
            if(!fencedInitially){
                assertEquals(List.of("A","B"),seen);fenced.set(true);
                Files.writeString(data,"C\nD\nE\n",StandardOpenOption.APPEND);source.doWork();
                seen.addAll(FileEventSourceAdmissionEdgesTest.drain(healthy));
            }
            var status=flows.feedStatus(List.of("file"));
            System.out.println("MIXED strategy="+strategy+" fencedInitially="+fencedInitially+" "+status.toJson());
            assertEquals(List.of("A","B","C","D","E"),seen);
            assertFalse(status.settled(),"the fenced queue still has unprocessed items: "+status.toJson());
            assertTrue(status.lossless(),"no queue is full, so released code has not dropped any item");
            assertEquals(0,p.droppedCount());
            if(replace){
                p.removeTargetQueueByName("healthy/file/onEvent");
                Files.writeString(data,"F\nG\n",StandardOpenOption.APPEND);
                assertEquals(0,source.doWork());assertEquals(5,p.getSequenceNumber());
                assertFalse(flows.feedStatus(List.of("file")).settled());
                var next=new OneToOneConcurrentArrayQueue<Object>(64);p.addTargetQueue(next,"replacement/file/onEvent");
                source.doWork();assertEquals(List.of("F","G"),FileEventSourceAdmissionEdgesTest.drain(next));
            }
        } finally {source.stop();}
    }
}
