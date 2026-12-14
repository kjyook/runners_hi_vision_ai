package com.runnershigh.service.observations;

import java.net.*;
import java.net.http.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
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

/** Prepared actual HTTP/Security/MySQL scenarios. Offline checks only compile this source. */
@Testcontainers
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.hikari.maximum-pool-size=2","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=2",
    "rhv.observation-intake.http.max-json-bytes=4096","rhv.observation-intake.http.max-concurrent-requests=8","rhv.observation-intake.http.request-timeout=2s",
    "rhv.capture-clock.max-wall-jump-ms=2","rhv.observation-intake.max-uncertainty-ms=20000","rhv.observation-intake.frame-timing-budget-ms=1.5",
    StudentCaptureSettingsHttpIntegrationTest.SETTINGS_PROPERTY
})
class StudentCaptureSettingsHttpIntegrationTest {
    static final String SETTINGS_PROPERTY="rhv.capture-settings.registry-json={\"schemaVersion\":1,\"version\":\"settings-http-test-v1\",\"facilities\":[{\"facilityId\":\"facility\",\"capture\":{\"version\":\"sampling-http-v1\",\"analysisScheduleVersion\":\"analysis-http-v1\",\"cadenceMs\":20000,\"maxLatenessMs\":500,\"frameTimeoutMs\":5000,\"processingTimeoutMs\":10000,\"mimeType\":\"image/jpeg\",\"targetScope\":\"assigned_study_place\"},\"storage\":{\"version\":\"retention-http-v1\",\"retentionDays\":7,\"maxLocalImageBytes\":100000000,\"minFreeBytes\":0,\"maxTransferGraceMs\":5000},\"camera\":{\"width\":640,\"height\":480,\"jpegQuality\":0.8},\"delivery\":{\"maxRecords\":5000,\"maxPayloadBytes\":16777216,\"maxAttempts\":10,\"retryDelayMs\":5000,\"entryTtlMs\":86400000,\"ackRetentionMs\":3600000,\"leaseMs\":30000,\"pollMs\":1000},\"maintenanceIntervalMs\":3600000}]}";
    static final String ROUTE="/api/observations/capture-settings";
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("student_capture_settings_http").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url",MYSQL::getJdbcUrl);properties.add("spring.datasource.username",MYSQL::getUsername);properties.add("spring.datasource.password",MYSQL::getPassword);
    }
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    CaptureClockHttpIntegrationTest fixture;
    @BeforeEach void seed() {
        fixture=new CaptureClockHttpIntegrationTest();fixture.jdbc=jdbc;fixture.encoder=encoder;fixture.port=port;fixture.seed();
    }
    Map<String,Object> query(CaptureClockHttpIntegrationTest.Active active) {
        return map("schemaVersion",1L,"facilityId","facility","studentId","student","deviceId",active.device());
    }
    Map<String,Object> checked(HttpResponse<String> response) {
        assertEquals("private, no-store",response.headers().firstValue("Cache-Control").orElseThrow());
        return StudentCaptureSettingsWire.result(fixture.body(response));
    }
    @Test void currentDeviceReceivesOnlyItsFacilitySettingsAndActualAssessmentClockLimits()throws Exception {
        var active=fixture.active();var response=fixture.post(active.client(),ROUTE,query(active));assertEquals(200,response.statusCode());
        var result=checked(response);assertEquals("ready",result.get("status"));var settings=object(result.get("settings"));
        assertEquals("settings-http-test-v1",settings.get("policyVersion"));assertEquals("facility",settings.get("facilityId"));
        assertEquals("student",settings.get("studentId"));assertEquals(active.device(),settings.get("deviceId"));
        assertEquals(map("maxWallJumpMs",2L,"frameTimingBudgetMs",1.5,"maxUncertaintyMs",20000L),settings.get("clock"));
        assertEquals(7L,object(settings.get("storage")).get("retentionDays"));assertTrue(instant(result.get("observedAt")));
        for(String secret:List.of("accountId","authSessionKeyHash","nonce","modelRegistry","facilities","localPath"))assertFalse(response.body().contains(secret));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_stream_binding",Long.class));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_clock_exchange",Long.class));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_interval",Long.class));
        assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class));
    }
    @Test void pausedStudyCanReadSettingsWithoutReceivingAnActiveCaptureGrant()throws Exception {
        var active=fixture.active();assertEquals(200,fixture.post(active.client(),"/api/study/session/commands",fixture.command(active.device(),"pause","pause",1,active.session())).statusCode());
        assertEquals("ready",checked(fixture.post(active.client(),ROUTE,query(active))).get("status"));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_stream_binding",Long.class));
    }
    @Test void authorizedButUnconfiguredFacilityReturnsUnavailableWithoutPolicyFallback()throws Exception {
        jdbc.update("INSERT INTO rhv_facility VALUES ('unconfigured','Unconfigured','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('new-student','unconfigured','New','active')");
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','new-membership','student','unconfigured','student','new-student',?,NULL)",Timestamp.from(Instant.now().minusSeconds(60)));
        var client=fixture.login("student");var registration=fixture.post(client,"/api/student-devices/register",map("facilityId","unconfigured","studentId","new-student","requestId","new-registration"));
        assertTrue(registration.statusCode()==200||registration.statusCode()==201);String device=(String)fixture.body(registration).get("deviceId");
        assertEquals(200,fixture.post(client,"/api/student-devices/"+device+"/connect",map("facilityId","unconfigured","studentId","new-student","requestId","new-connect","expectedRegistrationRevision",1L)).statusCode());
        var response=fixture.post(client,ROUTE,map("schemaVersion",1L,"facilityId","unconfigured","studentId","new-student","deviceId",device));
        assertEquals(503,response.statusCode());assertEquals(map("status","unavailable","reason","settings_not_configured"),checked(response));
    }
    @Test void authenticationCsrfRoleStudentScopeAndDeviceProofRemainMandatory()throws Exception {
        var active=fixture.active();var query=query(active);var anonymous=fixture.client();
        assertEquals(401,fixture.send(anonymous,"POST",ROUTE,encode(query),fixture.csrf(anonymous),"application/json").statusCode());
        assertEquals(403,fixture.send(active.client(),"POST",ROUTE,encode(query),null,"application/json").statusCode());
        var foreign=new LinkedHashMap<>(query);foreign.put("studentId","other");var denied=fixture.post(active.client(),ROUTE,foreign);
        assertEquals(403,denied.statusCode());assertEquals("unauthorized",checked(denied).get("reason"));
        for(String who:List.of("teacher","other"))assertEquals(403,fixture.post(fixture.login(who),ROUTE,query).statusCode());
        for(var cookie:List.copyOf(active.client().cookies().getCookieStore().getCookies()))if(cookie.getName().equals("RHV_DEVICE_LOCAL"))active.client().cookies().getCookieStore().remove(URI.create("http://127.0.0.1:"+port),cookie);
        var missing=fixture.post(active.client(),ROUTE,query);assertEquals(403,missing.statusCode());assertEquals("device_denied",checked(missing).get("reason"));
    }
    @Test void logoutAndDisconnectedDeviceCannotReadPreviouslyAvailableSettings()throws Exception {
        var active=fixture.active();assertEquals(200,fixture.post(active.client(),ROUTE,query(active)).statusCode());
        assertEquals(200,fixture.post(active.client(),"/api/student-devices/"+active.device()+"/disconnect",map("facilityId","facility","studentId","student","requestId","disconnect","expectedRegistrationRevision",1L,"expectedConnectionRevision",1L)).statusCode());
        var denied=fixture.post(active.client(),ROUTE,query(active));assertEquals(403,denied.statusCode());assertEquals("device_denied",checked(denied).get("reason"));
        assertEquals(204,fixture.send(active.client(),"POST","/api/auth/logout",null,fixture.csrf(active.client()),null).statusCode());
        assertEquals(401,fixture.post(active.client(),ROUTE,query(active)).statusCode());
    }
    @Test void malformedPrivateAndOversizedInputCannotExposeSettingsOrEchoPrivateValues()throws Exception {
        var active=fixture.active();String token=fixture.csrf(active.client());
        for(String raw:List.of("[]","null","{}{}","{\"schemaVersion\":1,\"schemaVersion\":1}","{}"))assertEquals(400,fixture.send(active.client(),"POST",ROUTE,raw,token,"application/json").statusCode());
        var raw=new LinkedHashMap<>(query(active));raw.put("imageBytes","private-photo-canary");var invalid=fixture.post(active.client(),ROUTE,raw);
        assertEquals(400,invalid.statusCode());assertEquals(map("status","rejected","reason","invalid_payload"),checked(invalid));assertFalse(invalid.body().contains("private-photo-canary"));
        assertEquals(415,fixture.send(active.client(),"POST",ROUTE,"{}",token,"text/plain").statusCode());
        assertEquals(413,fixture.send(active.client(),"POST",ROUTE," ".repeat(4097),token,"application/json").statusCode());
        assertEquals(400,fixture.post(active.client(),ROUTE+"?x=1",query(active)).statusCode());
    }
    @Test void duplicateDeviceCookieCannotChooseAnArbitraryProof()throws Exception {
        var active=fixture.active();var proof=active.client().cookies().getCookieStore().getCookies().stream().filter(cookie->cookie.getName().equals("RHV_DEVICE_LOCAL")).findFirst().orElseThrow();
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+ROUTE)).timeout(Duration.ofSeconds(15))
                .header("Content-Type","application/json").header("X-CSRF-TOKEN",fixture.csrf(active.client()))
                .header("Cookie",proof.getName()+"="+proof.getValue()+"; "+proof.getName()+"="+proof.getValue())
                .POST(HttpRequest.BodyPublishers.ofString(encode(query(active)))).build();
        var response=active.client().http().send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(403,response.statusCode());assertEquals("device_denied",checked(response).get("reason"));
    }
}
