package com.runnershigh.service.observations;

import java.net.http.HttpResponse;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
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

/** Real teacher HTTP session + MySQL, reusing the accepted student sender fixture. */
@Testcontainers
@Import(StudyIntervalHttpMysqlTest.Clocks.class)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.flyway.target=44","spring.datasource.hikari.maximum-pool-size=5","server.servlet.session.timeout=72h","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=5",
    "rhv.devices.connection-lease=1h","rhv.capture-streams.binding-ttl=1h","rhv.capture-clock.profile-validity=1h",
    "rhv.capture-clock.max-round-trip-ms=10000","rhv.capture-clock.max-commit-delay-ms=10000","rhv.capture-clock.max-uncertainty-ms=10000",
    "rhv.observation-intake.max-uncertainty-ms=20000","rhv.observation-intake.frame-timing-budget-ms=10",
    "rhv.capture-plan-policies.enabled=true","rhv.capture-plan-policies.max-json-bytes=4096","rhv.capture-plan-policies.max-concurrent-requests=8",
    "rhv.capture-plan-policies.request-timeout=5s","rhv.capture-plan-policies.max-policies=100","rhv.capture-plan-policies.max-requests=100",
    "rhv.capture-plan-events.enabled=true","rhv.capture-plan-events.max-records=200","rhv.capture-plan-events.max-report-rows=200",
    "rhv.interval-evidence.enabled=true","rhv.evidence.enabled=true","rhv.evidence.max-image-bytes=4096","rhv.evidence.max-concurrent-uploads=2","rhv.evidence.request-timeout=5s",
    "rhv.evidence.max-metadata-bytes=8192","rhv.evidence.max-concurrent-metadata-requests=4","rhv.evidence.server-retention-policy-version=wi06-read-evidence-fixture-v1","rhv.evidence.request-ttl=1h",
    "rhv.study-intervals.enabled=true","rhv.study-intervals.max-json-bytes=1048576","rhv.study-intervals.max-concurrent-requests=8","rhv.study-intervals.request-timeout=5s",
    "rhv.study-intervals.max-intervals-per-day=500","rhv.study-intervals.max-revisions-per-interval=10","rhv.study-intervals.max-stored-bytes-per-day=8000000",
    "rhv.study-intervals.max-read-rows=500","rhv.study-intervals.max-read-bytes=8000000","rhv.study-intervals.max-recent-receipts-per-day=500"
})

