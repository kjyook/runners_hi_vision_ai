package com.runnershigh.service.observations;

import com.runnershigh.service.ServiceApplication;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.shared.ServiceTime;
import java.net.URI;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Real Spring Security/HTTP/MySQL pipeline. All identities, labels and policies are fictional test fixtures. */
@Testcontainers
@Import(StudyIntervalHttpFixture.Clocks.class)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.flyway.target=44","spring.datasource.hikari.maximum-pool-size=5","server.servlet.session.timeout=72h","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=5",
    "rhv.devices.connection-lease=1h","rhv.capture-streams.binding-ttl=1h","rhv.capture-clock.profile-validity=1h",
    "rhv.capture-clock.max-round-trip-ms=10000","rhv.capture-clock.max-commit-delay-ms=10000","rhv.capture-clock.max-uncertainty-ms=10000",
    "rhv.observation-intake.max-uncertainty-ms=20000","rhv.observation-intake.frame-timing-budget-ms=10",
    "rhv.capture-plan-policies.enabled=true","rhv.capture-plan-policies.max-json-bytes=4096","rhv.capture-plan-policies.max-concurrent-requests=8",
    "rhv.capture-plan-policies.request-timeout=5s","rhv.capture-plan-policies.max-policies=100","rhv.capture-plan-policies.max-requests=100",
    "rhv.capture-plan-events.enabled=true","rhv.capture-plan-events.max-records=200","rhv.capture-plan-events.max-report-rows=200",
    "rhv.study-intervals.enabled=true","rhv.study-intervals.max-json-bytes=1048576","rhv.study-intervals.max-concurrent-requests=8","rhv.study-intervals.request-timeout=5s",
    "rhv.study-intervals.max-intervals-per-day=500","rhv.study-intervals.max-revisions-per-interval=10","rhv.study-intervals.max-stored-bytes-per-day=8000000",
    "rhv.study-intervals.max-read-rows=500","rhv.study-intervals.max-read-bytes=8000000","rhv.study-intervals.max-recent-receipts-per-day=500"
})
abstract class StudyIntervalHttpFixture {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
        .withDatabaseName("study_interval_http").withUsername("test").withPassword("fixture-only").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static final ZoneOffset KST=ZoneOffset.ofHours(9);
    static final LocalDate DATE=LocalDate.now(ZoneOffset.UTC).plusDays(1);
    static final Instant INITIAL=DATE.atTime(12,5).toInstant(KST);
    static final OffsetClock SHARED_CLOCK=new OffsetClock();
    static final Map<String,Object> MODEL=map("modelId","http-behavior-a","modelArtifactSha256","a".repeat(64),"preprocessVersion","http-preprocess-v1","decisionPolicyHash","b".repeat(64));
    static final String BASE="/api/study-intervals",SYNC=BASE+"/sync",PREPARE=BASE+"/prepare";
    @DynamicPropertySource static void settings(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",MYSQL::getJdbcUrl);r.add("spring.datasource.username",MYSQL::getUsername);r.add("spring.datasource.password",MYSQL::getPassword);
        r.add("rhv.study-intervals.policy-registry-json",()->encode(registry()));
        r.add("rhv.observation-intake.model-registry-json",()->encode(map("schemaVersion",1,"registryVersion","http-model-registry-v1","entries",List.of(map("model",MODEL,"compatibility","compatible")))));
    }
    static Map<String,Object> period(){return map("facilityId","facility","serviceDate",DATE.toString(),"start",iso(DATE.atStartOfDay().toInstant(KST).toEpochMilli()),"end",iso(DATE.atTime(22,0).toInstant(KST).toEpochMilli()),"timezone","Asia/Seoul","dayPolicyVersion","http-day-v1");}
    static Map<String,Object> quality(){return map("minPresenceObservations",1,"minReceivedCoverage",0.5,"minPresenceCoverage",0.5,"minDistinctPeriods",1);}
    static Map<String,Object> registry(){var p=period();var schedule=map("period",p,"firstDataCutoff",p.get("end"),"supplementDataCutoff",iso(ms(p.get("end"))+14400000));
        var aggregate=map("version","http-aggregate-v1","scope","day","mode","research","modelQuality","unverified","qualityEvidenceRef",null,"periodMinutes",30,"maxExpectedSlots",10000,"quality",quality(),"focus",null,"attention",null);
        var recent=map("quality",quality(),"qualityApproved",false,"attention",null,"absence",null);
        return map("schemaVersion",1,"version","http-interval-registry-v1","entries",List.of(map("schedule",schedule,"aggregationPolicy",aggregate,"evidencePolicy",null,"recentAnalysisPolicy",recent)));}
    @TestConfiguration(proxyBeanMethods=false) static class Clocks {@Bean @Primary OffsetClock intervalHttpClock(){return SHARED_CLOCK;}}
    static final class OffsetClock extends Clock {volatile long offset;
        void reset(){offset=Math.max(offset,INITIAL.toEpochMilli()-System.currentTimeMillis());}
        void advanceTo(long value){offset+=Math.max(0,value-instant().toEpochMilli());}
        public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return Instant.now().plusMillis(offset);}}
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;@Autowired PasswordEncoder encoder;@Autowired OffsetClock clock;
    CaptureClockHttpIntegrationTest http;
    @BeforeEach void seed(){
        clock.reset();
        for (String table : List.of("rhv_study_recent", "rhv_study_interval_revision", "rhv_study_interval_root",
                "rhv_study_sync_control WHERE student_id<>''", "rhv_capture_plan_event", "rhv_capture_plan_policy_request")) {
            jdbc.update("DELETE FROM " + table);
        }
        if (retiredSchema()) {
            jdbc.update("DELETE FROM rhv_study_interval_delivery");
        } else {
            for (String table : List.of("rhv_study_input_mode", "rhv_observation_assessment_audit", "rhv_capture_assessment_audit",
                    "rhv_observation_alias", "rhv_observation_state", "rhv_observation", "rhv_observation_key", "rhv_capture",
                    "rhv_intake_event_commit")) jdbc.update("DELETE FROM " + table);
            jdbc.update("UPDATE rhv_intake_revision SET revision=0 WHERE singleton=1");
        }
        http=new CaptureClockHttpIntegrationTest(){@Override String wall(){return ServiceTime.format(clock.instant());}@Override double mono(){return super.mono()+clock.offset;}};
        http.jdbc=jdbc;http.encoder=encoder;http.port=port;http.seed();
    }
    boolean retiredSchema() { return false; }
    record Run(CaptureClockHttpIntegrationTest.Active active,Map<String,Object> policy,Map<String,Object> clock,long anchor,long uncertainty){}
    static final long SHORT_WINDOW_END_MS=22_000;
    /** Test-only room for the existing short windows; real quarter splits stay explicit at their call sites. */
    static long shortWindowAnchor(long periodStart,long earliest,long validUntil){return shortWindowAnchor(periodStart,earliest,validUntil,SHORT_WINDOW_END_MS);}
    static long shortWindowAnchor(long periodStart,long earliest,long validUntil,long requiredWindowMs){
        assertTrue(requiredWindowMs>0&&requiredWindowMs<900_000,"fixture requested single-bucket span must be explicit and shorter than 15 minutes");
        assertTrue(earliest>=periodStart,"fixture START must be inside its configured operating day");
        long phase=Math.floorMod(earliest-periodStart,900_000),anchor=earliest;
        // A positive phase also keeps the explicit 15-minute test spanning exactly two basic buckets.
        if(phase==0)anchor++;
        else if(phase+requiredWindowMs>900_000)anchor+=900_000-phase+1;
        assertTrue(anchor+requiredWindowMs<=validUntil,"fixture windows must fit the original policy, clock and operating period");
        return anchor;
    }
    Run run()throws Exception {return run(SHORT_WINDOW_END_MS);}
    Run run(long requiredWindowMs)throws Exception {
        return startPlan(http.clock(),"clock-commit","plan-policy","http-plan",requiredWindowMs);
    }
    Run startPlan(CaptureClockHttpIntegrationTest.ClockRun probe,String clockRequest,String policyRequest,
            String planId,long requiredWindowMs)throws Exception {
        var active=probe.active();var client=active.client();
        var student = probe.probeRequest().get("studentId");
        var commit = new LinkedHashMap<>(http.commitRequest(probe, clockRequest));
        commit.put("studentId", student);
        var committed=http.post(client,CaptureClockHttpIntegrationTest.COMMIT,commit);
        assertEquals(200,committed.statusCode(),committed.body());
        var measured=object(ObservationCaptureClockWire.commitResult(http.body(committed)).get("measurement"));
        var prepared=http.post(client,"/api/observations/capture-plan-policies",map("schemaVersion",1,"requestId",policyRequest,
                "facilityId","facility","studentId",student,"deviceId",active.device(),"captureStreamId",probe.stream()));
        assertEquals(200,prepared.statusCode(),prepared.body());
        var policy=object(CapturePlanPolicyWire.result(http.body(prepared)).get("policy"));
        long uncertainty=((Number)measured.get("uncertaintyMs")).longValue()+1_000;
        long earliest=Math.max(ms(measured.get("validFrom")),ms(policy.get("issuedAt")))+uncertainty+25;
        long until=Math.min(ms(period().get("end")),Math.min(ms(measured.get("validUntil")),ms(policy.get("validUntil"))));
        long anchor=shortWindowAnchor(ms(period().get("start")),earliest,until,requiredWindowMs);
        clock.advanceTo(anchor+100);
        var run=new Run(active,policy,measured,anchor,uncertainty);
        var started=post(run,"/api/observations/capture-plan-events",planEvent(run,planId,"start",anchor));
        assertEquals(201,started.statusCode(),started.body());
        var receipt=object(CapturePlanEventWire.result(http.body(started)).get("receipt"));
        assertEquals("verified",receipt.get("verification"),started.body());
        assertEquals(iso(anchor),receipt.get("occurredAt"));
        return run;
    }
    Map<String,Object> request(Run r,Object model){return map("schemaVersion",1,"facilityId","facility","studentId","student","deviceId",r.active().device(),"model",model);}
    Map<String,Object> prepare(Run r,Object model)throws Exception {var response=http.post(r.active().client(),PREPARE,request(r,model));assertEquals(200,response.statusCode(),response.body());return StudyIntervalSyncWire.prepareResult(http.body(response));}
    static long ceil(long a,long b){return a/b+(a%b==0?0:1);}
    Map<String,Object> batch(Run r,String id,long left,long right){
        var p=r.policy();var capture=object(p.get("capture"));long cadence=countValue(capture.get("cadenceMs")),first=ceil(left-r.anchor(),cadence),count=ceil(right-r.anchor(),cadence)-first;assertTrue(count>=0&&count<=2048);
        long at=r.anchor()+first*cadence;
        var run=map("firstAt",iso(at),"stepMs",count==1?0:cadence,"firstSlotOrdinal",first,"count",count,"status","eligible","code",84,"captured",true,"received",true,"targetEligible",true,"compatible",true,"authorizedPhoneStudy",false,"contiguousToPrevious",first>0,"historyOriginKnown",first==0,"exclusionReasons",List.of());
        var metrics=metrics(count);long index=(at-ms(period().get("start")))/1800000;
        var summary=map("counts",map("capturesReceived",count,"observationsReceived",count,"targetCaptures",count,"presenceKnown",count,"seated",count,"absent",0,"unknownPresence",0,"failed",0,"skipped",0,"pending",0,"missingExpected",0,"excluded",0,"inconsistent",0),"metrics",metrics,"captureCoverage",ratio(count,count),"presenceCoverage",ratio(count,count),"absenceRatio",ratio(0,count),"jointStudyObservation",ratio(count,count),"headWithReading",ratio(count,count),"headWithResting",ratio(0,count),"factorUnknownCounts",map("person_visible",0,"phone_interaction",0,"head_down",0,"reading_or_writing",0,"desk_resting",0),"exclusionCounts",map(),"periodMetrics",count==0?List.of():List.of(map("periodKey",DATE+":period:"+index,"metrics",metrics,"presenceKnown",count,"positiveStudyObservations",count)));
        return StudyIntervalWire.batch(map("schemaVersion",1,"mode","interval-v1","batchId","batch-"+id,"intervalId","interval-"+id,"revision",1,"previousRevisionHash",null,
            "scope",map("facilityId","facility","studentId",p.get("studentId"),"deviceId",r.active().device(),"sessionId",r.active().session(),"captureStreamId",p.get("captureStreamId"),"planId","http-plan","policyReceiptId",p.get("policyReceiptId")),"period",period(),"window",map("start",iso(left),"end",iso(right)),
            "policy",map("aggregationVersion","http-aggregate-v1","samplingPolicyVersion",capture.get("version"),"analysisScheduleVersion",capture.get("analysisScheduleVersion"),"cadenceMs",cadence,"qualityPeriodMinutes",30,"model",MODEL),"clock",map("clockSyncId",r.clock().get("clockSyncId"),"clockUncertaintyMs",r.uncertainty()),"coverage",map("expectedObservations",count,"expectedCapturedObservations",count,"coveredPresenceObservations",count),"sessionState","observed","candidates",List.of(),"limitations",List.of(),"runs",count==0?List.of():List.of(run),"summary",summary));
    }
    static Map<String,Object> ratio(long a,long b){return map("numerator",a,"denominator",b,"value",b==0?null:(double)a/b);}
    static Map<String,Object> metrics(long count){return map("person_visible",ratio(count,count),"phone_interaction",ratio(0,count),"head_down",ratio(count,count),"reading_or_writing",ratio(count,count),"desk_resting",ratio(0,count));}
    Map<String,Object> envelope(Run r,Map<String,Object> batch,List<Map<String,Object>> sources,Map<String,Object> prepared,String id){
        var scope=object(batch.get("scope"));var recent=StudyIntervalSyncWire.buildRecent(map("snapshotId",id,"scope",pick(scope,"facilityId","studentId","deviceId"),"policyHash",prepared.get("policyHash")),sources.stream().map(b->map("batch",b,"contentHash",StudyIntervalWire.contentHash(b))).toList(),object(prepared.get("policy")).get("recentAnalysisPolicy"));
        return StudyIntervalSyncWire.submission(map("schemaVersion",1,"batch",batch,"recentState",recent));
    }
    HttpResponse<String> post(Run r,String route,Object body)throws Exception {return http.post(r.active().client(),route,body);}
    Map<String,Object> sync(Run r,Object body,int status)throws Exception {var response=post(r,SYNC,body);assertEquals(status,response.statusCode(),response.body());assertEquals("private, no-store",response.headers().firstValue("Cache-Control").orElseThrow());return StudyIntervalSyncWire.result(http.body(response));}
    long rows(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    void rawZero(){for(String table:List.of("rhv_capture","rhv_observation","rhv_capture_assessment_audit","rhv_observation_assessment_audit"))assertEquals(0,rows(table),table);}
    static Map<String,Object> mutable(Object raw){return object(json(encode(raw)));}

    static Map<String,Object> planEvent(Run run,String plan,String kind,long at) {
        var claim=new LinkedHashMap<>(pick(run.policy(),"schemaVersion","facilityId","studentId","deviceId","sessionId",
                "sessionRevision","clientInstanceId","captureStreamId","bindingRevision","settingsVersion","policyReceiptId","policyHash"));
        var profile=run.clock();
        var reading=map("capturedAt",iso(at),"generation",profile.get("clientClockGeneration"),
                "observedMonotonicMs",((Number)profile.get("clientReceivedMonoMs")).doubleValue()+at-ms(profile.get("estimatedServerAtClientReceive")),
                "clockSyncId",profile.get("clockSyncId"),"clockUncertaintyMs",run.uncertainty());
        var capture=object(run.policy().get("capture"));
        claim.putAll(map("planId",plan,"kind",kind,"samplingPolicyVersion",capture.get("version"),
                "analysisScheduleVersion",capture.get("analysisScheduleVersion"),"cadenceMs",capture.get("cadenceMs"),"reading",reading));
        return claim;
    }

}

