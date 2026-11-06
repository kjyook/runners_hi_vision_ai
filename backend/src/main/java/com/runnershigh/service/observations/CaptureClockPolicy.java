package com.runnershigh.service.observations;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Required policy; deployment and disposable test examples are supplied outside this class. */
@Component
public record CaptureClockPolicy(String version,Duration challengeTtl,Duration profileValidity,int maxChallenges,
        int maxReceipts,int maxJsonBytes,int maxConcurrentRequests,Duration requestTimeout,long maxRoundTripMs,
        long maxCommitDelayMs,long maxWallJumpMs,long maxUncertaintyMs,long timestampResolutionMs,double maxDriftPpm) {
    public CaptureClockPolicy(@Value("${rhv.capture-clock.policy-version}") String version,
            @Value("${rhv.capture-clock.challenge-ttl}") Duration challengeTtl,
            @Value("${rhv.capture-clock.profile-validity}") Duration profileValidity,
            @Value("${rhv.capture-clock.max-challenges}") int maxChallenges,
            @Value("${rhv.capture-clock.max-receipts}") int maxReceipts,
            @Value("${rhv.capture-clock.max-json-bytes}") int maxJsonBytes,
            @Value("${rhv.capture-clock.max-concurrent-requests}") int maxConcurrentRequests,
            @Value("${rhv.capture-clock.request-timeout}") Duration requestTimeout,
            @Value("${rhv.capture-clock.max-round-trip-ms}") long maxRoundTripMs,
            @Value("${rhv.capture-clock.max-commit-delay-ms}") long maxCommitDelayMs,
            @Value("${rhv.capture-clock.max-wall-jump-ms}") long maxWallJumpMs,
            @Value("${rhv.capture-clock.max-uncertainty-ms}") long maxUncertaintyMs,
            @Value("${rhv.capture-clock.timestamp-resolution-ms}") long timestampResolutionMs,
            @Value("${rhv.capture-clock.max-drift-ppm}") double maxDriftPpm) {
        if(!wholeMillis(challengeTtl)||!wholeMillis(profileValidity)||!wholeMillis(requestTimeout)||maxChallenges<1||maxReceipts<1
                ||maxJsonBytes<1||maxJsonBytes>65536||maxConcurrentRequests<1||maxConcurrentRequests>10000
                ||requestTimeout.compareTo(Duration.ofMinutes(5))>0)throw new IllegalArgumentException("invalid_capture_clock_policy");
        try {new ObservationClockCalibration.Policy(version,maxRoundTripMs,maxCommitDelayMs,maxWallJumpMs,profileValidity.toMillis(),maxUncertaintyMs,timestampResolutionMs,maxDriftPpm);}
        catch(RuntimeException invalid){throw new IllegalArgumentException("invalid_capture_clock_policy");}
        this.version=version;this.challengeTtl=challengeTtl;this.profileValidity=profileValidity;this.maxChallenges=maxChallenges;
        this.maxReceipts=maxReceipts;this.maxJsonBytes=maxJsonBytes;this.maxConcurrentRequests=maxConcurrentRequests;this.requestTimeout=requestTimeout;
        this.maxRoundTripMs=maxRoundTripMs;this.maxCommitDelayMs=maxCommitDelayMs;this.maxWallJumpMs=maxWallJumpMs;
        this.maxUncertaintyMs=maxUncertaintyMs;this.timestampResolutionMs=timestampResolutionMs;this.maxDriftPpm=maxDriftPpm;
    }
    public ObservationClockCalibration.Policy calibration() {
        return new ObservationClockCalibration.Policy(version,maxRoundTripMs,maxCommitDelayMs,maxWallJumpMs,profileValidity.toMillis(),maxUncertaintyMs,timestampResolutionMs,maxDriftPpm);
    }
    private static boolean wholeMillis(Duration value) {
        if(value==null||value.isNegative()||value.isZero())return false;
        try {long millis=value.toMillis();return millis>=1&&millis<=ObservationValues.MAX&&value.equals(Duration.ofMillis(millis));}
        catch(ArithmeticException invalid){return false;}
    }
}
