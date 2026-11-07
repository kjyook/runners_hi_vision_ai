package com.runnershigh.service.evidence;

import java.util.List;
import java.util.HashSet;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Required policy snapshot, not operating defaults. Local versions are resolved by the caller's facility adapter. */
public record EvidencePolicy(String localRetentionPolicyVersion,String serverRetentionPolicyVersion,long serverRetentionMs,
        long requestTtlMs,long maxBytesPerFile,List<String> allowedMimeTypes) {
    public EvidencePolicy {
        if(!version(localRetentionPolicyVersion)||!version(serverRetentionPolicyVersion)
                ||serverRetentionMs!=EvidenceBlobStore.SEVEN_DAYS_MS||requestTtlMs<1||requestTtlMs>MAX
                ||maxBytesPerFile<1||maxBytesPerFile>MAX||allowedMimeTypes==null||allowedMimeTypes.isEmpty()
                ||new HashSet<>(allowedMimeTypes).size()!=allowedMimeTypes.size()
                ||allowedMimeTypes.stream().anyMatch(s->!member(s,"image/jpeg","image/png","image/webp")))
            throw new IllegalArgumentException("invalid_evidence_policy");
        allowedMimeTypes=List.copyOf(allowedMimeTypes);
    }
}
