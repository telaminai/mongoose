/*
 * SPDX-FileCopyrightText: © 2027 Gregory Higgins <greg.higgins@telamin.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.telamin.mongoose.connector.file;

import com.telamin.mongoose.config.ReadStrategy;
import com.telamin.mongoose.dispatch.EventFlowManager;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.stream.Stream;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import static org.junit.jupiter.api.Assertions.*;

class FileEventSourcePollingAdmissionTest {
    @TempDir Path dir;
    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of(ReadStrategy.COMMITED, true, 1),
                Arguments.of(ReadStrategy.EARLIEST, true, 1),
                Arguments.of(ReadStrategy.EARLIEST, false, 2),
                Arguments.of(ReadStrategy.LATEST, true, 1),
                Arguments.of(ReadStrategy.LATEST, false, 1));
    }
    static class CountedStream extends FilterInputStream {
        int calls;
        CountedStream(InputStream stream) { super(stream); }
        @Override public int available() throws IOException { calls++; return super.available(); }
    }
    @ParameterizedTest @MethodSource("cases")
    void onlyGuardedFilesWithoutAConsumerNeedAnExtraEofObservation(
            ReadStrategy strategy, boolean consumer, int callsPerPoll) throws Exception {
        Path input=dir.resolve("empty.txt"); Files.writeString(input, "");
        FileEventSource source=new FileEventSource();source.setFilename(input.toString());source.setReadStrategy(strategy);
        var flows=new EventFlowManager();var publisher=flows.registerEventSource("file",source);source.setOutput(publisher);
        if(consumer) publisher.addTargetQueue(new OneToOneConcurrentArrayQueue<Object>(64),"reader/file/onEvent");
        source.start(); source.startComplete();
        try {
            source.doWork(); // connect the stream and reach EOF before counting idle duty cycles
            Field field=FileEventSource.class.getDeclaredField("stream");field.setAccessible(true);
            CountedStream counted=new CountedStream((InputStream)field.get(source));field.set(source,counted);
            for(int i=0;i<5;i++) assertEquals(0,source.doWork());
            assertEquals(5*callsPerPoll,counted.calls);
            assertEquals(0,publisher.getSequenceNumber());
        } finally { source.stop(); }
    }
}
