package com.stationly.backend.nationalrail.live;

import java.util.Map;

/** Where changed rail boards go. The live one is {@link RailFanOut}; tests record. */
public interface RailPublisher {
    /**
     * @param fcm    topic → payload trimmed for Android's 4 KB FCM cap
     * @param stream topic → full payload, for the live stream and the backend cache
     */
    void publish(Map<String, Object> fcm, Map<String, Object> stream);
}
