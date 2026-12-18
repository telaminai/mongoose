// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool.impl;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PoolDocumentationContract {
    @Test
    void correctedGuidanceMustNotReintroduceUnsafePublicationAdvice() {
        String examples = "src/test/java/com/telamin/mongoose/";
        assertAll(
                () -> reject("docs/architecture/object_pooling.md",
                        "tries to poll/offer there first", "Offer never blocks permanently",
                        "if a free instance is available it is used"),
                () -> reject("src/main/java/com/telamin/mongoose/service/pool/impl/ObjectPoolManager.java",
                        "spin-wait briefly"),
                () -> reject(examples + "benchmark/objectpool/BenchmarkObjectPoolDistribution.java",
                        "Publish a message value using try-with-resources"),
                () -> reject(examples + "example/objectpool/PoolEventSourceServerExample.java",
                        "Publish a message value using try-with-resources"));
    }

    private static void reject(String source, String... claims) throws IOException {
        String text = Files.readString(Path.of(source)).replaceAll("(?m)^\\s*\\* ?", "").replaceAll("\\s+", " ");
        for (String claim : claims) {
            assertFalse(text.contains(claim), () -> source + ": " + claim);
        }
    }
}
