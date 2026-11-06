package com.runnershigh.service.observations;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Predicate;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Public companion receipt schema. Wire validity never authorizes a caller or proves policy hash semantics. */
public final class CapturePlanPolicyWire {
    private CapturePlanPolicyWire(){}
    private static final String[] REQUEST={"schemaVersion","requestId","facilityId","studentId","deviceId","captureStreamId"};
    private static final String[] IDS={"policyReceiptId","facilityId","studentId","deviceId","sessionId","clientInstanceId","captureStreamId","bindingRevision"};
    private static final String[] POLICY={"schemaVersion","policyReceiptId","facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId","captureStreamId","bindingRevision","settingsVersion","capture","policyHash","issuedAt","validUntil"};
    private static ObservationFailure invalid(){return new ObservationFailure("invalid_shape","capturePlanPolicy");}
    private static Object snapshot(Object input,IdentityHashMap<Object,Boolean> ancestors,int depth){
        if(input==null||input instanceof String||input instanceof Boolean)return input;
        if(input instanceof Number number){
            if(!(number instanceof Byte||number instanceof Short||number instanceof Integer||number instanceof Long||number instanceof Float||number instanceof Double||number instanceof BigInteger||number instanceof BigDecimal))throw invalid();
            return freeze(number);
        }
        if(depth>64||ancestors.put(input,true)!=null)throw invalid();
        try{
            if(input instanceof Map<?,?> map){var copy=new LinkedHashMap<String,Object>();for(var e:map.entrySet()){if(!(e.getKey() instanceof String key))throw invalid();copy.put(key,snapshot(e.getValue(),ancestors,depth+1));}return Collections.unmodifiableMap(copy);}
            if(input instanceof List<?> list){var copy=new ArrayList<Object>();for(Object value:list)copy.add(snapshot(value,ancestors,depth+1));return Collections.unmodifiableList(copy);}
            throw invalid();
        }finally{ancestors.remove(input);}
    }
    private static Map<String,Object> boundary(Object raw,Predicate<Map<String,Object>> valid){
        try{var value=object(snapshot(raw,new IdentityHashMap<>(),0));if(!valid.test(value))throw invalid();return value;}catch(RuntimeException failure){throw invalid();}
    }
    private static boolean schema(Object value){return count(value,1)&&countValue(value)==1;}
    private static boolean requestValue(Map<String,Object> value){return keys(value,REQUEST)&&schema(value.get("schemaVersion"))&&Arrays.stream(REQUEST).skip(1).allMatch(k->id(value.get(k)));}
    private static boolean policyValue(Map<String,Object> value){
        if(!keys(value,POLICY)||!schema(value.get("schemaVersion"))||!Arrays.stream(IDS).allMatch(k->id(value.get(k)))||!count(value.get("sessionRevision"),1)
                ||!version(value.get("settingsVersion"))||!hash(value.get("policyHash"))||!instant(value.get("issuedAt"))||!instant(value.get("validUntil"))||compare(value.get("issuedAt"),value.get("validUntil"))>=0)return false;
        StudentCaptureSettingsWire.samplingPolicy(value.get("capture"));return true;
    }
    private static boolean resultValue(Map<String,Object> value){
        if(keys(value,"status","requestId","policy","observedAt","usable"))return Objects.equals(value.get("status"),"ready")&&id(value.get("requestId"))&&record(value.get("policy"))&&policyValue(object(value.get("policy")))&&instant(value.get("observedAt"))&&value.get("usable") instanceof Boolean
            &&compare(value.get("observedAt"),object(value.get("policy")).get("issuedAt"))>=0&&(!Boolean.TRUE.equals(value.get("usable"))||compare(value.get("observedAt"),object(value.get("policy")).get("validUntil"))<0);
        if(!keys(value,"status","requestId","reason")||!id(value.get("requestId")))return false;
        return Objects.equals(value.get("status"),"unavailable")&&Objects.equals(value.get("reason"),"settings_not_configured")
            ||Objects.equals(value.get("status"),"conflict")&&Objects.equals(value.get("reason"),"idempotency_conflict")
            ||Objects.equals(value.get("status"),"rejected")&&Objects.equals(value.get("reason"),"stream_unavailable")
            ||Objects.equals(value.get("status"),"retryable_error")&&member(value.get("reason"),"dependency_failure","capacity_exceeded");
    }
    public static Map<String,Object> request(Object input){return boundary(input,CapturePlanPolicyWire::requestValue);}
    public static Map<String,Object> policy(Object input){return boundary(input,CapturePlanPolicyWire::policyValue);}
    public static Map<String,Object> result(Object input){return boundary(input,CapturePlanPolicyWire::resultValue);}
    public static Map<String,Object> parse(String kind,Object input){return switch(kind){case "request"->request(input);case "policy"->policy(input);case "result"->result(input);default->throw invalid();};}
    public static Map<String,Object> validate(String kind,Object input){try{return map("ok",true,"value",parse(kind,input));}catch(RuntimeException failure){return map("ok",false,"issues",List.of(map("code","invalid_shape","path","capturePlanPolicy")));}}
}
