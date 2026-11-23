package com.runnershigh.service.evidence;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Serializable durable metadata transaction. No file/auth/network work belongs in its callback. */
public interface EvidenceRepository {
    record StoredRequest(Map<String,Object> request,String deduplicationKey,long serverRetentionMs,String serverRetentionPolicyVersion) {
        public StoredRequest {
            request=EvidenceWire.request(request);
            if(!hash(deduplicationKey)||serverRetentionMs!=EvidenceBlobStore.SEVEN_DAYS_MS||!version(serverRetentionPolicyVersion))
                throw new IllegalArgumentException("invalid_stored_evidence_request");
        }
        @Override public String toString(){return "StoredEvidenceRequest[status="+request.get("status")+"]";}
    }
    record StoredAsset(Map<String,Object> asset,EvidenceBlobStore.Descriptor blob) {
        public StoredAsset {
            asset=EvidenceWire.asset(asset);Objects.requireNonNull(blob);
            if(!EvidenceWire.binding(pick(asset,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash")).equals(blob.binding())
                    ||!Objects.equals(asset.get("storedAt"),blob.storedAt())||!Objects.equals(asset.get("serverExpiresAt"),blob.serverExpiresAt())
                    ||!Objects.equals(asset.get("serverRetentionPolicyVersion"),blob.serverRetentionPolicyVersion())
                    ||!Objects.equals(asset.get("mimeType"),blob.mimeType())||countValue(asset.get("byteSize"))!=blob.byteSize())
                throw new IllegalArgumentException("invalid_stored_evidence_asset");
        }
        @Override public String toString(){return "StoredEvidenceAsset[status="+asset.get("storageStatus")+"]";}
    }
    interface Transaction {
        Map<String,Object> getLocal(Map<String,Object> binding);
        void putLocal(Map<String,Object> record);
        StoredRequest getRequest(String requestId);
        StoredRequest findRequest(String deduplicationKey);
        /** Active candidates for polling. Finalized requests are addressed directly by request ID. */
        List<StoredRequest> listRequests(Map<String,Object> scope);
        void putRequest(StoredRequest record);
        StoredAsset getAsset(String assetId);
        List<StoredAsset> listAssets(Map<String,Object> binding);
        void putAsset(StoredAsset record);
    }
    /** Exception means rollback. Returned records must be detached and a successful return means durable commit. */
    <T> T transaction(Function<Transaction,T> operation);
}
