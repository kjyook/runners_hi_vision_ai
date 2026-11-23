package com.runnershigh.service.devices;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
@Component
public final class DeviceInput {
    private final DevicePolicy policy;
    private final JsonMapper json=JsonMapper.builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public DeviceInput(DevicePolicy policy){
        this.policy=policy;
    }
    public Map<String,Object> body(HttpServletRequest r,String...keys){
        var allowed=Set.of(keys);
        return body(r,allowed,allowed);
    }
    public Map<String,Object> connectBody(HttpServletRequest r){
        return body(r,Set.of("facilityId","studentId","requestId","expectedRegistrationRevision"),
                Set.of("facilityId","studentId","requestId","expectedRegistrationRevision","renewalOfConnectionRevision"));
    }
    @SuppressWarnings("unchecked") private Map<String,Object> body(HttpServletRequest r,Set<String> keys,Set<String> alternateKeys){
        query(r);
        if(r.getContentType()==null||!r.getContentType().split(";",2)[0].trim().equalsIgnoreCase("application/json"))throw invalid();
        try{
            byte[] data=r.getInputStream().readNBytes(policy.maxJsonBytes()+1);
            if(data.length>policy.maxJsonBytes())throw invalid();
            Object v=json.readValue(data,Object.class);
            if(!(v instanceof Map<?,?> m)||(!m.keySet().equals(keys)&&!m.keySet().equals(alternateKeys)))throw invalid();
            return(Map<String,Object>)m;
        }
        catch(DeviceFailure f){
            throw f;
        }
        catch(Exception e){
            throw invalid();
        }
    }
    public static void query(HttpServletRequest r,String...keys){
        if(!r.getParameterMap().keySet().equals(Set.of(keys)))throw invalid();
        for(String key:keys)if(r.getParameterValues(key).length!=1)throw invalid();
    }
    public static String id(String v){
        if(v==null||!v.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}"))throw invalid();
        return v;
    }
    public static String id(Map<String,Object>b,String key){
        if(!(b.get(key)instanceof String s))throw invalid();
        return id(s);
    }
    public static long revision(Map<String,Object>b,String key){
        Object value=b.get(key);
        if(!(value instanceof Number number))throw invalid();
        // Match the shared JSON.parse + Number.isSafeInteger contract, including 1.0 and 1e0.
        double normalized=number.doubleValue();
        if(!Double.isFinite(normalized)||normalized!=Math.rint(normalized)
                ||normalized<1||normalized>9007199254740991D)throw invalid();
        return (long)normalized;
    }
    static DeviceFailure invalid(){
        return new DeviceFailure(400,"invalid_input");
    }
}
