package com.runnershigh.service.observations;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

class ObservationAuditRecordsTest {
    static final String NOW="2026-11-04T03:00:00.000Z";
    static Map<String,Object> captureFixture(){
        var capture=ObservationWire.capture(map("schemaVersion",1L,"captureId","capture","deviceId","device","captureSequence",0L,"facilityId","facility","studentId","student","sessionId",null,"capturedAt",NOW,"captureStreamId","unknown-stream",
                "capturePurpose","manual","samplingPolicyVersion","sample-v1","analysisScheduleVersion",null,"analysisSlotId",null,"analysisEligibility","unknown","clockSyncId",null,"clockUncertaintyMs",null,"targetScope","unresolved","imageRef",null));
        var stored=ObservationWire.storedCapture(map("submission",capture,"receivedAt",NOW,"associationStatus","outside_session","assignmentRevision",null,"timeTrust","unverified"));
        return map("schemaVersion",1L,"accountId","account","assessmentPolicyVersion","assessment-v1","assessedAt",NOW,"capture",stored,"knownCaptureStreamId",null,"knownClockSyncId",null,
                "evidence",map("associationReason","outside_session","clockReason","missing_clock","bindingRevision",null,"intervalStart",null,"intervalEnd",null,"minimumClockUncertaintyMs",null,"clockPolicyVersion",null),
                "policy",map("version","assessment-v1","maxUncertaintyMs",3000,"frameTimingBudgetMs",1));
    }
    static Map<String,Object> observationFixture(){
        var raw=object(json(encode(fixture("observation-valid"))));raw.put("observationId","canonical");raw.put("captureId","capture");raw.put("focus",null);
        return map("schemaVersion",1L,"accountId","account","assessmentPolicyVersion","assessment-v1","modelRegistryVersion","registry-v1","assessedAt",NOW,
                "scope",map("facilityId","facility","studentId","student","deviceId","device"),"revision",map("submission",raw,"receivedAt",NOW,"compatibility","unverified"));
    }
    private static Map<String,Object> fixture(String name){
        try(var input=ObservationAuditRecordsTest.class.getResourceAsStream("/observation-golden.json")){
            var root=object(json(java.util.Objects.requireNonNull(input).readAllBytes()));
            for(Object raw:(java.util.List<?>)root.get("wireCases")){var item=object(raw);if(name.equals(item.get("name")))return object(json((String)item.get("rawJson")));}
            throw new IllegalStateException("fixture_missing");
        }catch(java.io.IOException failure){throw new IllegalStateException(failure);}
    }
    static Map<String,Object> mutable(Object input){return object(json(encode(input)));}
    private static void invalid(Runnable action){var failure=assertThrows(IllegalStateException.class,action::run);assertEquals("dependency_failure",failure.getMessage());assertNull(failure.getCause());}
    @Test void auditSnapshotsAreDeeplyImmutableAndOriginalReceiptIsFixed(){
        var capture=mutable(captureFixture());var stored=ObservationAuditRecords.capture(capture);object(capture.get("policy")).put("version","changed");
        assertEquals("assessment-v1",object(stored.get("policy")).get("version"));assertThrows(UnsupportedOperationException.class,()->object(stored.get("evidence")).put("clockReason","changed"));
        var obs=mutable(observationFixture());var accepted=ObservationAuditRecords.observation(obs);object(obs.get("revision")).put("receivedAt","2026-11-04T04:00:00.000Z");assertEquals(NOW,object(accepted.get("revision")).get("receivedAt"));
        assertThrows(UnsupportedOperationException.class,()->object(object(accepted.get("revision")).get("submission")).put("observationId","changed"));
    }
    @Test void privateExtrasChangedReceiptAndRegistryAreRejectedWithoutLeakingTheirValues(){
        for(String extra:new String[]{"nonce","localPath","bytes","captureLink"}){var value=mutable(captureFixture());value.put(extra,"private-secret");invalid(()->ObservationAuditRecords.capture(value));}
        for(String field:new String[]{"assessedAt","assessmentPolicyVersion"}){var value=mutable(captureFixture());value.put(field,field.equals("assessedAt")?"2026-11-04T04:00:00.000Z":"other");invalid(()->ObservationAuditRecords.capture(value));}
        for(Object registry:new Object[]{null,"bad registry",1L}){var value=mutable(observationFixture());value.put("modelRegistryVersion",registry);invalid(()->ObservationAuditRecords.observation(value));}
        var state=mutable(observationFixture());state.put("captureLink","linked");invalid(()->ObservationAuditRecords.observation(state));
    }
    @Test void knownEvidenceCannotBeInventedFromUnverifiedOrOutsideSessionCapture(){
        for(String field:new String[]{"knownCaptureStreamId","knownClockSyncId"}){var value=mutable(captureFixture());value.put(field,"invented");invalid(()->ObservationAuditRecords.capture(value));}
        for(var change:new Object[][]{{"bindingRevision","binding-v1"},{"clockReason","verified"},{"associationReason","matched"},{"intervalStart",NOW},{"minimumClockUncertaintyMs",0L}}){var value=mutable(captureFixture());object(value.get("evidence")).put((String)change[0],change[1]);invalid(()->ObservationAuditRecords.capture(value));}
    }
    @Test void policyMustBeExplicitFiniteAndPreserveItsVersion(){
        for(var change:new Object[][]{{"maxUncertaintyMs",0},{"frameTimingBudgetMs",-1},{"maxUncertaintyMs",Double.NaN},{"version","different"},{"extra",true}}){var value=mutable(captureFixture());object(value.get("policy")).put((String)change[0],change[1]);invalid(()->ObservationAuditRecords.capture(value));}
    }
    @Test void overflowedRequiredUncertaintyIsRetainedAsQuarantineEvidence(){
        var value=mutable(captureFixture());var capture=object(value.get("capture"));var sub=object(capture.get("submission"));sub.put("sessionId","session");sub.put("clockSyncId","sync");sub.put("clockUncertaintyMs",500L);sub.put("captureStreamId","stream");capture.put("associationStatus","unresolved");capture.put("timeTrust","quarantined");
        value.put("knownCaptureStreamId","stream");value.put("knownClockSyncId","sync");value.put("evidence",map("associationReason","clock_quarantined","clockReason","invalid_clock","bindingRevision","binding-v1","intervalStart",NOW,"intervalEnd",NOW,"minimumClockUncertaintyMs",1e16,"clockPolicyVersion","clock-v1"));
        assertEquals(1e16,object(ObservationAuditRecords.capture(value).get("evidence")).get("minimumClockUncertaintyMs"));
    }
}
