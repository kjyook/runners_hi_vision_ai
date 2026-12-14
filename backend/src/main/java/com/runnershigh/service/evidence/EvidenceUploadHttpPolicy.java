package com.runnershigh.service.evidence;

import java.time.Duration;
import java.util.Objects;

/** Explicit technical admission limits, independent of the seven-day photo retention policy. */
public record EvidenceUploadHttpPolicy(int maxImageBytes,int maxConcurrentUploads,Duration timeout) {
    public EvidenceUploadHttpPolicy {
        Objects.requireNonNull(timeout);
        if(maxImageBytes<1||maxImageBytes>64*1024*1024||maxConcurrentUploads<1||maxConcurrentUploads>1000
                ||timeout.toMillis()<1||timeout.toMillis()>300000||!timeout.equals(Duration.ofMillis(timeout.toMillis())))
            throw new IllegalArgumentException("invalid_evidence_http_policy");
    }
}
