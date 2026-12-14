package com.runnershigh.service.observations;

import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Exact service observation/session wire validation. No authority or model-quality attestation. */
public final class ObservationWire {
    private ObservationWire(){}
    private static final String[] CAPTURE={"schemaVersion","captureId","deviceId","captureSequence","facilityId","studentId","sessionId","capturedAt","captureStreamId","capturePurpose","samplingPolicyVersion","analysisScheduleVersion","analysisSlotId","analysisEligibility","clockSyncId","clockUncertaintyMs","targetScope","imageRef"};
    private static final String[] MODEL={"modelId","modelArtifactSha256","preprocessVersion","decisionPolicyHash"};
    private static final String[] OBSERVATION={"schemaVersion","observationId","captureId","analysisRevision","analyzedAt","inferenceStatus","factors","failureReason","model","focus"};
    private static final String[] FOCUS={"schemaVersion","captureId","status","model","labelSchemaVersion","calibrationVersion","studyVisualSupport","rawScore","calibratedScore","knownProbability","headDirection","gazeDirection","visibility","reason"};
    private static final String[] EVENT={"schemaVersion","eventId","sessionId","facilityId","studentId","deviceId","sequence","eventRevision","kind","occurredAt","reason","clockSyncId","clockUncertaintyMs"};
    private static final String[] FACTORS={"person_visible","phone_interaction","head_down","reading_or_writing","desk_resting"};
    private static final String[] FAILURES={"model_error","model_unavailable","cancelled","unsupported_input","resource_limit","not_requested","session_inactive","schedule_ineligible","unspecified"};
    private static final String[] FOCUS_REASONS={"model_error","model_unavailable","cancelled","unsupported_input","resource_limit","not_requested","session_inactive","schedule_ineligible","unspecified","incompatible_model","insufficient_visibility","unsupported_view","ambiguous_activity"};
    private static void require(boolean condition,String path){require(condition,"invalid_shape",path);}
    private static void require(boolean condition,String code,String path){if(!condition)throw new ObservationFailure(code,path);}
    private static boolean schema(Map<String,Object> m){return count(m.get("schemaVersion"),1)&&((Number)m.get("schemaVersion")).doubleValue()==1;}
    private static boolean probability(Object value){return value==null||number(value,0,1);}
    private static boolean evidence(Object value){return keys(value,"evidenceId","contentHash")&&id(object(value).get("evidenceId"))&&hash(object(value).get("contentHash"));}
    public static boolean isModel(Object value){if(!keys(value,MODEL))return false;var m=object(value);return version(m.get("modelId"))&&hash(m.get("modelArtifactSha256"))&&version(m.get("preprocessVersion"))&&hash(m.get("decisionPolicyHash"));}
    public static Map<String,Object> model(Object value){require(isModel(value),"model");return copy(value);}
    private static boolean factors(Object value){if(!keys(value,FACTORS))return false;var m=object(value);return Arrays.stream(FACTORS).allMatch(k->member(m.get(k),"yes","no","unknown"));}
    public static Map<String,Object> capture(Object value){
        require(keys(value,CAPTURE),"capture");var m=object(value);require(schema(m),"capture");
        require(Arrays.stream(new String[]{"captureId","deviceId","facilityId","studentId","captureStreamId"}).allMatch(k->id(m.get(k)))&&nullableId(m.get("sessionId"))&&nullableId(m.get("analysisSlotId"))&&nullableId(m.get("clockSyncId")),"invalid_id","capture.identity");
        require(instant(m.get("capturedAt")),"invalid_time","capture.capturedAt");
        require(count(m.get("captureSequence"),0)&&version(m.get("samplingPolicyVersion"))&&nullableVersion(m.get("analysisScheduleVersion"))&&member(m.get("capturePurpose"),"study_analysis","general","cctv","manual")&&member(m.get("analysisEligibility"),"eligible","ineligible","unknown")&&member(m.get("targetScope"),"assigned_study_place","unresolved"),"capture");
        require(m.get("analysisSlotId")==null||m.get("analysisScheduleVersion")!=null,"capture.analysisSlotId");
        require(m.get("clockUncertaintyMs")==null||number(m.get("clockUncertaintyMs"),0,MAX),"capture.clockUncertaintyMs");
        require((m.get("clockSyncId")==null)==(m.get("clockUncertaintyMs")==null),"capture.clockSyncId");
        require(m.get("imageRef")==null||evidence(m.get("imageRef")),"capture.imageRef");return copy(m);
    }
    public static Map<String,Object> storedCapture(Object value){
        require(keys(value,"submission","receivedAt","associationStatus","assignmentRevision","timeTrust"),"storedCapture");var m=object(value);var c=capture(m.get("submission"));
        require(instant(m.get("receivedAt")),"invalid_time","storedCapture.receivedAt");
        require(member(m.get("associationStatus"),"matched","outside_session","unresolved")&&nullableVersion(m.get("assignmentRevision"))&&member(m.get("timeTrust"),"verified","unverified","quarantined"),"storedCapture");
        require(!Objects.equals(m.get("associationStatus"),"matched")||(c.get("sessionId")!=null&&m.get("assignmentRevision")!=null),"storedCapture.associationStatus");
        require(!Objects.equals(m.get("associationStatus"),"outside_session")||c.get("sessionId")==null,"storedCapture.associationStatus");
        require(!Objects.equals(m.get("associationStatus"),"unresolved")||m.get("assignmentRevision")==null,"storedCapture.assignmentRevision");
        require(!Objects.equals(m.get("timeTrust"),"verified")||(c.get("clockSyncId")!=null&&c.get("clockUncertaintyMs")!=null),"storedCapture.timeTrust");return copy(m);
    }
    private static boolean head(Object value){return keys(value,"horizontal","vertical")&&member(object(value).get("horizontal"),"left","center","right","unknown")&&member(object(value).get("vertical"),"up","level","down","unknown");}
    private static boolean visibility(Object value){return keys(value,"eyes","face","hands","book")&&Arrays.stream(new String[]{"eyes","face","hands","book"}).allMatch(k->member(object(value).get(k),"visible","occluded","out_of_frame","unknown"));}
    public static Map<String,Object> focus(Object value){
        require(keys(value,FOCUS),"focus");var m=object(value);require(schema(m)&&id(m.get("captureId"))&&member(m.get("status"),"success","failed","not_run","incompatible"),"focus");
        require((m.get("model")==null||isModel(m.get("model")))&&nullableVersion(m.get("labelSchemaVersion"))&&nullableVersion(m.get("calibrationVersion"))&&(m.get("reason")==null||member(m.get("reason"),FOCUS_REASONS)),"focus.provenance");
        if(Objects.equals(m.get("status"),"success")){
            require(m.get("model")!=null&&m.get("labelSchemaVersion")!=null&&member(m.get("studyVisualSupport"),"yes","no","unknown")&&probability(m.get("rawScore"))&&probability(m.get("calibratedScore"))&&probability(m.get("knownProbability"))&&head(m.get("headDirection"))&&member(m.get("gazeDirection"),"front","down","left","right","up","unknown")&&visibility(m.get("visibility")),"focus.success");
            require(m.get("calibratedScore")==null||m.get("calibrationVersion")!=null,"focus.calibrationVersion");
            require(!Objects.equals(m.get("studyVisualSupport"),"unknown")||m.get("reason")!=null,"focus.reason");
            var v=object(m.get("visibility"));var h=object(m.get("headDirection"));
            require(Objects.equals(v.get("eyes"),"visible")||Objects.equals(m.get("gazeDirection"),"unknown"),"focus.gazeDirection");
            require(Objects.equals(v.get("face"),"visible")||(Objects.equals(h.get("horizontal"),"unknown")&&Objects.equals(h.get("vertical"),"unknown")),"focus.headDirection");
        }else require(m.get("reason")!=null&&Arrays.stream(new String[]{"studyVisualSupport","rawScore","calibratedScore","knownProbability","headDirection","gazeDirection","visibility"}).allMatch(k->m.get(k)==null),"focus.unavailable");
        return copy(m);
    }
    public static Map<String,Object> observation(Object value){
        require(keys(value,OBSERVATION),"observation");var m=object(value);require(schema(m),"observation");
        require(id(m.get("observationId"))&&id(m.get("captureId")),"invalid_id","observation.identity");
        require(count(m.get("analysisRevision"),1),"observation.analysisRevision");require(instant(m.get("analyzedAt")),"invalid_time","observation.analyzedAt");
        require(isModel(m.get("model"))&&member(m.get("inferenceStatus"),"success","failed","skipped"),"observation.model");
        if(Objects.equals(m.get("inferenceStatus"),"success"))require(factors(m.get("factors"))&&m.get("failureReason")==null,"observation.factors");
        else require(m.get("factors")==null&&member(m.get("failureReason"),FAILURES),"observation.failureReason");
        if(m.get("focus")!=null){var f=focus(m.get("focus"));require(f.get("captureId").equals(m.get("captureId")),"scope_mismatch","observation.focus.captureId");}return copy(m);
    }
    public static Map<String,Object> revision(Object value){require(keys(value,"submission","receivedAt","compatibility"),"observationRevision");var m=object(value);observation(m.get("submission"));require(instant(m.get("receivedAt")),"invalid_time","observationRevision.receivedAt");require(member(m.get("compatibility"),"compatible","unverified","incompatible"),"observationRevision.compatibility");return copy(m);}
    private static boolean reason(Object value){return keys(value,"origin","code")&&member(object(value).get("origin"),"manual","automatic","unknown")&&nullableId(object(value).get("code"));}
    public static Map<String,Object> eventSubmission(Object value){
        require(keys(value,EVENT),"sessionEvent");var m=object(value);require(schema(m),"sessionEvent");
        require(Arrays.stream(new String[]{"eventId","sessionId","facilityId","studentId","deviceId"}).allMatch(k->id(m.get(k)))&&nullableId(m.get("clockSyncId")),"invalid_id","sessionEvent");
        require(count(m.get("sequence"),1)&&count(m.get("eventRevision"),1)&&member(m.get("kind"),"start","pause","resume","end")&&reason(m.get("reason")),"sessionEvent");require(instant(m.get("occurredAt")),"invalid_time","sessionEvent.occurredAt");
        require((m.get("clockUncertaintyMs")==null||count(m.get("clockUncertaintyMs"),0))&&((m.get("clockSyncId")==null)==(m.get("clockUncertaintyMs")==null)),"sessionEvent.clock");return copy(m);
    }
    public static Map<String,Object> event(Object value){
        var all=new ArrayList<>(Arrays.asList(EVENT));all.add("receivedAt");all.add("timeTrust");require(keys(value,all.toArray(String[]::new)),"recordedSessionEvent");var m=object(value);var e=eventSubmission(pick(m,EVENT));
        require(instant(m.get("receivedAt"))&&member(m.get("timeTrust"),"verified","unverified"),"invalid_time","recordedSessionEvent.receipt");require(!Objects.equals(m.get("timeTrust"),"verified")||(e.get("clockSyncId")!=null&&compare(e.get("occurredAt"),m.get("receivedAt"))<=0),"invalid_time","recordedSessionEvent.timeTrust");return copy(m);
    }
    public static Map<String,Object> scope(Object value){require(keys(value,"facilityId","studentId","deviceId"),"scope");var m=object(value);require(id(m.get("facilityId"))&&id(m.get("studentId"))&&id(m.get("deviceId")),"invalid_id","scope");return copy(m);}
    public static Map<String,Object> envelope(Object value){require(keys(value,"scope","submission"),"envelope");var m=object(value);scope(m.get("scope"));observation(m.get("submission"));return copy(m);}
    public static Map<String,Object> scopedObservation(Object value){require(keys(value,"scope","revision","captureLink","captureReceivedAt"),"scopedObservation");var m=object(value);scope(m.get("scope"));require(member(m.get("captureLink"),"pending_capture","linked","scope_conflict")&&(Objects.equals(m.get("captureLink"),"linked")?instant(m.get("captureReceivedAt")):m.get("captureReceivedAt")==null),"scopedObservation");revision(m.get("revision"));return copy(m);}
    public static Map<String,Object> parse(String kind,Object value){return switch(kind){case "capture","CaptureSubmission"->capture(value);case "storedCapture","StoredCapture"->storedCapture(value);case "model","ModelProvenance"->model(value);case "focus","FocusObservation"->focus(value);case "observation","ObservationSubmission"->observation(value);case "revision","ObservationRevision"->revision(value);case "eventSubmission","SessionEventSubmission"->eventSubmission(value);case "event","RecordedSessionEvent"->event(value);case "scope"->scope(value);case "envelope"->envelope(value);case "scopedObservation"->scopedObservation(value);default->throw new IllegalArgumentException("Unknown contract kind");};}
    public static Map<String,Object> validate(String kind,Object value){try{return map("ok",true,"value",parse(kind,value));}catch(ObservationFailure bad){return map("ok",false,"issues",bad.issues());}}
}
