package com.runnershigh.service.observations;

import com.runnershigh.service.reports.ReportInputConfiguration;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Source-assessment fixtures only; genuine authentication/JDBC/HTTP is tested separately. */
class StudyIntervalAuthorityTest {
    static Map<String,Object> mutable(Object raw){return object(json(encode(raw)));}
    static final String ANCHOR="2026-11-18T00:00:00.000Z",BEFORE="2026-11-17T23:00:00.000Z",END="2026-11-18T08:00:00.000Z",NOW="2026-11-18T01:00:00.000Z";
    static Map<String,Object> batch()throws Exception{
        var corpus=object(json(Files.readString(Path.of("src/test/resources/study-interval-golden.json"))));
        var b=mutable(records(corpus.get("cases")).stream().filter(c->Objects.equals(c.get("name"),"normal")).findFirst().orElseThrow().get("input"));
        object(b.get("clock")).put("clockUncertaintyMs",100);return b;
    }
    static Map<String,Object> quality(){return map("minPresenceObservations",1,"minReceivedCoverage",0,"minPresenceCoverage",0,"minDistinctPeriods",1);}
    static Map<String,Object> config(Map<String,Object> b){
        return map("schedule",map("period",b.get("period"),"firstDataCutoff","2026-11-18T13:00:00.000Z","supplementDataCutoff","2026-11-18T17:00:00.000Z"),
                "aggregationPolicy",map("version","interval-a-v1","scope","day","mode","research","modelQuality","unverified","qualityEvidenceRef",null,
                    "periodMinutes",30,"maxExpectedSlots",10000,"quality",quality(),"focus",null,"attention",null),"evidencePolicy",null,
                "recentAnalysisPolicy",map("quality",quality(),"qualityApproved",false,"attention",null,"absence",null));
    }
    static StudyIntervalPolicyRegistry.Entry entry(Map<String,Object>b){var c=config(b);return new StudyIntervalPolicyRegistry.Entry(new ReportInputConfiguration(c.get("schedule"),c.get("aggregationPolicy"),null),object(c.get("recentAnalysisPolicy")));}
    static Map<String,Object> stream(){return map("accountId","account","authSessionKeyHash","a".repeat(64),"binding",map("bindingRevision","binding","issuedAt",BEFORE));}
    static Map<String,Object> historical(Map<String,Object>b){
        var s=object(b.get("scope"));return map("policy",map("facilityId",s.get("facilityId"),"studentId",s.get("studentId"),"deviceId",s.get("deviceId"),"sessionId",s.get("sessionId"),
                "captureStreamId",s.get("captureStreamId"),"policyReceiptId",s.get("policyReceiptId"),"issuedAt",BEFORE,"validUntil",END,
                "capture",map("version","sampling-v1","analysisScheduleVersion","schedule-v1","cadenceMs",20000,"maxLatenessMs",500,"frameTimeoutMs",5000,"targetScope","assigned_study_place")));
    }
    static CapturePlanEventCutoff.Committed start(){
        var s=map("schemaVersion",1,"planId","plan","kind","start","facilityId","facility","studentId","student","deviceId","device","sessionId","session",
                "sessionRevision",1,"clientInstanceId","client","captureStreamId","stream","bindingRevision","binding","settingsVersion","settings-v1","policyReceiptId","policy",
                "policyHash","a".repeat(64),"samplingPolicyVersion","sampling-v1","analysisScheduleVersion","schedule-v1","cadenceMs",20000,
                "reading",map("capturedAt",ANCHOR,"generation","generation","observedMonotonicMs",1000,"clockSyncId","clock","clockUncertaintyMs",100));
        return new CapturePlanEventCutoff.Committed("account",s,map("schemaVersion",1,"receiptId","receipt","planId","plan","kind","start","receivedAt",ANCHOR,"verification","verified","occurredAt",ANCHOR));
    }
    static Map<String,Object> clock(){return map("accountId","account","authSessionKeyHash","a".repeat(64),"bindingRevision","binding",
            "request",map("facilityId","facility","studentId","student","deviceId","device","captureStreamId","stream"),
            "measurement",map("clockSyncId","clock","validFrom",BEFORE,"validUntil",END,"uncertaintyMs",1,"maxDriftPpm",0,"estimatedServerAtClientReceive",ANCHOR));}
    static ObservationIntakePolicy intake(Map<String,Object>b){return new ObservationIntakePolicy("intake-v1",10000,10,10000,encode(map("schemaVersion",1,"registryVersion","models-v1","entries",List.of(map("model",map("modelId","fixture-a","modelArtifactSha256","a".repeat(64),"preprocessVersion","fixture-preprocess","decisionPolicyHash","b".repeat(64)),"compatibility","compatible")))));}
    static void assess(Map<String,Object>b){StudyIntervalAuthority.assess(b,entry(b),stream(),historical(b),start(),null,END,clock(),NOW,intake(b));}
    static void rejection(Map<String,Object>b,String expected){assertEquals(expected,assertThrows(StudyIntervalAuthority.Rejected.class,()->assess(b)).reason);}
    @Test void historicalInputsAuthorizeWithoutIndividualCaptureRows()throws Exception{assertDoesNotThrow(()->assess(batch()));}
    @Test void optionalExpectedSlotRangeMustMatchTheOriginalStartGrid()throws Exception{
        var b=batch();object(b.get("coverage")).put("expectedFirstSlotOrdinal",0);assertDoesNotThrow(()->assess(b));
        object(b.get("coverage")).put("expectedFirstSlotOrdinal",1);rejection(b,"unsupported_policy");
    }
    @Test void clientsCannotOverrideDayPolicyGridTargetModelOrPhoneContext()throws Exception{
        for(String kind:List.of("cadence","aggregation","grid","phone","origin","model")){
            var b=batch();var p=object(b.get("policy"));var run=records(b.get("runs")).getFirst();
            switch(kind){case "cadence"->p.put("cadenceMs",60000);case "aggregation"->p.put("aggregationVersion","forged-v1");case "grid"->object(b.get("coverage")).put("expectedObservations",1);
                case "phone"->run.put("authorizedPhoneStudy",true);case "origin"->run.put("firstSlotOrdinal",1);case "model"->object(p.get("model")).put("modelId","unregistered-model");}
            rejection(b,"unsupported_policy");
        }
        var b=batch();var historical=mutable(historical(b));object(object(historical.get("policy")).get("capture")).put("targetScope","unresolved");
        assertEquals("unsupported_policy",assertThrows(StudyIntervalAuthority.Rejected.class,()->StudyIntervalAuthority.assess(b,entry(b),stream(),historical,start(),null,END,clock(),NOW,intake(b))).reason);
    }
    @Test void clockUncertaintyCausalityAndSlotTimingAreIndependentChecks()throws Exception{
        for(String kind:List.of("missing","understated","excessive","wrongStream","early","late")){
            var b=batch();var c=mutable(clock());
            switch(kind){case "understated"->object(b.get("clock")).put("clockUncertaintyMs",0);case "excessive"->object(b.get("clock")).put("clockUncertaintyMs",20000);
                case "wrongStream"->object(c.get("request")).put("captureStreamId","other");case "early"->records(b.get("runs")).getFirst().put("firstAt","2026-11-17T23:59:59.000Z");
                case "late"->records(b.get("runs")).getFirst().put("firstAt","2026-11-18T00:00:06.000Z");}
            var profile=kind.equals("missing")?null:c;
            assertEquals("unverified_time",assertThrows(StudyIntervalAuthority.Rejected.class,()->StudyIntervalAuthority.assess(b,entry(b),stream(),historical(b),start(),null,END,profile,NOW,intake(b))).reason,kind);
        }
    }
    @Test void verifiedStopAndReceiptTimeBoundTheWholeWindow()throws Exception{
        var b=batch();var stop=new LinkedHashMap<>(start().submission());stop.putAll(map("kind","stop","reason","user_stopped","captureEnabled",true));
        var r=new LinkedHashMap<>(start().receipt());r.putAll(map("kind","stop","receiptId","stop-receipt"));
        var committed=new CapturePlanEventCutoff.Committed("account",stop,r);
        assertEquals("outside_session",assertThrows(StudyIntervalAuthority.Rejected.class,()->StudyIntervalAuthority.assess(b,entry(b),stream(),historical(b),start(),committed,END,clock(),NOW,intake(b))).reason);
        assertEquals("outside_session",assertThrows(StudyIntervalAuthority.Rejected.class,()->StudyIntervalAuthority.assess(b,entry(b),stream(),historical(b),start(),null,END,clock(),ANCHOR,intake(b))).reason);
    }
    @Test void renewalRequiresVerifiedEndpointsMatchingTheOriginalAutomaticStop()throws Exception{
        var next=batch();
        String previousStartAt="2026-11-17T23:54:57.000Z",previousStopAt="2026-11-17T23:59:57.000Z";
        String renewedAt="2026-11-17T23:59:58.000Z";
        next.put("renewal",map("previousCaptureStreamId","previous-stream","previousPlanId","previous-plan",
                "previousPlanStoppedAt",previousStopAt));
        var previousStart=previousEndpoint(true,previousStartAt,"connection_renewed",true);
        var previousStop=previousEndpoint(false,previousStopAt,"connection_renewed",true);
        var policy=map("policyReceiptId","policy","settingsVersion","settings-v1","policyHash","a".repeat(64));
        var earlier=map("policyReceiptId","previous-policy","settingsVersion","settings-v1","policyHash","a".repeat(64));

        assertDoesNotThrow(()->StudyIntervalAuthority.assessRenewal(next,start(),previousStart,previousStop,ms(renewedAt),renewedAt,earlier,policy));
        for(var invalid:List.of(previousEndpoint(false,previousStopAt,"user_stopped",true),
                previousEndpoint(false,previousStopAt,"connection_renewed",false),
                previousEndpoint(false,"2026-11-17T23:59:56.000Z","connection_renewed",true))){
            assertEquals("outside_session",assertThrows(StudyIntervalAuthority.Rejected.class,
                    ()->StudyIntervalAuthority.assessRenewal(next,start(),previousStart,invalid,ms(renewedAt),renewedAt,earlier,policy)).reason);
        }
        assertEquals("outside_session",assertThrows(StudyIntervalAuthority.Rejected.class,
                ()->StudyIntervalAuthority.assessRenewal(next,start(),previousStart,previousStop,ms(previousStopAt),renewedAt,earlier,policy)).reason);
        assertEquals("unsupported_policy",assertThrows(StudyIntervalAuthority.Rejected.class,
                ()->StudyIntervalAuthority.assessRenewal(next,start(),previousStart,previousStop,ms(renewedAt),renewedAt,earlier,
                        map("policyReceiptId","policy","settingsVersion","settings-v2","policyHash","a".repeat(64)))).reason);
    }