class TeacherStudyIntervalReadHttpMysqlTest {
    @Container static final MySQLContainer MYSQL=StudyIntervalHttpMysqlTest.MYSQL;
    @TempDir static Path privatePhotoRoot;
    @DynamicPropertySource static void settings(DynamicPropertyRegistry properties){StudyIntervalHttpMysqlTest.settings(properties);properties.add("rhv.evidence.private-root",()->{try{return privatePhotoRoot.toRealPath().resolve("photos").toString();}catch(IOException invalid){throw new IllegalStateException("fixture_private_root");}});}
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;@Autowired PasswordEncoder encoder;@Autowired StudyIntervalHttpMysqlTest.OffsetClock clock;
    @Autowired com.runnershigh.service.access.SessionBoundTransactions sessions;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean MysqlStudyIntervalRepository intervals;
    @Autowired StudyIntervalPolicyRegistry policies;
    @Autowired ObservationIntakePolicy intake;
    @Autowired org.springframework.context.ApplicationContext applicationContext;
    StudyIntervalHttpMysqlTest sender;CaptureClockHttpIntegrationTest http;
    String day(){return StudyIntervalHttpMysqlTest.DATE.toString();}
    String path(){return "/api/study-observations/facility/"+day();}
    @BeforeEach void seed(){sender=new StudyIntervalHttpMysqlTest();sender.port=port;sender.jdbc=jdbc;sender.encoder=encoder;sender.clock=clock;sender.seed();http=sender.http;jdbc.update("UPDATE rhv_student SET display_name='교사 담당 이름' WHERE student_id='student'");}
    void assign(String student){jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment',?, 'teacher','facility',?,?,NULL)","assignment-"+student,student,Timestamp.from(clock.instant().minusSeconds(30)));}
    HttpResponse<String> get(CaptureClockHttpIntegrationTest.Client client,String route)throws Exception{return http.send(client,"GET",route,null,null,null);}
    Map<String,Object> read(CaptureClockHttpIntegrationTest.Client client,String route,int status)throws Exception{var response=get(client,route);assertEquals(status,response.statusCode(),response.body());assertTrue(response.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));return http.body(response);}
    Map<String,Object> detail(CaptureClockHttpIntegrationTest.Client client)throws Exception{return read(client,path()+"/students/student?queryVersion=1",200);}
    @Test void emptyTeacherScopeIsNormalAndNamedNoDataStillHasFullAxis()throws Exception {
        var teacher=http.login("teacher");var empty=read(teacher,path()+"?queryVersion=1",200);assertEquals("available",empty.get("status"));assertEquals("assigned_students",empty.get("scope"));assertTrue(records(empty.get("students")).isEmpty());
        assign("student");var page=read(teacher,path()+"?queryVersion=1",200);assertEquals("교사 담당 이름",records(page.get("students")).getFirst().get("displayName"));var detail=detail(teacher);var observation=object(detail.get("observation"));assertEquals("not_received",observation.get("baseStatus"));assertNull(observation.get("analysis"));assertEquals(88,records(observation.get("buckets")).size());assertEquals("not_received",object(observation.get("recent")).get("status"));assertNull(observation.get("focusValue"));
        jdbc.update("INSERT INTO rhv_account VALUES('teacher-other','teacher-other.login',?,'active',1,?)",CaptureClockHttpIntegrationTest.passwordHash,Timestamp.from(clock.instant().minusSeconds(10)));jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','membership-teacher-other','teacher-other','facility','teacher',NULL,?,NULL)",Timestamp.from(clock.instant().minusSeconds(10)));var otherTeacher=http.login("teacher-other");assertTrue(records(read(otherTeacher,path()+"?queryVersion=1",200).get("students")).isEmpty());read(otherTeacher,path()+"/students/student?queryVersion=1",403);
        read(teacher,path()+"/students/other?queryVersion=1",403);read(teacher,"/api/study-observations/another/"+day()+"?queryVersion=1",403);
        assertEquals("policy_unavailable",read(teacher,"/api/study-observations/facility/"+StudyIntervalHttpMysqlTest.DATE.plusDays(1)+"?queryVersion=1",200).get("status"));
    }
    @Test void genuineSyncRemainsQueryableWithoutDeviceAndCorrectionMarksCacheStale()throws Exception {
        assign("student");var run=sender.run();var prepared=sender.prepare(run,StudyIntervalHttpMysqlTest.MODEL);var b=sender.batch(run,"teacher-read",run.anchor(),run.anchor()+2000);clock.advanceTo(run.anchor()+2500);
        sender.sync(run,sender.envelope(run,b,List.of(b),prepared,"teacher-recent"),201);var teacher=http.login("teacher");var initial=detail(teacher);var o=object(initial.get("observation"));assertEquals("received",o.get("baseStatus"));assertEquals(false,object(o.get("recent")).get("sourceStale"));assertEquals(canonical(b.get("summary")),canonical(object(o.get("analysis")).get("summary")));String firstReceived=(String)o.get("latestReceivedAt");
        // A distinct accepted revision is a current-source change, regardless of wall-clock age.
        var changed=StudyIntervalHttpMysqlTest.mutable(b);changed.put("revision",2);changed.put("batchId","teacher-corrected");changed.put("previousRevisionHash",com.runnershigh.service.intervals.StudyIntervalWire.contentHash(b));changed.put("limitations",List.of("late_revision"));
        clock.advanceTo(run.anchor()+3500);
        var corrected=sender.post(run,"/api/study-intervals",changed);assertEquals(201,corrected.statusCode(),corrected.body());
        run.active().client().http().close(); // The sending device has stopped; teacher reads only persisted server data.
        var after=object(detail(teacher).get("observation"));assertEquals(true,object(after.get("recent")).get("sourceStale"));assertTrue(compare(after.get("latestReceivedAt"),firstReceived)>0);assertEquals(2L,countValue(object(records(records(after.get("buckets")).stream().filter(bucket->!records(bucket.get("parts")).isEmpty()).findFirst().orElseThrow().get("parts")).getFirst().get("source")).get("revision")));
    }
    @Test void recentCommittedAfterPinnedQueryAtDoesNotHideReceivedBase()throws Exception {recentCommittedAfterPinnedQueryAt(false);}
    @Test void replacingCurrentCacheAfterPinnedQueryAtDoesNotFabricateOlderSnapshot()throws Exception {recentCommittedAfterPinnedQueryAt(true);}
    void recentCommittedAfterPinnedQueryAt(boolean existing)throws Exception {
        assign("student");var run=sender.run();var prepared=sender.prepare(run,StudyIntervalHttpMysqlTest.MODEL);var b=sender.batch(run,"recent-cutoff",run.anchor(),run.anchor()+2000);clock.advanceTo(run.anchor()+2500);assertEquals(201,sender.post(run,"/api/study-intervals",b).statusCode());
        if(existing)sender.sync(run,sender.envelope(run,b,List.of(b),prepared,"before-query"),200);
        var teacher=http.login("teacher");var initial=detail(teacher);var baseBefore=jdbc.queryForList("SELECT * FROM rhv_study_interval_revision ORDER BY row_id");
        var baseRead=new java.util.concurrent.CountDownLatch(1);var resume=new java.util.concurrent.CountDownLatch(1);var once=new java.util.concurrent.atomic.AtomicBoolean();var queryAt=new java.util.concurrent.atomic.AtomicReference<String>();
        org.mockito.Mockito.doAnswer(invocation->{var result=invocation.callRealMethod();if(once.compareAndSet(false,true)){queryAt.set(invocation.getArgument(3));baseRead.countDown();assertTrue(resume.await(10,java.util.concurrent.TimeUnit.SECONDS),"race writer did not finish");}return result;}).when(intervals).asOf(org.mockito.ArgumentMatchers.any(com.runnershigh.service.access.SessionBoundTransactions.Context.class),org.mockito.ArgumentMatchers.anyMap(),org.mockito.ArgumentMatchers.eq("student"),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyLong());
        try(var pool=java.util.concurrent.Executors.newSingleThreadExecutor()){
            var reading=pool.submit(()->get(teacher,path()+"/students/student?queryVersion=1"));Map<String,Object> acknowledged;
            try {assertTrue(baseRead.await(10,java.util.concurrent.TimeUnit.SECONDS),"teacher did not pin base");clock.advanceTo(ms(queryAt.get())+5);var written=sender.sync(run,sender.envelope(run,b,List.of(b),prepared,"after-query"),200);acknowledged=object(object(written.get("recentState")).get("receipt"));assertTrue(compare(acknowledged.get("receivedAt"),queryAt.get())>0);}finally{resume.countDown();}
            var response=reading.get(15,java.util.concurrent.TimeUnit.SECONDS);String output=System.getProperty("rhv.wi06.recent-cutoff-output");if(output!=null){var file=Path.of(output).resolve("race-"+(existing?"replaced":"first")+".json");java.nio.file.Files.createDirectories(file.getParent());java.nio.file.Files.writeString(file,encode(map("queryAt",queryAt.get(),"lateReceipt",acknowledged,"httpStatus",response.statusCode(),"body",http.body(response))));}
            assertEquals(200,response.statusCode(),response.body());var result=http.body(response);assertEquals(queryAt.get(),result.get("queryAt"));var observed=object(result.get("observation"));assertEquals("received",observed.get("baseStatus"));assertEquals(object(initial.get("observation")).get("analysis"),observed.get("analysis"));assertEquals(map("status","not_received"),observed.get("recent"));assertNull(observed.get("focusValue"));assertEquals(canonical(baseBefore),canonical(jdbc.queryForList("SELECT * FROM rhv_study_interval_revision ORDER BY row_id")));
            var next=object(object(detail(teacher).get("observation")).get("recent"));assertEquals("available",next.get("status"));assertEquals("after-query",object(next.get("snapshot")).get("snapshotId"));assertEquals(canonical(acknowledged),canonical(next.get("receipt")));assertEquals(false,next.get("sourceStale"));
            if(existing)assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_recent WHERE snapshot_id='before-query'",Integer.class));
        }
    }
    @Test void keysetDirectoryChangeRevocationExpiryAndStrictQueriesFailClosed()throws Exception {
        assign("student");assign("other");var teacher=http.login("teacher");var first=read(teacher,path()+"?queryVersion=1&limit=1",200);String after=(String)object(first.get("page")).get("nextAfter");assertNotNull(after);String version=(String)first.get("directoryVersion");
        var second=read(teacher,path()+"?queryVersion=1&limit=1&after="+after+"&directoryVersion="+version,200);assertEquals(1,records(second.get("students")).size());assertNotEquals(records(first.get("students")).getFirst().get("studentId"),records(second.get("students")).getFirst().get("studentId"));
        for(String query:List.of("queryVersion=1&limit=51","queryVersion=1&after=student","queryVersion=1&queryVersion=1","queryVersion=1&revision=1","queryVersion=2"))read(teacher,path()+"?"+query,400);
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0");assertEquals("scope_changed",read(teacher,path()+"?queryVersion=1&limit=1&after="+after+"&directoryVersion="+version,409).get("status"));
        jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment' AND student_id='student'");jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0");read(teacher,path()+"/students/student?queryVersion=1",403);
        read(http.login("student"),path()+"?queryVersion=1",403);read(http.client(),path()+"?queryVersion=1",401);
        jdbc.update("UPDATE SPRING_SESSION SET EXPIRY_TIME=0 WHERE PRINCIPAL_NAME='teacher'");assertEquals(401,get(teacher,path()+"?queryVersion=1").statusCode());
    }
    @Test void corruptedStoredPayloadNeverBecomesEmptyOrNormalObservation()throws Exception {
        assign("student");var run=sender.run();var b=sender.batch(run,"tamper",run.anchor(),run.anchor()+2000);clock.advanceTo(run.anchor()+2500);var accepted=sender.post(run,"/api/study-intervals",b);assertEquals(201,accepted.statusCode(),accepted.body());var teacher=http.login("teacher");assertEquals("not_received",object(object(detail(teacher).get("observation")).get("recent")).get("status"));
        jdbc.update("UPDATE rhv_study_interval_revision SET packed_payload=X'000102'");var failed=read(teacher,path()+"/students/student?queryVersion=1",503);assertEquals("retryable_error",failed.get("status"));assertFalse(failed.containsKey("observation"));
    }
    @Test void genuineReadCapabilityRejectsRowAndByteBudgetsExplicitly()throws Exception {
        assign("student");var run=sender.run();var first=sender.batch(run,"budget-one",run.anchor(),run.anchor()+2000);clock.advanceTo(run.anchor()+2500);assertEquals(201,sender.post(run,"/api/study-intervals",first).statusCode());
        var second=sender.batch(run,"budget-two",run.anchor()+20000,run.anchor()+22000);clock.advanceTo(run.anchor()+22500);assertEquals(201,sender.post(run,"/api/study-intervals",second).statusCode());
        var teacher=http.login("teacher");var authenticated=http.body(get(teacher,"/api/auth/session"));String sessionId=jdbc.queryForObject("SELECT SESSION_ID FROM SPRING_SESSION WHERE PRINCIPAL_NAME='teacher'",String.class);
        var actor=new com.runnershigh.service.auth.AccountPrincipal("teacher","teacher.login",1,Instant.parse((String)authenticated.get("authenticatedAt")));
        for(var limits:List.of(new com.runnershigh.service.teacherobservations.SessionStudyIntervalReadService.ReadLimits(1,8000000),new com.runnershigh.service.teacherobservations.SessionStudyIntervalReadService.ReadLimits(500,1))) {
            var service=new com.runnershigh.service.teacherobservations.SessionStudyIntervalReadService(sessions,jdbc,intervals,policies,limits,intake);
            var result=service.read(actor,new org.springframework.mock.web.MockHttpSession(null,sessionId),"facility",day(),"student",null,1,null);
            assertEquals("retryable_error",result.get("status"));assertEquals("capacity_exceeded",result.get("reason"));assertFalse(result.containsKey("observation"));
        }
    }
    @Test void dailyAlternating2160SurvivesActualHttpSharedCodecAndFrontendTransport()throws Exception {
        assign("student");var run=sender.run();var prepared=sender.prepare(run,StudyIntervalHttpMysqlTest.MODEL);var period=object(object(prepared.get("policy")).get("period"));
        var template=sender.batch(run,"capacity-template",run.anchor(),run.anchor()+2000);
        var batches=com.runnershigh.service.teacherobservations.TeacherObservationCapacityFixture.alternating(template,period,2160,20_000);
        clock.advanceTo(ms(period.get("start"))+43_200_000+1000);
        var authenticated=http.body(get(run.active().client(),"/api/auth/session"));String sessionId=jdbc.queryForObject("SELECT SESSION_ID FROM SPRING_SESSION WHERE PRINCIPAL_NAME='student'",String.class);
        var actor=new com.runnershigh.service.auth.AccountPrincipal("student","student.login",1,Instant.parse((String)authenticated.get("authenticatedAt")));
        var entry=policies.forFacilityDate("facility",day());var provenance=new MysqlStudyIntervalRepository.Acceptance(entry.report().policyHash(),(String)object(prepared.get("policy")).get("modelRegistryVersion"));
        // Seed codec-checked historical compact rows through genuine scoped repository transactions; this is not an intake/time-proof test.
        sessions.executeConcurrent(actor,new org.springframework.mock.web.MockHttpSession(null,sessionId),"observation.write","facility","student",ctx->{
            for(var b:batches)assertEquals("accepted",intervals.accept(ctx,b,provenance).get("status"));
            var last=batches.subList(batches.size()-2,batches.size());var snapshot=com.runnershigh.service.intervals.StudyIntervalSyncWire.buildRecent(map("snapshotId","capacity-recent","scope",pick(object(template.get("scope")),"facilityId","studentId","deviceId"),"policyHash",prepared.get("policyHash")),last.stream().map(b->map("batch",b,"contentHash",com.runnershigh.service.intervals.StudyIntervalWire.contentHash(b))).toList(),object(prepared.get("policy")).get("recentAnalysisPolicy"));
            assertEquals("accepted",intervals.acceptRecent(ctx,snapshot).get("status"));return true;
        });
        var sourceBefore=jdbc.queryForList("SELECT batch_id,content_hash,canonical_bytes,packed_payload FROM rhv_study_interval_revision ORDER BY row_id");var teacher=http.login("teacher");
        var response=get(teacher,path()+"/students/student?queryVersion=1");assertEquals(200,response.statusCode(),response.body());var body=http.body(response);var observation=object(body.get("observation"));
        assertEquals(2160,records(object(observation.get("analysis")).get("episodes")).size());assertEquals(2160L,countValue(object(object(object(observation.get("analysis")).get("summary")).get("counts")).get("observationsReceived")));assertEquals("available",object(observation.get("recent")).get("status"));
        assertEquals(canonical(sourceBefore),canonical(jdbc.queryForList("SELECT batch_id,content_hash,canonical_bytes,packed_payload FROM rhv_study_interval_revision ORDER BY row_id")));
        var root=Path.of("..").toAbsolutePath().normalize();String output=System.getProperty("rhv.wi06.capacity-output");var jsonFile=output==null?privatePhotoRoot.resolve("server-http-2160.json"):Path.of(output).resolve("server-http-2160.json");java.nio.file.Files.createDirectories(jsonFile.getParent());java.nio.file.Files.writeString(jsonFile,response.body());
        var process=new ProcessBuilder(System.getProperty("rhv.wi06.node","node"),"--experimental-transform-types",root.resolve("frontend/src/teacher-observations/capacity-bridge.mjs").toString(),jsonFile.toString()).directory(root.toFile()).redirectErrorStream(true).start();boolean done=process.waitFor(30,java.util.concurrent.TimeUnit.SECONDS);if(!done)process.destroyForcibly();assertTrue(done,"codec/transport bridge timed out");String log=new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);assertEquals(0,process.exitValue(),log);
    }
    @Test void dailyResponseBeyondRepresentationBudgetIsExplicitCapacityWithoutChangingOriginalRows()throws Exception {
        assign("student");var run=sender.run();var prepared=sender.prepare(run,StudyIntervalHttpMysqlTest.MODEL);var period=object(object(prepared.get("policy")).get("period"));
        var batches=com.runnershigh.service.teacherobservations.TeacherObservationCapacityFixture.alternating(sender.batch(run,"capacity-template",run.anchor(),run.anchor()+2000),period,10080,5000);
        clock.advanceTo(ms(period.get("start"))+50_400_000+1000);
        var authenticated=http.body(get(run.active().client(),"/api/auth/session"));String sessionId=jdbc.queryForObject("SELECT SESSION_ID FROM SPRING_SESSION WHERE PRINCIPAL_NAME='student'",String.class);
        var actor=new com.runnershigh.service.auth.AccountPrincipal("student","student.login",1,Instant.parse((String)authenticated.get("authenticatedAt")));
        var entry=policies.forFacilityDate("facility",day());var provenance=new MysqlStudyIntervalRepository.Acceptance(entry.report().policyHash(),(String)object(prepared.get("policy")).get("modelRegistryVersion"));
        sessions.executeConcurrent(actor,new org.springframework.mock.web.MockHttpSession(null,sessionId),"observation.write","facility","student",ctx->{for(var b:batches)assertEquals("accepted",intervals.accept(ctx,b,provenance).get("status"));return true;});
        var before=jdbc.queryForList("SELECT batch_id,content_hash,canonical_bytes,packed_payload FROM rhv_study_interval_revision ORDER BY row_id");assertEquals(56,before.size());
        long sourceBytes=jdbc.queryForObject("SELECT SUM(canonical_bytes+OCTET_LENGTH(packed_payload)) FROM rhv_study_interval_revision",Long.class);assertTrue(sourceBytes<8_000_000,"fixture must fit the existing input byte budget");
        var response=read(http.login("teacher"),path()+"/students/student?queryVersion=1",503);assertEquals(map("status","retryable_error","reason","capacity_exceeded"),response);
        assertEquals(canonical(before),canonical(jdbc.queryForList("SELECT batch_id,content_hash,canonical_bytes,packed_payload FROM rhv_study_interval_revision ORDER BY row_id")));
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="rhv.wi06.chrome-probe",matches="true")
    void actualChromeAppUsesRealServerAndClearsAfterAssignmentRevocation()throws Exception {
        assign("student");var run=sender.run();var prepared=sender.prepare(run,StudyIntervalHttpMysqlTest.MODEL);var b=sender.batch(run,"chrome-read",run.anchor(),run.anchor()+2000);clock.advanceTo(run.anchor()+2500);
        sender.sync(run,sender.envelope(run,b,List.of(b),prepared,"chrome-recent"),201);run.active().client().http().close();
        var control=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        control.createContext("/revoke",exchange->{jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment' AND account_id='teacher'");jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0");exchange.sendResponseHeaders(204,-1);exchange.close();});control.start();
        try {
            var root=java.nio.file.Path.of("..").toAbsolutePath().normalize();var script=root.resolve("frontend/src/teacher-observations/chrome-probe.mjs");
            var supplied=System.getenv("RHV_STUDY_OBSERVATIONS_CHROME_OUTPUT");java.nio.file.Path out;
            if(supplied==null||supplied.isBlank()){
                var runs=root.resolve(".local/wi06-browser-runs");java.nio.file.Files.createDirectories(runs);out=java.nio.file.Files.createTempDirectory(runs,"run-");
            }else{
                out=java.nio.file.Path.of(supplied).toAbsolutePath().normalize();java.nio.file.Files.createDirectories(out);
                try(var existing=java.nio.file.Files.list(out)){assertTrue(existing.findAny().isEmpty(),"native output directory must be empty to preserve earlier evidence");}
            }
            var diagnosticTeacher=http.login("teacher");var observationResponse=get(diagnosticTeacher,path()+"/students/student?queryVersion=1");var photoResponse=get(diagnosticTeacher,"/api/interval-evidence/facility/"+day()+"/students/student");
            var mappings=applicationContext.getBean("requestMappingHandlerMapping",org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class).getHandlerMethods().entrySet().stream().filter(entry->entry.getValue().getBeanType().getName().equals("com.runnershigh.service.evidence.TeacherIntervalEvidenceController")).map(entry->entry.getKey().toString()).toList();
            java.nio.file.Files.writeString(out.resolve("fixture-dependency-trace.json"),encode(map("schemaVersion",1,"registeredPhotoHandlers",mappings,"observationStatus",observationResponse.statusCode(),"observationBody",http.body(observationResponse),"photoStatus",photoResponse.statusCode(),"photoBody",http.body(photoResponse),"photoDirectoryHeader",photoResponse.headers().firstValue("X-RHV-Directory-Version").orElse(null))));assertEquals(200,observationResponse.statusCode(),observationResponse.body());
            assertFalse(mappings.isEmpty(),"the real current photo controller is a required observation workspace dependency");assertEquals(200,photoResponse.statusCode(),photoResponse.body());var photo=http.body(photoResponse);assertEquals("available",photo.get("status"));assertEquals(List.of(),photo.get("refs"));assertEquals(map("facilityId","facility","serviceDate",day(),"studentId","student"),photo.get("target"));assertEquals(http.body(observationResponse).get("directoryVersion"),photo.get("directoryVersion"));assertEquals(photo.get("directoryVersion"),photoResponse.headers().firstValue("X-RHV-Directory-Version").orElseThrow());assertTrue(((String)photo.get("directoryVersion")).matches("directory-v[1-9][0-9]*"));
            var log=out.resolve("chrome-test.log");
            var child=new ProcessBuilder(System.getProperty("rhv.wi06.node","node"),script.toString(),"http://127.0.0.1:"+port,day(),"http://127.0.0.1:"+control.getAddress().getPort(),out.toString()).directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            if(!child.waitFor(120,java.util.concurrent.TimeUnit.SECONDS)){child.destroyForcibly();fail("chrome probe timeout; see "+log);}
            assertEquals(0,child.exitValue(),java.nio.file.Files.readString(log));
        }finally{control.stop(0);}
    }

}

/** Independent approved-shape 1min test policy; never changes the existing 30min HTTP fixture. */
@Testcontainers
@Import(StudyIntervalHttpMysqlTest.Clocks.class)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class TeacherStudyIntervalDailyPeriodsHttpMysqlTest {
    @Container static final MySQLContainer MYSQL=StudyIntervalHttpMysqlTest.MYSQL;
    @TempDir static Path photoRoot;
    @Autowired org.springframework.context.ApplicationContext context;
    @Value("${local.server.port}")int port;
    static Map<String,Object> registry(){
        var r=object(json(encode(StudyIntervalHttpMysqlTest.registry())));var entry=records(r.get("entries")).getFirst();object(entry.get("aggregationPolicy")).put("periodMinutes",1);
        var rule=map("minObservations",1,"minSpanMs",0,"prolongedSpanMs",0,"minEpisodesForRepeat",2,"minPeriodsForRepeat",2);
        var recent=object(entry.get("recentAnalysisPolicy"));recent.put("qualityApproved",true);recent.put("attention",map("version","periods-test-attention-v1","rules",map("absence_observed",rule,"phone_interaction_observed",rule,"desk_resting_observed",rule),"stableMinJointObservations",1,"stableMinJointRatio",0,"stableMinPresenceRatio",0));return r;
    }
    @DynamicPropertySource static void settings(DynamicPropertyRegistry r){
        for(String property:TeacherStudyIntervalReadHttpMysqlTest.class.getAnnotation(SpringBootTest.class).properties()){int split=property.indexOf('=');String value=property.substring(split+1);r.add(property.substring(0,split),()->value);}
        StudyIntervalHttpMysqlTest.settings(r);r.add("rhv.study-intervals.policy-registry-json",()->encode(registry()));r.add("rhv.evidence.private-root",()->{try{return photoRoot.toRealPath().resolve("photos").toString();}catch(IOException invalid){throw new IllegalStateException(invalid);}});
    }
    @Test void configuredOneMinute129PeriodsSurviveActualHttpCodecAndTransport()throws Exception {
        var h=new TeacherStudyIntervalReadHttpMysqlTest();h.port=port;h.jdbc=context.getBean(JdbcTemplate.class);h.encoder=context.getBean(PasswordEncoder.class);h.clock=context.getBean(StudyIntervalHttpMysqlTest.OffsetClock.class);h.sessions=context.getBean(com.runnershigh.service.access.SessionBoundTransactions.class);h.intervals=context.getBean(MysqlStudyIntervalRepository.class);h.policies=context.getBean(StudyIntervalPolicyRegistry.class);h.intake=context.getBean(ObservationIntakePolicy.class);h.seed();h.assign("student");
        var run=h.sender.run();var prepared=h.sender.prepare(run,StudyIntervalHttpMysqlTest.MODEL);assertEquals(1L,countValue(object(prepared.get("policy")).get("qualityPeriodMinutes")));var period=object(object(prepared.get("policy")).get("period"));
        var template=h.sender.batch(run,"period-template",run.anchor(),run.anchor()+2000);var batches=com.runnershigh.service.teacherobservations.TeacherObservationCapacityFixture.continuousMinutes(template,period,129);
        var auth=h.http.body(h.get(run.active().client(),"/api/auth/session"));String sessionId=h.jdbc.queryForObject("SELECT SESSION_ID FROM SPRING_SESSION WHERE PRINCIPAL_NAME='student'",String.class);var actor=new com.runnershigh.service.auth.AccountPrincipal("student","student.login",1,Instant.parse((String)auth.get("authenticatedAt")));
        var entry=h.policies.forFacilityDate("facility",h.day());var provenance=new MysqlStudyIntervalRepository.Acceptance(entry.report().policyHash(),(String)object(prepared.get("policy")).get("modelRegistryVersion"));
        h.sessions.executeConcurrent(actor,new org.springframework.mock.web.MockHttpSession(null,sessionId),"observation.write","facility","student",ctx->{for(var b:batches)assertEquals("accepted",h.intervals.accept(ctx,b,provenance).get("status"));var last=batches.subList(batches.size()-2,batches.size());var snapshot=com.runnershigh.service.intervals.StudyIntervalSyncWire.buildRecent(map("snapshotId","period-recent","scope",pick(object(template.get("scope")),"facilityId","studentId","deviceId"),"policyHash",prepared.get("policyHash")),last.stream().map(b->map("batch",b,"contentHash",com.runnershigh.service.intervals.StudyIntervalWire.contentHash(b))).toList(),object(prepared.get("policy")).get("recentAnalysisPolicy"));assertEquals("accepted",h.intervals.acceptRecent(ctx,snapshot).get("status"));return true;});
        var before=h.jdbc.queryForList("SELECT batch_id,content_hash,canonical_bytes,packed_payload FROM rhv_study_interval_revision ORDER BY row_id");var response=h.get(h.http.login("teacher"),h.path()+"/students/student?queryVersion=1");assertEquals(200,response.statusCode(),response.body());var body=h.http.body(response);var analysis=object(object(body.get("observation")).get("analysis"));assertEquals(129,records(object(analysis.get("summary")).get("periodMetrics")).size());assertEquals(129,((List<?>)records(analysis.get("episodes")).getFirst().get("periodKeys")).size());assertEquals(129,((List<?>)records(analysis.get("findings")).getFirst().get("periodKeys")).size());assertNull(analysis.get("focusValue"));assertEquals(canonical(before),canonical(h.jdbc.queryForList("SELECT batch_id,content_hash,canonical_bytes,packed_payload FROM rhv_study_interval_revision ORDER BY row_id")));
        String output=System.getProperty("rhv.wi06.periods-output");var file=output==null?photoRoot.resolve("server-http-129.json"):Path.of(output).resolve("server-http-129.json");java.nio.file.Files.createDirectories(file.getParent());java.nio.file.Files.writeString(file,response.body());
        var root=Path.of("..").toAbsolutePath().normalize();var child=new ProcessBuilder(System.getProperty("rhv.wi06.node","node"),"--experimental-transform-types",root.resolve("frontend/src/teacher-observations/capacity-bridge.mjs").toString(),file.toString(),"periods","129").directory(root.toFile()).redirectErrorStream(true).start();boolean done=child.waitFor(30,java.util.concurrent.TimeUnit.SECONDS);if(!done)child.destroyForcibly();assertTrue(done,"codec bridge timed out");assertEquals(0,child.exitValue(),new String(child.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
    }
}
