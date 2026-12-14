package com.runnershigh.service.aggregation;

import com.runnershigh.service.observations.ObservationWire;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Validates a server-supplied read input; never authenticates a browser or selects operating defaults. */
public final class AggregationInput {
    private AggregationInput(){}
    private static final String[] REASONS={"absence_observed","phone_interaction_observed","desk_resting_observed"};
    public static boolean isPolicy(Object raw){try{
        if(!keys(raw,"version","scope","mode","modelQuality","qualityEvidenceRef","periodMinutes","maxExpectedSlots","quality","focus","attention"))return false;var p=object(raw);
        if(!version(p.get("version"))||!member(p.get("scope"),"day","window")||!member(p.get("mode"),"research","validated")||!member(p.get("modelQuality"),"unverified","research_validated","field_validated")||!nullableId(p.get("qualityEvidenceRef"))||!count(p.get("periodMinutes"),1)||!count(p.get("maxExpectedSlots"),1))return false;
        Object quality=p.get("quality");if(!keys(quality,"minPresenceObservations","minReceivedCoverage","minPresenceCoverage","minDistinctPeriods"))return false;var q=object(quality);
        if(!count(q.get("minPresenceObservations"),1)||!number(q.get("minReceivedCoverage"),0,1)||!number(q.get("minPresenceCoverage"),0,1)||!count(q.get("minDistinctPeriods"),1))return false;
        if(p.get("focus")!=null){var f=object(p.get("focus"));if(!keys(f,"version","scoreDefinitionVersion","absencePolicyVersion","calibrationVersion","labelSchemaVersion","compatibleModelKeys","minScoredObservations","minScoreCoverage","graceMs","minReturnObservations","minReturnSpanMs")
                ||!Arrays.stream(new String[]{"version","scoreDefinitionVersion","absencePolicyVersion","calibrationVersion","labelSchemaVersion"}).allMatch(k->version(f.get(k)))||!(f.get("compatibleModelKeys") instanceof List<?> models)||models.isEmpty()||new HashSet<>(models).size()!=models.size()
                ||!count(f.get("minScoredObservations"),1)||!number(f.get("minScoreCoverage"),0,1)||!count(f.get("graceMs"),900000)||countValue(f.get("graceMs"))!=900000||!count(f.get("minReturnObservations"),2)||!count(f.get("minReturnSpanMs"),0))return false;
            for(Object model:models){if(!(model instanceof String key))return false;Object parsed=json(key);if(!(parsed instanceof List<?> tuple)||tuple.size()!=4||!version(tuple.get(0))||!version(tuple.get(2))||!hash(tuple.get(1))||!hash(tuple.get(3))||!encode(tuple).equals(key))return false;}
        }
        if(p.get("attention")!=null){var a=object(p.get("attention"));if(!keys(a,"version","rules","stableMinJointObservations","stableMinJointRatio","stableMinPresenceRatio")||!version(a.get("version"))||!count(a.get("stableMinJointObservations"),1)||!number(a.get("stableMinJointRatio"),0,1)||!number(a.get("stableMinPresenceRatio"),0,1)||!keys(a.get("rules"),REASONS))return false;
            for(String reason:REASONS){var rule=object(object(a.get("rules")).get(reason));if(!keys(rule,"minObservations","minSpanMs","prolongedSpanMs","minEpisodesForRepeat","minPeriodsForRepeat")||!count(rule.get("minObservations"),2)||!count(rule.get("minSpanMs"),0)||!count(rule.get("prolongedSpanMs"),0)||countValue(rule.get("prolongedSpanMs"))<countValue(rule.get("minSpanMs"))||!count(rule.get("minEpisodesForRepeat"),2)||!count(rule.get("minPeriodsForRepeat"),2)||reason.equals("absence_observed")&&countValue(rule.get("minSpanMs"))<900000)return false;}
        }return true;
    }catch(RuntimeException invalid){return false;}}
    private static Map<String,Object> bad(String path){return map("ok",false,"issues",List.of(path));}
    private static final class ReceiptFailure extends RuntimeException {final String path;ReceiptFailure(String path){this.path=path;}}
    private static List<Object> received(Object raw,String path,boolean nested,String cutoff){
        var result=new ArrayList<Object>();for(Object item:(List<?>)raw){Object receipt=record(item)&&nested?object(item).get("revision"):item;if(!record(receipt)||!instant(object(receipt).get("receivedAt")))throw new ReceiptFailure(path);if(compare(object(receipt).get("receivedAt"),cutoff)<=0)result.add(item);}return result;
    }
    public static Map<String,Object> validate(Object raw){
        if(!keys(raw,"period","window","dataCutoff","rosterPages","sessions","plans","captures","observations","context","policy"))return bad("aggregation_input");var v=object(raw);
        try{StudyReadModels.period(v.get("period"));}catch(RuntimeException invalid){return bad("period_or_cutoff");}if(!instant(v.get("dataCutoff")))return bad("period_or_cutoff");var period=object(v.get("period"));
        Object w=v.get("window");if(!keys(w,"start","end"))return bad("window");var window=object(w);
        if(!instant(window.get("start"))||!instant(window.get("end"))||compare(window.get("start"),window.get("end"))>=0||compare(window.get("start"),period.get("start"))<0||compare(window.get("end"),period.get("end"))>0||compare(window.get("end"),v.get("dataCutoff"))>0)return bad("window");
        if(!isPolicy(v.get("policy")))return bad("policy");if(Objects.equals(object(v.get("policy")).get("scope"),"day")&&(!Objects.equals(window.get("start"),period.get("start"))||!Objects.equals(window.get("end"),period.get("end"))))return bad("day_window");
        if(!(v.get("rosterPages") instanceof List<?>)||!(v.get("captures") instanceof List<?>)||!(v.get("observations") instanceof List<?>)||!(v.get("context") instanceof List<?>)||!(v.get("plans")==null||v.get("plans") instanceof List<?>))return bad("collections");
        Object sessions=v.get("sessions");if(!keys(sessions,"status","receivedAt","completeFrom","events","activeConfirmations"))return bad("sessions");var s=object(sessions);
        if(!member(s.get("status"),"available","unavailable")||!instant(s.get("receivedAt"))||!(s.get("completeFrom")==null||instant(s.get("completeFrom"))&&compare(s.get("completeFrom"),s.get("receivedAt"))<=0)||!(s.get("events") instanceof List<?>)||!(s.get("activeConfirmations") instanceof List<?>))return bad("sessions");String cutoff=(String)v.get("dataCutoff");
        try{
            var captures=received(v.get("captures"),"capture_receipt",false,cutoff);for(Object capture:captures)try{ObservationWire.storedCapture(capture);}catch(RuntimeException invalid){return bad("capture");}
            var observations=received(v.get("observations"),"observation_receipt",true,cutoff);for(Object observation:observations)try{ObservationWire.scopedObservation(observation);}catch(RuntimeException invalid){return bad("observation");}
            var events=compare(s.get("receivedAt"),cutoff)<=0?received(s.get("events"),"session_receipt",false,cutoff):List.of();for(Object event:events)try{ObservationWire.event(event);}catch(RuntimeException invalid){return bad("session_event");}
            var confirmations=compare(s.get("receivedAt"),cutoff)<=0?received(s.get("activeConfirmations"),"confirmation_receipt",false,cutoff):List.of();
            for(Object item:confirmations){if(!keys(item,"sessionId","through","receivedAt"))return bad("confirmation");var c=object(item);if(!id(c.get("sessionId"))||!instant(c.get("through"))||!instant(c.get("receivedAt"))||compare(c.get("through"),c.get("receivedAt"))>0)return bad("confirmation");}
            var plans=v.get("plans")==null?null:received(v.get("plans"),"plan_receipt",false,cutoff);
            if(plans!=null)for(Object item:plans){if(!keys(item,"planId","facilityId","studentId","deviceId","sessionId","captureStreamId","samplingPolicyVersion","analysisScheduleVersion","receivedAt","start","end","anchorAt","cadenceMs","slotIdPrefix"))return bad("plan");var p=object(item);
                if(!Arrays.stream(new String[]{"planId","facilityId","studentId","deviceId","sessionId","captureStreamId","slotIdPrefix"}).allMatch(k->id(p.get(k)))||!version(p.get("samplingPolicyVersion"))||!version(p.get("analysisScheduleVersion"))||!instant(p.get("start"))||!instant(p.get("end"))||!instant(p.get("anchorAt"))||compare(p.get("start"),p.get("end"))>=0||compare(p.get("anchorAt"),p.get("start"))>0||!count(p.get("cadenceMs"),1))return bad("plan");}
            var context=received(v.get("context"),"context_receipt",false,cutoff);for(Object item:context){if(!keys(item,"exclusionId","facilityId","studentId","sessionId","start","end","receivedAt","reason","revision"))return bad("context");var c=object(item);
                if(!Arrays.stream(new String[]{"exclusionId","facilityId","studentId","sessionId"}).allMatch(k->id(c.get(k)))||!instant(c.get("start"))||!instant(c.get("end"))||compare(c.get("start"),c.get("end"))>=0||!count(c.get("revision"),1)||!member(c.get("reason"),"authorized_break","authorized_phone_study"))return bad("context");}
            var result=new LinkedHashMap<>(v);result.put("captures",captures);result.put("observations",observations);result.put("plans",plans);result.put("context",context);var catalog=new LinkedHashMap<>(s);catalog.put("status",compare(s.get("receivedAt"),cutoff)<=0?s.get("status"):"unavailable");catalog.put("events",events);catalog.put("activeConfirmations",confirmations);result.put("sessions",catalog);
            return map("ok",true,"value",snapshot(result));
        }catch(ReceiptFailure invalid){return bad(invalid.path);}catch(RuntimeException invalid){return bad("invalid_receipt");}
    }
}
