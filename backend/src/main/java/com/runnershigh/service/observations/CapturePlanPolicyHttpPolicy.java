package com.runnershigh.service.observations;

import java.time.Duration;

/** Explicit deployment budgets only; this value does not enable the endpoint. */
public record CapturePlanPolicyHttpPolicy(int maxJsonBytes,int maxConcurrentRequests,Duration requestTimeout) {
    public CapturePlanPolicyHttpPolicy {
        if(maxJsonBytes<1||maxJsonBytes>65536||maxConcurrentRequests<1||maxConcurrentRequests>10000
                ||!wholeMillis(requestTimeout)||requestTimeout.compareTo(Duration.ofMinutes(5))>0)
            throw new IllegalArgumentException("invalid_capture_plan_policy_http_policy");
    }
    private static boolean wholeMillis(Duration value) {
        if(value==null||value.isNegative()||value.isZero())return false;
        try {long millis=value.toMillis();return millis>=1&&value.equals(Duration.ofMillis(millis));}
        catch(ArithmeticException invalid){return false;}
    }
}
