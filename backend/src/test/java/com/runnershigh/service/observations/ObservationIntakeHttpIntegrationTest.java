package com.runnershigh.service.observations;

import com.runnershigh.service.shared.ServiceTime;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Actual HTTP/Security/MySQL regression source prepared offline; never loaded by the pure probe. */
@Testcontainers
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.flyway.target=44",
    "spring.datasource.hikari.maximum-pool-size=2","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=2",
    "rhv.observation-intake.http.max-json-bytes=4096","rhv.observation-intake.http.max-concurrent-requests=8","rhv.observation-intake.http.request-timeout=2s",
    "rhv.observation-intake.policy-version=intake-http-test-v1","rhv.observation-intake.max-uncertainty-ms=20000",
    "rhv.observation-intake.frame-timing-budget-ms=0","rhv.observation-intake.max-audit-records=1000",
    "rhv.observation-intake.model-registry-json={\"schemaVersion\":1,\"registryVersion\":\"http-unverified-v1\",\"entries\":[]}"
})
class ObservationIntakeHttpIntegrationTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("observation_intake_http").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url",MYSQL::getJdbcUrl);properties.add("spring.datasource.username",MYSQL::getUsername);properties.add("spring.datasource.password",MYSQL::getPassword);
    }
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    static final String CAPTURES="/api/observations/captures",ANALYSES="/api/observations/analyses";
    CaptureClockHttpIntegrationTest fixture;
    @BeforeEach void seed() {
        for(String table:List.of("rhv_observation_assessment_audit","rhv_capture_assessment_audit","rhv_observation_alias","rhv_observation_state","rhv_observation","rhv_observation_key","rhv_capture","rhv_intake_event_commit"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_intake_revision SET revision=0 WHERE singleton=1");
        assertEquals(0L,jdbc.queryForObject("SELECT legacy_max_revision FROM rhv_assessment_legacy_boundary WHERE singleton=1",Long.class));
        fixture=new CaptureClockHttpIntegrationTest();fixture.jdbc=jdbc;fixture.encoder=encoder;fixture.port=port;fixture.seed();
    }
    Map<String,Object> capture(CaptureClockHttpIntegrationTest.Active active,String id) {
        return map("schemaVersion",1L,"captureId",id,"deviceId",active.device(),"captureSequence",0L,"facilityId","facility","studentId","student",
                "sessionId",active.session(),"capturedAt",ServiceTime.format(Instant.now()),"captureStreamId","unknown-stream","capturePurpose","study_analysis",
                "samplingPolicyVersion","fixture-v1","analysisScheduleVersion",null,"analysisSlotId",null,"analysisEligibility","eligible","clockSyncId",null,
                "clockUncertaintyMs",null,"targetScope","assigned_study_place","imageRef",null);
    }
    Map<String,Object> analysis(CaptureClockHttpIntegrationTest.Active active,String id,String captureId) {
        return map("scope",map("facilityId","facility","studentId","student","deviceId",active.device()),"submission",
                map("schemaVersion",1L,"observationId",id,"captureId",captureId,"analysisRevision",1L,"analyzedAt",ServiceTime.format(Instant.now()),
                        "inferenceStatus","success","factors",map("person_visible","yes","phone_interaction","unknown","head_down","unknown","reading_or_writing","unknown","desk_resting","no"),
                        "failureReason",null,"model",map("modelId","fixture-model","modelArtifactSha256","a".repeat(64),"preprocessVersion","fixture-v1","decisionPolicyHash","b".repeat(64)),"focus",null));
    }
    Map<String,Object> checked(HttpResponse<String> response,boolean analysis) {
        assertEquals("private, no-store",response.headers().firstValue("Cache-Control").orElseThrow());
        return analysis?ObservationIntakeWire.observationResult(fixture.body(response)):ObservationIntakeWire.captureResult(fixture.body(response));
    }
    long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    String audit(String table){return jdbc.queryForObject("SELECT record_json FROM "+table,String.class);}
    @Test void captureAndAnalysisAcknowledgmentsKeepOriginalReceiptsAndAliasOnlyAddsOneKey()throws Exception {
        var active=fixture.active();var capture=capture(active,"capture");
        var first=fixture.post(active.client(),CAPTURES,capture);assertEquals(201,first.statusCode());var accepted=checked(first,false);
        assertEquals("accepted",accepted.get("status"));assertEquals("unverified",object(accepted.get("record")).get("timeTrust"));
        String captureAudit=audit("rhv_capture_assessment_audit");var replay=fixture.post(active.client(),CAPTURES,capture);assertEquals(200,replay.statusCode());
        assertEquals(accepted.get("record"),checked(replay,false).get("record"));assertEquals(captureAudit,audit("rhv_capture_assessment_audit"));
        var raw=analysis(active,"observation","capture");var analysed=fixture.post(active.client(),ANALYSES,raw);assertEquals(201,analysed.statusCode());var initial=checked(analysed,true);
        assertEquals("linked",object(initial.get("record")).get("captureLink"));String original=audit("rhv_observation_assessment_audit");
        var alias=object(json(encode(raw)));object(alias.get("submission")).put("observationId","alias");
        var duplicate=fixture.post(active.client(),ANALYSES,alias);assertEquals(200,duplicate.statusCode());assertEquals(initial.get("record"),checked(duplicate,true).get("record"));
        assertEquals(1,count("rhv_capture"));assertEquals(1,count("rhv_observation"));assertEquals(1,count("rhv_observation_alias"));assertEquals(1,count("rhv_observation_assessment_audit"));
        assertEquals(original,audit("rhv_observation_assessment_audit"));assertFalse(first.body().contains("authSessionKeyHash"));assertFalse(analysed.body().contains("modelRegistryVersion"));
    }
    @Test void modelBProbabilitySurvivesMysqlAuditAndIdenticalReplay() throws Exception {
        var active = fixture.active();
        assertEquals(201,fixture.post(active.client(),CAPTURES,capture(active,"focus-capture")).statusCode());
        var input = object(json(encode(analysis(active,"focus-observation","focus-capture"))));
        var submission = object(input.get("submission"));
        double score = 0.9997239186394784;
        var focus = map("schemaVersion",1,"captureId","focus-capture","status","success","model",submission.get("model"),
                "labelSchemaVersion","focus-labels-v1","calibrationVersion","focus-calibration-v1","studyVisualSupport","yes",
                "rawScore",score,"calibratedScore",score,"knownProbability",0.9985716917330005,
                "headDirection",map("horizontal","unknown","vertical","unknown"),"gazeDirection","unknown",
                "visibility",map("eyes","unknown","face","unknown","hands","unknown","book","unknown"),"reason",null);
        submission.put("focus",focus);
        var first = fixture.post(active.client(),ANALYSES,input);
        assertEquals(201,first.statusCode(),first.body());
        var replay = fixture.post(active.client(),ANALYSES,input);
        assertEquals(200,replay.statusCode(),replay.body());
        var firstRecord = object(checked(first,true).get("record"));
        assertEquals(firstRecord,checked(replay,true).get("record"));
        assertEquals(focus,object(object(firstRecord.get("revision")).get("submission")).get("focus"));
        assertEquals(1,count("rhv_observation_assessment_audit"));
    }

    @Test void analysisBeforeCaptureRetainsFirstAuditAndLaterReplayShowsLink()throws Exception {
        var active=fixture.active();var raw=analysis(active,"pending","late-capture");var first=fixture.post(active.client(),ANALYSES,raw);
        assertEquals(201,first.statusCode());assertEquals("pending_capture",object(checked(first,true).get("record")).get("captureLink"));String original=audit("rhv_observation_assessment_audit");
        assertEquals(201,fixture.post(active.client(),CAPTURES,capture(active,"late-capture")).statusCode());
        var replay=fixture.post(active.client(),ANALYSES,raw);assertEquals(200,replay.statusCode());assertEquals("linked",object(checked(replay,true).get("record")).get("captureLink"));
        assertEquals(original,audit("rhv_observation_assessment_audit"));assertEquals(1,count("rhv_observation_assessment_audit"));
    }
    @Test void changedContentConflictsWithoutReplacingMetadataOrAudit()throws Exception {
        var active=fixture.active();var capture=capture(active,"capture");var first=fixture.post(active.client(),CAPTURES,capture);assertEquals(201,first.statusCode());String original=audit("rhv_capture_assessment_audit");
        var changed=new LinkedHashMap<>(capture);changed.put("captureSequence",1L);var conflict=fixture.post(active.client(),CAPTURES,changed);assertEquals(409,conflict.statusCode());
        assertEquals(map("status","conflict","reason","content_conflict"),checked(conflict,false));assertEquals(original,audit("rhv_capture_assessment_audit"));
        assertEquals(checked(first,false).get("record"),checked(fixture.post(active.client(),CAPTURES,capture),false).get("record"));
    }
    @Test void malformedRootPrivatePayloadAndTransportBoundsNeverReachStorage()throws Exception {
        var active=fixture.active();
        for(String path:List.of(CAPTURES,ANALYSES)) {
            for(String bad:List.of("[]","null","{}{}","{\"a\":1,\"a\":1}"))assertEquals(400,fixture.send(active.client(),"POST",path,bad,fixture.csrf(active.client()),"application/json").statusCode());
            assertEquals(415,fixture.send(active.client(),"POST",path,"{}",fixture.csrf(active.client()),"text/plain").statusCode());
            assertEquals(413,fixture.send(active.client(),"POST",path," ".repeat(4097),fixture.csrf(active.client()),"application/json").statusCode());
            assertEquals(400,fixture.post(active.client(),path+"?x=1",map()).statusCode());
        }
        var raw=new LinkedHashMap<>(capture(active,"capture"));raw.put("imageBytes","private-photo-bytes");var rejected=fixture.post(active.client(),CAPTURES,raw);assertEquals(400,rejected.statusCode());
        assertEquals("invalid_payload",checked(rejected,false).get("reason"));assertFalse(rejected.body().contains("private-photo-bytes"));
        for(String table:List.of("rhv_capture","rhv_observation","rhv_capture_assessment_audit","rhv_observation_assessment_audit"))assertEquals(0,count(table));
    }
    @Test void currentAuthenticationCsrfDeviceProofAndStudentScopeAreRequired()throws Exception {
        var active=fixture.active();var capture=capture(active,"capture");var anonymous=fixture.client();
        assertEquals(401,fixture.send(anonymous,"POST",CAPTURES,encode(capture),fixture.csrf(anonymous),"application/json").statusCode());
        assertEquals(403,fixture.send(active.client(),"POST",CAPTURES,encode(capture),null,"application/json").statusCode());
        var foreign=new LinkedHashMap<>(capture);foreign.put("studentId","other");var denied=fixture.post(active.client(),CAPTURES,foreign);assertEquals(403,denied.statusCode());assertEquals("unauthorized",checked(denied,false).get("reason"));
        var teacher=fixture.login("teacher");assertEquals(403,fixture.post(teacher,ANALYSES,analysis(active,"observation","capture")).statusCode());
        for(var cookie:List.copyOf(active.client().cookies().getCookieStore().getCookies()))if(cookie.getName().equals("RHV_DEVICE_LOCAL"))active.client().cookies().getCookieStore().remove(URI.create("http://127.0.0.1:"+port),cookie);
        var missingProof=fixture.post(active.client(),CAPTURES,capture);assertEquals(403,missingProof.statusCode());assertEquals("device_denied",checked(missingProof,false).get("reason"));
        assertEquals(0,count("rhv_capture"));assertEquals(0,count("rhv_observation"));
    }
    @Test void concurrentExactRequestsCommitOneMetadataAndAuditPair()throws Exception {
        var active=fixture.active();var raw=capture(active,"capture");String token=fixture.csrf(active.client());var workers=Executors.newFixedThreadPool(4);
        try {
            var futures=new ArrayList<Future<HttpResponse<String>>>();for(int i=0;i<4;i++)futures.add(workers.submit(()->fixture.send(active.client(),"POST",CAPTURES,encode(raw),token,"application/json")));
            int accepted=0;Map<String,Object> original=null;
            for(var future:futures){var response=future.get(20,TimeUnit.SECONDS);assertTrue(response.statusCode()==200||response.statusCode()==201);if(response.statusCode()==201)accepted++;var result=checked(response,false);if(original==null)original=object(result.get("record"));else assertEquals(original,result.get("record"));}
            assertEquals(1,accepted);assertEquals(1,count("rhv_capture"));assertEquals(1,count("rhv_capture_assessment_audit"));
        }finally{workers.shutdownNow();}
    }
    @Test void missingRequiredAuditRollsBackAliasAndReturnsSanitizedDependencyFailure()throws Exception {
        var active=fixture.active();var raw=analysis(active,"original","capture");assertEquals(201,fixture.post(active.client(),ANALYSES,raw).statusCode());
        jdbc.update("DELETE FROM rhv_observation_assessment_audit");var alias=object(json(encode(raw)));object(alias.get("submission")).put("observationId","alias");
        var failed=fixture.post(active.client(),ANALYSES,alias);assertEquals(503,failed.statusCode());assertEquals(map("status","retryable_error","reason","dependency_failure"),checked(failed,true));
        assertEquals(1,count("rhv_observation"));assertEquals(0,count("rhv_observation_alias"));assertFalse(failed.body().contains("SQL"));assertFalse(failed.body().contains("nonce"));
    }
    @Test void incompleteBodyTimesOutWithoutWritingAndAnotherRouteRemainsAvailable()throws Exception {
        var active=fixture.active();String token=fixture.csrf(active.client());
        try(var socket=new Socket("127.0.0.1",port)) {
            socket.setSoTimeout(6000);String cookies=active.client().cookies().getCookieStore().getCookies().stream().filter(cookie->!cookie.hasExpired()).map(cookie->cookie.getName()+"="+cookie.getValue()).collect(java.util.stream.Collectors.joining("; "));
            String headers="POST "+CAPTURES+" HTTP/1.1\r\nHost: 127.0.0.1:"+port+"\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: 100\r\nX-CSRF-TOKEN: "+token+"\r\nCookie: "+cookies+"\r\n\r\n{";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.UTF_8));socket.getOutputStream().flush();String response=new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);assertTrue(response.contains("503"));assertTrue(response.contains("dependency_failure"));
        }
        assertEquals(0,count("rhv_capture"));assertEquals(201,fixture.post(active.client(),ANALYSES,analysis(active,"observation","capture")).statusCode());
    }
}
