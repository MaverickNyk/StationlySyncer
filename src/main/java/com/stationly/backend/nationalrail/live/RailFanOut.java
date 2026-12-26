package com.stationly.backend.nationalrail.live;

import com.stationly.backend.service.FcmService;
import com.stationly.backend.service.LiveStreamPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/** The same two consumers TfL boards use (TflPollingService step 3), in the same order. */
@Slf4j
@Component
@RequiredArgsConstructor
public class RailFanOut implements RailPublisher {

    private final FcmService fcmService;
    private final LiveStreamPublisher liveStreamPublisher;

    @Override
    public void publish(Map<String, Object> fcm, Map<String, Object> stream) {
        if (!fcm.isEmpty()) fcmService.publishAll(fcm);
        try {
            if (!stream.isEmpty()) liveStreamPublisher.publishAll(stream);
        } catch (Exception wsErr) {
            log.warn("🚆 [NR] Live-stream enqueue failed (FCM unaffected): {}", wsErr.getMessage());
        }
    }
}