class StudyIntervalHttpMysqlTest extends StudyIntervalHttpFixture {
    @Test void realStartPrepareSyncAndOriginalReceiptsKeepOneCompactContribution()throws Exception {
        var r=run();var prepared=prepare(r,MODEL);assertEquals("compatible",object(prepared.get("policy")).get("modelCompatibility"));assertTrue(records(prepared.get("sources")).isEmpty());
        var b=batch(r,"short",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);var sent=envelope(r,b,List.of(b),prepared,"recent-short");var first=sync(r,sent,201);assertEquals("accepted",object(first.get("batch")).get("status"));assertEquals("accepted",object(first.get("recentState")).get("status"));
        var duplicate=sync(r,sent,200);assertEquals("duplicate",object(duplicate.get("batch")).get("status"));assertEquals(object(first.get("batch")).get("receipt"),object(duplicate.get("batch")).get("receipt"));assertEquals(object(first.get("recentState")).get("receipt"),object(duplicate.get("recentState")).get("receipt"));
        var after=prepare(r,MODEL);assertEquals(1,records(after.get("sources")).size());assertEquals(canonical(b),canonical(records(after.get("sources")).getFirst().get("batch")));assertEquals(1,rows("rhv_study_interval_revision"));assertEquals(1,rows("rhv_study_recent"));rawZero();
    }
    @Test void automaticRenewalProofRetriesUntilOldStopArrivesAndThenCannotChangeRevision()throws Exception {
        var previous=run(90_000);
        long stoppedAt=previous.anchor()+80_000;
        clock.advanceTo(stoppedAt+4_000);
        var rotation=http.post(previous.active().client(),"/api/student-devices/"+previous.active().device()+"/connect",
                map("facilityId","facility","studentId","student","requestId","verified-rotation",
                        "expectedRegistrationRevision",1,"renewalOfConnectionRevision",1));
        assertEquals(200,rotation.statusCode(),rotation.body());
        assertEquals(1L,rows("rhv_device_connection_version WHERE renewed_at_ms IS NOT NULL"));
        var next=nextRun(previous.active(),"http-renewed-plan");
        var awaiting=mutable(batch(next,"first-on-renewal",next.anchor(),next.anchor()+2_000));
        object(awaiting.get("scope")).put("planId","http-renewed-plan");
        object(awaiting.get("coverage")).put("expectedFirstSlotOrdinal",0);
        awaiting.put("renewal",map("previousCaptureStreamId",previous.policy().get("captureStreamId"),
                "previousPlanId","http-plan","previousPlanStoppedAt",iso(stoppedAt)));
        clock.advanceTo(next.anchor()+2_200);

        var retry=post(next,BASE,awaiting);
        assertEquals(503,retry.statusCode(),retry.body());
        assertEquals("dependency_failure",http.body(retry).get("reason"));
        assertEquals(0L,rows("rhv_study_interval_revision"));

        var stop=new LinkedHashMap<>(planEvent(previous,"http-plan","stop",stoppedAt));
        stop.putAll(map("reason","connection_renewed","captureEnabled",true));
        var stopResult=post(previous,"/api/observations/capture-plan-events",stop);
        assertEquals(201,stopResult.statusCode(),stopResult.body());
        assertEquals("verified",object(http.body(stopResult).get("receipt")).get("verification"),stopResult.body());

        var forged=mutable(awaiting);
        object(forged.get("renewal")).put("previousPlanStoppedAt",iso(stoppedAt-1));
        var denied=post(next,BASE,forged);
        assertEquals(403,denied.statusCode(),denied.body());
        assertEquals("outside_session",http.body(denied).get("reason"));

        var accepted=post(next,BASE,awaiting);
        assertEquals(201,accepted.statusCode(),accepted.body());
        assertEquals(1L,rows("rhv_study_interval_revision"));
        var saved=object(http.body(accepted).get("receipt"));
        var duplicate=post(next,BASE,awaiting);
        assertEquals(200,duplicate.statusCode(),duplicate.body());
        assertEquals(saved,object(http.body(duplicate).get("receipt")));

        var withoutProof=mutable(awaiting);
        withoutProof.remove("renewal");
        withoutProof.putAll(map("batchId","without-original-proof","revision",2,"previousRevisionHash",saved.get("contentHash")));
        var changed=post(next,BASE,withoutProof);
        assertEquals(409,changed.statusCode(),changed.body());
        assertEquals("identity_conflict",http.body(changed).get("reason"));

        var predecessor=mutable(batch(previous,"arrived-after-renewal",previous.anchor(),stoppedAt));
        object(predecessor.get("coverage")).put("expectedFirstSlotOrdinal",0);
        var older=post(previous,BASE,predecessor);
        assertEquals(201,older.statusCode(),older.body());
        assertEquals(2L,rows("rhv_study_interval_revision"));
        rawZero();
    }

