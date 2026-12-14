package com.runnershigh.service.observations;

import java.time.Instant;
import java.util.Map;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Exact public capture-clock.ts shapes, not nonce authentication, clock verification or issuance. */
public final class ObservationCaptureClockWire {
    private ObservationCaptureClockWire() {}
    private static ObservationFailure invalid() {return new ObservationFailure("invalid_shape","captureClock");}
    private static void require(boolean condition) {if(!condition)throw invalid();}
    private static Map<String,Object> checked(Object input,String... names) {
        require(keys(input,names));try{return copy(input);}catch(ObservationFailure bad){throw invalid();}
    }
    private static void ids(Map<String,Object> value,String... names) {for(String name:names)require(id(value.get(name)));}
    private static boolean nonce(Object input) {return input instanceof String s&&s.length()==43&&s.matches("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]");}
    private static void schema(Map<String,Object> value) {require(Long.valueOf(1).equals(value.get("schemaVersion")));}
    private static void mono(Object input) {require(number(input,0,MAX));}
    public static Map<String,Object> probeRequest(Object input) {
        var v=checked(input,"schemaVersion","requestId","facilityId","studentId","deviceId","captureStreamId","clientClockGeneration","clientSentWallAt","clientSentMonoMs");schema(v);
        ids(v,"requestId","facilityId","studentId","deviceId","captureStreamId","clientClockGeneration");
        require(instant(v.get("clientSentWallAt")));mono(v.get("clientSentMonoMs"));return v;
    }
    public static Map<String,Object> challenge(Object input) {
        var v=checked(input,"schemaVersion","requestId","challengeId","captureStreamId","clientClockGeneration","serverReceivedAt","serverSentAt","expiresAt","nonce");schema(v);
        ids(v,"requestId","challengeId","captureStreamId","clientClockGeneration");
        require(nonce(v.get("nonce"))&&instant(v.get("serverReceivedAt"))&&instant(v.get("serverSentAt"))&&instant(v.get("expiresAt"))
                &&compare(v.get("serverReceivedAt"),v.get("serverSentAt"))<=0&&compare(v.get("serverSentAt"),v.get("expiresAt"))<0);return v;
    }
    public static Map<String,Object> commitRequest(Object input) {
        var v=checked(input,"schemaVersion","requestId","facilityId","studentId","deviceId","captureStreamId","challengeId","nonce","clientClockGeneration","clientReceivedWallAt","clientReceivedMonoMs");schema(v);
        ids(v,"requestId","facilityId","studentId","deviceId","captureStreamId","challengeId","clientClockGeneration");
        require(nonce(v.get("nonce"))&&instant(v.get("clientReceivedWallAt")));mono(v.get("clientReceivedMonoMs"));return v;
    }
    public static Map<String,Object> measurement(Object input) {
        var v=checked(input,"schemaVersion","clockSyncId","captureStreamId","clientClockGeneration","clientReceivedMonoMs","estimatedServerAtClientReceive","uncertaintyMs","validFrom","validUntil","policyVersion","maxDriftPpm");schema(v);
        ids(v,"clockSyncId","captureStreamId","clientClockGeneration");mono(v.get("clientReceivedMonoMs"));
        require(count(v.get("uncertaintyMs"),1)&&number(v.get("maxDriftPpm"),0,1_000_000)&&((Number)v.get("maxDriftPpm")).doubleValue()<1_000_000
                &&version(v.get("policyVersion"))&&instant(v.get("estimatedServerAtClientReceive"))&&instant(v.get("validFrom"))&&instant(v.get("validUntil"))
                &&compare(v.get("estimatedServerAtClientReceive"),v.get("validFrom"))<=0&&compare(v.get("validFrom"),v.get("validUntil"))<0);
        long base=Instant.parse((String)v.get("estimatedServerAtClientReceive")).toEpochMilli(),from=Instant.parse((String)v.get("validFrom")).toEpochMilli();
        require(from-base<=countValue(v.get("uncertaintyMs")));return v;
    }
    private static Map<String,Object> failure(Object input) {
        if(!keys(input,"status","reason"))return null;
        var v=checked(input,"status","reason");Object status=v.get("status"),reason=v.get("reason");
        require(("rejected".equals(status)&&member(reason,"invalid_payload","unauthorized","device_denied","invalid_measurement"))
                ||("conflict".equals(status)&&member(reason,"idempotency_conflict","identity_conflict","stream_inactive","challenge_consumed"))
                ||("retryable_error".equals(status)&&"dependency_failure".equals(reason)));return v;
    }
    public static Map<String,Object> probeResult(Object input) {
        require(record(input));var failed=failure(input);if(failed!=null)return failed;
        var v=checked(input,"status","challenge","observedAt","usable");
        require(member(v.get("status"),"issued","duplicate")&&instant(v.get("observedAt"))&&v.get("usable") instanceof Boolean);
        var receipt=challenge(v.get("challenge"));boolean usable=Boolean.TRUE.equals(v.get("usable"));
        require(compare(v.get("observedAt"),receipt.get("serverSentAt"))>=0&&(!usable||compare(v.get("observedAt"),receipt.get("expiresAt"))<0)
                &&(!"issued".equals(v.get("status"))||usable));
        return map("status",v.get("status"),"challenge",receipt,"observedAt",v.get("observedAt"),"usable",usable);
    }
    public static Map<String,Object> commitResult(Object input) {
        require(record(input));var failed=failure(input);if(failed!=null)return failed;
        var v=checked(input,"status","requestId","measurement","observedAt","usable");
        require(member(v.get("status"),"recorded","duplicate")&&id(v.get("requestId"))&&instant(v.get("observedAt"))&&v.get("usable") instanceof Boolean);
        var receipt=measurement(v.get("measurement"));boolean usable=Boolean.TRUE.equals(v.get("usable"));
        require(compare(v.get("observedAt"),receipt.get("validFrom"))>=0&&(!usable||compare(v.get("observedAt"),receipt.get("validUntil"))<0)
                &&(!"recorded".equals(v.get("status"))||usable));
        return map("status",v.get("status"),"requestId",v.get("requestId"),"measurement",receipt,"observedAt",v.get("observedAt"),"usable",usable);
    }
    public static Map<String,Object> validate(String kind,Object input) {
        try{return map("ok",true,"value",switch(kind){case "probeRequest"->probeRequest(input);case "challenge"->challenge(input);case "probeResult"->probeResult(input);case "commitRequest"->commitRequest(input);case "measurement"->measurement(input);case "commitResult"->commitResult(input);default->throw new IllegalArgumentException("Unknown capture clock kind");});}
        catch(ObservationFailure bad){return map("ok",false,"issues",invalid().issues());}
    }
}
