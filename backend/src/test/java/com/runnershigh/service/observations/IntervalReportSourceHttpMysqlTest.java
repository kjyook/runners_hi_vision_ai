package com.runnershigh.service.observations;

import com.runnershigh.service.reports.*;
import com.runnershigh.service.reports.bounded.*;
import com.runnershigh.service.roster.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.concurrent.atomic.AtomicReference;
import static com.runnershigh.service.reports.bounded.BoundedReportPorts.*;
import com.runnershigh.service.intervals.StudyIntervalAggregation;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.shared.ServiceTime;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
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
@org.springframework.test.annotation.DirtiesContext(classMode=org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@Import(IntervalReportSourceHttpMysqlTest.Clocks.class)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.flyway.target=44",
    "spring.datasource.hikari.maximum-pool-size=5","server.servlet.session.timeout=72h","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=5",
    "rhv.devices.connection-lease=24h","rhv.capture-streams.binding-ttl=24h","rhv.capture-clock.profile-validity=24h",
    "rhv.capture-clock.max-round-trip-ms=10000","rhv.capture-clock.max-commit-delay-ms=10000","rhv.capture-clock.max-uncertainty-ms=10000",
    "rhv.observation-intake.max-uncertainty-ms=20000","rhv.observation-intake.frame-timing-budget-ms=10",
    "rhv.capture-plan-policies.enabled=true","rhv.capture-plan-policies.max-json-bytes=4096","rhv.capture-plan-policies.max-concurrent-requests=8",
    "rhv.capture-plan-policies.request-timeout=5s","rhv.capture-plan-policies.max-policies=100","rhv.capture-plan-policies.max-requests=100",
    "rhv.capture-plan-events.enabled=true","rhv.capture-plan-events.max-records=200","rhv.capture-plan-events.max-report-rows=200",
    "rhv.study-intervals.enabled=true","rhv.study-intervals.max-json-bytes=1048576","rhv.study-intervals.max-concurrent-requests=8","rhv.study-intervals.request-timeout=5s",
    "rhv.study-intervals.max-intervals-per-day=500","rhv.study-intervals.max-revisions-per-interval=10","rhv.study-intervals.max-stored-bytes-per-day=8000000",
    "rhv.study-intervals.max-read-rows=500","rhv.study-intervals.max-read-bytes=8000000","rhv.study-intervals.max-recent-receipts-per-day=500"
})
class IntervalReportSourceHttpMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
        .withDatabaseName("interval_report_source_http").withUsername("test").withPassword("fixture-only").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static final ZoneOffset KST=ZoneOffset.ofHours(9);
    static final LocalDate DATE=LocalDate.now(ZoneOffset.UTC).plusDays(1);
    static final Instant INITIAL=DATE.atTime(12,5).toInstant(KST);
    static final OffsetClock SHARED_CLOCK=new OffsetClock();
    static final Map<String,Object> MODEL=map("modelId","http-behavior-a","modelArtifactSha256","a".repeat(64),"preprocessVersion","http-preprocess-v1","decisionPolicyHash","b".repeat(64));
    static final String BASE="/api/study-intervals",SYNC=BASE+"/sync",PREPARE=BASE+"/prepare";
    @DynamicPropertySource static void settings(DynamicPropertyRegistry registry){ jdbcSettings(registry,MYSQL); }

    static void jdbcSettings(DynamicPropertyRegistry registry, MySQLContainer mysql){
        registry.add("spring.datasource.url",mysql::getJdbcUrl);
        registry.add("spring.datasource.username",mysql::getUsername);
        registry.add("spring.datasource.password",mysql::getPassword);
        registry.add("rhv.study-intervals.policy-registry-json",()->encode(registry()));
        registry.add("rhv.observation-intake.model-registry-json",()->encode(map("schemaVersion",1,"registryVersion","http-model-registry-v1",
                "entries",List.of(map("model",MODEL,"compatibility","compatible")))));
    }
    static Map<String,Object> period(){return map("facilityId","facility","serviceDate",DATE.toString(),"start",iso(DATE.atStartOfDay().toInstant(KST).toEpochMilli()),"end",iso(DATE.atTime(22,0).toInstant(KST).toEpochMilli()),"timezone","Asia/Seoul","dayPolicyVersion","http-day-v1");}
    static Map<String,Object> quality(){return map("minPresenceObservations",1,"minReceivedCoverage",0.5,"minPresenceCoverage",0.5,"minDistinctPeriods",1);}
    static Map<String,Object> registry(){var p=period();var schedule=map("period",p,"firstDataCutoff",p.get("end"),"supplementDataCutoff",iso(ms(p.get("end"))+14400000));
        var aggregate=map("version","http-aggregate-v1","scope","day","mode","research","modelQuality","unverified","qualityEvidenceRef",null,"periodMinutes",30,"maxExpectedSlots",10000,"quality",quality(),"focus",null,"attention",null);
        var recent=map("quality",quality(),"qualityApproved",false,"attention",null,"absence",null);
        return map("schemaVersion",1,"version","http-interval-registry-v1","entries",List.of(map("schedule",schedule,"aggregationPolicy",aggregate,"evidencePolicy",null,"recentAnalysisPolicy",recent)));}
    @TestConfiguration(proxyBeanMethods=false) static class Clocks {@Bean @Primary OffsetClock intervalHttpClock(){return SHARED_CLOCK;}}
    static final class OffsetClock extends Clock {volatile long offset;volatile Long fixed;
        void reset(){fixed=null;offset=INITIAL.toEpochMilli()-System.currentTimeMillis();}
        void advanceTo(long value){offset+=Math.max(0,value-instant().toEpochMilli());}
        public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return fixed==null?Instant.now().plusMillis(offset):Instant.ofEpochMilli(fixed);}}
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;@Autowired PasswordEncoder encoder;@Autowired OffsetClock clock;
    CaptureClockHttpIntegrationTest http;
    String selectedStudent="student";
    @Autowired PlatformTransactionManager transactions;
    @Autowired(required=false) MysqlObservationRepository observations;
    @Autowired MysqlStudyIntervalRepository intervals;
    @Autowired MysqlCapturePlanEventRepository plans;
    @Autowired StudyIntervalPolicyRegistry intervalPolicies;
    static final String REPORT="/api/reports/facility/"+DATE;
    static final long FIRST=ms(period().get("end")),SECOND=FIRST+14400000;
    ReportInputConfiguration config(){var e=records(registry().get("entries")).getFirst();return new ReportInputConfiguration(e.get("schedule"),e.get("aggregationPolicy"),e.get("evidencePolicy"));}
    ReportJobTransactions jobs(){return new ReportJobTransactions(jdbc,transactions,clock,()->new ReportJobRegistry("source-jobs-v1",List.of(map("jobId","source-report-job","facilityId","facility","serviceDate",DATE.toString(),"policyHash",config().policyHash(),"validFrom",iso(INITIAL.toEpochMilli()-3600000),"validUntil",iso(SECOND+3600000)))));}
    void anchor(){jobs().execute("facility",DATE.toString(),c->{new MysqlRosterHistoryRepository(jdbc).anchorForJob(c);return null;});}
    Map<String,Object> limits(){return map("pageSize",2,"maxMembers",10,"payloadBytes",1000000,"maxMemberAttempts",2,"maxJobAttempts",5,"leaseMs",60000,"maxPagesPerTurn",30,"rosterHistoryRows",20,"rosterEntryBytes",100000,"rosterTotalBytes",2000000,"directoryRows",100,"maxCaptureBindings",100,"maxSessionIds",100,"maxJdbcRows",1000);}
    IntervalReportDevelopmentJob developmentJob(){return developmentJob(iso(INITIAL.toEpochMilli()-3600000));}
    IntervalReportDevelopmentJob developmentJob(String catalogFrom){var e=records(registry().get("entries")).getFirst();return new IntervalReportDevelopmentJob(jdbc,transactions,observations,intervals,plans,intervalPolicies,clock,encode(map("schemaVersion",1,"version","source-jobs-v1","limits",limits(),"entries",List.of(map("jobId","source-report-job","validFrom",iso(INITIAL.toEpochMilli()-3600000),"validUntil",iso(SECOND+3600000),"schedule",e.get("schedule"),"aggregationPolicy",e.get("aggregationPolicy"),"evidencePolicy",null,"sessionCatalogCompleteFrom",catalogFrom)))),Duration.ofSeconds(1));}
    MysqlBoundedReportSources sources(){return new MysqlBoundedReportSources(jdbc,observations,intervals,new MysqlBoundedRosterHistory(jdbc,new MysqlBoundedRosterHistory.Limits(20,100000,2000000,100)),plans,new MysqlObservationRepository.BatchLimits(100,100,1000),iso(INITIAL.toEpochMilli()-3600000));}
    MysqlBoundedReportStore store(){return new MysqlBoundedReportStore(jdbc,jobs(),sources(),new Limits(2,10,1000000,2,5,60000));}
    Request request(String slot){return new Request("source-report-job",config(),slot);}
    Map<String,Object> publish(){var result=developmentJob().runDue().getFirst();assertEquals("published",result.get("status"),result.toString()+diagnostic());return result;}
    String diagnostic(){return jdbc.queryForList("SELECT student_id,member_state,error_code FROM rhv_report_publication_member").toString();}

    @BeforeEach void seed(){ seed(true); }

    void seed(boolean legacy){
        clock.reset();selectedStudent="student";
        for(String table:List.of("rhv_report_confirmation","rhv_report_slot","rhv_report_publication_member","rhv_report_publication_job",
                "rhv_report_student_detail","rhv_report_student","rhv_report_bundle","rhv_report_day"))jdbc.update("DELETE FROM "+table);
        for(String table:List.of("rhv_study_recent","rhv_study_interval_revision","rhv_study_interval_root",
                "rhv_study_sync_control WHERE student_id<>''","rhv_capture_plan_event","rhv_capture_plan_policy_request"))jdbc.update("DELETE FROM "+table);
        if(legacy){
            for(String table:List.of("rhv_study_input_mode","rhv_observation_assessment_audit","rhv_capture_assessment_audit",
                    "rhv_observation_alias","rhv_observation_state","rhv_observation","rhv_observation_key","rhv_capture","rhv_intake_event_commit"))
                jdbc.update("DELETE FROM "+table);
            jdbc.update("UPDATE rhv_intake_revision SET revision=0 WHERE singleton=1");
        }
        http=new CaptureClockHttpIntegrationTest(){
            @Override Active active()throws Exception {var client=login(selectedStudent);var registration=post(client,"/api/student-devices/register",map("facilityId","facility","studentId",selectedStudent,"requestId",UUID.randomUUID().toString()));assertEquals(201,registration.statusCode(),registration.body());String device=(String)body(registration).get("deviceId");assertEquals(200,post(client,"/api/student-devices/"+device+"/connect",map("facilityId","facility","studentId",selectedStudent,"requestId",UUID.randomUUID().toString(),"expectedRegistrationRevision",1)).statusCode());var start=post(client,"/api/study/session/commands",command(device,"start-"+device,"start",currentStudyRevision(selectedStudent),null));assertEquals(200,start.statusCode(),start.body());return new Active(client,device,(String)body(start).get("sessionId"));}
            @Override Map<String,Object> command(String d,String id,String k,long rev,String session){var value=new LinkedHashMap<>(super.command(d,id,k,rev,session));value.put("studentId",selectedStudent);return value;}
            @Override Map<String,Object> issue(Active active,String id){var value=new LinkedHashMap<>(super.issue(active,id));value.put("studentId",selectedStudent);value.put("requestId",id+"-"+active.device());value.put("sessionRevision",currentStudyRevision(selectedStudent));return value;}
            @Override Map<String,Object> probeRequest(Active active,String stream,String id){var value=new LinkedHashMap<>(super.probeRequest(active,stream,id));value.put("requestId",id+"-"+active.device());value.put("studentId",selectedStudent);return value;}
            @Override Map<String,Object> commitRequest(ClockRun run,String id){var value=new LinkedHashMap<>(super.commitRequest(run,id));value.put("requestId",id+"-"+run.active().device());value.put("studentId",selectedStudent);return value;}
            @Override String wall(){return ServiceTime.format(clock.instant());}@Override double mono(){return super.mono()+clock.offset+1_000_000_000L;}};
        http.jdbc=jdbc;http.encoder=encoder;http.port=port;http.seed();
        var before=Timestamp.from(INITIAL.minusSeconds(3600));jdbc.update("INSERT INTO rhv_student VALUES ('quiet','facility','무관찰 이름','active')");
        jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)","outsider","outsider.login",encoder.encode(CaptureClockHttpIntegrationTest.PASSWORD),before);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','membership-outsider','outsider','facility','teacher',NULL,?,NULL)",before);
        for(String student:List.of("student","other","quiet"))jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment',?,?,?,?,?,NULL)","assignment-"+student,"teacher","facility",student,before);
        jdbc.update("UPDATE rhv_student SET display_name='구간 이름' WHERE student_id='student'");

    }
    long currentStudyRevision(String student){var rows=jdbc.queryForList("SELECT revision FROM rhv_study_session WHERE is_current=TRUE AND facility_id='facility' AND student_id=?",student);return rows.isEmpty()?0:countValue(rows.getFirst().get("revision"));}
    record Run(String student,String planId,CaptureClockHttpIntegrationTest.Active active,Map<String,Object> policy,Map<String,Object> clock,long anchor,long uncertainty){}
    Run run()throws Exception {return run("student");}
    Run run(String student)throws Exception {
        selectedStudent=student;
        return startPlan(student,http.clock(),"clock-commit","plan-policy-");
    }
    private Run startPlan(String student,CaptureClockHttpIntegrationTest.ClockRun probe,String clockId,
            String policyPrefix)throws Exception {
        var active=probe.active();var client=active.client();
        var committed=http.post(client,CaptureClockHttpIntegrationTest.COMMIT,http.commitRequest(probe,clockId));
        assertEquals(200,committed.statusCode(),committed.body());
        var measured=object(ObservationCaptureClockWire.commitResult(http.body(committed)).get("measurement"));
        var policyResponse=http.post(client,"/api/observations/capture-plan-policies",map("schemaVersion",1,
                "requestId",policyPrefix+active.device(),"facilityId","facility","studentId",student,
                "deviceId",active.device(),"captureStreamId",probe.stream()));
        assertEquals(200,policyResponse.statusCode(),policyResponse.body());
        var policy=object(CapturePlanPolicyWire.result(http.body(policyResponse)).get("policy"));
        long uncertainty=((Number)measured.get("uncertaintyMs")).longValue()+1_000;
        long anchor=Math.max(ms(measured.get("validFrom")),ms(policy.get("issuedAt")))+uncertainty+25;
        clock.advanceTo(anchor+100);
        var run=new Run(student,"http-plan-"+student+"-"+probe.stream(),active,policy,measured,anchor,uncertainty);
        submitPlanEvent(run,planEvent(run,"start",anchor),anchor);
        return run;
    }
    private Map<String,Object> planEvent(Run run,String kind,long at){
        var result=new LinkedHashMap<>(pick(run.policy,"schemaVersion","facilityId","studentId","deviceId","sessionId",
                "sessionRevision","clientInstanceId","captureStreamId","bindingRevision","settingsVersion","policyReceiptId","policyHash"));
        var reading=map("capturedAt",iso(at),"generation",run.clock.get("clientClockGeneration"),
                "observedMonotonicMs",((Number)run.clock.get("clientReceivedMonoMs")).doubleValue()
                    +at-ms(run.clock.get("estimatedServerAtClientReceive")),
                "clockSyncId",run.clock.get("clockSyncId"),"clockUncertaintyMs",run.uncertainty);
        var settings=object(run.policy.get("capture"));
        result.putAll(map("planId",run.planId,"kind",kind,"samplingPolicyVersion",settings.get("version"),
                "analysisScheduleVersion",settings.get("analysisScheduleVersion"),"cadenceMs",settings.get("cadenceMs"),"reading",reading));
        return result;
    }
    private void submitPlanEvent(Run run,Map<String,Object> event,long at)throws Exception {
        var response=post(run,"/api/observations/capture-plan-events",event);
        assertEquals(201,response.statusCode(),response.body());
        var receipt=object(CapturePlanEventWire.result(http.body(response)).get("receipt"));
        assertEquals("verified",receipt.get("verification"),response.body());
        assertEquals(iso(at),receipt.get("occurredAt"));
    }
    private Run rotate(Run previous,long stoppedAt)throws Exception {
        clock.advanceTo(stoppedAt+4_000);
        var stop=planEvent(previous,"stop",stoppedAt);
        stop.putAll(map("reason","connection_renewed","captureEnabled",true));
        submitPlanEvent(previous,stop,stoppedAt);
        var active=previous.active;var client=active.client();
        var connected=http.post(client,"/api/student-devices/"+active.device()+"/connect",map("facilityId","facility",
                "studentId",previous.student,"requestId","automatic-report-renewal","expectedRegistrationRevision",1,
                "renewalOfConnectionRevision",1));
        assertEquals(200,connected.statusCode(),connected.body());
        assertEquals(2L,countValue(http.body(connected).get("connectionRevision")));
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_connection_version WHERE renewed_at_ms IS NOT NULL",Long.class));

        var issued=http.post(client,"/api/observations/capture-streams",http.issue(active,"renewed-stream"));
        assertEquals(200,issued.statusCode(),issued.body());
        String stream=(String)object(ObservationCaptureStreamWire.result(http.body(issued)).get("binding")).get("captureStreamId");
        var request=http.probeRequest(active,stream,"renewed-probe");
        var challenge=http.post(client,CaptureClockHttpIntegrationTest.PROBE,request);
        var clientReceivedAt=http.wall();double receivedMono=http.mono();
        assertEquals(200,challenge.statusCode(),challenge.body());
        var probe=new CaptureClockHttpIntegrationTest.ClockRun(active,stream,request,
                object(ObservationCaptureClockWire.probeResult(http.body(challenge)).get("challenge")),clientReceivedAt,receivedMono);
        return startPlan(previous.student,probe,"renewed-clock","renewed-policy-");
    }
    Map<String,Object> request(Run r,Object model){return map("schemaVersion",1,"facilityId","facility","studentId",r.student,"deviceId",r.active.device(),"model",model);}
    Map<String,Object> prepare(Run r,Object model)throws Exception {var response=http.post(r.active.client(),PREPARE,request(r,model));assertEquals(200,response.statusCode(),response.body());return StudyIntervalSyncWire.prepareResult(http.body(response));}
    static long ceil(long a,long b){return a/b+(a%b==0?0:1);}
    Map<String,Object> batch(Run r,String id,long left,long right){
        var p=r.policy;var capture=object(p.get("capture"));long cadence=countValue(capture.get("cadenceMs")),first=ceil(left-r.anchor,cadence),count=ceil(right-r.anchor,cadence)-first;assertTrue(count>=0&&count<=2048);
        long at=r.anchor+first*cadence;
        var run=map("firstAt",iso(at),"stepMs",count==1?0:cadence,"firstSlotOrdinal",first,"count",count,"status","eligible","code",84,"captured",true,"received",true,"targetEligible",true,"compatible",true,"authorizedPhoneStudy",false,"contiguousToPrevious",first>0,"historyOriginKnown",first==0,"exclusionReasons",List.of());
        var metrics=metrics(count);long index=(at-ms(period().get("start")))/1800000;
        var summary=map("counts",map("capturesReceived",count,"observationsReceived",count,"targetCaptures",count,"presenceKnown",count,"seated",count,"absent",0,"unknownPresence",0,"failed",0,"skipped",0,"pending",0,"missingExpected",0,"excluded",0,"inconsistent",0),"metrics",metrics,"captureCoverage",ratio(count,count),"presenceCoverage",ratio(count,count),"absenceRatio",ratio(0,count),"jointStudyObservation",ratio(count,count),"headWithReading",ratio(count,count),"headWithResting",ratio(0,count),"factorUnknownCounts",map("person_visible",0,"phone_interaction",0,"head_down",0,"reading_or_writing",0,"desk_resting",0),"exclusionCounts",map(),"periodMetrics",count==0?List.of():List.of(map("periodKey",DATE+":period:"+index,"metrics",metrics,"presenceKnown",count,"positiveStudyObservations",count)));
        return StudyIntervalWire.batch(map("schemaVersion",1,"mode","interval-v1","batchId","batch-"+id,"intervalId","interval-"+id,"revision",1,"previousRevisionHash",null,
            "scope",map("facilityId","facility","studentId",r.student,"deviceId",r.active.device(),"sessionId",r.active.session(),"captureStreamId",p.get("captureStreamId"),"planId",r.planId,"policyReceiptId",p.get("policyReceiptId")),"period",period(),"window",map("start",iso(left),"end",iso(right)),
            "policy",map("aggregationVersion","http-aggregate-v1","samplingPolicyVersion",capture.get("version"),"analysisScheduleVersion",capture.get("analysisScheduleVersion"),"cadenceMs",cadence,"qualityPeriodMinutes",30,"model",MODEL),"clock",map("clockSyncId",r.clock.get("clockSyncId"),"clockUncertaintyMs",r.uncertainty),"coverage",map("expectedObservations",count,"expectedCapturedObservations",count,"coveredPresenceObservations",count),"sessionState","observed","candidates",List.of(),"limitations",List.of(),"runs",count==0?List.of():List.of(run),"summary",summary));
    }
    static Map<String,Object> ratio(long a,long b){return map("numerator",a,"denominator",b,"value",b==0?null:(double)a/b);}
    static Map<String,Object> metrics(long count){return map("person_visible",ratio(count,count),"phone_interaction",ratio(0,count),"head_down",ratio(count,count),"reading_or_writing",ratio(count,count),"desk_resting",ratio(0,count));}
    Map<String,Object> envelope(Run r,Map<String,Object> batch,List<Map<String,Object>> sources,Map<String,Object> prepared,String id){
        var scope=object(batch.get("scope"));var recent=StudyIntervalSyncWire.buildRecent(map("snapshotId",id,"scope",pick(scope,"facilityId","studentId","deviceId"),"policyHash",prepared.get("policyHash")),sources.stream().map(b->map("batch",b,"contentHash",StudyIntervalWire.contentHash(b))).toList(),object(prepared.get("policy")).get("recentAnalysisPolicy"));
        return StudyIntervalSyncWire.submission(map("schemaVersion",1,"batch",batch,"recentState",recent));
    }
    HttpResponse<String> post(Run r,String route,Object body)throws Exception {return http.post(r.active.client(),route,body);}
    Map<String,Object> sync(Run r,Object body,int status)throws Exception {var response=post(r,SYNC,body);assertEquals(status,response.statusCode(),response.body());assertEquals("private, no-store",response.headers().firstValue("Cache-Control").orElseThrow());return StudyIntervalSyncWire.result(http.body(response));}
    long rows(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    void rawZero(){
        for(String table:List.of("rhv_capture","rhv_observation","rhv_capture_assessment_audit","rhv_observation_assessment_audit")){
            long present=jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?",Long.class,table);
            if(present!=0)assertEquals(0,rows(table),table);
        }
    }
    static Map<String,Object> mutable(Object raw){return object(json(encode(raw)));}

    Map<String,Object> accepted(Run r,Map<String,Object> batch)throws Exception {
        var response=post(r,BASE,batch);assertEquals(201,response.statusCode(),response.body());
        return object(StudyIntervalWire.result(http.body(response)).get("receipt"));
    }
    Map<String,Object> revision(Map<String,Object> previous,String id){var next=mutable(previous);next.put("batchId",id);next.put("revision",countValue(previous.get("revision"))+1);next.put("previousRevisionHash",StudyIntervalWire.contentHash(previous));return next;}
    Map<String,Object> rawCapture(Run r,String id){return map("schemaVersion",1,"captureId",id,"captureSequence",0,"facilityId","facility","studentId",r.student,"deviceId",r.active.device(),"sessionId",r.active.session(),"capturedAt",iso(r.anchor),"captureStreamId",r.policy.get("captureStreamId"),"capturePurpose","study_analysis","samplingPolicyVersion",object(r.policy.get("capture")).get("version"),"analysisScheduleVersion",object(r.policy.get("capture")).get("analysisScheduleVersion"),"analysisSlotId",r.planId+"_0","analysisEligibility","eligible","clockSyncId",r.clock.get("clockSyncId"),"clockUncertaintyMs",r.uncertainty,"targetScope","assigned_study_place","imageRef",null);}
    void raw(Run r)throws Exception {
        clock.advanceTo(r.anchor+2500);var capture=http.post(r.active.client(),"/api/observations/captures",rawCapture(r,"raw-capture"));assertEquals(201,capture.statusCode(),capture.body());var storedCapture=object(ObservationIntakeWire.captureResult(http.body(capture)).get("record"));assertEquals("matched",storedCapture.get("associationStatus"));assertEquals("verified",storedCapture.get("timeTrust"));
        var observation=map("scope",map("facilityId","facility","studentId",r.student,"deviceId",r.active.device()),"submission",map("schemaVersion",1,"observationId","raw-observation","captureId","raw-capture","analysisRevision",1,"analyzedAt",iso(clock.instant().toEpochMilli()),"inferenceStatus","success","factors",map("person_visible","yes","phone_interaction","no","head_down","yes","reading_or_writing","yes","desk_resting","no"),"failureReason",null,"model",MODEL,"focus",null));
        var response=http.post(r.active.client(),"/api/observations/analyses",observation);assertEquals(201,response.statusCode(),response.body());assertEquals("compatible",object(object(ObservationIntakeWire.observationResult(http.body(response)).get("record")).get("revision")).get("compatibility"));
        // A real raw plan needs a closed, policy-proven range and the matching analysis slot.
        long at=r.anchor+2000;clock.advanceTo(at+500);var event=new LinkedHashMap<>(pick(r.policy,"schemaVersion","facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId","captureStreamId","bindingRevision","settingsVersion","policyReceiptId","policyHash"));var capturePolicy=object(r.policy.get("capture"));event.putAll(map("planId",r.planId,"kind","stop","samplingPolicyVersion",capturePolicy.get("version"),"analysisScheduleVersion",capturePolicy.get("analysisScheduleVersion"),"cadenceMs",capturePolicy.get("cadenceMs"),"reading",map("capturedAt",iso(at),"generation",r.clock.get("clientClockGeneration"),"observedMonotonicMs",((Number)r.clock.get("clientReceivedMonoMs")).doubleValue()+at-ms(r.clock.get("estimatedServerAtClientReceive")),"clockSyncId",r.clock.get("clockSyncId"),"clockUncertaintyMs",r.uncertainty),"reason","user_stopped","captureEnabled",true));var stop=http.post(r.active.client(),"/api/observations/capture-plan-events",CapturePlanEventWire.submission(event));assertEquals(201,stop.statusCode(),stop.body());assertEquals("verified",object(http.body(stop).get("receipt")).get("verification"));
        selectedStudent=r.student;var end=http.post(r.active.client(),"/api/study/session/commands",http.command(r.active.device(),"raw-end-"+r.active.device(),"end",countValue(r.policy.get("sessionRevision")),r.active.session()));assertEquals(200,end.statusCode(),end.body());
    }
    HttpResponse<String> get(CaptureClockHttpIntegrationTest.Client who,String path)throws Exception {return http.send(who,"GET",path,null,null,null);}
    Map<String,Object> index(CaptureClockHttpIntegrationTest.Client who)throws Exception {var response=get(who,REPORT+"/index");assertEquals(200,response.statusCode(),response.body());assertEquals("private, no-store",response.headers().firstValue("Cache-Control").orElseThrow());assertEquals("directory-v"+jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class),response.headers().firstValue("X-RHV-Directory-Version").orElseThrow());return http.body(response);}
    static String detailPath(Map<String,Object> target){return REPORT+"/students/"+target.get("studentId")+"/"+target.get("reportId")+"/revisions/"+target.get("revision");}
    static String confirmationPath(Map<String,Object> target){return "/api/reports/facility/students/"+target.get("studentId")+"/"+target.get("reportId")+"/revisions/"+target.get("revision")+"/confirmation";}
    Map<String,Object> detail(CaptureClockHttpIntegrationTest.Client teacher,Map<String,Object> target)throws Exception {var response=get(teacher,detailPath(target));assertEquals(200,response.statusCode(),response.body());assertEquals("directory-v"+jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class),response.headers().firstValue("X-RHV-Directory-Version").orElseThrow());var body=http.body(response);assertEquals(2,countValue(body.get("schemaVersion")));assertEquals(target,body.get("target"));return body;}
    Map<String,Object> target(Map<String,Object> index,String student){return object(records(index.get("items")).stream().filter(i->student.equals(i.get("studentId"))).findFirst().orElseThrow().get("target"));}
    Map<String,Object> confirm(CaptureClockHttpIntegrationTest.Client teacher,Map<String,Object> target)throws Exception {var response=http.send(teacher,"POST",confirmationPath(target),null,http.csrf(teacher),null);assertEquals(200,response.statusCode(),response.body());return object(http.body(response).get("confirmation"));}
    void rename(String student,String name){new TransactionTemplate(transactions).executeWithoutResult(tx->{long rev=jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE",Long.class);var history=new MysqlRosterHistoryRepository(jdbc);history.beforeMutation(rev,clock.instant());jdbc.update("UPDATE rhv_student SET display_name=? WHERE student_id=?",name,student);jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0");history.afterMutation(rev+1,clock.instant());});}
    JobSnapshot frozen(){return MysqlBoundedReportStore.snapshot(jdbc.queryForList("SELECT * FROM rhv_report_publication_job WHERE slot='first_22'").getFirst());}
    List<MysqlStudyIntervalRepository.Stored> asOf(String cutoff,long max){return jobs().executeBounded("facility",DATE.toString(),c->intervals.asOf(c,period(),"student",cutoff,max));}

    @Test void genuineCompactAndRawAndUnobservedRosterPublishThroughActualJobAndTeacherHttp()throws Exception {
        var interval=run();var prepared=prepare(interval,MODEL);var b=batch(interval,"day",interval.anchor,interval.anchor+2000);clock.advanceTo(interval.anchor+2500);
        var ack=sync(interval,envelope(interval,b,List.of(b),prepared,"recent-day"),201);assertEquals("accepted",object(ack.get("batch")).get("status"));
        raw(run("other"));anchor();clock.advanceTo(FIRST+1000);rename("student","늦은 현재 이름");publish();
        var teacher=http.login("teacher");var idx=index(teacher);assertEquals(3,countValue(object(idx.get("counts")).get("rosterStudents")));assertEquals(1,countValue(object(idx.get("counts")).get("noDataStudents")));assertEquals(0,countValue(object(idx.get("counts")).get("processingFailedStudents")));
        var items=records(idx.get("items"));assertEquals("구간 이름",items.stream().filter(i->"student".equals(i.get("studentId"))).findFirst().orElseThrow().get("displayName"));
        var doc=object(detail(teacher,target(idx,"student")).get("document"));assertEquals("interval-v1",doc.get("sourceKind"));var facts=object(doc.get("facts"));assertNull(facts.get("focusValue"));assertEquals(canonical(ratio(1,1)),canonical(object(object(facts.get("summary")).get("metrics")).get("reading_or_writing")));
        var timeline=object(doc.get("timeline"));assertEquals("interval-v1",timeline.get("resolution"));assertEquals(1,records(timeline.get("entries")).size());assertFalse(encode(timeline).contains("captureId"));
        var manifest=object(doc.get("sourceManifest"));assertEquals(iso(FIRST),manifest.get("dataCutoff"));assertEquals(manifestHash(manifest.get("selected")),manifest.get("manifestHash"));var refs=records(manifest.get("selected"));var actual=refs.stream().filter(x->"interval-v1".equals(x.get("sourceKind"))).findFirst().orElseThrow();assertEquals(StudyIntervalWire.contentHash(b),actual.get("contentHash"));assertEquals(object(ack.get("batch")).get("receipt"),map("schemaVersion",1,"batchId",actual.get("batchId"),"intervalId",actual.get("intervalId"),"revision",actual.get("revision"),"contentHash",actual.get("contentHash"),"receivedAt",actual.get("receivedAt")));assertEquals(jdbc.queryForObject("SELECT row_id FROM rhv_study_interval_revision",Long.class).longValue(),countValue(actual.get("rowId")));
        var rawDoc=object(detail(teacher,target(idx,"other")).get("document"));assertEquals("raw-observations-v1",rawDoc.get("sourceKind"));assertNull(object(object(rawDoc.get("facts")).get("focus")).get("value"));assertEquals(canonical(ratio(1,1)),canonical(object(object(rawDoc.get("facts")).get("metrics")).get("reading_or_writing")));assertEquals(1,records(object(rawDoc.get("timeline")).get("entries")).stream().filter(e->"observation".equals(e.get("kind"))).count());
        var none=object(detail(teacher,target(idx,"quiet")).get("document"));assertEquals("no-data-v1",none.get("sourceKind"));assertEquals("unresolved",object(none.get("facts")).get("sessionState"));assertTrue(strings(object(none.get("facts")).get("limitations")).contains("incomplete_session_history"));assertNull(object(none.get("facts")).get("expectedObservations"));assertTrue(records(object(none.get("timeline")).get("entries")).isEmpty());assertEquals(1,rows("rhv_capture"));assertEquals(1,rows("rhv_observation"));
        var receipt=confirm(teacher,target(idx,"student"));assertEquals(receipt,confirm(teacher,target(idx,"student")));assertEquals(1,rows("rhv_report_confirmation"));var outsider=http.login("outsider");assertEquals(403,get(outsider,detailPath(target(idx,"student"))).statusCode());assertTrue(records(index(outsider).get("items")).isEmpty());
        assertEquals("duplicate",developmentJob().runDue().getFirst().get("status"));assertEquals(1,rows("rhv_report_bundle"));
    }

    @Test void predecessorArrivingAfter22OnlyJoinsTheRenewedEpisodeInThe02Report()throws Exception {
        var previous=run();
        long stoppedAt=previous.anchor+89_000;
        var successor=rotate(previous,stoppedAt);
        assertTrue(successor.anchor-stoppedAt<=20_000,"The observed handoff must fit one real sample cadence");
        var old=phoneBatch(previous,"older-after-22",stoppedAt);
        var renewed=phoneBatch(successor,"renewed-before-22",successor.anchor+89_000);
        renewed.put("renewal",map("previousCaptureStreamId",previous.policy.get("captureStreamId"),
                "previousPlanId",previous.planId,"previousPlanStoppedAt",iso(stoppedAt)));
        clock.advanceTo(successor.anchor+90_000);
        var renewedReceipt=accepted(successor,StudyIntervalWire.batch(renewed));
        assertTrue(ms(renewedReceipt.get("receivedAt"))<FIRST);
        assertEquals(1L,rows("rhv_study_interval_revision"));

        anchor();clock.advanceTo(FIRST+1_000);publish();
        var teacher=http.login("teacher");
        var firstTarget=target(index(teacher),"student");
        assertEquals(1L,countValue(firstTarget.get("revision")));
        var first=detail(teacher,firstTarget);
        var firstDocument=object(first.get("document"));
        var originalConfirmation=confirm(teacher,firstTarget);
        String persistedFirst=jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE report_id=? AND revision=1",
                String.class,firstTarget.get("reportId"));
        assertOriginalReportEpisode(firstDocument,renewed,5);
        assertCutoffSources(firstDocument,FIRST,Map.of((String)renewed.get("batchId"),renewedReceipt),List.of(renewed));
        var selectedAt22=frozen();
        assertEquals(List.of(renewed.get("batchId")),asOf(selectedAt22.dataCutoff(),selectedAt22.input().intervalMaxRowId())
                .stream().map(v->v.body().get("batchId")).toList());

        var oldReceipt=accepted(previous,StudyIntervalWire.batch(old));
        assertTrue(ms(oldReceipt.get("receivedAt"))>FIRST&&ms(oldReceipt.get("receivedAt"))<SECOND);
        assertEquals(List.of(renewed.get("batchId")),asOf(selectedAt22.dataCutoff(),selectedAt22.input().intervalMaxRowId())
                .stream().map(v->v.body().get("batchId")).toList());
        clock.advanceTo(SECOND+1_000);publish();
        teacher=http.login("teacher");
        var supplementTarget=target(index(teacher),"student");
        assertEquals(2L,countValue(supplementTarget.get("revision")));
        assertEquals("unconfirmed",http.body(get(teacher,confirmationPath(supplementTarget))).get("status"));
        var supplement=object(detail(teacher,supplementTarget).get("document"));
        assertOriginalReportEpisode(supplement,old,10);
        assertCutoffSources(supplement,SECOND,Map.of((String)old.get("batchId"),oldReceipt,
                (String)renewed.get("batchId"),renewedReceipt),List.of(old,renewed));
        assertEquals(first,detail(teacher,firstTarget));
        assertEquals(persistedFirst,jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE report_id=? AND revision=1",
                String.class,firstTarget.get("reportId")));
        assertEquals(originalConfirmation,object(http.body(get(teacher,confirmationPath(firstTarget))).get("confirmation")));
        assertEquals(1L,rows("rhv_report_confirmation"));
        assertEquals(2L,rows("rhv_report_bundle"));
        rawZero();
    }

    private Map<String,Object> phoneBatch(Run run,String suffix,long end){
        var batch=mutable(batch(run,suffix,run.anchor,end));
        var coverage=object(batch.get("coverage"));
        coverage.put("expectedFirstSlotOrdinal",0);
        long count=countValue(coverage.get("expectedObservations"));
        assertEquals(5L,count);
        // Joint code 108 records seated, phone, and head-down with a definitive non-reading/non-resting result.
        records(batch.get("runs")).getFirst().put("code",108);
        var summary=object(batch.get("summary"));
        var phoneMetrics=mutable(metrics(count));phoneMetrics.putAll(map("phone_interaction",ratio(count,count),
                "reading_or_writing",ratio(0,count)));
        summary.putAll(map("metrics",phoneMetrics,"jointStudyObservation",ratio(0,count),"headWithReading",ratio(0,count)));
        records(summary.get("periodMetrics")).getFirst().putAll(map("metrics",phoneMetrics,"positiveStudyObservations",0));
        String episode=StudyIntervalAggregation.episodeKey(object(batch.get("scope")),"phone_interaction_observed",0);
        batch.put("candidates",List.of(map("evidenceId","evidence-"+suffix,"captureId","capture-"+suffix,
                "contentHash",manifestHash(List.of("fixture-photo",suffix)),"mimeType","image/jpeg","byteSize",12,
                "capturedAt",iso(run.anchor),"reason","phone_interaction_observed","episodeKey",episode)));
        return batch;
    }

    private static void assertOriginalReportEpisode(Map<String,Object> document,Map<String,Object> origin,long count){
        var facts=object(document.get("facts"));
        var episodes=records(facts.get("episodes"));
        assertEquals(1,episodes.size());
        var episode=episodes.getFirst();
        assertEquals("phone_interaction_observed",episode.get("reason"));
        assertEquals(StudyIntervalAggregation.episodeKey(object(origin.get("scope")),"phone_interaction_observed",0),
                episode.get("episodeKey"));
        assertEquals(count,countValue(episode.get("observationCount")));
        var coverage=object(object(facts.get("summary")).get("captureCoverage"));
        assertEquals(count,countValue(coverage.get("numerator")));
        assertEquals(count,countValue(coverage.get("denominator")));
        assertFalse(strings(facts.get("limitations")).contains("interval_gap"));
    }

    private static void assertCutoffSources(Map<String,Object> document,long cutoff,Map<String,Map<String,Object>> receipts,
            List<Map<String,Object>> batches){
        var manifest=object(document.get("sourceManifest"));
        assertEquals(iso(cutoff),manifest.get("dataCutoff"));
        assertEquals(manifestHash(manifest.get("selected")),manifest.get("manifestHash"));
        var selected=records(manifest.get("selected")).stream().filter(ref->"interval-v1".equals(ref.get("sourceKind"))).toList();
        assertEquals(batches.size(),selected.size());
        var entries=records(object(document.get("timeline")).get("entries"));
        assertEquals(batches.size(),entries.size());
        for(var batch:batches){
            var ref=selected.stream().filter(s->batch.get("batchId").equals(s.get("batchId"))).findFirst().orElseThrow();
            var receipt=receipts.get(batch.get("batchId"));
            assertEquals(canonical(pick(receipt,"batchId","intervalId","revision","contentHash","receivedAt")),
                    canonical(pick(ref,"batchId","intervalId","revision","contentHash","receivedAt")));
            assertEquals(canonical(batch.get("candidates")),canonical(ref.get("candidates")));
            var timeline=entries.stream().filter(e->batch.get("intervalId").equals(object(e.get("sourceRef")).get("intervalId")))
                    .findFirst().orElseThrow();
            assertEquals(batch.get("window"),timeline.get("window"));
        }
    }

    @Test void candidateOnlyLateRevisionIsAsOfFrozenAndDoesNotPublish02OrChangeFirstConfirmation()throws Exception {
        var r=run();var b=batch(r,"candidate",r.anchor,r.anchor+2000);clock.advanceTo(r.anchor+2500);accepted(r,b);anchor();clock.advanceTo(FIRST+1000);publish();var teacher=http.login("teacher");var idx=index(teacher);var target=target(idx,"student");var first=detail(teacher,target);var confirmed=confirm(teacher,target);var j=frozen();
        var next=revision(b,"candidate-r2");next.put("candidates",List.of(map("evidenceId","candidate-image","captureId","candidate-capture","contentHash","d".repeat(64),"mimeType","image/jpeg","byteSize",100,"capturedAt",iso(r.anchor),"reason","phone_interaction_observed","episodeKey","fixture-episode")));next=StudyIntervalWire.batch(next);accepted(r,next);
        assertEquals(1,countValue(asOf(iso(FIRST),9007199254740991L).getFirst().body().get("revision")));assertEquals(1,countValue(asOf(iso(clock.instant().toEpochMilli()),j.input().intervalMaxRowId()).getFirst().body().get("revision")));assertEquals(2,countValue(asOf(iso(clock.instant().toEpochMilli()),9007199254740991L).getFirst().body().get("revision")));
        clock.advanceTo(SECOND+1000);assertEquals("unchanged",developmentJob().runDue().getFirst().get("status"));teacher=http.login("teacher");assertEquals(first,detail(teacher,target));assertEquals(confirmed,object(http.body(get(teacher,confirmationPath(target))).get("confirmation")));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle WHERE publication_state='committed'",Long.class));assertEquals(1,jdbc.queryForObject("SELECT latest_revision FROM rhv_report_day",Long.class));
    }

    @Test void unknownAndMissingRemainExplicitAndLateSemanticCorrectionPublishesNewImmutableRevision()throws Exception {
        var r=run();var base=mutable(batch(r,"quality",r.anchor,r.anchor+40001));var runs=new ArrayList<Map<String,Object>>();var prototype=records(base.get("runs")).getFirst();
        for(int i=0;i<3;i++){var one=new LinkedHashMap<>(prototype);one.putAll(map("firstAt",iso(r.anchor+i*20000),"stepMs",0,"firstSlotOrdinal",i,"count",1,"contiguousToPrevious",i>0,"historyOriginKnown",i==0));if(i==1)one.put("code",242);if(i==2)one.putAll(map("status","missing","captured",false,"received",false,"code",null));runs.add(one);}base.put("runs",runs);base.put("coverage",map("expectedObservations",3,"expectedCapturedObservations",2,"coveredPresenceObservations",1));
        var summary=object(base.get("summary"));summary.putAll(map("counts",map("capturesReceived",2,"observationsReceived",2,"targetCaptures",2,"presenceKnown",1,"seated",1,"absent",0,"unknownPresence",1,"failed",0,"skipped",0,"pending",0,"missingExpected",1,"excluded",0,"inconsistent",0),"metrics",metrics(1),"captureCoverage",ratio(2,3),"presenceCoverage",ratio(1,3),"absenceRatio",ratio(0,1),"jointStudyObservation",ratio(1,1),"headWithReading",ratio(1,1),"headWithResting",ratio(0,1),"factorUnknownCounts",map("person_visible",1,"phone_interaction",0,"head_down",0,"reading_or_writing",0,"desk_resting",0)));var pm=records(summary.get("periodMetrics")).getFirst();pm.putAll(map("metrics",metrics(1),"presenceKnown",1,"positiveStudyObservations",1));var b=StudyIntervalWire.batch(base);clock.advanceTo(r.anchor+41000);accepted(r,b);anchor();clock.advanceTo(FIRST+1000);publish();var teacher=http.login("teacher");var oldTarget=target(index(teacher),"student");var original=detail(teacher,oldTarget);var firstReceipt=confirm(teacher,oldTarget);
        var next=revision(b,"quality-r2");next.put("sessionState","end_unknown");next=StudyIntervalWire.batch(next);accepted(r,next);clock.advanceTo(SECOND+1000);publish();teacher=http.login("teacher");var target=target(index(teacher),"student");assertEquals(2,countValue(target.get("revision")));var current=detail(teacher,target);assertEquals("end_unknown",object(object(current.get("document")).get("facts")).get("sessionState"));var facts=object(object(original.get("document")).get("facts"));var counts=object(object(facts.get("summary")).get("counts"));assertEquals(1,countValue(counts.get("unknownPresence")));assertEquals(1,countValue(counts.get("missingExpected")));assertEquals(canonical(ratio(2,3)),canonical(object(facts.get("summary")).get("captureCoverage")));assertEquals(original,detail(teacher,oldTarget));assertEquals(firstReceipt,object(http.body(get(teacher,confirmationPath(oldTarget))).get("confirmation")));assertEquals("unconfirmed",http.body(get(teacher,confirmationPath(target))).get("status"));
    }

    @Test void missingRosterAnchorTamperAndCapacityFailExplicitlyAndNeverCommitEmptySuccess()throws Exception {
        clock.advanceTo(FIRST+1000);assertEquals("roster_unavailable",developmentJob().runDue().getFirst().get("status"));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle WHERE publication_state='committed'",Long.class));assertEquals("roster_unavailable",http.body(get(http.login("teacher"),REPORT+"/index")).get("status"));
        // Independent real journal checks need a genuine pre-cutoff anchor, never a fabricated backdated row.
        seed();anchor();clock.advanceTo(FIRST+1000);var source=sources();var frozen=jobs().execute("facility",DATE.toString(),c->source.freeze(c,request("first_22"))).rosterSource();
        var tight=new MysqlBoundedRosterHistory(jdbc,new MysqlBoundedRosterHistory.Limits(20,1,20,100));assertThrows(IllegalStateException.class,()->jobs().executeBounded("facility",DATE.toString(),c->tight.freeze(c,iso(FIRST))));
        jdbc.update("UPDATE rhv_report_roster_history SET record_json=JSON_SET(record_json,'$.state.students[0].displayName','tampered')");assertThrows(IllegalStateException.class,()->jobs().executeBounded("facility",DATE.toString(),c->new MysqlBoundedRosterHistory(jdbc,new MysqlBoundedRosterHistory.Limits(20,100000,2000000,100)).page(c,frozen,null,2)));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle WHERE publication_state='committed'",Long.class));
    }

    @Test void genuineWritableSharedContextExpiresAndRootTamperFailsJoinedOldRevisionReads()throws Exception {
        var r=run();var b=batch(r,"root",r.anchor,r.anchor+2000);clock.advanceTo(r.anchor+2500);accepted(r,b);anchor();clock.advanceTo(FIRST+1000);var saved=new AtomicReference<ReportJobTransactions.Context>();var other=new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()));jobs().executeBounded("facility",DATE.toString(),c->{saved.set(c);c.requireJdbc(jdbc);assertThrows(IllegalStateException.class,()->c.requireJdbc(other));assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly());assertEquals(1,intervals.asOf(c,period(),"student",iso(FIRST),9007199254740991L).size());return null;});assertThrows(IllegalStateException.class,()->saved.get().requireJdbc(jdbc));
        var next=StudyIntervalWire.batch(revision(b,"root-r2"));accepted(r,next);assertEquals(1,countValue(asOf(iso(FIRST),9007199254740991L).getFirst().body().get("revision")));jdbc.update("UPDATE rhv_study_interval_root SET identity_hash=? WHERE interval_id=?","f".repeat(64),b.get("intervalId"));assertThrows(IllegalStateException.class,()->asOf(iso(FIRST),9007199254740991L));rawZero();
    }

    @Test void sameMillisecondPlanAndSessionReceiptsRespectFrozenSequencesAndStagedRowsStayInvisible()throws Exception {
        var r=run();var b=batch(r,"sequences",r.anchor,r.anchor+2000);clock.advanceTo(r.anchor+2500);accepted(r,b);anchor();clock.fixed=FIRST;
        var store=store();var lease=store.claim(request("first_22"),"sequence-worker").lease();assertNotNull(lease);var j=lease.snapshot();
        var member=jobs().executeBounded("facility",DATE.toString(),c->sources().roster(c,j,null,100)).items().stream().filter(m->"student".equals(m.get("studentId"))).findFirst().orElseThrow();
        var before=jobs().executeBounded("facility",DATE.toString(),c->sources().student(c,j,member));assertEquals(1,before.sourceRefs().stream().filter(x->"session-event-v1".equals(x.get("sourceKind"))).count());assertEquals(1,before.sourceRefs().stream().filter(x->"capture-execution-v1".equals(x.get("sourceKind"))).count());
        var event=new LinkedHashMap<>(pick(r.policy,"schemaVersion","facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId","captureStreamId","bindingRevision","settingsVersion","policyReceiptId","policyHash"));var capture=object(r.policy.get("capture"));long at=r.anchor+2000;event.putAll(map("planId",r.planId,"kind","stop","samplingPolicyVersion",capture.get("version"),"analysisScheduleVersion",capture.get("analysisScheduleVersion"),"cadenceMs",capture.get("cadenceMs"),"reading",map("capturedAt",iso(at),"generation",r.clock.get("clientClockGeneration"),"observedMonotonicMs",((Number)r.clock.get("clientReceivedMonoMs")).doubleValue()+at-ms(r.clock.get("estimatedServerAtClientReceive")),"clockSyncId",r.clock.get("clockSyncId"),"clockUncertaintyMs",r.uncertainty),"reason","user_stopped","captureEnabled",true));
        var stopped=http.post(r.active.client(),"/api/observations/capture-plan-events",event);assertEquals(201,stopped.statusCode(),stopped.body());assertEquals(iso(FIRST),object(http.body(stopped).get("receipt")).get("receivedAt"));assertEquals("verified",object(http.body(stopped).get("receipt")).get("verification"));
        selectedStudent="student";var ended=http.post(r.active.client(),"/api/study/session/commands",http.command(r.active.device(),"same-ms-end","end",1,r.active.session()));assertEquals(200,ended.statusCode(),ended.body());assertTrue(jdbc.queryForObject("SELECT MAX(report_source_seq) FROM rhv_study_event",Long.class)>j.input().eventMaxSeq());assertTrue(jdbc.queryForObject("SELECT MAX(report_source_seq) FROM rhv_capture_plan_event",Long.class)>j.input().planEventMaxSeq());
        var after=jobs().executeBounded("facility",DATE.toString(),c->sources().student(c,j,member));assertEquals(before.sourceRefs(),after.sourceRefs());
        var current=jobs().executeBounded("facility",DATE.toString(),c->plans.read(c,config(),"student",iso(FIRST)));assertEquals(2,current.events().size());assertEquals(1,current.scheduledRanges().size());
        assertTrue(store.snapshotPage(lease));assertFalse(store.snapshotPage(lease));var work=store.claimMembers(lease);assertFalse(work.isEmpty());var first=work.getFirst();store.stage(lease,first,BoundedReportPreparation.prepare(j,first,store.read(lease,first)));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student",Long.class));
        var teacher=http.login("teacher");assertEquals(404,get(teacher,REPORT+"/index").statusCode());var target=map("studentId",first.studentId(),"reportId",first.reportId(),"revision",first.revision());assertEquals(404,get(teacher,detailPath(target)).statusCode());assertEquals(404,get(teacher,confirmationPath(target)).statusCode());store.yield(lease);
    }

    // Synthetic metadata fixtures below exercise stored-source cutoff/date semantics only. They
    // retain unverified/unresolved status and never claim a real capture clock or model inference.
    long fixtureCommit(){jdbc.update("UPDATE rhv_intake_revision SET revision=revision+1 WHERE singleton=1");return jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class);}
    long metadataCapture(Run r,String id,long captured,long received){return metadataCapture(r,id,captured,received,r.active.device());}
    long metadataCapture(Run r,String id,long captured,long received,String device){
        var submission=mutable(rawCapture(r,id));submission.put("capturedAt",iso(captured));submission.put("deviceId",device);var value=ObservationWire.storedCapture(map("submission",submission,"receivedAt",iso(received),"associationStatus","unresolved","assignmentRevision",null,"timeTrust","unverified"));long revision=fixtureCommit();
        jdbc.update("INSERT INTO rhv_capture(capture_id,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json) VALUES(?,?,?,?,?,?,?,?)",id,r.student,"facility",r.student,device,received,revision,encode(value));return revision;
    }
    long metadataObservation(Run r,String id,String capture,long received,String link,Long captureReceived){
        var submission=map("schemaVersion",1,"observationId",id,"captureId",capture,"analysisRevision",1,"analyzedAt",iso(received),"inferenceStatus","success","factors",map("person_visible","unknown","phone_interaction","unknown","head_down","unknown","reading_or_writing","unknown","desk_resting","unknown"),"failureReason",null,"model",MODEL,"focus",null);
        var value=ObservationWire.scopedObservation(map("scope",map("facilityId","facility","studentId",r.student,"deviceId",r.active.device()),"revision",map("submission",submission,"receivedAt",iso(received),"compatibility","compatible"),"captureLink",link,"captureReceivedAt",captureReceived==null?null:iso(captureReceived)));long revision=fixtureCommit();
        jdbc.update("INSERT INTO rhv_observation_key(observation_id,capture_id,key_kind) VALUES(?,?,'canonical')",id,capture);jdbc.update("INSERT INTO rhv_observation(observation_id,capture_id,analysis_revision,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json,latest_state_revision,latest_state_order,state_count) VALUES(?,?,1,?,?,?,?,?,?,?, ?,1,1)",id,capture,r.student,"facility",r.student,r.active.device(),received,revision,encode(value),revision);
        jdbc.update("INSERT INTO rhv_observation_state(observation_id,commit_revision,transition_order,effective_at_ms,capture_link,capture_received_at_ms) VALUES(?,?,1,?,?,?)",id,revision,received,link,captureReceived);return revision;
    }
    void metadataTransition(String id,String link,long effective,Long captureReceived){long revision=fixtureCommit();jdbc.update("INSERT INTO rhv_observation_state(observation_id,commit_revision,transition_order,effective_at_ms,capture_link,capture_received_at_ms) VALUES(?,?,1,?,?,?)",id,revision,effective,link,captureReceived);jdbc.update("UPDATE rhv_observation SET latest_state_revision=?,latest_state_order=1,state_count=state_count+1 WHERE observation_id=?",revision,id);}
    MysqlObservationRepository.BatchSnapshot boundedRaw(String cutoff,long watermark,MysqlObservationRepository.BatchLimits limits){long sequence=jdbc.queryForObject("SELECT COALESCE(MAX(report_source_seq),0) FROM rhv_study_event",Long.class);return jobs().executeBounded("facility",DATE.toString(),c->observations.batchForJobStudent(c,period(),"student",cutoff,watermark,sequence,limits));}

    @Test void periodRawSelectionRunsBeforeIdentityBudgetAndKeepsExactCutoffsUndatedAndCarryIn()throws Exception {
        long start=ms(period().get("start")),end=ms(period().get("end"));var before=Timestamp.from(INITIAL.minusSeconds(172800));jdbc.update("UPDATE rhv_account SET created_at=?",before);jdbc.update("UPDATE rhv_access_grant SET valid_from=?",before);jdbc.update("UPDATE rhv_access_grant SET valid_from=?",before);clock.offset=start-60000-System.currentTimeMillis();var r=run();clock.advanceTo(start+60000);selectedStudent="student";var ended=http.post(r.active.client(),"/api/study/session/commands",http.command(r.active.device(),"carry-end","end",countValue(r.policy.get("sessionRevision")),r.active.session()));assertEquals(200,ended.statusCode(),ended.body());
        var client=http.login("student");var registered=http.post(client,"/api/student-devices/register",map("facilityId","facility","studentId","student","requestId",UUID.randomUUID().toString()));assertEquals(201,registered.statusCode(),registered.body());String foreignDevice=(String)http.body(registered).get("deviceId");long foreignReceipt=clock.instant().toEpochMilli();
        long receipt=start+60000;for(int i=1;i<=4;i++)metadataCapture(r,"prior-"+i,start-i,receipt);metadataObservation(r,"late-prior-label","prior-1",end-1000,"linked",receipt);metadataCapture(r,"exact-start",start,receipt);metadataCapture(r,"last-millisecond",end-1,receipt);metadataCapture(r,"exact-end",end,receipt);clock.advanceTo(end+1000);long selected=jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class);
        var bounded=boundedRaw(iso(end),selected,new MysqlObservationRepository.BatchLimits(2,100,1000));assertEquals(Set.of("exact-start","last-millisecond"),bounded.captures().stream().map(x->(String)object(x.get("submission")).get("captureId")).collect(java.util.stream.Collectors.toSet()));assertTrue(bounded.observations().isEmpty());assertTrue(bounded.events().stream().anyMatch(e->"start".equals(e.get("kind"))&&ms(e.get("occurredAt"))<start));assertTrue(bounded.events().stream().anyMatch(e->"end".equals(e.get("kind"))&&ms(e.get("occurredAt"))>start));
        var replay=com.runnershigh.service.aggregation.StudySessionReplay.replay(bounded.events(),map("sessionId",r.active.session(),"dataCutoff",iso(end)));assertTrue(records(replay.get("intervals")).stream().anyMatch(i->"active".equals(i.get("state"))&&ms(i.get("start"))<start&&ms(i.get("end"))>start));
        metadataObservation(r,"undated-orphan","never-arrived",start-5000,"pending_capture",null);metadataObservation(r,"pending-late-prior","late-prior-photo",end-3000,"pending_capture",null);long oldWatermark=jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class);long lateReceipt=end+5000;metadataCapture(r,"late-prior-photo",start-1,lateReceipt);metadataTransition("pending-late-prior","linked",lateReceipt,lateReceipt);metadataCapture(r,"late-today-photo",start+1,lateReceipt);
        var beforeLate=boundedRaw(iso(end),jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class),new MysqlObservationRepository.BatchLimits(10,100,1000));assertEquals(Set.of("undated-orphan","pending-late-prior"),beforeLate.observations().stream().map(x->(String)object(object(x.get("revision")).get("submission")).get("observationId")).collect(java.util.stream.Collectors.toSet()));assertTrue(beforeLate.observations().stream().allMatch(o->"pending_capture".equals(o.get("captureLink"))));
        clock.advanceTo(SECOND+1000);var oldAsOf=boundedRaw(iso(SECOND),oldWatermark,new MysqlObservationRepository.BatchLimits(10,100,1000));assertEquals(2,oldAsOf.observations().size());assertEquals(2,oldAsOf.captures().size());var afterLate=boundedRaw(iso(SECOND),jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class),new MysqlObservationRepository.BatchLimits(10,100,1000));assertEquals(3,afterLate.captures().size());assertEquals(List.of("undated-orphan"),afterLate.observations().stream().map(x->(String)object(object(x.get("revision")).get("submission")).get("observationId")).toList());
        // A visible but foreign-device capture cannot date this observation's original scope.
        metadataObservation(r,"conflicting-scope","foreign-device-prior",foreignReceipt-1,"pending_capture",null);metadataCapture(r,"foreign-device-prior",start-1,foreignReceipt,foreignDevice);metadataTransition("conflicting-scope","scope_conflict",foreignReceipt,null);var conflict=boundedRaw(iso(SECOND),jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class),new MysqlObservationRepository.BatchLimits(10,100,1000));assertTrue(conflict.captures().stream().noneMatch(c->"foreign-device-prior".equals(object(c.get("submission")).get("captureId"))));assertTrue(conflict.observations().stream().anyMatch(o->"scope_conflict".equals(o.get("captureLink"))));
        // A terminal conflict remains quarantined even if a later same-scope capture is accepted.
        metadataObservation(r,"terminal-conflict","matching-prior",foreignReceipt-1,"pending_capture",null);metadataTransition("terminal-conflict","scope_conflict",foreignReceipt,null);metadataCapture(r,"matching-prior",start-1,foreignReceipt+1);var terminal=boundedRaw(iso(SECOND),jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class),new MysqlObservationRepository.BatchLimits(10,100,1000));assertTrue(terminal.observations().stream().anyMatch(o->"terminal-conflict".equals(object(object(o.get("revision")).get("submission")).get("observationId"))&&"scope_conflict".equals(o.get("captureLink"))));
    }

    @Test void actualSameDayRawAndIntervalStillPublishesExplicitMixedUnsupported()throws Exception {
        var first=run();raw(first);var interval=run();var b=batch(interval,"same-day-mixed",interval.anchor,interval.anchor+2000);clock.advanceTo(interval.anchor+2500);var ack=accepted(interval,b);anchor();clock.advanceTo(FIRST+1000);publish();var teacher=http.login("teacher");var doc=object(detail(teacher,target(index(teacher),"student")).get("document"));assertEquals("mixed-unsupported-v1",doc.get("sourceKind"));assertTrue(strings(object(doc.get("facts")).get("limitations")).contains("mixed_source_unsupported"));assertTrue(records(object(doc.get("sourceManifest")).get("selected")).stream().anyMatch(r->"raw-capture-v1".equals(r.get("sourceKind"))));assertTrue(records(object(doc.get("sourceManifest")).get("selected")).stream().anyMatch(r->"interval-v1".equals(r.get("sourceKind"))));var duplicate=post(interval,BASE,b);assertEquals(200,duplicate.statusCode(),duplicate.body());assertEquals(ack,object(StudyIntervalWire.result(http.body(duplicate)).get("receipt")));
    }

    @Test void invalidStoredCaptureDatesFailClosedAndCanonicalLeapDayBoundsRemainExact()throws Exception {
        var r=run();raw(r);clock.advanceTo(FIRST+1000);String original=jdbc.queryForObject("SELECT record_json FROM rhv_capture WHERE capture_id='raw-capture'",String.class);var limit=new MysqlObservationRepository.BatchLimits(10,100,1000);
        var invalid=Arrays.asList(null,42,true,map("unexpected","date"),List.of("date"),"2026-11-19T00:00:00Z","2026-11-19T00:00:00.00Z","2026-11-19T00:00:00.0000Z","2026-11-19T00:00:00.000+00:00","2026-11-19T00:00:00.000Z\n","2026-02-30T12:00:00.000Z","1900-02-29T12:00:00.000Z","2100-02-29T12:00:00.000Z","2026-04-31T12:00:00.000Z","2026-00-01T12:00:00.000Z","2026-13-01T12:00:00.000Z","2026-11-00T12:00:00.000Z","2026-11-19T24:00:00.000Z","2026-11-19T12:60:00.000Z","2026-11-19T12:00:60.000Z");
        try {
            for(Object value:invalid){
                assertFalse(instant(value),"Fixture must be rejected by the existing canonical wire: "+encode(value));
                var damaged=mutable(json(original));object(damaged.get("submission")).put("capturedAt",value);jdbc.update("UPDATE rhv_capture SET record_json=? WHERE capture_id='raw-capture'",encode(damaged));
                assertThrows(IllegalStateException.class,()->boundedRaw(iso(FIRST),jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class),limit),"Invalid capturedAt must not disappear as out-of-period: "+encode(value));
            }
            var missing=mutable(json(original));object(missing.get("submission")).remove("capturedAt");jdbc.update("UPDATE rhv_capture SET record_json=? WHERE capture_id='raw-capture'",encode(missing));assertThrows(IllegalStateException.class,()->boundedRaw(iso(FIRST),jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class),limit));
            for(String value:List.of("0000-02-29T12:00:00.000Z","0400-02-29T12:00:00.000Z","1900-02-28T12:00:00.000Z","2000-02-29T12:00:00.000Z","2024-02-29T12:00:00.000Z","9999-12-31T23:59:59.999Z")){
                assertTrue(instant(value),"Valid Gregorian fixtures must agree with the existing wire");var dated=mutable(json(original));object(dated.get("submission")).put("capturedAt",value);jdbc.update("UPDATE rhv_capture SET record_json=? WHERE capture_id='raw-capture'",encode(dated));var outside=boundedRaw(iso(FIRST),jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class),limit);assertTrue(outside.captures().isEmpty());assertTrue(outside.observations().isEmpty());
            }
        } finally {jdbc.update("UPDATE rhv_capture SET record_json=? WHERE capture_id='raw-capture'",original);}
        var leapDate=LocalDate.of(2024,2,29);var leapPeriod=mutable(period());leapPeriod.put("serviceDate",leapDate.toString());leapPeriod.put("start",iso(leapDate.atStartOfDay().toInstant(KST).toEpochMilli()));leapPeriod.put("end",iso(leapDate.atTime(22,0).toInstant(KST).toEpochMilli()));long start=ms(leapPeriod.get("start")),end=ms(leapPeriod.get("end")),received=clock.instant().toEpochMilli();metadataCapture(r,"leap-before",start-1,received);metadataCapture(r,"leap-start",start,received);metadataCapture(r,"leap-last",end-1,received);metadataCapture(r,"leap-end",end,received);
        var leapConfig=new ReportInputConfiguration(map("period",leapPeriod,"firstDataCutoff",leapPeriod.get("end"),"supplementDataCutoff",iso(end+14400000)),config().aggregationPolicy(),null);long selected=jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class),sequence=jdbc.queryForObject("SELECT MAX(report_source_seq) FROM rhv_study_event",Long.class);var leap=historicalJobs(leapConfig).executeBounded("facility",leapDate.toString(),c->observations.batchForJobStudent(c,leapPeriod,"student",iso(clock.instant().toEpochMilli()),selected,sequence,new MysqlObservationRepository.BatchLimits(2,100,1000)));assertEquals(Set.of("leap-start","leap-last"),leap.captures().stream().map(x->(String)object(x.get("submission")).get("captureId")).collect(java.util.stream.Collectors.toSet()));
    }

    ReportInputConfiguration historicalConfig(){var p=mutable(period());p.put("serviceDate",DATE.minusDays(1).toString());for(String key:List.of("start","end"))p.put(key,iso(ms(p.get(key))-86400000));return new ReportInputConfiguration(map("period",p,"firstDataCutoff",p.get("end"),"supplementDataCutoff",iso(ms(p.get("end"))+14400000)),config().aggregationPolicy(),null);}
    ReportJobTransactions historicalJobs(ReportInputConfiguration config){return new ReportJobTransactions(jdbc,transactions,clock,()->new ReportJobRegistry("history-source-jobs-v1",List.of(map("jobId","history-source-job","facilityId","facility","serviceDate",config.period().get("serviceDate"),"policyHash",config.policyHash(),"validFrom",iso(INITIAL.toEpochMilli()-172800000),"validUntil",iso(SECOND+3600000)))));}
    Map<String,Object> publishHistoricalRaw(ReportInputConfiguration config){
        var boundary=historicalJobs(config);var input=new MysqlReportInput(boundary,new MysqlRosterHistoryRepository(jdbc),observations,config,new MysqlObservationRepository.BatchLimits(100,100,1000),new MysqlReportInput.AuxiliarySource(){
            public MysqlReportInput.AuxiliarySnapshot read(ReportJobTransactions.Context c,Map<String,Object> p,String cutoff){return new MysqlReportInput.AuxiliarySnapshot(null,List.of(),(String)p.get("start"),List.of());}
            public CapturePlanEventRead.Snapshot captureExecutions(ReportJobTransactions.Context c,ReportInputConfiguration configured,String student,String cutoff){return plans.read(c,configured,student,cutoff);}
        });
        try(var calls=new ReportEvidenceCalls(1)){var engine=new ReportPublicationEngine(new ReportPublicationEngine.Ports(clock,input,new MysqlReportPublicationRepository(jdbc,boundary),new ReportPublicationEngine.Evidence(){public Object resolveMetadata(List<Map<String,Object>> x,ReportEvidenceCalls.Cancellation c){throw new AssertionError("no_photo_fixture");}public Object dispatch(List<Map<String,Object>> x,ReportEvidenceCalls.Cancellation c){throw new AssertionError("no_photo_fixture");}}),calls);var result=engine.run(map("schedule",config.schedule(),"slot","first_22","evidencePolicy",null));assertEquals("published",result.get("status"),result.toString());return ReportRecords.bundle(result.get("bundle"));}
    }
    @Test void historicalRawDoesNotReplaceTodaysGenuineIntervalAndKeepsOriginalReportAndReceipts()throws Exception {
        // An isolated fictional facility exists before both operating days; no roster is backdated.
        var before=Timestamp.from(INITIAL.minusSeconds(172800));jdbc.update("UPDATE rhv_account SET created_at=?",before);jdbc.update("UPDATE rhv_access_grant SET valid_from=?",before);jdbc.update("UPDATE rhv_access_grant SET valid_from=?",before);clock.offset=INITIAL.toEpochMilli()-86400000-System.currentTimeMillis();
        var prior=run();raw(prior);String captureBefore=jdbc.queryForObject("SELECT record_json FROM rhv_capture WHERE capture_id='raw-capture'",String.class),analysisBefore=jdbc.queryForObject("SELECT record_json FROM rhv_observation WHERE observation_id='raw-observation'",String.class);var old=historicalConfig();historicalJobs(old).execute("facility",DATE.minusDays(1).toString(),c->{new MysqlRosterHistoryRepository(jdbc).anchorForJob(c);return null;});clock.advanceTo(FIRST-86400000+1000);var oldBundle=publishHistoricalRaw(old);var oldDoc=records(oldBundle.get("reports")).stream().filter(d->"student".equals(object(d.get("facts")).get("studentId"))).findFirst().orElseThrow();assertEquals(canonical(ratio(1,1)),canonical(object(object(oldDoc.get("facts")).get("metrics")).get("reading_or_writing")));var oldTarget=map("studentId","student","reportId",oldDoc.get("reportId"),"revision",oldDoc.get("revision"));var oldReceipt=confirm(http.login("teacher"),oldTarget);String oldStored=jdbc.queryForObject("SELECT record_json FROM rhv_report_bundle WHERE facility_id='facility' AND service_date=?",String.class,DATE.minusDays(1).toString());
        clock.advanceTo(INITIAL.toEpochMilli());var today=run();var b=batch(today,"after-history",today.anchor,today.anchor+2000);clock.advanceTo(today.anchor+2500);var ack=accepted(today,b);anchor();clock.advanceTo(FIRST+1000);publish();var teacher=http.login("teacher");var idx=index(teacher);var document=object(detail(teacher,target(idx,"student")).get("document"));
        assertEquals("interval-v1",document.get("sourceKind"),"Retained raw captures from another operating day must not select today's mixed branch");assertEquals(canonical(ratio(1,1)),canonical(object(object(object(document.get("facts")).get("summary")).get("metrics")).get("reading_or_writing")));assertTrue(records(object(document.get("sourceManifest")).get("selected")).stream().noneMatch(r->"raw-capture-v1".equals(r.get("sourceKind"))||"raw-observation-v1".equals(r.get("sourceKind"))));
        var j=frozen();var batch=jobs().executeBounded("facility",DATE.toString(),c->observations.batchForJobStudent(c,period(),"student",j.dataCutoff(),j.input().rawWatermark(),j.input().eventMaxSeq(),new MysqlObservationRepository.BatchLimits(1,100,1000)));assertTrue(batch.captures().isEmpty());assertTrue(batch.observations().isEmpty());assertTrue(batch.events().stream().anyMatch(e->prior.active.session().equals(e.get("sessionId"))&&"start".equals(e.get("kind"))));assertTrue(batch.events().stream().anyMatch(e->prior.active.session().equals(e.get("sessionId"))&&"end".equals(e.get("kind"))));
        assertEquals(captureBefore,jdbc.queryForObject("SELECT record_json FROM rhv_capture WHERE capture_id='raw-capture'",String.class));assertEquals(analysisBefore,jdbc.queryForObject("SELECT record_json FROM rhv_observation WHERE observation_id='raw-observation'",String.class));assertEquals(oldStored,jdbc.queryForObject("SELECT record_json FROM rhv_report_bundle WHERE facility_id='facility' AND service_date=?",String.class,DATE.minusDays(1).toString()));assertEquals(oldReceipt,object(http.body(get(teacher,confirmationPath(oldTarget))).get("confirmation")));var duplicate=post(today,BASE,b);assertEquals(200,duplicate.statusCode(),duplicate.body());assertEquals(ack,object(StudyIntervalWire.result(http.body(duplicate)).get("receipt")));
    }

    /** AC13 compatibility fixture only: the same real legacy engine/repository boundary used by
     * ReportConfirmationHttpIntegrationTest, with a new explicit empty raw aggregation fixture.
     * It does not claim historical raw ingestion, photos, inference or a journaled past roster. */
    Map<String,Object> publishLegacyCompatibilityFixture(){
        LocalDate date=DATE.minusDays(1);String cutoff=iso(date.atTime(22,0).toInstant(KST).toEpochMilli());
        var period=map("facilityId","facility","serviceDate",date.toString(),"start",iso(date.atStartOfDay().toInstant(KST).toEpochMilli()),"end",cutoff,"timezone","Asia/Seoul","dayPolicyVersion","legacy-compat-day-v1");
        var schedule=map("period",period,"firstDataCutoff",cutoff,"supplementDataCutoff",iso(ms(cutoff)+14400000));var config=new ReportInputConfiguration(schedule,config().aggregationPolicy(),null);
        String name=jdbc.queryForObject("SELECT display_name FROM rhv_student WHERE facility_id='facility' AND student_id='student'",String.class);
        // Identity/name is shared with current authorization. Historical assignment is deliberately
        // absent from this synthetic roster; current assigned-teacher authority is checked by HTTP.
        var student=map("studentId","student","facilityId","facility","displayName",name,"status","active","teacherAccountIds",List.of());
        var page=map("status","ready","facilityId","facility","snapshotId","legacy-compat-snapshot","rosterVersion","legacy-compat-roster-v1","scopeKey","legacy-compat-facility-scope","effectiveAt",cutoff,"generatedAt",cutoff,"totalCount",1,"offset",0,"limit",100,"nextOffset",null,"items",List.of(student));
        var input=map("period",period,"window",pick(period,"start","end"),"dataCutoff",cutoff,"rosterPages",List.of(page),"sessions",map("status","available","receivedAt",cutoff,"completeFrom",period.get("start"),"events",List.of(),"activeConfirmations",List.of()),"plans",List.of(),"captures",List.of(),"observations",List.of(),"context",List.of(),"policy",config.aggregationPolicy());
        var valid=com.runnershigh.service.aggregation.AggregationInput.validate(input);assertEquals(true,valid.get("ok"),valid.toString());
        var registry=new ReportJobRegistry("legacy-compat-jobs-v1",List.of(map("jobId","legacy-compat-job","facilityId","facility","serviceDate",date.toString(),"policyHash",config.policyHash(),"validFrom",iso(clock.instant().minusSeconds(3600).toEpochMilli()),"validUntil",iso(clock.instant().plusSeconds(3600).toEpochMilli()))));
        var boundary=new ReportJobTransactions(jdbc,transactions,clock,()->registry);var repository=new MysqlReportPublicationRepository(jdbc,boundary);
        try(var calls=new ReportEvidenceCalls(1)){
            var engine=new ReportPublicationEngine(new ReportPublicationEngine.Ports(clock,query->{config.requireRequest(query);return input;},repository,new ReportPublicationEngine.Evidence(){
                public Object resolveMetadata(List<Map<String,Object>> candidates,ReportEvidenceCalls.Cancellation cancellation){throw new AssertionError("legacy_fixture_has_no_images");}
                public Object dispatch(List<Map<String,Object>> intents,ReportEvidenceCalls.Cancellation cancellation){throw new AssertionError("legacy_fixture_has_no_evidence_dispatch");}
            }),calls);
            var result=engine.run(map("schedule",schedule,"slot","first_22","evidencePolicy",null));assertEquals("published",result.get("status"),result.toString());var bundle=ReportRecords.bundle(result.get("bundle"));var document=records(bundle.get("reports")).getFirst();
            assertEquals("no_data",object(document.get("facts")).get("quality"));assertEquals("student-report-"+manifestHash(List.of("facility",date.toString(),"student")),document.get("reportId"));
            assertEquals("raw-full-v1",jdbc.queryForObject("SELECT storage_kind FROM rhv_report_bundle WHERE facility_id='facility' AND service_date=?",String.class,date.toString()));assertEquals("legacy-report-v1",jdbc.queryForObject("SELECT payload_schema FROM rhv_report_student WHERE facility_id='facility' AND service_date=?",String.class,date.toString()));
            assertEquals("bounded-v1",jdbc.queryForObject("SELECT writer_kind FROM rhv_report_day WHERE facility_id='facility' AND service_date=?",String.class,DATE.toString()));assertEquals(2,jdbc.queryForObject("SELECT latest_revision FROM rhv_report_day WHERE facility_id='facility' AND service_date=?",Long.class,DATE.toString()));
            return map("facilityId","facility","serviceDate",date.toString(),"studentId","student","reportId",document.get("reportId"),"revision",document.get("revision"));
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="RHV_INTERVAL_REPORT_CHROME",matches="1")
    void nativeChromeUsesActualAppPublicationsConfirmationAndJournaledScopeRevocation()throws Exception {
        // This new isolated database starts empty; this case explicitly declares full operating-day
        // catalog completeness. The default six cases retain their later partial-history anchor.
        String fullCatalog=(String)period().get("start");
        var r=run();var prepared=prepare(r,MODEL);
        var candidateBatch=StudyIntervalHttpMysqlTest.mutable(batch(r,"chrome",r.anchor,r.anchor+2000));
        candidateBatch.put("candidates",List.of(map(
                "evidenceId","chrome-local-photo-reference","captureId","chrome-local-capture",
                "contentHash","d".repeat(64),"mimeType","image/jpeg","byteSize",100,
                "capturedAt",iso(r.anchor),"reason","phone_interaction_observed","episodeKey","chrome-fixture-reference")));
        var b=StudyIntervalWire.batch(candidateBatch);clock.advanceTo(r.anchor+2500);sync(r,envelope(r,b,List.of(b),prepared,"chrome-recent"),201);raw(run("other"));anchor();clock.advanceTo(FIRST+1000);
        assertEquals("published",developmentJob(fullCatalog).runDue().getFirst().get("status"));
        var next=revision(b,"chrome-r2");next.put("sessionState","end_unknown");accepted(r,StudyIntervalWire.batch(next));clock.advanceTo(SECOND+1000);assertEquals("published",developmentJob(fullCatalog).runDue().getFirst().get("status"));
        var teacher=http.login("teacher");var quiet=object(object(detail(teacher,target(index(teacher),"quiet")).get("document")).get("facts"));assertEquals("no_data",quiet.get("quality"));assertEquals("not_started",quiet.get("sessionState"));assertFalse(strings(quiet.get("limitations")).contains("incomplete_session_history"));
        var legacyTarget=publishLegacyCompatibilityFixture();String legacyDate=(String)legacyTarget.get("serviceDate"),legacyRoot="/api/reports/facility/"+legacyDate;var legacyIndex=get(teacher,legacyRoot+"/index");assertEquals(200,legacyIndex.statusCode(),legacyIndex.body());assertEquals("legacy",http.body(legacyIndex).get("status"));
        var legacyExact=get(teacher,legacyRoot+"/students/student/"+legacyTarget.get("reportId")+"/revisions/"+legacyTarget.get("revision"));assertEquals(200,legacyExact.statusCode(),legacyExact.body());assertEquals("available",http.body(legacyExact).get("status"));assertEquals(legacyTarget.get("reportId"),records(object(http.body(legacyExact).get("report")).get("reports")).getFirst().get("reportId"));
        assertEquals("unconfirmed",http.body(get(teacher,confirmationPath(legacyTarget))).get("status"));String legacyStored=jdbc.queryForObject("SELECT record_json FROM rhv_report_bundle WHERE facility_id='facility' AND service_date=?",String.class,legacyDate);

        var root=java.nio.file.Path.of("..").toAbsolutePath().normalize();var output=java.nio.file.Path.of(Objects.requireNonNull(System.getenv("RHV_INTERVAL_REPORT_CHROME_OUTPUT"))).toAbsolutePath().normalize();java.nio.file.Files.createDirectories(output);java.nio.file.Files.writeString(output.resolve("legacy-fixture.json"),encode(map("target",legacyTarget,"source","explicit synthetic empty raw AggregationInput; actual ReportPublicationEngine + genuine ReportJobTransactions + MysqlReportPublicationRepository","scope","AC13 storage/query/exact confirmation compatibility; no historical ingestion/photo/inference claim","storageKind","raw-full-v1","payloadSchema","legacy-report-v1")));java.nio.file.Files.deleteIfExists(output.resolve("revoke-request"));java.nio.file.Files.deleteIfExists(output.resolve("revoke-complete"));
        var builder=new ProcessBuilder(Objects.requireNonNull(System.getenv("RHV_CHROME_NODE")),root.resolve("backend/src/test/browser/interval-report-chrome.mjs").toString(),root.resolve("frontend").toString(),Integer.toString(port),DATE.toString(),output.toString(),legacyDate,encode(legacyTarget));builder.environment().put("RHV_BROWSER_FIXTURE_PASSWORD",CaptureClockHttpIntegrationTest.PASSWORD);builder.redirectErrorStream(true).redirectOutput(output.resolve("process.log").toFile());var process=builder.start();boolean revoked=false;long deadline=System.nanoTime()+Duration.ofMinutes(3).toNanos();
        try {
            while(process.isAlive()&&System.nanoTime()<deadline){
                if(!revoked&&java.nio.file.Files.exists(output.resolve("revoke-request"))){new TransactionTemplate(transactions).executeWithoutResult(tx->{long rev=jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE",Long.class);var history=new MysqlRosterHistoryRepository(jdbc);history.beforeMutation(rev,clock.instant());assertEquals(1,jdbc.update("DELETE FROM rhv_access_grant WHERE assignment_id='assignment-student'"));jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0");history.afterMutation(rev+1,clock.instant());});revoked=true;java.nio.file.Files.writeString(output.resolve("revoke-complete"),"committed\n");}
                Thread.sleep(50);
            }
            assertFalse(process.isAlive(),"native Chrome probe timed out");assertEquals(0,process.exitValue(),"See native Chrome result.json/process.log under requested output directory");assertTrue(revoked);assertEquals("pass",object(json(java.nio.file.Files.readString(output.resolve("result.json")))).get("status"));assertEquals(3,rows("rhv_report_confirmation"));assertEquals(0,rows("rhv_evidence_asset"));assertEquals(0,rows("rhv_interval_evidence_selection"));assertEquals(legacyStored,jdbc.queryForObject("SELECT record_json FROM rhv_report_bundle WHERE facility_id='facility' AND service_date=?",String.class,legacyDate));
        } finally {if(process.isAlive()){process.destroy();if(!process.waitFor(5,java.util.concurrent.TimeUnit.SECONDS))process.destroyForcibly();}}
    }
}