    @Test void ordinaryReconnectCannotClaimAContinuousObservationEvenWithAVerifiedStop()throws Exception {
        var previous=run(90_000);long stoppedAt=previous.anchor()+80_000;
        clock.advanceTo(stoppedAt+4_000);
        var stop=new LinkedHashMap<>(planEvent(previous,"http-plan","stop",stoppedAt));
        stop.putAll(map("reason","connection_renewed","captureEnabled",true));
        var stopped=post(previous,"/api/observations/capture-plan-events",stop);
        assertEquals(201,stopped.statusCode(),stopped.body());
        assertEquals("verified",object(http.body(stopped).get("receipt")).get("verification"),stopped.body());
        var ordinary=http.post(previous.active().client(),"/api/student-devices/"+previous.active().device()+"/connect",
                map("facilityId","facility","studentId","student","requestId","ordinary-reconnect","expectedRegistrationRevision",1));
        assertEquals(200,ordinary.statusCode(),ordinary.body());
        assertEquals(0L,rows("rhv_device_connection_version WHERE renewed_at_ms IS NOT NULL"));

        var next=nextRun(previous.active(),"http-renewed-plan");
        var unproven=mutable(batch(next,"ordinary-reconnect-part",next.anchor(),next.anchor()+2_000));
        object(unproven.get("scope")).put("planId","http-renewed-plan");
        object(unproven.get("coverage")).put("expectedFirstSlotOrdinal",0);
        unproven.put("renewal",map("previousCaptureStreamId",previous.policy().get("captureStreamId"),
                "previousPlanId","http-plan","previousPlanStoppedAt",iso(stoppedAt)));
        clock.advanceTo(next.anchor()+2_200);
        var denied=post(next,BASE,unproven);
        assertEquals(403,denied.statusCode(),denied.body());
        assertEquals("outside_session",http.body(denied).get("reason"));
        assertEquals(0L,rows("rhv_study_interval_revision"));
    }

