package com.runnershigh.service.study;

import com.runnershigh.service.shared.ServiceTime;
import java.time.Instant;
import java.util.*;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Exact contracts/service/study-commands.ts JSON meaning, with detached immutable values. */
public final class StudyWire {
    public static final long MAX=9007199254740991L;
    private static final JsonMapper JSON=JsonMapper.builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private StudyWire() {}
    public static Object json(String raw) { try { return JSON.readValue(raw,Object.class); } catch(Exception e) { throw StudyFailure.invalid(); } }
    public static String encode(Object value) { try { return JSON.writeValueAsString(value); } catch(Exception e) { throw StudyFailure.dependency(); } }
    public static Object freeze(Object value) {
        if(value instanceof Map<?,?> input) {
            var copy=new LinkedHashMap<String,Object>();
            for(var entry:input.entrySet()) { if(!(entry.getKey() instanceof String key))throw StudyFailure.invalid();copy.put(key,freeze(entry.getValue())); }
            return Collections.unmodifiableMap(copy);
        }
        if(value instanceof List<?> list)return Collections.unmodifiableList(list.stream().map(StudyWire::freeze).toList());
        return value;
    }
    @SuppressWarnings("unchecked") public static Map<String,Object> map(Object... fields) {
        var value=new LinkedHashMap<String,Object>();for(int i=0;i<fields.length;i+=2)value.put((String)fields[i],fields[i+1]);return (Map<String,Object>)freeze(value);
    }
    @SuppressWarnings("unchecked") public static Map<String,Object> object(Object value) {
        if(!(value instanceof Map<?,?> m)||m.keySet().stream().anyMatch(k->!(k instanceof String)))throw StudyFailure.invalid();return (Map<String,Object>)m;
    }
    public static void keys(Map<String,Object> value,String... keys) { if(!value.keySet().equals(Set.of(keys)))throw StudyFailure.invalid(); }
    public static String id(Object value) { if(!(value instanceof String s)||!s.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}"))throw StudyFailure.invalid();return s; }
    public static String text(Map<String,Object> value,String key) { return (String)value.get(key); }
    public static long count(Object value,long minimum) {
        if(!(value instanceof Number n))throw StudyFailure.invalid();double d=n.doubleValue();
        if(!Double.isFinite(d)||d!=Math.rint(d)||d<minimum||d>MAX)throw StudyFailure.invalid();return (long)d;
    }
    public static String member(Object value,String... members) { if(!(value instanceof String s)||!List.of(members).contains(s))throw StudyFailure.invalid();return s; }
    public static String instant(Object value) {
        if(!(value instanceof String s)||!s.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"))throw StudyFailure.invalid();
        try { if(!ServiceTime.format(Instant.parse(s)).equals(s))throw StudyFailure.invalid();return s; }catch(RuntimeException e){throw StudyFailure.invalid();}
    }
    private static void version(Map<String,Object> m) { if(count(m.get("schemaVersion"),1)!=1)throw StudyFailure.invalid(); }
    public static Map<String,Object> query(Object value) {
        var m=object(value);keys(m,"facilityId","studentId","deviceId","clientInstanceId");
        return map("facilityId",id(m.get("facilityId")),"studentId",id(m.get("studentId")),"deviceId",id(m.get("deviceId")),"clientInstanceId",id(m.get("clientInstanceId")));
    }
    public static Map<String,Object> command(Object value) {
        var m=object(value);keys(m,"facilityId","studentId","deviceId","clientInstanceId","schemaVersion","commandId","kind","expectedRevision","sessionId");version(m);
        String kind=member(m.get("kind"),"start","pause","resume","end");Object session=m.get("sessionId");
        if(kind.equals("start")){if(session!=null)throw StudyFailure.invalid();}else session=id(session);
        return map("facilityId",id(m.get("facilityId")),"studentId",id(m.get("studentId")),"deviceId",id(m.get("deviceId")),"clientInstanceId",id(m.get("clientInstanceId")),"schemaVersion",1L,"commandId",id(m.get("commandId")),"kind",kind,"expectedRevision",count(m.get("expectedRevision"),0),"sessionId",session);
    }
    public static Map<String,Object> scope(Map<String,Object> value) { return map("facilityId",id(value.get("facilityId")),"studentId",id(value.get("studentId"))); }
    public static Map<String,Object> initial(Map<String,Object> query) { return map("schemaVersion",1L,"facilityId",query.get("facilityId"),"studentId",query.get("studentId"),"revision",0L,"session",null); }
    public static Map<String,Object> state(Object value) {
        var m=object(value);keys(m,"schemaVersion","facilityId","studentId","revision","session");version(m);
        long rev=count(m.get("revision"),0);Object session=m.get("session");
        if(session==null){if(rev!=0)throw StudyFailure.invalid();}
        else {
            var s=object(session);keys(s,"sessionId","deviceId","writerInstanceId","state","lastSequence","startedAt","updatedAt","endedAt");
            String status=member(s.get("state"),"active","paused","ended"),started=instant(s.get("startedAt")),updated=instant(s.get("updatedAt"));
            long sequence=count(s.get("lastSequence"),1);Object end=s.get("endedAt");
            if(sequence>rev||started.compareTo(updated)>0||(status.equals("ended")?!updated.equals(end):end!=null)
                    ||(sequence==1&&(!status.equals("active")||!started.equals(updated)))||(status.equals("ended")&&sequence<2))throw StudyFailure.invalid();
            session=map("sessionId",id(s.get("sessionId")),"deviceId",id(s.get("deviceId")),"writerInstanceId",id(s.get("writerInstanceId")),"state",status,"lastSequence",sequence,"startedAt",started,"updatedAt",updated,"endedAt",end);
        }
        return map("schemaVersion",1L,"facilityId",id(m.get("facilityId")),"studentId",id(m.get("studentId")),"revision",rev,"session",session);
    }
    public static Map<String,Object> snapshot(Map<String,Object> value,String now) {
        var state=state(value);instant(now);
        if(state.get("session")!=null&&text(object(state.get("session")),"updatedAt").compareTo(now)>0)throw StudyFailure.dependency();
        var result=new LinkedHashMap<>(state);result.put("observedAt",now);return object(freeze(result));
    }
    public static Map<String,Object> snapshot(Object value) {
        var m=object(value);keys(m,"schemaVersion","facilityId","studentId","revision","session","observedAt");
        return snapshot(map("schemaVersion",m.get("schemaVersion"),"facilityId",m.get("facilityId"),"studentId",m.get("studentId"),"revision",m.get("revision"),"session",m.get("session")),instant(m.get("observedAt")));
    }
    public static Map<String,Object> receipt(Object value) {
        var m=object(value);keys(m,"commandId","appliedRevision","sessionId","eventId");
        return map("commandId",id(m.get("commandId")),"appliedRevision",count(m.get("appliedRevision"),1),"sessionId",id(m.get("sessionId")),"eventId",id(m.get("eventId")));
    }
    public static Map<String,Object> stored(Object value) {
        var m=object(value);keys(m,"accountId","command","receipt");var c=command(m.get("command"));var r=receipt(m.get("receipt"));
        if(!c.get("commandId").equals(r.get("commandId"))||count(c.get("expectedRevision"),0)+1!=count(r.get("appliedRevision"),1)
                ||(!c.get("kind").equals("start")&&!c.get("sessionId").equals(r.get("sessionId"))))throw StudyFailure.invalid();
        return map("accountId",id(m.get("accountId")),"command",c,"receipt",r);
    }
    public static Map<String,Object> event(Object value) {
        var m=object(value);keys(m,"schemaVersion","eventId","sessionId","facilityId","studentId","deviceId","sequence","eventRevision","kind","occurredAt","reason","clockSyncId","clockUncertaintyMs","receivedAt","timeTrust");version(m);
        var reason=object(m.get("reason"));keys(reason,"origin","code");String occurred=instant(m.get("occurredAt")),received=instant(m.get("receivedAt"));
        String trust=member(m.get("timeTrust"),"verified","unverified");Object clock=m.get("clockSyncId"),uncertainty=m.get("clockUncertaintyMs");
        if((clock==null)!=(uncertainty==null))throw StudyFailure.invalid();if(clock!=null){clock=id(clock);uncertainty=count(uncertainty,0);}
        if(trust.equals("verified")&&(clock==null||occurred.compareTo(received)>0))throw StudyFailure.invalid();
        return map("schemaVersion",1L,"eventId",id(m.get("eventId")),"sessionId",id(m.get("sessionId")),"facilityId",id(m.get("facilityId")),"studentId",id(m.get("studentId")),"deviceId",id(m.get("deviceId")),"sequence",count(m.get("sequence"),1),"eventRevision",count(m.get("eventRevision"),1),"kind",member(m.get("kind"),"start","pause","resume","end"),"occurredAt",occurred,"reason",map("origin",member(reason.get("origin"),"manual","automatic","unknown"),"code",reason.get("code")==null?null:id(reason.get("code"))),"clockSyncId",clock,"clockUncertaintyMs",uncertainty,"receivedAt",received,"timeTrust",trust);
    }
    public static Map<String,Object> failure(String reason) { return map("status",reason.equals("dependency_failure")?"retryable_error":"rejected","reason",reason); }
}
