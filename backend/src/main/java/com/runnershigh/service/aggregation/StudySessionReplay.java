package com.runnershigh.service.aggregation;

import com.runnershigh.service.observations.ObservationWire;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Receipt-cutoff session reconstruction, separate from durable session commands and authorization. */
public final class StudySessionReplay {
    private StudySessionReplay(){}
    private static Map<String,Object> failure(String reason,List<?> ids){return map("status","unresolved","reason",reason,"eventIds",ids.stream().distinct().sorted((a,b)->((String)a).compareTo((String)b)).toList());}
    private static boolean options(Object value){return keys(value,"sessionId","dataCutoff")&&id(object(value).get("sessionId"))&&instant(object(value).get("dataCutoff"));}
    public static Map<String,Object> select(Object rawRecords,Object rawOptions){
        if(!(rawRecords instanceof List<?> records)||!options(rawOptions))return failure("invalid_input",List.of());var options=object(rawOptions);var groups=new LinkedHashMap<String,List<Map<String,Object>>>();long excluded=0;
        try{
            for(Object raw:records){var event=ObservationWire.event(raw);if(compare(event.get("receivedAt"),options.get("dataCutoff"))>0){if(Objects.equals(event.get("sessionId"),options.get("sessionId")))excluded++;continue;}groups.computeIfAbsent((String)event.get("eventId"),k->new ArrayList<>()).add(event);}
        }catch(RuntimeException invalid){return failure("invalid_input",List.of());}
        var events=new ArrayList<Map<String,Object>>();long duplicates=0,superseded=0;
        for(var entry:groups.entrySet()){
            var group=entry.getValue();if(group.stream().noneMatch(e->Objects.equals(e.get("sessionId"),options.get("sessionId"))))continue;
            if(group.stream().map(e->pick(e,"sessionId","facilityId","studentId","deviceId","sequence")).distinct().count()!=1)return failure("identity_conflict",List.of(entry.getKey()));
            var revisions=new LinkedHashMap<Long,Map<String,Object>>();
            for(var event:group){long n=countValue(event.get("eventRevision"));var before=revisions.get(n);if(before!=null){var a=new LinkedHashMap<>(before);a.remove("receivedAt");var b=new LinkedHashMap<>(event);b.remove("receivedAt");if(!a.equals(b))return failure("conflicting_event",List.of(entry.getKey()));duplicates++;if(compare(event.get("receivedAt"),before.get("receivedAt"))<0)revisions.put(n,event);}else revisions.put(n,event);}
            events.add(revisions.get(Collections.max(revisions.keySet())));superseded+=revisions.size()-1;
        }
        events.sort(Comparator.comparingLong((Map<String,Object> e)->countValue(e.get("sequence"))).thenComparing(e->(String)e.get("eventId"),AggregationSupport::localeCompare));
        if(events.stream().map(e->pick(e,"facilityId","studentId","deviceId")).distinct().count()>1)return failure("identity_conflict",events.stream().map(e->e.get("eventId")).toList());
        for(int i=1;i<events.size();i++)if(Objects.equals(events.get(i-1).get("sequence"),events.get(i).get("sequence")))return failure("sequence_conflict",List.of(events.get(i-1).get("eventId"),events.get(i).get("eventId")));
        return map("status","selected","sessionId",options.get("sessionId"),"dataCutoff",options.get("dataCutoff"),"events",events,"duplicateDeliveries",duplicates,"excludedAfterCutoff",excluded,"supersededRevisions",superseded);
    }
    private static Map<String,Object> unresolved(Object rawOptions,String reason){var options=record(rawOptions)?object(rawOptions):Map.<String,Object>of();return map("sessionId",id(options.get("sessionId"))?options.get("sessionId"):"unresolved","dataCutoff",instant(options.get("dataCutoff"))?options.get("dataCutoff"):"unverified","status","unresolved","state","unknown","identity",null,"selectedEvents",List.of(),"intervals",List.of(),"issues",List.of(map("code",reason,"eventId",null)),"endStatus","no_start","lastTrustedEventAt",null,"duplicateDeliveries",0,"excludedAfterCutoff",0,"supersededRevisions",0);}
    private static final class Replay {
        String state="inactive",lastTrusted=null;Map<String,Object> open;long sequence=0;boolean broken=false,sawStart=false,sawEnd=false;
        final List<Map<String,Object>> intervals=new ArrayList<>(),issues=new ArrayList<>();
        void issue(String code,Object eventId){issues.add(map("code",code,"eventId",eventId));broken=true;state="unknown";if(open!=null)open.put("state","unknown");}
        void close(String at,Object eventId){if(open!=null&&compare(open.get("start"),at)<0)intervals.add(map("state",open.get("state"),"start",open.get("start"),"end",at,"sourceEventIds",List.of(open.get("eventId"),eventId)));open=null;}
        void open(String state,String at,Object eventId){open=new LinkedHashMap<>();open.put("state",state);open.put("start",at);open.put("eventId",eventId);}
    }
    public static Map<String,Object> replay(Object records,Object options){
        var selection=select(records,options);if(Objects.equals(selection.get("status"),"unresolved"))return unresolved(options,(String)selection.get("reason"));var events=records(selection.get("events"));
        if(events.isEmpty()){var result=new LinkedHashMap<>(unresolved(options,"missing_start"));for(String k:new String[]{"duplicateDeliveries","excludedAfterCutoff","supersededRevisions"})result.put(k,selection.get(k));return copy(result);}
        var r=new Replay();
        for(var event:events){long sequence=countValue(event.get("sequence"));String kind=(String)event.get("kind"),at=(String)event.get("occurredAt");Object eventId=event.get("eventId");
            if(r.sequence==0&&(sequence!=1||!kind.equals("start")))r.issue("missing_start",eventId);else if(sequence!=r.sequence+1)r.issue("missing_event",eventId);r.sequence=sequence;
            if(!Objects.equals(event.get("timeTrust"),"verified")){r.issue("unverified_event_time",eventId);continue;}
            if(r.lastTrusted!=null&&at.compareTo(r.lastTrusted)<0){r.issue("non_monotonic_event_time",eventId);continue;}r.lastTrusted=at;
            if(r.broken){if(kind.equals("end")){r.close(at,eventId);r.sawEnd=true;}else if(r.open==null&&!r.sawEnd)r.open("unknown",at,eventId);continue;}
            boolean valid=r.state.equals("inactive")&&kind.equals("start")||r.state.equals("active")&&(kind.equals("pause")||kind.equals("end"))||r.state.equals("paused")&&(kind.equals("resume")||kind.equals("end"));
            if(!valid){r.issue("invalid_transition",eventId);continue;}r.close(at,eventId);
            if(kind.equals("start"))r.sawStart=true;
            if(kind.equals("end")){r.state="ended";r.sawEnd=true;}else{r.state=kind.equals("pause")?"paused":"active";r.open(r.state,at,eventId);}
        }
        if(r.open!=null)r.intervals.add(map("state",r.open.get("state"),"start",r.open.get("start"),"end",null,"sourceEventIds",List.of(r.open.get("eventId"))));
        String end=r.sawEnd?"explicit_end":r.sawStart?"session_end_unknown":"no_start";if(end.equals("session_end_unknown"))r.issues.add(map("code","session_end_unknown","eventId",null));
        return map("sessionId",selection.get("sessionId"),"dataCutoff",selection.get("dataCutoff"),"status",r.issues.isEmpty()?"resolved":"limited","state",r.broken?"unknown":r.state,"identity",pick(events.getFirst(),"facilityId","studentId","deviceId"),"selectedEvents",events,"intervals",r.intervals,"issues",r.issues,"endStatus",end,"lastTrustedEventAt",r.lastTrusted,"duplicateDeliveries",selection.get("duplicateDeliveries"),"excludedAfterCutoff",selection.get("excludedAfterCutoff"),"supersededRevisions",selection.get("supersededRevisions"));
    }
}
