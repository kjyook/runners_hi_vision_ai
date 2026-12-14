package com.runnershigh.service.observations;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Required deployment policy. Development/test examples are supplied separately. */
@Component
public record CaptureStreamPolicy(String version,Duration bindingTtl,int maxRecords,int maxJsonBytes,
        int maxConcurrentRequests,Duration requestTimeout) {
    public CaptureStreamPolicy(@Value("${rhv.capture-streams.policy-version}") String version,
            @Value("${rhv.capture-streams.binding-ttl}") Duration bindingTtl,
            @Value("${rhv.capture-streams.max-records}") int maxRecords,
            @Value("${rhv.capture-streams.max-json-bytes}") int maxJsonBytes,
            @Value("${rhv.capture-streams.max-concurrent-requests}") int maxConcurrentRequests,
            @Value("${rhv.capture-streams.request-timeout}") Duration requestTimeout) {
        if(!ObservationValues.version(version)||!wholeMillis(bindingTtl)||!wholeMillis(requestTimeout)
                ||maxRecords<1||maxJsonBytes<1||maxJsonBytes>65536||maxConcurrentRequests<1||maxConcurrentRequests>10000
                ||requestTimeout.compareTo(Duration.ofMinutes(5))>0)throw new IllegalArgumentException("invalid_capture_stream_policy");
        this.version=version;this.bindingTtl=bindingTtl;this.maxRecords=maxRecords;this.maxJsonBytes=maxJsonBytes;
        this.maxConcurrentRequests=maxConcurrentRequests;this.requestTimeout=requestTimeout;
    }
    private static boolean wholeMillis(Duration value) {
        if(value==null||value.isNegative()||value.isZero())return false;
        try {long millis=value.toMillis();return millis>=1&&millis<=ObservationValues.MAX&&value.equals(Duration.ofMillis(millis));}
        catch(ArithmeticException invalid){return false;}
    }
}