    private static CapturePlanEventCutoff.Committed previousEndpoint(boolean isStart,String at,String reason,boolean enabled){
        var submission=mutable(start().submission());
        String kind=isStart?"start":"stop";
        submission.putAll(map("kind",kind,"planId","previous-plan","captureStreamId","previous-stream",
                "policyReceiptId","previous-policy"));
        object(submission.get("reading")).put("capturedAt",at);
        if(!isStart)submission.putAll(map("reason",reason,"captureEnabled",enabled));
        var receipt=map("schemaVersion",1,"receiptId","previous-"+kind,"planId","previous-plan","kind",kind,
                "receivedAt",at,"verification","verified","occurredAt",at);
        return new CapturePlanEventCutoff.Committed("account",submission,receipt);
    }

    @Test void registryRejectsUnknownOverlappingOrMalformedDaysInsteadOfFallingBack()throws Exception{
        var b=batch();var cfg=config(b);var registry=new StudyIntervalPolicyRegistry(encode(map("schemaVersion",1,"version","registry-v1","entries",List.of(cfg))));
        assertNotNull(registry.forPeriod(object(b.get("period"))));assertNull(registry.current("other",NOW));assertNull(registry.current("facility",END));
        for(Object schema:List.of(0,1.5,"1"))assertThrows(IllegalArgumentException.class,()->new StudyIntervalPolicyRegistry(encode(map("schemaVersion",schema,"version","registry-v1","entries",List.of(cfg)))));
        assertThrows(IllegalArgumentException.class,()->new StudyIntervalPolicyRegistry(encode(map("schemaVersion",1,"version","registry-v1","entries",List.of(cfg,cfg)))));
        var alternate=mutable(cfg);object(object(alternate.get("schedule")).get("period")).put("serviceDate","2026-11-17");
        assertThrows(IllegalArgumentException.class,()->new StudyIntervalPolicyRegistry(encode(map("schemaVersion",1,"version","registry-v1","entries",List.of(cfg,alternate)))));
    }
}
