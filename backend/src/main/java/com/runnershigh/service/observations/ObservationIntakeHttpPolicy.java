package com.runnershigh.service.observations;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Explicit metadata request resource bounds, independent of model/assessment decisions. */
@Component
public record ObservationIntakeHttpPolicy(int maxJsonBytes,int maxConcurrentRequests,Duration requestTimeout) {
    public ObservationIntakeHttpPolicy(@Value("${rhv.observation-intake.http.max-json-bytes}") int maxJsonBytes,
            @Value("${rhv.observation-intake.http.max-concurrent-requests}") int maxConcurrentRequests,
            @Value("${rhv.observation-intake.http.request-timeout}") Duration requestTimeout) {
        if(maxJsonBytes<1||maxJsonBytes>65536||maxConcurrentRequests<1||maxConcurrentRequests>10000
                ||!wholeMillis(requestTimeout))throw new IllegalArgumentException("invalid_observation_intake_http_policy");
        this.maxJsonBytes=maxJsonBytes;this.maxConcurrentRequests=maxConcurrentRequests;this.requestTimeout=requestTimeout;
    }
    private static boolean wholeMillis(Duration value) {
        if(value==null||value.isNegative()||value.isZero()||value.compareTo(Duration.ofMinutes(5))>0)return false;
        try {long millis=value.toMillis();return millis>=1&&value.equals(Duration.ofMillis(millis));}
        catch(ArithmeticException invalid){return false;}
    }
}
