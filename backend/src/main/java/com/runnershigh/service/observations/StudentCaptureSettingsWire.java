package com.runnershigh.service.observations;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Predicate;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Explicit public camera configuration. A valid wire value is not ownership or operating-policy approval. */
public final class StudentCaptureSettingsWire {
    private StudentCaptureSettingsWire() {}
    private static final long TIMER_MAX=2147483647L;
    private static ObservationFailure invalid() { return new ObservationFailure("invalid_shape","captureSettings"); }
    private static Map<String,Object> boundary(Object input,Predicate<Map<String,Object>> valid) {
        try {
            var value=object(snapshot(input,new IdentityHashMap<>(),0));
            if(!valid.test(value))throw invalid();
            return value;
        } catch(RuntimeException failure) { throw invalid(); }
    }
    /** Cycle/depth guard also protects direct callers, rather than relying solely on JSON parser limits. */
    private static Object snapshot(Object input,IdentityHashMap<Object,Boolean> ancestors,int depth) {
        if(input==null||input instanceof String||input instanceof Boolean)return input;
        if(input instanceof Number number) {
            if(!(number instanceof Byte||number instanceof Short||number instanceof Integer||number instanceof Long
                    ||number instanceof Float||number instanceof Double||number instanceof BigInteger||number instanceof BigDecimal))throw invalid();
            return freeze(number);
        }
        if(depth>64||ancestors.put(input,true)!=null)throw invalid();
        try {
            if(input instanceof Map<?,?> source) {
                var target=new LinkedHashMap<String,Object>();
                for(var entry:source.entrySet()) {
                    if(!(entry.getKey() instanceof String key))throw invalid();
                    target.put(key,snapshot(entry.getValue(),ancestors,depth+1));
                }
                return Collections.unmodifiableMap(target);
            }
            if(input instanceof List<?> source) {
                var target=new ArrayList<Object>();
                for(Object item:source)target.add(snapshot(item,ancestors,depth+1));
                return Collections.unmodifiableList(target);
            }
            throw invalid();
        } finally {ancestors.remove(input);}
    }
    private static boolean integer(Object input,long min,long max) {
        return count(input,min)&&((Number)input).doubleValue()<=max;
    }
    private static boolean queryValue(Map<String,Object> value) {
        return keys(value,"schemaVersion","facilityId","studentId","deviceId")&&integer(value.get("schemaVersion"),1,1)
                &&id(value.get("facilityId"))&&id(value.get("studentId"))&&id(value.get("deviceId"));
    }
    private static boolean sampling(Object input) {
        if(!keys(input,"version","analysisScheduleVersion","cadenceMs","maxLatenessMs","frameTimeoutMs","processingTimeoutMs","mimeType","targetScope"))return false;
        var value=object(input);
        return version(value.get("version"))&&version(value.get("analysisScheduleVersion"))
                &&integer(value.get("cadenceMs"),1,TIMER_MAX)
                &&integer(value.get("maxLatenessMs"),0,countValue(value.get("cadenceMs"))-1)
                &&integer(value.get("frameTimeoutMs"),1,TIMER_MAX)&&integer(value.get("processingTimeoutMs"),1,TIMER_MAX)
                &&member(value.get("mimeType"),"image/jpeg","image/png","image/webp")
                &&member(value.get("targetScope"),"assigned_study_place","unresolved");
    }
    private static boolean storage(Object input) {
        if(!keys(input,"version","retentionDays","maxLocalImageBytes","minFreeBytes","maxTransferGraceMs"))return false;
        var value=object(input);
        return version(value.get("version"))&&integer(value.get("retentionDays"),7,7)&&integer(value.get("maxLocalImageBytes"),1,MAX)
                &&integer(value.get("minFreeBytes"),0,MAX)&&integer(value.get("maxTransferGraceMs"),0,TIMER_MAX);
    }
    private static boolean camera(Object input) {
        if(!keys(input,"width","height","jpegQuality"))return false;
        var value=object(input);
        return integer(value.get("width"),1,8192)&&integer(value.get("height"),1,8192)&&number(value.get("jpegQuality"),0,1);
    }
    private static boolean clock(Object input) {
        if(!keys(input,"maxWallJumpMs","frameTimingBudgetMs","maxUncertaintyMs"))return false;
        var value=object(input);
        return number(value.get("maxWallJumpMs"),0,MAX)&&number(value.get("frameTimingBudgetMs"),0,MAX)
                &&number(value.get("maxUncertaintyMs"),0,MAX)&&((Number)value.get("maxUncertaintyMs")).doubleValue()>0;
    }
    private static boolean delivery(Object input) {
        String[] fields={"maxRecords","maxPayloadBytes","maxAttempts","retryDelayMs","entryTtlMs","ackRetentionMs","leaseMs","pollMs"};
        if(!keys(input,fields))return false;
        var value=object(input);
        for(String field:fields)if(!integer(value.get(field),field.equals("ackRetentionMs")?0:1,field.equals("pollMs")?TIMER_MAX:MAX))return false;
        return true;
    }
    private static boolean configuration(Map<String,Object> value) {
        return id(value.get("facilityId"))&&sampling(value.get("capture"))&&storage(value.get("storage"))&&camera(value.get("camera"))
                &&delivery(value.get("delivery"))&&integer(value.get("maintenanceIntervalMs"),1,TIMER_MAX);
    }
    private static boolean facilityValue(Map<String,Object> value) {
        return keys(value,"facilityId","capture","storage","camera","delivery","maintenanceIntervalMs")&&configuration(value);
    }
    private static boolean settingsValue(Map<String,Object> value) {
        return keys(value,"schemaVersion","policyVersion","facilityId","studentId","deviceId","capture","storage","camera","clock","delivery","maintenanceIntervalMs")
                &&integer(value.get("schemaVersion"),1,1)&&version(value.get("policyVersion"))&&id(value.get("studentId"))&&id(value.get("deviceId"))
                &&configuration(value)&&clock(value.get("clock"));
    }
    private static boolean resultValue(Map<String,Object> value) {
        if(keys(value,"status","settings","observedAt"))return "ready".equals(value.get("status"))&&record(value.get("settings"))
                &&settingsValue(object(value.get("settings")))&&instant(value.get("observedAt"));
        if(!keys(value,"status","reason"))return false;
        return "unavailable".equals(value.get("status"))&&"settings_not_configured".equals(value.get("reason"))
                ||"rejected".equals(value.get("status"))&&member(value.get("reason"),"invalid_payload","unauthorized","device_denied")
                ||"retryable_error".equals(value.get("status"))&&"dependency_failure".equals(value.get("reason"));
    }
    public static Map<String,Object> query(Object input) {return boundary(input,StudentCaptureSettingsWire::queryValue);}
    public static Map<String,Object> samplingPolicy(Object input) {return boundary(input,StudentCaptureSettingsWire::sampling);}
    public static Map<String,Object> settings(Object input) {return boundary(input,StudentCaptureSettingsWire::settingsValue);}
    public static Map<String,Object> facility(Object input) {return boundary(input,StudentCaptureSettingsWire::facilityValue);}
    public static Map<String,Object> result(Object input) {return boundary(input,StudentCaptureSettingsWire::resultValue);}
    public static Map<String,Object> parse(String kind,Object input) {
        return switch(kind) {
            case "query" -> query(input);case "settings" -> settings(input);case "facility" -> facility(input);case "result" -> result(input);
            default -> throw new IllegalArgumentException("unknown_capture_settings_kind");
        };
    }
    public static Map<String,Object> validate(String kind,Object input) {
        try {return map("ok",true,"value",parse(kind,input));}
        catch(ObservationFailure failure){return map("ok",false,"issues",failure.issues());}
    }
}
