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

    @Test
    void aBackendNotReadyYetSaysRailPendingAndThatIsNoAnswer() {
        // PR #208 review: a worker that has not read its flags says railPending, and
        // the Syncer keeps its last answer rather than reading it as "no".
        assertTrue(LiveStreamPublisher.railPendingIn("{\"stations\":1,\"railPending\":true}"));
        assertFalse(LiveStreamPublisher.railPendingIn("{\"stations\":1,\"rail\":false}"));
        assertFalse(LiveStreamPublisher.railPendingIn("{\"x\":{\"railPending\":true}}"), "only at the top level");
        assertFalse(LiveStreamPublisher.railPendingIn("{\"railPending\":\"true\"}"), "a boolean only");
        assertFalse(LiveStreamPublisher.railPendingIn("not json"));
        assertFalse(LiveStreamPublisher.railPendingIn(null));
    }
}
