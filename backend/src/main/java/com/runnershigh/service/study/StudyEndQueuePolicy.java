package com.runnershigh.service.study;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
record StudyEndQueuePolicy(boolean enabled, int maxRequests, Duration timeout) {
    StudyEndQueuePolicy(@Value("${rhv.messaging.enabled:false}") boolean enabled,
            @Value("${rhv.study.max-concurrent-end-requests:128}") int maxRequests,
            @Value("${rhv.study.end-request-timeout:15s}") Duration timeout) {
        if (maxRequests < 1 || maxRequests > 1_000 || timeout == null
                || timeout.toMillis() < 1 || timeout.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new IllegalArgumentException("invalid_study_end_queue_policy");
        }
        this.enabled = enabled;
        this.maxRequests = maxRequests;
        this.timeout = timeout;
    }
}