    private Run nextRun(CaptureClockHttpIntegrationTest.Active active,String id)throws Exception {
        var issued=http.post(active.client(),"/api/observations/capture-streams",http.issue(active,"renewal-stream"));
        assertEquals(200,issued.statusCode(),issued.body());
        String stream=(String)object(ObservationCaptureStreamWire.result(http.body(issued)).get("binding")).get("captureStreamId");
        var probe=http.probeRequest(active,stream,"renewal-probe");
        var challenged=http.post(active.client(),CaptureClockHttpIntegrationTest.PROBE,probe);
        var received=http.wall();double receivedMono=http.mono();
        assertEquals(200,challenged.statusCode(),challenged.body());
        var challenge=object(ObservationCaptureClockWire.probeResult(http.body(challenged)).get("challenge"));
        var attempt=new CaptureClockHttpIntegrationTest.ClockRun(active,stream,probe,challenge,received,receivedMono);
        return startPlan(attempt,"renewal-clock","renewal-policy",id,SHORT_WINDOW_END_MS);
    }


    @Test void validButFalseRecentClaimCannotUndoAcceptedBaseAndCorrectSnapshotCanRetry()throws Exception {
        var r=run();var prepared=prepare(r,MODEL);var b=batch(r,"claim",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);var good=envelope(r,b,List.of(b),prepared,"recent-good");var bad=mutable(good);var snapshot=object(bad.get("recentState"));snapshot.put("snapshotId","recent-bad-policy");snapshot.put("policyHash","c".repeat(64));
        var first=sync(r,bad,201);assertEquals("accepted",object(first.get("batch")).get("status"));assertEquals("policy_mismatch",object(first.get("recentState")).get("reason"));assertEquals(1,rows("rhv_study_interval_revision"));assertEquals(0,rows("rhv_study_recent"));
        var fakePolicy=new LinkedHashMap<>(object(object(prepared.get("policy")).get("recentAnalysisPolicy")));fakePolicy.put("qualityApproved",true);
        var claimed=StudyIntervalSyncWire.buildRecent(map("snapshotId","recent-false-result","scope",pick(object(b.get("scope")),"facilityId","studentId","deviceId"),"policyHash",prepared.get("policyHash")),List.of(map("batch",b,"contentHash",StudyIntervalWire.contentHash(b))),fakePolicy);
        var second=sync(r,map("schemaVersion",1,"batch",b,"recentState",claimed),200);assertEquals("duplicate",object(second.get("batch")).get("status"));assertEquals("claim_mismatch",object(second.get("recentState")).get("reason"));
        var fixed=sync(r,good,200);assertEquals("accepted",object(fixed.get("recentState")).get("status"));assertEquals(object(first.get("batch")).get("receipt"),object(fixed.get("batch")).get("receipt"));rawZero();
    }
    @Test void currentLoginCsrfStudentAndDeviceProofAreRequiredForPrepareAndSync()throws Exception {
        var r=run();var b=batch(r,"auth",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);var prepared=prepare(r,MODEL);var sent=envelope(r,b,List.of(b),prepared,"recent-auth");
        var anonymous=http.client();assertEquals(401,http.send(anonymous,"POST",SYNC,encode(sent),http.csrf(anonymous),"application/json").statusCode());assertEquals(403,http.send(r.active().client(),"POST",SYNC,encode(sent),null,"application/json").statusCode());
        for(String account:List.of("other","teacher"))assertEquals(403,http.post(http.login(account),PREPARE,request(r,MODEL)).statusCode());
        var wrong=mutable(b);object(wrong.get("scope")).put("studentId","other");assertEquals(403,post(r,BASE,wrong).statusCode());object(wrong.get("scope")).put("studentId","student");object(wrong.get("scope")).put("deviceId","wrong-device");assertEquals(403,post(r,BASE,wrong).statusCode());
        var origin=URI.create("http://127.0.0.1:"+port);for(var cookie:List.copyOf(r.active().client().cookies().getCookieStore().getCookies()))if(cookie.getName().equals("RHV_DEVICE_LOCAL"))r.active().client().cookies().getCookieStore().remove(origin,cookie);
        assertEquals(403,post(r,BASE,b).statusCode());assertEquals(0,rows("rhv_study_interval_revision"));rawZero();
    }
    @Test void unverifiedClockWrongPolicyAndUnsupportedModelClaimsCannotBecomeContributions()throws Exception {
        var r=run();var b=batch(r,"denied",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);
        var noClock=mutable(b);noClock.put("clock",map("clockSyncId",null,"clockUncertaintyMs",null));var denied=post(r,BASE,noClock);assertEquals(403,denied.statusCode(),denied.body());assertEquals("unverified_time",http.body(denied).get("reason"));
        var version=mutable(b);object(version.get("policy")).put("aggregationVersion","unknown-aggregate");denied=post(r,BASE,version);assertEquals(403,denied.statusCode());assertEquals("unsupported_policy",http.body(denied).get("reason"));
        var model=mutable(b);object(object(model.get("policy")).get("model")).put("modelId","unregistered-model");denied=post(r,BASE,model);assertEquals(403,denied.statusCode(),denied.body());assertEquals("unsupported_policy",http.body(denied).get("reason"));
        assertEquals(0,rows("rhv_study_interval_revision"));rawZero();
    }
    @Test void reloginReturnsOriginalReceiptsButMembershipRevocationCannotReplayThem()throws Exception {
        var r=run();var prepared=prepare(r,MODEL);var b=batch(r,"relogin",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);var sent=envelope(r,b,List.of(b),prepared,"recent-relogin");var first=sync(r,sent,201);
        var proof=r.active().client().cookies().getCookieStore().getCookies().stream().filter(c->c.getName().equals("RHV_DEVICE_LOCAL")).findFirst().orElseThrow();assertEquals(204,http.send(r.active().client(),"POST","/api/auth/logout",null,http.csrf(r.active().client()),null).statusCode());var client=http.login("student");client.cookies().getCookieStore().add(URI.create("http://127.0.0.1:"+port),proof);
        assertEquals(200,http.post(client,"/api/student-devices/"+r.active().device()+"/connect",map("facilityId","facility","studentId","student","requestId","reconnected","expectedRegistrationRevision",1)).statusCode());
        var replay=http.post(client,SYNC,sent);assertEquals(200,replay.statusCode(),replay.body());var duplicate=StudyIntervalSyncWire.result(http.body(replay));assertEquals(object(first.get("batch")).get("receipt"),object(duplicate.get("batch")).get("receipt"));assertEquals(object(first.get("recentState")).get("receipt"),object(duplicate.get("recentState")).get("receipt"));
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND membership_id='membership-student'",Timestamp.from(clock.instant().minusMillis(1)));assertEquals(403,http.post(client,SYNC,sent).statusCode());assertEquals(1,rows("rhv_study_interval_revision"));assertEquals(1,rows("rhv_study_recent"));rawZero();
    }
    @Test void virtualFifteenMinutesUsesActualPolicyGridAndStoresTwoPartsInsteadOfFortyFiveRows()throws Exception {
        var r=run();var prepared=prepare(r,MODEL);long end=r.anchor()+900000,edge=ms(period().get("start"))+((r.anchor()-ms(period().get("start")))/900000+1)*900000;var parts=new ArrayList<Map<String,Object>>();long left=r.anchor();
        for(int i=0;left<end;i++){long right=Math.min(edge,end);parts.add(batch(r,"fifteen-"+i,left,right));left=right;edge+=900000;}
        assertEquals(2,parts.size());clock.advanceTo(end+100);for(int i=0;i<parts.size()-1;i++){var accepted=post(r,BASE,parts.get(i));assertEquals(201,accepted.statusCode(),accepted.body());}
        var last=parts.getLast();var result=sync(r,envelope(r,last,parts,prepared,"recent-fifteen"),201);assertEquals("accepted",object(result.get("recentState")).get("status"));var available=prepare(r,MODEL);assertEquals(2,records(available.get("sources")).size());assertEquals(2,rows("rhv_study_interval_revision"));assertEquals(1,rows("rhv_study_recent"));long observed=parts.stream().mapToLong(p->countValue(object(object(p.get("summary")).get("counts")).get("capturesReceived"))).sum();assertEquals(45,observed);rawZero();
    }
    Map<String,Object> rawCapture(Run r,String id){return map("schemaVersion",1,"captureId",id,"captureSequence",0,"facilityId","facility","studentId","student","deviceId",r.active().device(),"sessionId",r.active().session(),"capturedAt",iso(r.anchor()),"captureStreamId",r.policy().get("captureStreamId"),"capturePurpose","study_analysis","samplingPolicyVersion",object(r.policy().get("capture")).get("version"),"analysisScheduleVersion",object(r.policy().get("capture")).get("analysisScheduleVersion"),"analysisSlotId",null,"analysisEligibility","eligible","clockSyncId",r.clock().get("clockSyncId"),"clockUncertaintyMs",r.uncertainty(),"targetScope","assigned_study_place","imageRef",null);}
    @Test void intervalThenRawCannotDoubleContributeInOneStream()throws Exception {
        var r=run();var b=batch(r,"mode",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);var accepted=post(r,BASE,b);assertEquals(201,accepted.statusCode(),accepted.body());var raw=http.post(r.active().client(),"/api/observations/captures",rawCapture(r,"blocked-raw"));assertEquals(409,raw.statusCode(),raw.body());assertEquals("identity_conflict",http.body(raw).get("reason"));assertEquals(1,rows("rhv_study_interval_revision"));rawZero();
    }
    @Test void rejectedRawSessionCannotSelectTheInputModeBeforeAValidInterval()throws Exception {
        var r=run();var b=batch(r,"after-rejected-raw",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);
        var wrong=mutable(rawCapture(r,"rejected-raw-session"));wrong.put("sessionId","wrong-session");
        var denied=http.post(r.active().client(),"/api/observations/captures",wrong);
        assertEquals(409,denied.statusCode(),denied.body());assertEquals("identity_conflict",http.body(denied).get("reason"));
        assertEquals(0,rows("rhv_study_input_mode"));rawZero();
        var accepted=post(r,BASE,b);assertEquals(201,accepted.statusCode(),accepted.body());
        assertEquals("interval-v1",jdbc.queryForObject("SELECT input_mode FROM rhv_study_input_mode",String.class));
        assertEquals(1,rows("rhv_study_interval_revision"));rawZero();
    }
    @Test void rawContentConflictCannotLeaveANewModeOrChangeTheOriginalCapture()throws Exception {
        var r=run();clock.advanceTo(r.anchor()+2500);
        var original=mutable(rawCapture(r,"old-unbound-capture"));
        original.put("sessionId",null);original.put("captureStreamId","unknown-old-stream");
        original.put("clockSyncId",null);original.put("clockUncertaintyMs",null);
        var stored=http.post(r.active().client(),"/api/observations/captures",original);
        assertEquals(201,stored.statusCode(),stored.body());assertEquals(0,rows("rhv_study_input_mode"));
        var conflict=http.post(r.active().client(),"/api/observations/captures",rawCapture(r,"old-unbound-capture"));
        assertEquals(409,conflict.statusCode(),conflict.body());assertEquals("content_conflict",http.body(conflict).get("reason"));
        assertEquals(0,rows("rhv_study_input_mode"));assertEquals(1,rows("rhv_capture"));
        assertEquals(1,rows("rhv_capture_assessment_audit"));
        var duplicate=http.post(r.active().client(),"/api/observations/captures",original);
        assertEquals(200,duplicate.statusCode(),duplicate.body());assertEquals(http.body(stored).get("record"),http.body(duplicate).get("record"));
        assertEquals(0,rows("rhv_study_input_mode"));
        var accepted=post(r,BASE,batch(r,"after-raw-content-conflict",r.anchor(),r.anchor()+2000));
        assertEquals(201,accepted.statusCode(),accepted.body());
        assertEquals("interval-v1",jdbc.queryForObject("SELECT input_mode FROM rhv_study_input_mode",String.class));
        assertEquals(1,rows("rhv_capture"));assertEquals(1,rows("rhv_capture_assessment_audit"));
    }
    @Test void auditFailureRollsBackBothTheNewRawModeAndCapture()throws Exception {
        var r=run();clock.advanceTo(r.anchor()+2500);
        jdbc.execute("CREATE TRIGGER reject_fixture_capture_audit BEFORE INSERT ON rhv_capture_assessment_audit FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture_audit_failure'");
        try{
            var failed=http.post(r.active().client(),"/api/observations/captures",rawCapture(r,"failed-raw-audit"));
            assertEquals(503,failed.statusCode(),failed.body());
        }finally{jdbc.execute("DROP TRIGGER reject_fixture_capture_audit");}
        assertEquals(0,rows("rhv_study_input_mode"));rawZero();
        var accepted=post(r,BASE,batch(r,"after-raw-audit-failure",r.anchor(),r.anchor()+2000));
        assertEquals(201,accepted.statusCode(),accepted.body());rawZero();
    }
    @Test void rejectedRawCaptureKeepsTheExistingForeignPendingQuarantineTransition()throws Exception {
        var r=run();clock.advanceTo(r.anchor()+2500);var other=http.login("other");
        var registration=http.post(other,"/api/student-devices/register",map("facilityId","facility","studentId","other","requestId","pending-other-device"));
        assertEquals(201,registration.statusCode(),registration.body());String device=(String)http.body(registration).get("deviceId");
        var connected=http.post(other,"/api/student-devices/"+device+"/connect",map("facilityId","facility","studentId","other","requestId","pending-other-connect","expectedRegistrationRevision",1));
        assertEquals(200,connected.statusCode(),connected.body());
        var observation=map("scope",map("facilityId","facility","studentId","other","deviceId",device),"submission",map(
                "schemaVersion",1,"observationId","foreign-pending","captureId","pending-scope-capture","analysisRevision",1,"analyzedAt",iso(clock.instant().toEpochMilli()),
                "model",MODEL,"inferenceStatus","success","factors",map("person_visible","yes","phone_interaction","no","head_down","yes","reading_or_writing","yes","desk_resting","no"),"failureReason",null,"focus",null));
        var pending=http.post(other,"/api/observations/analyses",observation);
        assertEquals(201,pending.statusCode(),pending.body());assertEquals("pending_capture",object(http.body(pending).get("record")).get("captureLink"));
        long watermark=jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class);
        String originalAudit=jdbc.queryForObject("SELECT record_json FROM rhv_observation_assessment_audit WHERE observation_id='foreign-pending'",String.class);
        var denied=http.post(r.active().client(),"/api/observations/captures",rawCapture(r,"pending-scope-capture"));
        assertEquals(409,denied.statusCode(),denied.body());assertEquals("identity_conflict",http.body(denied).get("reason"));
        assertEquals("scope_conflict",jdbc.queryForObject("SELECT capture_link FROM rhv_observation_state WHERE observation_id='foreign-pending' ORDER BY commit_revision DESC,transition_order DESC LIMIT 1",String.class));
        assertEquals(watermark+1,jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class));
        assertEquals(originalAudit,jdbc.queryForObject("SELECT record_json FROM rhv_observation_assessment_audit WHERE observation_id='foreign-pending'",String.class));
        assertEquals(0,rows("rhv_study_input_mode"));assertEquals(0,rows("rhv_capture"));
        assertEquals(1,rows("rhv_observation"));assertEquals(1,rows("rhv_observation_assessment_audit"));
        var accepted=post(r,BASE,batch(r,"after-pending-quarantine",r.anchor(),r.anchor()+2000));
        assertEquals(201,accepted.statusCode(),accepted.body());assertEquals(1,rows("rhv_study_interval_revision"));
    }
    @Test void rawFirstStreamCannotBecomeCompactAndPrepareModelUnavailableStaysExplicit()throws Exception {
        var r=run();var b=batch(r,"raw-first",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);var missing=prepare(r,null);assertEquals("unverified",object(missing.get("policy")).get("modelCompatibility"));assertNull(object(missing.get("policy")).get("model"));
        var original=rawCapture(r,"original-raw");var raw=http.post(r.active().client(),"/api/observations/captures",original);assertEquals(201,raw.statusCode(),raw.body());
        long claimedAt=jdbc.queryForObject("SELECT claimed_at_ms FROM rhv_study_input_mode",Long.class);
        var wrong=mutable(rawCapture(r,"rejected-after-raw"));wrong.put("sessionId","wrong-session");
        assertEquals(409,http.post(r.active().client(),"/api/observations/captures",wrong).statusCode());
        var duplicate=http.post(r.active().client(),"/api/observations/captures",original);assertEquals(200,duplicate.statusCode(),duplicate.body());
        assertEquals(http.body(raw).get("record"),http.body(duplicate).get("record"));
        assertEquals(claimedAt,jdbc.queryForObject("SELECT claimed_at_ms FROM rhv_study_input_mode",Long.class));
        assertEquals("raw-observations-v1",jdbc.queryForObject("SELECT input_mode FROM rhv_study_input_mode",String.class));
        var denied=post(r,BASE,b);assertEquals(409,denied.statusCode(),denied.body());assertEquals("input_mode_conflict",http.body(denied).get("reason"));assertEquals(0,rows("rhv_study_interval_revision"));assertEquals(1,rows("rhv_capture"));assertEquals(0,rows("rhv_observation"));
    }
    @Test void prepareCanResumeConfirmedStudentHistoryOnAnotherAuthorizedDevice()throws Exception {
        var r=run();var b=batch(r,"prior-device",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);assertEquals(201,post(r,BASE,b).statusCode());
        var client=http.login("student");var registration=http.post(client,"/api/student-devices/register",map("facilityId","facility","studentId","student","requestId","resume-device"));assertTrue(registration.statusCode()==200||registration.statusCode()==201,registration.body());String device=(String)http.body(registration).get("deviceId");assertNotEquals(r.active().device(),device);
        var connection=http.post(client,"/api/student-devices/"+device+"/connect",map("facilityId","facility","studentId","student","requestId","resume-connect","expectedRegistrationRevision",1));assertEquals(200,connection.statusCode(),connection.body());
        var response=http.post(client,PREPARE,map("schemaVersion",1,"facilityId","facility","studentId","student","deviceId",device,"model",MODEL));assertEquals(200,response.statusCode(),response.body());var resumed=StudyIntervalSyncWire.prepareResult(http.body(response));assertEquals(device,object(object(resumed.get("policy")).get("scope")).get("deviceId"));var prior=records(resumed.get("sources"));assertEquals(1,prior.size());assertEquals(r.active().device(),object(object(prior.getFirst().get("batch")).get("scope")).get("deviceId"));rawZero();
    }

    @Test void disablingOnlyNewIntakeRetainsPersistedModeGuardThroughASecondRealApplication()throws Exception {
        var r=run();var b=batch(r,"rollback",r.anchor(),r.anchor()+2000);clock.advanceTo(r.anchor()+2500);var accepted=post(r,BASE,b);assertEquals(201,accepted.statusCode(),accepted.body());assertEquals(1,rows("rhv_study_interval_revision"));rawZero();
        var settings=new LinkedHashMap<String,String>();for(String value:StudyIntervalHttpMysqlTest.class.getAnnotation(SpringBootTest.class).properties()){int split=value.indexOf('=');settings.put(value.substring(0,split),value.substring(split+1));}
        settings.put("server.port","0");settings.put("rhv.study-intervals.enabled","false");settings.put("spring.datasource.url",MYSQL.getJdbcUrl());settings.put("spring.datasource.username",MYSQL.getUsername());settings.put("spring.datasource.password",MYSQL.getPassword());
        settings.put("rhv.observation-intake.model-registry-json",encode(map("schemaVersion",1,"registryVersion","http-model-registry-v1","entries",List.of(map("model",MODEL,"compatibility","compatible")))));
        String[] args=settings.entrySet().stream().map(e->"--"+e.getKey()+"="+e.getValue()).toArray(String[]::new);
        try(var restarted=new SpringApplicationBuilder(ServiceApplication.class,Clocks.class).run(args)){
            assertSame(clock,restarted.getBean(OffsetClock.class));var bridge=new CaptureClockHttpIntegrationTest();bridge.port=Integer.parseInt(restarted.getEnvironment().getRequiredProperty("local.server.port"));assertNotEquals(port,bridge.port);
            // Same real persisted session, original device proof and ownership. No test bypass or direct mode insertion.
            assertTrue(restarted.getBeansOfType(StudyIntervalController.class).isEmpty());assertTrue(restarted.getBeansOfType(StudyIntervalService.class).isEmpty());assertNotNull(restarted.getBean(StudyInputModeGuard.class));
            var sameSession=bridge.send(r.active().client(),"GET","/api/auth/session",null,null,null);assertEquals(200,sameSession.statusCode(),sameSession.body());
            var noApi=bridge.post(r.active().client(),BASE,b);assertEquals(403,noApi.statusCode(),noApi.body());
            var denied=bridge.post(r.active().client(),"/api/observations/captures",rawCapture(r,"rollback-blocked-raw"));assertEquals(409,denied.statusCode(),denied.body());assertEquals("identity_conflict",bridge.body(denied).get("reason"));
            assertEquals(1,rows("rhv_study_interval_revision"));assertEquals("interval-v1",jdbc.queryForObject("SELECT input_mode FROM rhv_study_input_mode",String.class));rawZero();
        }
    }

    @Test void samePlanOrdinalCannotBeAcceptedTwiceAcrossAdjacentActualWindows()throws Exception {
        var r=run();
        // The physical capture instants differ while both are legitimate late observations of scheduled slot0.
        var a=mutable(batch(r,"slot-a",r.anchor(),r.anchor()+150));object(((List<?>)a.get("runs")).getFirst()).put("firstAt",iso(r.anchor()+100));a=StudyIntervalWire.batch(a);
        var b=mutable(a);b.put("batchId","batch-slot-b");b.put("intervalId","interval-slot-b");b.put("window",map("start",iso(r.anchor()+150),"end",iso(r.anchor()+250)));var run=object(((List<?>)b.get("runs")).getFirst());run.put("firstAt",iso(r.anchor()+200));run.put("historyOriginKnown",false);
        b.put("coverage",map("expectedObservations",0,"expectedCapturedObservations",0,"coveredPresenceObservations",0));var summary=object(b.get("summary"));summary.put("captureCoverage",ratio(0,0));summary.put("presenceCoverage",ratio(0,0));b=StudyIntervalWire.batch(b);
        assertEquals(0L,countValue(object(records(a.get("runs")).getFirst()).get("firstSlotOrdinal")));assertEquals(0L,countValue(object(records(b.get("runs")).getFirst()).get("firstSlotOrdinal")));clock.advanceTo(r.anchor()+1000);
        var accepted=post(r,BASE,a);assertEquals(201,accepted.statusCode(),accepted.body());var original=StudyIntervalWire.result(http.body(accepted));var denied=post(r,BASE,b);assertEquals(409,denied.statusCode(),denied.body());assertEquals("overlapping_interval",http.body(denied).get("reason"));
        var retry=post(r,BASE,a);assertEquals(200,retry.statusCode(),retry.body());assertEquals(original.get("receipt"),StudyIntervalWire.result(http.body(retry)).get("receipt"));assertEquals(1,rows("rhv_study_interval_revision"));assertEquals(1,rows("rhv_study_interval_root"));var latest=records(prepare(r,MODEL).get("sources"));assertEquals(1,latest.size());assertEquals(a.get("batchId"),object(latest.getFirst().get("batch")).get("batchId"));rawZero();
    }
    @Test void firstOldSnapshotAfterNewerBaseIsAcknowledgedWithoutBecomingAFreshCurrentCache()throws Exception {
        var r=run();var prepared=prepare(r,MODEL);long left=ms(period().get("start"))+((r.anchor()-ms(period().get("start")))/900000+1)*900000;
        var a=batch(r,"old-first",left,left+900000);var b=batch(r,"new-base",left+900000,left+1800000);clock.advanceTo(left+900000+100);var first=post(r,BASE,a);assertEquals(201,first.statusCode(),first.body());var original=StudyIntervalWire.result(http.body(first));assertEquals(0,rows("rhv_study_recent"));
        clock.advanceTo(left+1800000+100);var newer=post(r,BASE,b);assertEquals(201,newer.statusCode(),newer.body());assertEquals(0,rows("rhv_study_recent"));
        var late=sync(r,envelope(r,a,List.of(a),prepared,"first-old-recent"),200);assertEquals("duplicate",object(late.get("batch")).get("status"));assertEquals(original.get("receipt"),object(late.get("batch")).get("receipt"));assertEquals("accepted",object(late.get("recentState")).get("status"));
        // Read-only physical storage inspection after real HTTP intake. This is not a public student/report read API.
        var projection=jdbc.queryForList("SELECT * FROM rhv_study_recent WHERE facility_id=? AND student_id=? AND service_date=? AND current_payload=1","facility","student",DATE.toString());assertTrue(projection.size()<=1);
        if(!projection.isEmpty()){
            var row=projection.getFirst();assertEquals(Boolean.TRUE,jdbc.queryForObject("SELECT stale FROM rhv_study_recent WHERE facility_id=? AND student_id=? AND service_date=? AND current_payload=1",Boolean.class,"facility","student",DATE.toString()));
            var payload=StudyIntervalPayload.unpack(assertInstanceOf(byte[].class,row.get("packed_payload")),Math.toIntExact(countValue(row.get("canonical_bytes"))),StudyIntervalSyncWire.MAX_BYTES,(String)row.get("content_hash"));var snapshot=StudyIntervalSyncWire.recent(payload);assertEquals("first-old-recent",snapshot.get("snapshotId"));assertEquals(object(a.get("window")).get("end"),snapshot.get("asOf"));
        }
        assertEquals(1,rows("rhv_study_recent"));assertEquals(ms(object(b.get("window")).get("end")),jdbc.queryForObject("SELECT MAX(window_end_ms) FROM rhv_study_interval_root WHERE facility_id=? AND student_id=? AND service_date=?",Long.class,"facility","student",DATE.toString()));
        var latest=records(prepare(r,MODEL).get("sources"));assertEquals(2,latest.size());assertTrue(latest.stream().anyMatch(x->Objects.equals(object(x.get("batch")).get("batchId"),b.get("batchId"))));assertEquals(2,rows("rhv_study_interval_revision"));rawZero();
    }

    @Test void missingEarlierSourceAndPendingRevisionCanRecoverTheSameFrozenRecentEnvelope()throws Exception {
        var r=run();var prepared=prepare(r,MODEL);
        long left=ms(period().get("start"))+((r.anchor()-ms(period().get("start")))/900000+1)*900000;
        var a=batch(r,"dependency-a",left,left+900000);
        var b=batch(r,"dependency-b",left+900000,left+1800000);
        clock.advanceTo(left+1800000+100);
        var sent=envelope(r,b,List.of(a,b),prepared,"recent-dependency");

        var first=sync(r,sent,201);
        var original=object(first.get("batch")).get("receipt");
        assertEquals("accepted",object(first.get("batch")).get("status"));
        assertEquals(map("status","deferred","reason","sources_unavailable"),first.get("recentState"));
        var waiting=sync(r,sent,200);
        assertEquals(original,object(waiting.get("batch")).get("receipt"));
        assertEquals(first.get("recentState"),waiting.get("recentState"));
        assertEquals(1,rows("rhv_study_interval_revision"));assertEquals(0,rows("rhv_study_recent"));

        // A missing source must not hide a contradictory reference to an already committed source.
        var forged=mutable(sent);var forgedSnapshot=object(forged.get("recentState"));
        forgedSnapshot.put("snapshotId","recent-dependency-forged");
        records(forgedSnapshot.get("sourceRefs")).stream().filter(v->Objects.equals(v.get("intervalId"),b.get("intervalId"))).findFirst().orElseThrow().put("contentHash","c".repeat(64));
        var rejected=sync(r,forged,200);
        assertEquals(map("status","rejected","reason","source_conflict"),rejected.get("recentState"));
        assertEquals(original,object(rejected.get("batch")).get("receipt"));
        assertEquals(0,rows("rhv_study_recent"));

        assertEquals(201,post(r,BASE,a).statusCode());
        var recovered=sync(r,sent,200);
        assertEquals("accepted",object(recovered.get("recentState")).get("status"));
        assertEquals(original,object(recovered.get("batch")).get("receipt"));
        var replay=sync(r,sent,200);
        assertEquals("duplicate",object(replay.get("recentState")).get("status"));
        assertEquals(object(recovered.get("recentState")).get("receipt"),object(replay.get("recentState")).get("receipt"));

        var next=mutable(a);next.put("batchId","batch-dependency-a-r2");next.put("revision",2);
        next.put("previousRevisionHash",StudyIntervalWire.contentHash(a));next=StudyIntervalWire.batch(next);
        var revisionEnvelope=envelope(r,b,List.of(next,b),prepared,"recent-dependency-revision");
        var pending=sync(r,revisionEnvelope,200);
        assertEquals(map("status","deferred","reason","sources_unavailable"),pending.get("recentState"));
        assertEquals(original,object(pending.get("batch")).get("receipt"));
        assertEquals(201,post(r,BASE,next).statusCode());
        var revised=sync(r,revisionEnvelope,200);
        assertEquals("accepted",object(revised.get("recentState")).get("status"));
        assertEquals(original,object(revised.get("batch")).get("receipt"));

        var omitted=sync(r,envelope(r,b,List.of(b),prepared,"recent-dependency-omitted"),200);
        assertEquals(map("status","rejected","reason","source_conflict"),omitted.get("recentState"));
        assertEquals(3,rows("rhv_study_interval_revision"));assertEquals(2,rows("rhv_study_recent"));rawZero();
    }

    @Test void originalStartSlotProofIsAcceptedButForgedFirstOrdinalNeverStoresAContribution()throws Exception {
        var r=run();var prepared=prepare(r,MODEL);var b=mutable(batch(r,"proof-ok",r.anchor(),r.anchor()+1000));object(b.get("coverage")).put("expectedFirstSlotOrdinal",0);b=StudyIntervalWire.batch(b);clock.advanceTo(r.anchor()+2500);
        var first=sync(r,envelope(r,b,List.of(b),prepared,"recent-proof-ok"),201);assertEquals("accepted",object(first.get("batch")).get("status"));assertEquals("accepted",object(first.get("recentState")).get("status"));
        var original=object(first.get("batch")).get("receipt");assertEquals(StudyIntervalWire.contentHash(b),object(original).get("contentHash"));
        var wrong=mutable(batch(r,"proof-wrong",r.anchor()+1000,r.anchor()+2000));object(wrong.get("coverage")).put("expectedFirstSlotOrdinal",2);wrong=StudyIntervalWire.batch(wrong);
        var denied=post(r,BASE,wrong);assertEquals(403,denied.statusCode(),denied.body());assertEquals("unsupported_policy",http.body(denied).get("reason"));
        var duplicate=post(r,BASE,b);assertEquals(200,duplicate.statusCode(),duplicate.body());assertEquals(original,StudyIntervalWire.result(http.body(duplicate)).get("receipt"));
        var oldShape=mutable(b);object(oldShape.get("coverage")).remove("expectedFirstSlotOrdinal");assertEquals(409,post(r,BASE,oldShape).statusCode());
        assertEquals(1,rows("rhv_study_interval_revision"));assertEquals(1,rows("rhv_study_recent"));assertEquals(0L,countValue(object(object(records(prepare(r,MODEL).get("sources")).getFirst().get("batch")).get("coverage")).get("expectedFirstSlotOrdinal")));rawZero();
    }
}

