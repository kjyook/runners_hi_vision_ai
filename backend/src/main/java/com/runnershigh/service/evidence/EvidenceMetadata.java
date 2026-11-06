package com.runnershigh.service.evidence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.evidence.EvidenceRepository.*;

/** Private ledger codec and immutable-history checks. No authorization is inferred from these values. */
final class EvidenceMetadata {
    private EvidenceMetadata(){}
    static IllegalStateException failure(){return new IllegalStateException("dependency_failure");}
    static void require(boolean value){if(!value)throw failure();}
    static Map<String,Object> binding(Map<String,Object> record){var b=new LinkedHashMap<>(pick(record,"facilityId","studentId","deviceId","captureId","evidenceId"));b.put("contentHash",record.containsKey("expectedHash")?record.get("expectedHash"):record.get("contentHash"));return EvidenceWire.binding(b);}
    static String key(Map<String,Object> record){
        var b=binding(record);try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encode(List.of(b.get("facilityId"),b.get("studentId"),b.get("deviceId"),b.get("captureId"),b.get("evidenceId"),b.get("contentHash"))).getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw failure();}
    }
    static Map<String,Object> omit(Map<String,Object> value,String...fields){var copy=new LinkedHashMap<>(value);for(String f:fields)copy.remove(f);return copy;}
    static long epoch(Object value){require(instant(value));return Instant.parse((String)value).toEpochMilli();}
    static Map<String,Object> blob(EvidenceBlobStore.Descriptor value){return map("storageKey",value.storageKey(),"binding",value.binding(),"mimeType",value.mimeType(),"byteSize",value.byteSize(),"storedAt",value.storedAt(),"serverExpiresAt",value.serverExpiresAt(),"serverRetentionPolicyVersion",value.serverRetentionPolicyVersion(),"state",value.state());}
    static EvidenceBlobStore.Descriptor blob(Object raw){
        require(keys(raw,"storageKey","binding","mimeType","byteSize","storedAt","serverExpiresAt","serverRetentionPolicyVersion","state"));var v=object(raw);
        require(count(v.get("byteSize"),1));return new EvidenceBlobStore.Descriptor((String)v.get("storageKey"),object(v.get("binding")),(String)v.get("mimeType"),countValue(v.get("byteSize")),(String)v.get("storedAt"),(String)v.get("serverExpiresAt"),(String)v.get("serverRetentionPolicyVersion"),(String)v.get("state"));
    }
    static void localHistory(Map<String,Object> old,Map<String,Object> next){
        require(epoch(next.get("localExpiresAt"))-epoch(object(next.get("retentionAnchor")).get("startedAt"))==EvidenceBlobStore.SEVEN_DAYS_MS);
        if(old==null)return;
        require(omit(old,"localState","lastConfirmedAt").equals(omit(next,"localState","lastConfirmedAt")));
        require(compare(next.get("lastConfirmedAt"),old.get("lastConfirmedAt"))>=0);
        require(!Objects.equals(old.get("localState"),"deleted")||Objects.equals(next.get("localState"),"deleted"));
        require(!member(old.get("localState"),"deleting","expired")||member(next.get("localState"),"deleting","expired","deleted","missing"));
    }
    static void requestHistory(StoredRequest old,StoredRequest next){
        if(old==null)return;
        require(old.deduplicationKey().equals(next.deduplicationKey())&&old.serverRetentionMs()==next.serverRetentionMs()&&old.serverRetentionPolicyVersion().equals(next.serverRetentionPolicyVersion()));
        require(omit(old.request(),"status","assetId").equals(omit(next.request(),"status","assetId")));
        if(member(old.request().get("status"),"ready","expired"))require(Objects.equals(old.request().get("status"),next.request().get("status"))&&Objects.equals(old.request().get("assetId"),next.request().get("assetId")));
    }
    static void assetHistory(StoredAsset old,StoredAsset next){
        require(member(next.asset().get("storageStatus"),"available","expired","deleted"));
        require(!Objects.equals(next.asset().get("storageStatus"),"available")||next.blob().state().equals("available"));
        require(!Objects.equals(next.asset().get("storageStatus"),"deleted")||next.blob().state().equals("deleted"));
        if(old==null)return;
        require(omit(old.asset(),"usageRefs","storageStatus").equals(omit(next.asset(),"usageRefs","storageStatus")));
        require(omit(blob(old.blob()),"state").equals(omit(blob(next.blob()),"state")));
        require(((List<?>)next.asset().get("usageRefs")).containsAll((List<?>)old.asset().get("usageRefs")));
        if(member(old.asset().get("storageStatus"),"expired","deleted"))require(member(next.asset().get("storageStatus"),"expired","deleted"));
        if(Objects.equals(old.asset().get("storageStatus"),"deleted"))require(Objects.equals(next.asset().get("storageStatus"),"deleted"));
        if(member(old.blob().state(),"deleting","deleted"))require(member(next.blob().state(),"deleting","deleted"));
        if(old.blob().state().equals("deleted"))require(next.blob().state().equals("deleted"));
    }
    static void identity(Map<String,Object> row,Map<String,Object> value){
        var b=binding(value);for(String field:new String[]{"facilityId","studentId","deviceId","captureId","evidenceId","contentHash"}){
            String column=switch(field){case "facilityId"->"facility_id";case "studentId"->"student_id";case "deviceId"->"device_id";case "captureId"->"capture_id";case "evidenceId"->"evidence_id";default->"content_hash";};require(Objects.equals(row.get(column),b.get(field)));
        }require(Objects.equals(row.get("binding_key"),key(value)));
    }
    static long integer(Map<String,Object> row,String field){Object value=row.get(field);require(count(value,0));return countValue(value);}
    static long timestamp(Map<String,Object> row,String field){Object v=row.get(field);require(number(v,-MAX,MAX)&&((Number)v).doubleValue()==Math.rint(((Number)v).doubleValue()));return ((Number)v).longValue();}
    static Map<String,Object> local(Map<String,Object> row){try{var v=EvidenceWire.local(json((String)row.get("record_json")));localHistory(null,v);identity(row,v);require(Objects.equals(row.get("state"),v.get("localState"))&&timestamp(row,"expires_at_ms")==epoch(v.get("localExpiresAt")));return v;}catch(RuntimeException bad){throw failure();}}
    static StoredRequest request(Map<String,Object> row){try{var v=EvidenceWire.request(json((String)row.get("record_json")));identity(row,v);require(Objects.equals(row.get("request_id"),v.get("requestId"))&&Objects.equals(row.get("state"),v.get("status"))&&timestamp(row,"expires_at_ms")==epoch(v.get("expiresAt"))&&Objects.equals(row.get("asset_id"),v.get("assetId")));return new StoredRequest(v,(String)row.get("deduplication_key"),integer(row,"server_retention_ms"),(String)row.get("server_policy_version"));}catch(RuntimeException bad){throw failure();}}
    static StoredAsset asset(Map<String,Object> row){try{var v=EvidenceWire.asset(json((String)row.get("record_json")));identity(row,v);var b=blob(json((String)row.get("blob_json")));require(Objects.equals(row.get("asset_id"),v.get("assetId"))&&Objects.equals(row.get("state"),v.get("storageStatus"))&&timestamp(row,"expires_at_ms")==epoch(v.get("serverExpiresAt"))&&Objects.equals(row.get("storage_key"),b.storageKey()));var result=new StoredAsset(v,b);assetHistory(null,result);return result;}catch(RuntimeException bad){throw failure();}}
}
