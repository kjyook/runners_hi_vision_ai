package com.runnershigh.service.evidence;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Private bytes/receipt boundary. A descriptor is not authorization and must never be a public DTO. */
public interface EvidenceBlobStore {
    long SEVEN_DAYS_MS=604800000L;
    record Descriptor(String storageKey,Map<String,Object> binding,String mimeType,long byteSize,
            String storedAt,String serverExpiresAt,String serverRetentionPolicyVersion,String state) {
        public Descriptor {
            binding=EvidenceWire.binding(binding);
            if(!hash(storageKey)||!member(mimeType,"image/jpeg","image/png","image/webp")||byteSize<1||byteSize>MAX
                    ||!instant(storedAt)||!instant(serverExpiresAt)||!version(serverRetentionPolicyVersion)
                    ||!member(state,"available","deleting","deleted")
                    ||Instant.parse(serverExpiresAt).toEpochMilli()-Instant.parse(storedAt).toEpochMilli()!=SEVEN_DAYS_MS)
                throw new IllegalArgumentException("invalid_blob_descriptor");
        }
        @Override public String toString(){return "EvidenceBlobDescriptor[state="+state+"]";}
    }
    /** Holds the app's per-blob exclusion until fresh authority/metadata checks finish. */
    interface ReadLease extends AutoCloseable {
        Descriptor descriptor();
        byte[] bytes();
        /** Fresh bytes/receipt/expiry check, not just the cached descriptor from open(). */
        void verify();
        @Override void close();
    }
    final class Failure extends RuntimeException {
        private final String code;
        public Failure(String code) {
            super(Objects.requireNonNull(code));
            if(!java.util.Set.of("invalid_input","storage_unavailable","file_conflict","missing","expired","busy","resource_limit").contains(code))
                throw new IllegalArgumentException("invalid_blob_failure");
            this.code=code;
        }
        public String code(){return code;}
    }
    /** First complete durable publication creates a permanent receipt; duplicate/retry never resets its clock. */
    Descriptor put(Map<String,Object> binding,String mimeType,byte[] bytes,String policyVersion,long retentionMs);
    /** null only when no durable receipt exists. A deleted receipt prevents resurrection. */
    Descriptor inspect(Map<String,Object> binding);
    ReadLease open(Descriptor expected);
    /** Requires elapsed original expiry; never recursively deletes a caller-provided path or modified image. */
    boolean deleteExpired(Descriptor expected);
}