/** No server or sleep: deterministic requested-window regression against the genuine wire codec. */
class StudyIntervalFixtureWindowTest {
    static StudyIntervalHttpMysqlTest.Run run(long anchor){return new StudyIntervalHttpMysqlTest.Run(
            new CaptureClockHttpIntegrationTest.Active(null,"device","session"),
            map("studentId","student","captureStreamId","stream","policyReceiptId","policy","capture",map("cadenceMs",20000,"version","sampling-v1","analysisScheduleVersion","schedule-v1")),
            map("clockSyncId","clock"),anchor,0);}
    @Test void rawFirstTwoSecondPayloadAtKnownQuarterEndMustBeBuildable(){
        long start=ms(StudyIntervalHttpMysqlTest.period().get("start")),candidate=start+900000-1000;
        long anchor=StudyIntervalHttpMysqlTest.shortWindowAnchor(start,candidate,start+7200000);
        assertDoesNotThrow(()->new StudyIntervalHttpMysqlTest().batch(run(anchor),"raw-first",anchor,anchor+2000));
    }
    @Test void shortRequestedWindowsBeforeAtAndAfterQuarterStayWholeInOneBucket(){
        long start=ms(StudyIntervalHttpMysqlTest.period().get("start")),edge=start+900000;
        for(long candidate:new long[]{edge-22001,edge-22000,edge-21999,edge-2000,edge-1999,edge-1000,edge-1,edge,edge+1}){
            long anchor=StudyIntervalHttpMysqlTest.shortWindowAnchor(start,candidate,start+7200000);
            assertTrue(anchor>=candidate);assertTrue(anchor-candidate<=22001,"must not jump a whole quarter");
            var fixture=new StudyIntervalHttpMysqlTest();var r=run(anchor);
            for(long[] offsets:new long[][]{{0,2000},{0,4000},{20000,22000}}){long left=anchor+offsets[0],right=anchor+offsets[1];
                var body=assertDoesNotThrow(()->fixture.batch(r,"edge-"+(candidate-start)+"-"+offsets[1],left,right),"candidate="+(candidate-start)+",window="+Arrays.toString(offsets));
                assertEquals(map("start",iso(left),"end",iso(right)),body.get("window"),"requested windows must never be clipped");}
        }
    }
    @Test void safeInteriorAndExactFitDoNotMoveButAnExactEdgeKeepsTwoExplicitFifteenMinuteParts(){
        long start=ms(StudyIntervalHttpMysqlTest.period().get("start")),edge=start+900000;
        assertEquals(start+1000,StudyIntervalHttpMysqlTest.shortWindowAnchor(start,start+1000,start+7200000));
        assertEquals(edge-22000,StudyIntervalHttpMysqlTest.shortWindowAnchor(start,edge-22000,start+7200000));
        long anchor=StudyIntervalHttpMysqlTest.shortWindowAnchor(start,edge,start+7200000);assertEquals(edge+1,anchor);
        long next=start+((anchor-start)/900000+1)*900000,end=anchor+900000;assertTrue(next<end);
        var fixture=new StudyIntervalHttpMysqlTest();var r=run(anchor);
        var first=fixture.batch(r,"quarter-a",anchor,next);var second=fixture.batch(r,"quarter-b",next,end);
        assertEquals(map("start",iso(anchor),"end",iso(next)),first.get("window"));assertEquals(map("start",iso(next),"end",iso(end)),second.get("window"));
        assertEquals(45L,countValue(object(object(first.get("summary")).get("counts")).get("capturesReceived"))+countValue(object(object(second.get("summary")).get("counts")).get("capturesReceived")));
    }
    @Test void insufficientPolicyClockOrOperatingPeriodCannotInventAnOutOfValidityStart(){
        long start=ms(StudyIntervalHttpMysqlTest.period().get("start"));
        assertThrows(AssertionError.class,()->StudyIntervalHttpMysqlTest.shortWindowAnchor(start,start-1,start+7200000));
        assertThrows(AssertionError.class,()->StudyIntervalHttpMysqlTest.shortWindowAnchor(start,start+899999,start+900001));
    }
    @Test void explicitEightySecondEvidenceWindowsBeforeAtAndAfterQuarterStayWhole(){
        long start=ms(StudyIntervalHttpMysqlTest.period().get("start")),edge=start+900000;
        for(long candidate:new long[]{edge-80001,edge-80000,edge-79999,edge-40000,edge-1,edge,edge+1}){
            long anchor=StudyIntervalHttpMysqlTest.shortWindowAnchor(start,candidate,start+7200000,80000);
            assertTrue(anchor>=candidate&&anchor-candidate<=80001);var body=new StudyIntervalHttpMysqlTest().batch(run(anchor),"eighty",anchor,anchor+80000);
            assertEquals(map("start",iso(anchor),"end",iso(anchor+80000)),body.get("window"));assertTrue((anchor-start)/900000==(anchor+80000-1-start)/900000);
        }
        for(long span:new long[]{0,-1,900000})assertThrows(AssertionError.class,()->StudyIntervalHttpMysqlTest.shortWindowAnchor(start,start+1000,start+7200000,span));
    }

}
