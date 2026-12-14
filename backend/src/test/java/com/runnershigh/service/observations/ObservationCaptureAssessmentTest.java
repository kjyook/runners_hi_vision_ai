package com.runnershigh.service.observations;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

class ObservationCaptureAssessmentTest {
    static final String RECEIVED="2026-11-04T04:00:00.000Z",END="2026-11-04T03:05:00.000Z";
    static final ObservationCaptureAssessment.Policy POLICY=new ObservationCaptureAssessment.Policy("assessment-test-v1",20_000,0);
    static Map<String,Object> mutable(Object value) {return object(json(encode(value)));}
    static Map<String,Object> stream() {return mutable(CaptureStreamRecordsTest.fixture());}
    static Map<String,Object> clock() {return mutable(CaptureClockRecordsTest.receiptFixture());}
    static Map<String,Object> capture() {
        return mutable(map("schemaVersion",1,"captureId","capture","deviceId","device","captureSequence",0,"facilityId","facility","studentId","student",
                "sessionId","session","capturedAt","2026-11-04T03:00:10.000Z","captureStreamId","stream","capturePurpose","study_analysis","samplingPolicyVersion","sample-v1",
                "analysisScheduleVersion",null,"analysisSlotId",null,"analysisEligibility","eligible","clockSyncId","clock-sync","clockUncertaintyMs",200,
                "targetScope","assigned_study_place","imageRef",null));
    }
    static ObservationCaptureAssessment.Decision assess(Map<String,Object> capture) {
        return ObservationCaptureAssessment.assess(capture,"account",RECEIVED,stream(),END,clock(),POLICY);
    }
    static void dependency(Runnable call) {
        var failure=assertThrows(IllegalStateException.class,call::run);assertEquals("dependency_failure",failure.getMessage());assertNull(failure.getCause());
    }
    static void identity(Runnable call) {
        var failure=assertThrows(ObservationCaptureAssessment.IdentityConflict.class,call::run);assertEquals("identity_conflict",failure.getMessage());assertNull(failure.getCause());
    }
    @Test void historicalClockAndSessionStayUsableAfterCurrentExpiry() {
        var result=assess(capture());
        assertEquals("matched",result.assessment().get("associationStatus"));assertEquals("verified",result.assessment().get("timeTrust"));
        assertEquals("binding-v1",result.assessment().get("assignmentRevision"));assertEquals("stream",result.captureStreamId());assertEquals("clock-sync",result.clockSyncId());
        assertEquals("2026-11-04T03:00:00.300Z",result.evidence().get("intervalStart"));
        assertEquals("2026-11-04T03:01:00.000Z",result.evidence().get("intervalEnd"));assertEquals(104L,result.evidence().get("minimumClockUncertaintyMs"));
    }
    @Test void unknownStreamAndClockArePreservedWithoutGuessingActiveSession() {
        var raw=capture();
        var result=ObservationCaptureAssessment.assess(raw,"account",RECEIVED,null,null,null,POLICY);
        assertEquals("unresolved",result.assessment().get("associationStatus"));assertEquals("unverified",result.assessment().get("timeTrust"));
        assertEquals("stream_missing",result.evidence().get("associationReason"));assertEquals("unknown_clock",result.evidence().get("clockReason"));
        assertNull(result.captureStreamId());assertNull(result.clockSyncId());assertNull(result.evidence().get("intervalStart"));
        raw.put("clockSyncId",null);raw.put("clockUncertaintyMs",null);
        result=ObservationCaptureAssessment.assess(raw,"account",RECEIVED,stream(),END,null,POLICY);
        assertEquals("missing_clock",result.evidence().get("clockReason"));assertEquals("clock_unverified",result.evidence().get("associationReason"));
        assertEquals("binding-v1",result.evidence().get("bindingRevision"));assertNull(result.assessment().get("assignmentRevision"));
    }
    @Test void generalOutsideSessionMetadataDoesNotRequireAStudyStream() {
        var raw=capture();raw.put("sessionId",null);raw.put("capturePurpose","manual");raw.put("clockSyncId",null);raw.put("clockUncertaintyMs",null);
        var result=ObservationCaptureAssessment.assess(raw,"account",RECEIVED,null,null,null,POLICY);
        assertEquals("outside_session",result.assessment().get("associationStatus"));assertNull(result.assessment().get("assignmentRevision"));
        assertEquals("outside_session",result.evidence().get("associationReason"));
        identity(()->ObservationCaptureAssessment.assess(raw,"account",RECEIVED,stream(),END,null,POLICY));
    }
    @Test void fractionalUpperBoundKeepsTheExclusiveEndExact() {
        var raw=capture();raw.put("clockUncertaintyMs",499.999);
        var result=ObservationCaptureAssessment.assess(raw,"account",RECEIVED,stream(),"2026-11-04T03:00:10.500Z",clock(),POLICY);
        assertEquals("matched",result.assessment().get("associationStatus"));
        for(double uncertainty:new double[]{500,500.001}) {
            raw.put("clockUncertaintyMs",uncertainty);
            result=ObservationCaptureAssessment.assess(raw,"account",RECEIVED,stream(),"2026-11-04T03:00:10.500Z",clock(),POLICY);
            assertEquals("unresolved",result.assessment().get("associationStatus"));assertEquals("verified",result.assessment().get("timeTrust"));
            assertEquals("interval_boundary",result.evidence().get("associationReason"));assertNull(result.assessment().get("assignmentRevision"));
        }
    }
    @Test void fractionalLowerBoundIsNotTruncatedAndStartIsInclusive() {
        var raw=capture();raw.put("clockUncertaintyMs",9700);
        assertEquals("matched",assess(raw).assessment().get("associationStatus"));
        raw.put("clockUncertaintyMs",9700.001);
        var result=assess(raw);assertEquals("unresolved",result.assessment().get("associationStatus"));assertEquals("verified",result.assessment().get("timeTrust"));
    }
    @Test void driftRoundingAndExplicitFrameBudgetCannotBeUnderclaimed() {
        var raw=capture();raw.put("clockUncertaintyMs",103.999);
        assertEquals("quarantined",assess(raw).assessment().get("timeTrust"));
        raw.put("clockUncertaintyMs",104);assertEquals("verified",assess(raw).assessment().get("timeTrust"));
        var result=ObservationCaptureAssessment.assess(raw,"account",RECEIVED,stream(),END,clock(),new ObservationCaptureAssessment.Policy("budget-v1",20_000,1.25));
        assertEquals(105L,result.evidence().get("minimumClockUncertaintyMs"));assertEquals("quarantined",result.assessment().get("timeTrust"));
        result=ObservationCaptureAssessment.assess(raw,"account",RECEIVED,stream(),END,clock(),new ObservationCaptureAssessment.Policy("huge-budget-v1",20_000,MAX));
        assertTrue(((Number)result.evidence().get("minimumClockUncertaintyMs")).doubleValue()>MAX);assertEquals("quarantined",result.assessment().get("timeTrust"));
    }
    @Test void maxUncertaintyAndClockValidityContradictionsAreQuarantined() {
        var raw=capture();raw.put("clockUncertaintyMs",104);
        assertEquals("verified",ObservationCaptureAssessment.assess(raw,"account",RECEIVED,stream(),END,clock(),new ObservationCaptureAssessment.Policy("max-v1",104,0)).assessment().get("timeTrust"));
        raw.put("clockUncertaintyMs",104.001);
        assertEquals("quarantined",ObservationCaptureAssessment.assess(raw,"account",RECEIVED,stream(),END,clock(),new ObservationCaptureAssessment.Policy("max-v1",104,0)).assessment().get("timeTrust"));
        for(String at:new String[]{"2026-11-04T03:00:00.299Z","2026-11-04T03:01:00.000Z"}) {
            raw=capture();raw.put("capturedAt",at);var result=assess(raw);
            assertEquals("quarantined",result.assessment().get("timeTrust"));assertEquals("clock_quarantined",result.evidence().get("associationReason"));assertEquals("invalid_clock",result.evidence().get("clockReason"));
        }
    }
    @Test void authorityOverlapEmptyIntervalsAndFutureClaimsDoNotGetClipped() {
        var raw=capture();
        var result=ObservationCaptureAssessment.assess(raw,"account",RECEIVED,stream(),"2026-11-04T03:00:00.100Z",clock(),POLICY);
        assertEquals("verified",result.assessment().get("timeTrust"));assertEquals("unresolved",result.assessment().get("associationStatus"));
        result=ObservationCaptureAssessment.assess(raw,"account","2026-11-04T03:00:10.100Z",stream(),END,clock(),POLICY);
        assertEquals("verified",result.assessment().get("timeTrust"));assertEquals("unresolved",result.assessment().get("associationStatus"));
        result=ObservationCaptureAssessment.assess(raw,"account","2026-11-04T03:00:09.799Z",stream(),END,clock(),POLICY);
        assertEquals("quarantined",result.assessment().get("timeTrust"));
        result=ObservationCaptureAssessment.assess(raw,"account","2026-11-04T03:00:09.800Z",stream(),END,clock(),POLICY);
        assertEquals("verified",result.assessment().get("timeTrust"));assertEquals("unresolved",result.assessment().get("associationStatus"));
    }
    @Test void knownValidForeignOwnershipIsTypedConflictNotAlteredScope() {
        for(String field:new String[]{"facilityId","studentId","deviceId","captureStreamId","sessionId"}) {
            var raw=capture();raw.put(field,"other");identity(()->assess(raw));
        }
        var foreign=stream();foreign.put("accountId","other");identity(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,foreign,END,clock(),POLICY));
        var foreignClock=clock();foreignClock.put("accountId","other");identity(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,stream(),END,foreignClock,POLICY));
        var clock=clock();clock.put("bindingRevision","other-v1");identity(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,stream(),END,clock,POLICY));
        var raw=capture();raw.put("clockSyncId","other");identity(()->assess(raw));
    }
    @Test void trustedMissingLinksMalformedEvidenceAndArgumentsFailClosed() {
        dependency(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,null,null,clock(),POLICY));
        var damaged=stream();damaged.put("extra",true);dependency(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,damaged,END,null,POLICY));
        var terminal=clock();terminal.put("outcome","stream_inactive");terminal.put("measurement",null);
        dependency(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,stream(),END,terminal,POLICY));
        dependency(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,stream(),null,null,POLICY));
        dependency(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,stream(),"2026-11-04T03:05:00.001Z",null,POLICY));
        dependency(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,null,END,null,POLICY));
        dependency(()->ObservationCaptureAssessment.assess(capture(),"account",RECEIVED,null,null,null,null));
        dependency(()->ObservationCaptureAssessment.assess(capture(),"bad account",RECEIVED,null,null,null,POLICY));
    }
    @Test void publicShapeErrorsRemainPublicAndNoRawPrivateMaterialEscapes() {
        var invalid=capture();invalid.put("clockUncertaintyMs",Double.NaN);
        assertThrows(ObservationFailure.class,()->assess(invalid));
        var raw=capture();var inputStream=stream();var result=ObservationCaptureAssessment.assess(raw,"account",RECEIVED,inputStream,END,clock(),POLICY);
        raw.put("studentId","changed");object(inputStream.get("binding")).put("bindingRevision","changed");
        assertEquals("student",object(result.assessment().get("scope")).get("studentId"));assertEquals("binding-v1",result.evidence().get("bindingRevision"));
        String serialized=encode(map("assessment",result.assessment(),"evidence",result.evidence()));
        assertFalse(serialized.contains("nonce"));assertFalse(serialized.contains("authSessionKeyHash"));assertFalse(serialized.contains("clientClockGeneration"));
        assertThrows(UnsupportedOperationException.class,()->object(result.assessment().get("scope")).put("studentId","changed"));
        assertThrows(UnsupportedOperationException.class,()->result.evidence().put("clockReason","changed"));
        var target=capture();target.put("targetScope","unresolved");assertEquals("matched",assess(target).assessment().get("associationStatus"));
    }
    @Test void trustedServerEvidenceCannotComeAfterTheFixedReceiptButEqualityIsAllowed() {
        var noClock=capture();noClock.put("clockSyncId",null);noClock.put("clockUncertaintyMs",null);
        var sameStreamInstant=ObservationCaptureAssessment.assess(noClock,"account","2026-11-04T03:00:00.100Z",stream(),END,null,POLICY);
        assertEquals("unverified",sameStreamInstant.assessment().get("timeTrust"));
        assertEquals("clock_unverified",sameStreamInstant.evidence().get("associationReason"));
        dependency(()->ObservationCaptureAssessment.assess(noClock,"account","2026-11-04T03:00:00.099Z",stream(),END,null,POLICY));
        var sameClockInstant=ObservationCaptureAssessment.assess(capture(),"account","2026-11-04T03:00:00.300Z",stream(),END,clock(),POLICY);
        assertEquals("quarantined",sameClockInstant.assessment().get("timeTrust"));
        assertEquals("invalid_clock",sameClockInstant.evidence().get("clockReason"));
        dependency(()->ObservationCaptureAssessment.assess(capture(),"account","2026-11-04T03:00:00.299Z",stream(),END,clock(),POLICY));
    }
    @Test void validForeignIdentitiesTakePriorityOverFutureTrustedServerEvidence() {
        var foreignScope=capture();foreignScope.put("studentId","other");
        identity(()->ObservationCaptureAssessment.assess(foreignScope,"account","2026-11-04T03:00:00.099Z",stream(),END,clock(),POLICY));
        var foreignSession=capture();foreignSession.put("sessionId","other");
        identity(()->ObservationCaptureAssessment.assess(foreignSession,"account","2026-11-04T03:00:00.099Z",stream(),END,clock(),POLICY));
        var foreignClock=clock();foreignClock.put("accountId","other");
        identity(()->ObservationCaptureAssessment.assess(capture(),"account","2026-11-04T03:00:00.099Z",stream(),END,foreignClock,POLICY));
        var foreignClockScope=clock();object(foreignClockScope.get("request")).put("studentId","other");
        identity(()->ObservationCaptureAssessment.assess(capture(),"account","2026-11-04T03:00:00.299Z",stream(),END,foreignClockScope,POLICY));
    }
    @Test void policyHasNoFallbackForInvalidOrNonfiniteLimits() {
        for(double max:new double[]{0,-1,Double.NaN,Double.POSITIVE_INFINITY})assertThrows(IllegalArgumentException.class,()->new ObservationCaptureAssessment.Policy("policy-v1",max,0));
        for(double budget:new double[]{-1,Double.NaN,Double.POSITIVE_INFINITY})assertThrows(IllegalArgumentException.class,()->new ObservationCaptureAssessment.Policy("policy-v1",100,budget));
        assertThrows(IllegalArgumentException.class,()->new ObservationCaptureAssessment.Policy(null,100,0));
        assertThrows(IllegalArgumentException.class,()->new ObservationCaptureAssessment.Policy("bad version",100,0));
    }
}
