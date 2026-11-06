package com.runnershigh.service.evidence;

import com.runnershigh.service.observations.ObservationFailure;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import java.util.regex.Pattern;
import java.util.function.Function;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Existing evidence JSON contracts only. Shape validity is never current ownership or selection authority. */
public final class EvidenceWire {
    private EvidenceWire() {}
    private static final String[] BINDING={"facilityId","studentId","captureId","deviceId","evidenceId","contentHash"};
    private static final String[] LOCAL={"facilityId","studentId","captureId","deviceId","evidenceId","contentHash","schemaVersion","capturedAt","captureTimeTrust","retentionAnchor","mimeType","byteSize","localState","localExpiresAt","lastConfirmedAt","retentionPolicyVersion"};
    private static final String[] REQUEST={"facilityId","studentId","captureId","deviceId","evidenceId","schemaVersion","requestId","expectedHash","capturedAt","captureTimeTrust","mimeType","byteSize","purpose","targetRef","requesterScope","requestedAt","expiresAt","status","assetId"};
    private static final String[] ASSET={"facilityId","studentId","captureId","deviceId","evidenceId","contentHash","schemaVersion","assetId","capturedAt","captureTimeTrust","mimeType","byteSize","storedAt","serverExpiresAt","serverRetentionPolicyVersion","storageStatus","usageRefs"};
    private static final String[] CLEANUP={"facilityId","studentId","captureId","deviceId","evidenceId","contentHash","schemaVersion","cleanupId","state","requestedAt","startedAt","completedAt","lastError","retentionPolicyVersion"};
    // Full-input semantics match the existing TypeScript regexes without multiline mode.
    private static final Pattern ID=Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$");
    private static final Pattern VERSION=Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static boolean identifier(Object v){return v instanceof String s&&ID.matcher(s).matches();}
    private static boolean policy(Object v){return v instanceof String s&&VERSION.matcher(s).matches();}
    private static boolean mime(Object v){return member(v,"image/jpeg","image/png","image/webp");}
    private static boolean trust(Object v){return member(v,"verified","unverified","quarantined");}
    private static boolean nullableInstant(Object v){return v==null||instant(v);}
    private static ObservationFailure bad(String path){return new ObservationFailure("invalid_shape",path);}
    private static ObservationFailure bad(String path,String code){return new ObservationFailure(code,path);}
    private static void require(boolean valid,String path){if(!valid)throw bad(path);}
    private static void require(boolean valid,String path,String code){if(!valid)throw bad(path,code);}
    private static boolean identity(Map<String,Object> v){return List.of("facilityId","studentId","captureId","deviceId","evidenceId").stream().allMatch(k->identifier(v.get(k)));}
    private static boolean bound(Map<String,Object> v){return identity(v)&&hash(v.get("contentHash"));}
    private static String root(String kind){return switch(kind){case "binding"->"binding";case "target"->"targetRef";case "requester"->"requesterScope";case "usage"->"usageRef";case "local"->"localEvidence";case "request"->"request";case "asset"->"asset";case "cleanup"->"cleanup";case "selection"->"selection";case "ack"->"storageAck";default->"evidence";};}
    private static Object snapshot(Object input,IdentityHashMap<Object,Boolean> ancestors,int depth){
        if(input==null||input instanceof String||input instanceof Boolean)return input;
        if(input instanceof Number n){
            if(!(n instanceof Byte||n instanceof Short||n instanceof Integer||n instanceof Long||n instanceof Float||n instanceof Double||n instanceof BigInteger||n instanceof BigDecimal))throw bad("evidence");
            return freeze(n);
        }
        if(depth>64||ancestors.put(input,true)!=null)throw bad("evidence");
        try{
            if(input instanceof Map<?,?> source){var result=new LinkedHashMap<String,Object>();for(var entry:source.entrySet()){if(!(entry.getKey() instanceof String key))throw bad("evidence");result.put(key,snapshot(entry.getValue(),ancestors,depth+1));}return Collections.unmodifiableMap(result);}
            if(input instanceof List<?> source){var result=new ArrayList<Object>();for(Object item:source)result.add(snapshot(item,ancestors,depth+1));return Collections.unmodifiableList(result);}
            throw bad("evidence");
        }finally{ancestors.remove(input);}
    }
    private static Map<String,Object> boundary(Object input,String kind,Function<Object,Map<String,Object>> validator){
        final Object stable;
        try{stable=snapshot(input,new IdentityHashMap<>(),0);}catch(RuntimeException invalid){throw bad(root(kind));}
        try{return validator.apply(stable);}catch(ObservationFailure invalid){throw invalid;}catch(RuntimeException invalid){throw bad(root(kind));}
    }
    private static Map<String,Object> bindingValue(Object input){
        require(keys(input,BINDING),"binding");var v=object(input);require(identity(v),"binding.identity","invalid_id");require(hash(v.get("contentHash")),"binding.contentHash");return copy(v);
    }
    private static Map<String,Object> targetValue(Object input){
        require(record(input),"targetRef");var v=object(input);
        if(Objects.equals(v.get("kind"),"report")&&keys(v,"kind","reportId","revision")&&identifier(v.get("reportId"))&&count(v.get("revision"),1))return copy(v);
        if(Objects.equals(v.get("kind"),"episode")&&keys(v,"kind","episodeId","policyVersion")&&identifier(v.get("episodeId"))&&policy(v.get("policyVersion")))return copy(v);
        throw bad("targetRef");
    }
    private static Map<String,Object> requesterValue(Object input){
        require(record(input),"requesterScope");var v=object(input);require(identifier(v.get("facilityId"))&&identifier(v.get("studentId")),"requesterScope");
        if(Objects.equals(v.get("kind"),"service_job")&&keys(v,"kind","facilityId","studentId","jobId")&&identifier(v.get("jobId")))return copy(v);
        if(Objects.equals(v.get("kind"),"teacher")&&keys(v,"kind","facilityId","studentId","accountId")&&identifier(v.get("accountId")))return copy(v);
        throw bad("requesterScope");
    }
    private static Map<String,Object> usageValue(Object input){
        require(keys(input,"purpose","targetRef"),"usageRef");var v=object(input);require(member(v.get("purpose"),"report_evidence","attention_evidence","teacher_evidence"),"usageRef");
        var target=targetValue(v.get("targetRef"));require(Objects.equals(v.get("purpose"),"teacher_evidence")||Objects.equals(v.get("purpose"),"report_evidence")&&Objects.equals(target.get("kind"),"report")||Objects.equals(v.get("purpose"),"attention_evidence")&&Objects.equals(target.get("kind"),"episode"),"usageRef.targetRef","scope_mismatch");
        return map("purpose",v.get("purpose"),"targetRef",target);
    }
    private static Map<String,Object> localValue(Object input){
        require(keys(input,LOCAL)&&Objects.equals(object(input).get("schemaVersion"),1L),"localEvidence");var v=object(input);
        require(bound(v),"localEvidence.binding");require(mime(v.get("mimeType"))&&count(v.get("byteSize"),1)&&policy(v.get("retentionPolicyVersion")),"localEvidence.metadata");
        require(member(v.get("localState"),"pending","stored","permission_required","storage_error","missing","expired","deleting","deleted"),"localEvidence.localState","invalid_enum");
        require(trust(v.get("captureTimeTrust")),"localEvidence.captureTimeTrust","invalid_enum");
        require(instant(v.get("capturedAt"))&&instant(v.get("localExpiresAt"))&&instant(v.get("lastConfirmedAt")),"localEvidence.time","invalid_time");
        var a=v.get("retentionAnchor");require(keys(a,"startedAt","basis","reason"),"localEvidence.retentionAnchor");var anchor=object(a);
        require(instant(anchor.get("startedAt")),"localEvidence.retentionAnchor.startedAt","invalid_time");
        boolean verified=Objects.equals(v.get("captureTimeTrust"),"verified");
        require(verified?Objects.equals(anchor.get("basis"),"verified_capture")&&Objects.equals(anchor.get("reason"),"verified_capture_time")&&Objects.equals(anchor.get("startedAt"),v.get("capturedAt"))
                :Objects.equals(anchor.get("basis"),"device_storage")&&Objects.equals(anchor.get("reason"),v.get("captureTimeTrust")+"_capture_time"),"localEvidence.retentionAnchor");
        require(compare(v.get("localExpiresAt"),anchor.get("startedAt"))>0&&compare(v.get("lastConfirmedAt"),anchor.get("startedAt"))>=0&&(!Objects.equals(v.get("localState"),"expired")||compare(v.get("lastConfirmedAt"),v.get("localExpiresAt"))>=0),"localEvidence.time","invalid_period");return copy(v);
    }
    private static Map<String,Object> requestValue(Object input){
        require(keys(input,REQUEST)&&Objects.equals(object(input).get("schemaVersion"),1L),"request");var v=object(input);
        require(identity(v)&&identifier(v.get("requestId")),"request.identity","invalid_id");require(hash(v.get("expectedHash"))&&mime(v.get("mimeType"))&&count(v.get("byteSize"),1),"request.metadata");
        require(member(v.get("status"),"requested","waiting_device","transferring","storing","ready","failed","expired"),"request.status","invalid_enum");require(trust(v.get("captureTimeTrust")),"request.captureTimeTrust","invalid_enum");
        require(Objects.equals(v.get("status"),"ready")?identifier(v.get("assetId")):v.get("assetId")==null,"request.assetId");
        require(instant(v.get("capturedAt"))&&instant(v.get("requestedAt"))&&instant(v.get("expiresAt")),"request.time","invalid_time");
        require((!Objects.equals(v.get("captureTimeTrust"),"verified")||compare(v.get("requestedAt"),v.get("capturedAt"))>=0)&&compare(v.get("expiresAt"),v.get("requestedAt"))>0,"request.time","invalid_period");
        var usage=usageValue(map("purpose",v.get("purpose"),"targetRef",v.get("targetRef")));var scope=requesterValue(v.get("requesterScope"));
        require(Objects.equals(scope.get("facilityId"),v.get("facilityId"))&&Objects.equals(scope.get("studentId"),v.get("studentId"))&&Objects.equals(Objects.equals(usage.get("purpose"),"teacher_evidence"),Objects.equals(scope.get("kind"),"teacher")),"request.requesterScope","scope_mismatch");return copy(v);
    }
    private static Map<String,Object> assetValue(Object input){
        require(keys(input,ASSET)&&Objects.equals(object(input).get("schemaVersion"),1L),"asset");var v=object(input);
        require(bound(v)&&identifier(v.get("assetId")),"asset.binding");require(mime(v.get("mimeType"))&&count(v.get("byteSize"),1)&&policy(v.get("serverRetentionPolicyVersion")),"asset.metadata");
        require(member(v.get("storageStatus"),"pending","storing","available","failed","expired","deleted"),"asset.storageStatus","invalid_enum");require(trust(v.get("captureTimeTrust")),"asset.captureTimeTrust","invalid_enum");
        require(instant(v.get("capturedAt"))&&instant(v.get("serverExpiresAt"))&&nullableInstant(v.get("storedAt")),"asset.time","invalid_time");
        boolean persisted=member(v.get("storageStatus"),"available","expired","deleted");require(persisted?v.get("storedAt")!=null:v.get("storedAt")==null,"asset.storedAt");
        require((!Objects.equals(v.get("captureTimeTrust"),"verified")||compare(v.get("serverExpiresAt"),v.get("capturedAt"))>0)&&(v.get("storedAt")==null||(!Objects.equals(v.get("captureTimeTrust"),"verified")||compare(v.get("storedAt"),v.get("capturedAt"))>=0)&&compare(v.get("storedAt"),v.get("serverExpiresAt"))<0),"asset.time","invalid_period");
        require(v.get("usageRefs") instanceof List<?> l&&!l.isEmpty(),"asset.usageRefs");var seen=new HashSet<Map<String,Object>>();int index=0;
        for(Object raw:(List<?>)v.get("usageRefs")){Map<String,Object> usage;try{usage=usageValue(raw);}catch(ObservationFailure invalid){throw bad("asset.usageRefs["+index+"]");}require(seen.add(usage),"asset.usageRefs["+index+"]","duplicate_id");index++;}return copy(v);
    }
    private static Map<String,Object> cleanupValue(Object input){
        require(keys(input,CLEANUP)&&Objects.equals(object(input).get("schemaVersion"),1L),"cleanup");var v=object(input);
        require(bound(v)&&identifier(v.get("cleanupId"))&&policy(v.get("retentionPolicyVersion")),"cleanup.binding");require(member(v.get("state"),"pending","running","succeeded","failed"),"cleanup.state","invalid_enum");
        require(instant(v.get("requestedAt"))&&nullableInstant(v.get("startedAt"))&&nullableInstant(v.get("completedAt")),"cleanup.time","invalid_time");
        require((v.get("startedAt")==null||compare(v.get("startedAt"),v.get("requestedAt"))>=0)&&(v.get("completedAt")==null||v.get("startedAt")!=null&&compare(v.get("completedAt"),v.get("startedAt"))>=0),"cleanup.time","invalid_period");
        boolean valid=switch((String)v.get("state")){case "pending"->v.get("startedAt")==null&&v.get("completedAt")==null&&v.get("lastError")==null;case "running"->v.get("startedAt")!=null&&v.get("completedAt")==null&&v.get("lastError")==null;case "succeeded"->v.get("startedAt")!=null&&v.get("completedAt")!=null&&v.get("lastError")==null;case "failed"->v.get("startedAt")!=null&&v.get("completedAt")!=null&&member(v.get("lastError"),"permission_required","delete_failed","index_conflict","storage_unavailable");default->false;};require(valid,"cleanup.stateFields");return copy(v);
    }
    private static Map<String,Object> selectionValue(Object input){
        require(keys(input,"requestKey","binding","usage"),"selection");var v=object(input);require(identifier(v.get("requestKey")),"selection.requestKey","invalid_id");return map("requestKey",v.get("requestKey"),"binding",bindingValue(v.get("binding")),"usage",usageValue(v.get("usage")));
    }
    private static Map<String,Object> ackValue(Object input){
        require(keys(input,"requestId","assetId","contentHash","storedAt","serverExpiresAt"),"storageAck");var v=object(input);require(identifier(v.get("requestId"))&&identifier(v.get("assetId"))&&hash(v.get("contentHash")),"storageAck.binding");require(instant(v.get("storedAt"))&&instant(v.get("serverExpiresAt")),"storageAck.time","invalid_time");require(compare(v.get("storedAt"),v.get("serverExpiresAt"))<0,"storageAck.time","invalid_period");return copy(v);
    }
    public static Map<String,Object> binding(Object input){return boundary(input,"binding",EvidenceWire::bindingValue);}
    public static Map<String,Object> target(Object input){return boundary(input,"target",EvidenceWire::targetValue);}
    public static Map<String,Object> requester(Object input){return boundary(input,"requester",EvidenceWire::requesterValue);}
    public static Map<String,Object> usage(Object input){return boundary(input,"usage",EvidenceWire::usageValue);}
    public static Map<String,Object> selection(Object input){return boundary(input,"selection",EvidenceWire::selectionValue);}
    public static Map<String,Object> ack(Object input){return boundary(input,"ack",EvidenceWire::ackValue);}
    public static Map<String,Object> local(Object input){return boundary(input,"local",EvidenceWire::localValue);}
    public static Map<String,Object> request(Object input){return boundary(input,"request",EvidenceWire::requestValue);}
    public static Map<String,Object> asset(Object input){return boundary(input,"asset",EvidenceWire::assetValue);}
    public static Map<String,Object> cleanup(Object input){return boundary(input,"cleanup",EvidenceWire::cleanupValue);}
    public static Map<String,Object> validate(String kind,Object input){
        if(kind==null)return map("ok",false,"issues",List.of(map("code","invalid_shape","path","evidence")));
        try{return map("ok",true,"value",switch(kind){case "binding"->binding(input);case "target"->target(input);case "requester"->requester(input);case "usage"->usage(input);case "selection"->selection(input);case "ack"->ack(input);case "local"->local(input);case "request"->request(input);case "asset"->asset(input);case "cleanup"->cleanup(input);default->throw bad("evidence");});}
        catch(ObservationFailure invalid){return map("ok",false,"issues",invalid.issues());}
    }
}
