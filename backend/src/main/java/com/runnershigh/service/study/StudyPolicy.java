package com.runnershigh.service.study;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Required deployment inputs. Local/test examples are configured outside this module. */
@Component
public record StudyPolicy(int maxJsonBytes,int maxConcurrentRequests,Duration requestTimeout) {
    public StudyPolicy(@Value("${rhv.study.max-json-bytes}") int maxJsonBytes,
            @Value("${rhv.study.max-concurrent-requests}") int maxConcurrentRequests,
            @Value("${rhv.study.request-timeout}") Duration requestTimeout) {
        if(maxJsonBytes<1||maxJsonBytes>65536||maxConcurrentRequests<1||maxConcurrentRequests>10000
                ||requestTimeout==null||requestTimeout.compareTo(Duration.ofMillis(1))<0||requestTimeout.compareTo(Duration.ofMinutes(5))>0)throw new IllegalArgumentException("invalid_study_policy");
        this.maxJsonBytes=maxJsonBytes;this.maxConcurrentRequests=maxConcurrentRequests;this.requestTimeout=requestTimeout;
    }
}
