// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose;

import com.telamin.fluxtion.runtime.event.NamedFeedEvent;
import com.telamin.mongoose.connector.memory.InMemoryEventSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BootFeedTest {
    @Test
    void eventLogFollowsLiveBindingOnly() {
        @SuppressWarnings("unchecked")
        NamedFeedEvent<Object>[] records = new NamedFeedEvent[1];
        var feed = new BootFeed("web", new InMemoryEventSource<>() {
            @Override public NamedFeedEvent<Object>[] eventLog() { return records; }
        });
        assertSame(records, feed.eventLog());
        feed.revoke();
        assertEquals(0, feed.eventLog().length);
    }
}
