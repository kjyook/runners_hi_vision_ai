package com.runnershigh.service.observations;

import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Decisions inside the caller's authoritative transaction. Infrastructure failures escape for rollback. */
public final class ObservationIntakeKernel {
    private final ObservationAssessments assessments;
    public ObservationIntakeKernel(ObservationAssessments assessments) {
        this.assessments=Objects.requireNonNull(assessments);
    }
    private static Map<String,Object> rejected(ObservationFailure bad) {
        return map("status","rejected","reason","invalid_payload","issues",bad.issues());
    }
    private static Map<String,Object> conflict(String reason) {return map("status","conflict","reason",reason);}
    private static Map<String,Object> result(String status,Map<String,Object> record) {return map("status",status,"record",record);}
    private static Map<String,Object> scope(Map<String,Object> m) {return copy(pick(m,"facilityId","studentId","deviceId"));}
    private static boolean sameScope(Map<String,Object> a,Map<String,Object> b) {return scope(a).equals(scope(b));}
    private static Map<String,Object> without(Map<String,Object> m,String... excluded) {
        var copy=new LinkedHashMap<>(m);for(String key:excluded)copy.remove(key);return ObservationValues.copy(copy);
    }
    private static Map<String,Object> context(ObservationTransaction tx) {
        if(!id(tx.accountId())||!instant(tx.receivedAt()))throw new IllegalStateException("Invalid intake context");
        return map("accountId",tx.accountId(),"receivedAt",tx.receivedAt());
    }
    private static Map<String,Object> assessment(Object raw,String... keys) {
        if(!keys(raw,keys))throw new IllegalStateException("Invalid intake assessment");
        var assessed=copy(raw);ObservationWire.scope(assessed.get("scope"));return assessed;
    }
    private static Map<String,Object> relink(Map<String,Object> observation,String state,Object receipt) {
        var changed=new LinkedHashMap<>(observation);changed.put("captureLink",state);changed.put("captureReceivedAt",receipt);
        return ObservationWire.scopedObservation(changed);
    }
    public Map<String,Object> ingestCapture(Object input,ObservationTransaction tx) {
        final Map<String,Object> submission;
        try{submission=ObservationWire.capture(input);}catch(ObservationFailure bad){return rejected(bad);}
        var ctx=context(tx);var owner=scope(submission);
        var previous=tx.getCapture((String)submission.get("captureId"));
        if(previous!=null){
            var existing=ObservationWire.storedCapture(previous);
            if(!sameScope(object(existing.get("submission")),owner))return conflict("identity_conflict");
            return object(existing.get("submission")).equals(submission)?result("duplicate",existing):conflict("content_conflict");
        }
        var attributed=assessment(assessments.assessCapture(submission,ctx),"scope","captureId","capturedAt","sessionId","associationStatus","assignmentRevision","timeTrust");
        if(!sameScope(object(attributed.get("scope")),owner)||!Objects.equals(attributed.get("captureId"),submission.get("captureId"))
            ||!Objects.equals(attributed.get("capturedAt"),submission.get("capturedAt"))||!Objects.equals(attributed.get("sessionId"),submission.get("sessionId")))return conflict("identity_conflict");
        var record=ObservationWire.storedCapture(map("submission",submission,"receivedAt",ctx.get("receivedAt"),"associationStatus",attributed.get("associationStatus"),"assignmentRevision",attributed.get("assignmentRevision"),"timeTrust",attributed.get("timeTrust")));
        var pending=tx.listCaptureObservations((String)submission.get("captureId")).stream().map(ObservationWire::scopedObservation).toList();
        if(pending.stream().anyMatch(o->!sameScope(object(o.get("scope")),owner))){
            for(var observation:pending)if(!sameScope(object(observation.get("scope")),owner))tx.putObservation(relink(observation,"scope_conflict",null));
            return conflict("identity_conflict");
        }
        tx.putCapture(record);
        for(var observation:pending)if(!Objects.equals(observation.get("captureLink"),"scope_conflict"))tx.putObservation(relink(observation,"linked",record.get("receivedAt")));
        return result("accepted",record);
    }
    public Map<String,Object> ingestObservation(Object input,ObservationTransaction tx) {
        if(!keys(input,"scope","submission"))return map("status","rejected","reason","invalid_payload");
        final Map<String,Object> owner;
        try{owner=ObservationWire.scope(object(input).get("scope"));}catch(ObservationFailure bad){return map("status","rejected","reason","invalid_payload");}
        final Map<String,Object> submission;
        try{submission=ObservationWire.observation(object(input).get("submission"));}catch(ObservationFailure bad){return rejected(bad);}
        var ctx=context(tx);String captureId=(String)submission.get("captureId");String observationId=(String)submission.get("observationId");
        var byId=tx.getObservation(observationId);var byRevision=tx.getObservationRevision(captureId,countValue(submission.get("analysisRevision")));
        if(byId!=null||byRevision!=null){
            var existing=ObservationWire.scopedObservation(byId!=null?byId:byRevision);
            if(!sameScope(object(existing.get("scope")),owner))return conflict("identity_conflict");
            var original=object(object(existing.get("revision")).get("submission"));
            if(!without(original,"observationId").equals(without(submission,"observationId")))return conflict("content_conflict");
            if(byId==null)tx.putObservationAlias(observationId,(String)original.get("observationId"));
            return result("duplicate",existing);
        }
        var stored=tx.getCapture(captureId);var capture=stored==null?null:ObservationWire.storedCapture(stored);
        if(capture!=null&&!sameScope(object(capture.get("submission")),owner))return conflict("identity_conflict");
        var pending=tx.listCaptureObservations(captureId).stream().map(ObservationWire::scopedObservation).toList();
        if(pending.stream().anyMatch(o->!sameScope(object(o.get("scope")),owner)))return conflict("identity_conflict");
        Object compatibility=assessments.assessCompatibility(submission);
        if(!member(compatibility,"compatible","incompatible","unverified"))throw new IllegalStateException("Invalid compatibility assessment");
        var record=ObservationWire.scopedObservation(map("scope",owner,"revision",map("submission",submission,"receivedAt",ctx.get("receivedAt"),"compatibility",compatibility),"captureLink",capture==null?"pending_capture":"linked","captureReceivedAt",capture==null?null:capture.get("receivedAt")));
        tx.putObservation(record);return result("accepted",record);
    }
    public Map<String,Object> ingestSessionEvent(Object input,ObservationTransaction tx) {
        final Map<String,Object> submission;
        try{submission=ObservationWire.eventSubmission(input);}catch(ObservationFailure bad){return rejected(bad);}
        var ctx=context(tx);var owner=scope(submission);String eventId=(String)submission.get("eventId");String sessionId=(String)submission.get("sessionId");
        var previous=tx.getSessionEvent(eventId,countValue(submission.get("eventRevision")));
        if(previous!=null){
            var existing=ObservationWire.event(previous);
            if(!sameScope(existing,owner))return conflict("identity_conflict");
            return without(existing,"receivedAt","timeTrust").equals(submission)?result("duplicate",existing):conflict("content_conflict");
        }
        // Existing authoritative study commands are immutable and cannot acquire generic revisions/events.
        if(tx.isCommandOwnedEvent(eventId)||tx.isCommandOwnedSession(sessionId))return conflict("identity_conflict");
        var revisions=tx.listEventRevisions(eventId).stream().map(ObservationWire::event).toList();
        if(revisions.stream().anyMatch(e->!sameScope(e,owner)||!Objects.equals(e.get("sessionId"),sessionId)))return conflict("identity_conflict");
        if(revisions.stream().anyMatch(e->!Objects.equals(e.get("sequence"),submission.get("sequence"))))return conflict("sequence_conflict");
        var events=tx.listSessionEvents(sessionId).stream().map(ObservationWire::event).toList();
        if(events.stream().anyMatch(e->!sameScope(e,owner)))return conflict("identity_conflict");
        if(events.stream().anyMatch(e->Objects.equals(e.get("sequence"),submission.get("sequence"))&&!Objects.equals(e.get("eventId"),eventId)))return conflict("sequence_conflict");
        var attributed=assessment(assessments.assessSessionEvent(submission,ctx),"scope","eventId","sessionId","occurredAt","timeTrust");
        if(!sameScope(object(attributed.get("scope")),owner)||!Objects.equals(attributed.get("eventId"),eventId)||!Objects.equals(attributed.get("sessionId"),sessionId)||!Objects.equals(attributed.get("occurredAt"),submission.get("occurredAt")))return conflict("identity_conflict");
        var recorded=new LinkedHashMap<>(submission);recorded.put("receivedAt",ctx.get("receivedAt"));recorded.put("timeTrust",attributed.get("timeTrust"));
        var record=ObservationWire.event(recorded);tx.putSessionEvent(record);return result("accepted",record);
    }
}