/** Exercises interval-only reporting against the final physical schema and production bean conditions. */
@Testcontainers
@org.springframework.test.annotation.DirtiesContext(classMode=org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@Import(IntervalReportSourceHttpMysqlTest.Clocks.class)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.hikari.maximum-pool-size=5","server.servlet.session.timeout=72h","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=5",
    "rhv.devices.connection-lease=24h","rhv.capture-streams.binding-ttl=24h","rhv.capture-clock.profile-validity=24h",
    "rhv.capture-clock.max-round-trip-ms=10000","rhv.capture-clock.max-commit-delay-ms=10000","rhv.capture-clock.max-uncertainty-ms=10000",
    "rhv.observation-intake.max-uncertainty-ms=20000","rhv.observation-intake.frame-timing-budget-ms=10",
    "rhv.capture-plan-policies.enabled=true","rhv.capture-plan-policies.max-json-bytes=4096","rhv.capture-plan-policies.max-concurrent-requests=8",
    "rhv.capture-plan-policies.request-timeout=5s","rhv.capture-plan-policies.max-policies=100","rhv.capture-plan-policies.max-requests=100",
    "rhv.capture-plan-events.enabled=true","rhv.capture-plan-events.max-records=200","rhv.capture-plan-events.max-report-rows=200",
    "rhv.study-intervals.enabled=true","rhv.study-intervals.max-json-bytes=1048576","rhv.study-intervals.max-concurrent-requests=8","rhv.study-intervals.request-timeout=5s",
    "rhv.study-intervals.max-intervals-per-day=500","rhv.study-intervals.max-revisions-per-interval=10","rhv.study-intervals.max-stored-bytes-per-day=8000000",
    "rhv.study-intervals.max-read-rows=500","rhv.study-intervals.max-read-bytes=8000000","rhv.study-intervals.max-recent-receipts-per-day=500"
})
class ConsolidatedReportHttpMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
        .withCommand("--skip-log-bin").withDatabaseName("consolidated_report_http").withUsername("test").withPassword("fixture-only")
        .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");

    @DynamicPropertySource static void settings(DynamicPropertyRegistry registry){
        IntervalReportSourceHttpMysqlTest.jdbcSettings(registry,MYSQL);
    }

    @Autowired org.springframework.context.ConfigurableApplicationContext context;

    @Test void publishesFirstAndSupplementAndKeepsOriginalConfirmationWithoutLegacyStorage()throws Exception {
        var fixture=new IntervalReportSourceHttpMysqlTest();
        context.getAutowireCapableBeanFactory().autowireBean(fixture);
        assertNull(fixture.observations);
        assertTrue(context.getBeansOfType(ObservationIntakeController.class).isEmpty());
        assertEquals(38,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_type='BASE TABLE'",Long.class));
        fixture.seed(false);
        fixture.predecessorArrivingAfter22OnlyJoinsTheRenewedEpisodeInThe02Report();
    }

    @Test
    void reportSelectionRelaysOnlyTheBoundDevicePhotoWithThePublishedDigest() throws Exception {
        var fixture = new IntervalReportSourceHttpMysqlTest();
        context.getAutowireCapableBeanFactory().autowireBean(fixture);
        fixture.seed(false);
        var authorizedAt = Timestamp.from(fixture.clock.instant().minusSeconds(60));
        fixture.jdbc.update("INSERT INTO rhv_account VALUES ('admin','admin.login',?,'active',1,?)",
                fixture.encoder.encode(CaptureClockHttpIntegrationTest.PASSWORD), authorizedAt);
        fixture.jdbc.update("""
                INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,valid_from)
                VALUES ('membership','report-photo-admin','admin','facility','facility_admin',?)
                """, authorizedAt);
        var run = fixture.run();
        byte[] photo;
        try (var output = new ByteArrayOutputStream()) {
            var image = new BufferedImage(3, 3, BufferedImage.TYPE_INT_RGB);
            assertTrue(ImageIO.write(image, "jpeg", output));
            photo = output.toByteArray();
        }
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(photo));
        var batch = new LinkedHashMap<>(fixture.batch(run, "report-relay", run.anchor(), run.anchor() + 2_000));
        batch.put("candidates", List.of(map("evidenceId", "report-image", "captureId", "report-capture",
                "contentHash", expected, "mimeType", "image/jpeg", "byteSize", photo.length,
                "capturedAt", iso(run.anchor()), "reason", "phone_interaction_observed", "episodeKey", "report-relay-episode")));
        fixture.clock.advanceTo(run.anchor() + 2_500);
        fixture.accepted(run, StudyIntervalWire.batch(batch));
        fixture.anchor();
        fixture.clock.advanceTo(IntervalReportSourceHttpMysqlTest.FIRST + 1_000);
        fixture.publish();
        var admin = fixture.http.login("admin");
        var published = fixture.target(fixture.index(admin), "student");
        String api = "/api/local-photos";
        var selection = map("kind", "report", "facilityId", "facility", "studentId", "student",
                "serviceDate", IntervalReportSourceHttpMysqlTest.DATE.toString(), "reportId", published.get("reportId"),
                "revision", published.get("revision"), "evidenceId", "report-image");
        var created = fixture.http.post(admin, api + "/requests", selection);
        assertEquals(201, created.statusCode(), created.body());
        String requestId = (String) fixture.http.body(created).get("requestId");
        var origin = "http://127.0.0.1:" + fixture.port;
        var view = admin.http().sendAsync(HttpRequest.newBuilder(URI.create(origin + api + "/requests/" + requestId + "/view"))
                .header("Sec-Fetch-Site", "same-origin").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        var student = run.active().client();
        var device = map("facilityId", "facility", "studentId", "student", "deviceId", run.active().device());
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        HttpResponse<String> offer;
        do {
            offer = fixture.http.post(student, api + "/device/poll", device);
            if (offer.statusCode() == 204) Thread.sleep(50);
        } while (offer.statusCode() == 204 && System.nanoTime() < deadline);
        assertEquals(200, offer.statusCode(), offer.body());
        assertEquals(expected, fixture.http.body(offer).get("expectedHash"));
        assertEquals("report-capture", fixture.http.body(offer).get("captureId"));
        var upload = HttpRequest.newBuilder(URI.create(origin + api + "/device/" + requestId + "/image"))
                .header("Content-Type", "image/jpeg").header("X-CSRF-TOKEN", fixture.http.csrf(student));
        byte[] other = photo.clone();
        other[20] ^= 1;
        var rejected = student.http().send(upload.POST(HttpRequest.BodyPublishers.ofByteArray(other)).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(422, rejected.statusCode());
        var submitted = student.http().send(upload.POST(HttpRequest.BodyPublishers.ofByteArray(photo)).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(204, submitted.statusCode());
        var shown = view.get(5, TimeUnit.SECONDS);
        assertEquals(200, shown.statusCode());
        assertArrayEquals(photo, shown.body());
    }
}
