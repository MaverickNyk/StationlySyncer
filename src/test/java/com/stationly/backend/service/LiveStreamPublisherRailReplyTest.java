package com.stationly.backend.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The backend's {@code rail} answer is read from the reply's top level only (PR #94 review). */
class LiveStreamPublisherRailReplyTest {

    @Test
    void onlyATopLevelBooleanRailCounts() {
        assertEquals(Boolean.TRUE, LiveStreamPublisher.railIn("{\"ok\":true,\"rail\":true}"));
        assertEquals(Boolean.FALSE, LiveStreamPublisher.railIn("{\"rail\": false, \"accepted\": 3}"));
        assertNull(LiveStreamPublisher.railIn("{\"ok\":true}"), "not said: no answer");
        assertNull(LiveStreamPublisher.railIn("{\"stations\":{\"x\":{\"rail\":false}}}"), "a rail field deeper down is not the answer");
        assertNull(LiveStreamPublisher.railIn("{\"rail\":\"false\"}"), "not a boolean");
        assertNull(LiveStreamPublisher.railIn("not json \"rail\": false"), "unreadable: no answer");
        assertNull(LiveStreamPublisher.railIn(""));
        assertNull(LiveStreamPublisher.railIn(null));
    }
}
