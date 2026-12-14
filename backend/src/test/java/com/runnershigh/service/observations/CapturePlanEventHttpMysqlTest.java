package com.runnershigh.service.observations;

import com.runnershigh.service.shared.ServiceTime;
import java.net.URI;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.hikari.maximum-pool-size=3", "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000", "rhv.auth.login-window=1m", "rhv.auth.login-max-tracked-origins=100", "rhv.auth.login-max-concurrent=3",
    "rhv.capture-plan-policies.enabled=true", "rhv.capture-plan-policies.max-json-bytes=4096",
    "rhv.capture-plan-policies.max-concurrent-requests=8", "rhv.capture-plan-policies.request-timeout=5s",
    "rhv.capture-plan-policies.max-policies=100", "rhv.capture-plan-policies.max-requests=100",
    "rhv.capture-plan-events.enabled=true", "rhv.capture-plan-events.max-records=100", "rhv.capture-plan-events.max-report-rows=20",
    "rhv.capture-clock.max-round-trip-ms=10000", "rhv.capture-clock.max-commit-delay-ms=10000",
    "rhv.capture-clock.max-uncertainty-ms=10000", "rhv.observation-intake.max-uncertainty-ms=20000"
})
class CapturePlanEventHttpMysqlTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("capture_plan_event_http").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");

    @DynamicPropertySource static void db(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    private CaptureClockHttpIntegrationTest fixture;
    private static final String ROUTE = "/api/observations/capture-plan-events";

    @BeforeEach void seed() {
        for (String table : List.of("rhv_capture_plan_event", "rhv_capture_plan_policy_request"))
            jdbc.update("DELETE FROM " + table);
        fixture = new CaptureClockHttpIntegrationTest();
        fixture.port = port; fixture.jdbc = jdbc; fixture.encoder = encoder; fixture.seed();
    }

    record Run(CaptureClockHttpIntegrationTest.Active active, Map<String, Object> policy, Map<String, Object> clock) {}

    Run run() throws Exception {
        var clock = fixture.clock();
        var commit = fixture.post(clock.active().client(), CaptureClockHttpIntegrationTest.COMMIT, fixture.commitRequest(clock, "commit"));
        assertEquals(200, commit.statusCode(), commit.body());
        var measured = object(ObservationCaptureClockWire.commitResult(fixture.body(commit)).get("measurement"));
        var response = fixture.post(clock.active().client(), "/api/observations/capture-plan-policies",
                map("schemaVersion", 1, "requestId", "policy-request", "facilityId", "facility", "studentId", "student",
                    "deviceId", clock.active().device(), "captureStreamId", clock.stream()));
        assertEquals(200, response.statusCode(), response.body());
        var policy = object(CapturePlanPolicyWire.result(fixture.body(response)).get("policy"));
        return new Run(clock.active(), policy, measured);
    }

    private Map<String, Object> reading(Run run, int extraMs) {
        long base = Instant.parse((String) run.clock().get("estimatedServerAtClientReceive")).toEpochMilli();
        long uncertainty = countValue(run.clock().get("uncertaintyMs")) + 100;
        long at = Math.max(Instant.parse((String) run.clock().get("validFrom")).toEpochMilli(),
                Instant.parse((String) run.policy().get("issuedAt")).toEpochMilli()) + uncertainty + 20 + extraMs;
        return map("capturedAt", ServiceTime.format(Instant.ofEpochMilli(at)), "generation", run.clock().get("clientClockGeneration"),
                "observedMonotonicMs", ((Number) run.clock().get("clientReceivedMonoMs")).doubleValue() + at - base,
                "clockSyncId", run.clock().get("clockSyncId"), "clockUncertaintyMs", uncertainty);
    }

    Map<String, Object> event(Run run, String id, String kind, Map<String, Object> reading, boolean enabled) {
        var p = run.policy();
        var capture = object(p.get("capture"));
        var event = new LinkedHashMap<>(pick(p, "schemaVersion", "facilityId", "studentId", "deviceId", "sessionId", "sessionRevision",
                "clientInstanceId", "captureStreamId", "bindingRevision", "settingsVersion", "policyReceiptId", "policyHash"));
        event.putAll(map("planId", id, "kind", kind, "samplingPolicyVersion", capture.get("version"),
                "analysisScheduleVersion", capture.get("analysisScheduleVersion"), "cadenceMs", capture.get("cadenceMs"), "reading", reading));
        if ("stop".equals(kind)) event.putAll(map("reason", "user_stopped", "captureEnabled", enabled));
        return copy(event);
    }

    private Map<String, Object> receipt(HttpResponse<String> response, int status) {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals("private, no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        return object(CapturePlanEventWire.result(fixture.body(response)).get("receipt"));
    }
    private HttpResponse<String> post(Run run, Map<String, Object> event) throws Exception {
        return fixture.post(run.active().client(), ROUTE, event);
    }
    private long records() { return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_plan_event", Long.class); }

    @Test void exactFractionalStopAndLegacyNumericStartKeepOriginalReceipts() throws Exception {
        var run = run();
        var startReading = new LinkedHashMap<>(reading(run, 0));
        startReading.put("observedMonotonicMs", 1000.125);
        var start = event(run, "fractional-plan", "start", startReading, false);
        var originalStart = receipt(post(run, start), 201);
        jdbc.update("UPDATE rhv_capture_plan_event SET submission_json=JSON_SET(submission_json,'$.reading.observedMonotonicMs',1000.125) WHERE event_kind='start'");
        var stopReading = new LinkedHashMap<>(reading(run, 50));
        stopReading.put("observedMonotonicMs", 11476.599999964237);
        var stop = event(run, "fractional-plan", "stop", stopReading, true);
        var originalStop = receipt(post(run, stop), 201);
        assertEquals(originalStop, receipt(post(run, stop), 200));
        assertEquals(originalStart, receipt(post(run, start), 200));
        assertEquals("unverified", originalStop.get("verification"));
        assertNull(originalStop.get("occurredAt"));
        stopReading.put("observedMonotonicMs", Math.nextUp(11476.599999964237));
        var changed = post(run, event(run, "fractional-plan", "stop", stopReading, true));
        assertEquals(409, changed.statusCode(), changed.body());
        assertEquals("idempotency_conflict", fixture.body(changed).get("reason"));
        assertEquals(2, records());
    }

    @Test void stopFirstConcurrentRetryOriginalReceiptAndRelogin() throws Exception {
        var run = run();
        var startAt = reading(run, 0);
        var stopAt = reading(run, 50);
        long until = Instant.parse((String) stopAt.get("capturedAt")).toEpochMilli() + 10;
        TimeUnit.MILLISECONDS.sleep(Math.max(0, until - System.currentTimeMillis()));
        var stop = event(run, "plan", "stop", stopAt, true);
        var start = event(run, "plan", "start", startAt, false);
        var originalStop = receipt(post(run, stop), 201);
        assertEquals("verified", originalStop.get("verification"));
        assertEquals(1, records());
        String token = fixture.csrf(run.active().client());
        Map<String, Object> originalStart = null;
        try (var workers = Executors.newFixedThreadPool(3)) {
            var results = new ArrayList<Future<HttpResponse<String>>>();
            for (int i = 0; i < 3; i++) results.add(workers.submit(() ->
                fixture.send(run.active().client(), "POST", ROUTE, encode(start), token, "application/json")));
            int accepted = 0;
            for (var future : results) {
                var response = future.get(15, TimeUnit.SECONDS);
                assertTrue(response.statusCode() == 201 || response.statusCode() == 200, response.body());
                if (response.statusCode() == 201) accepted++;
                var got = receipt(response, response.statusCode());
                if (originalStart == null) originalStart = got;
                assertEquals(originalStart, got);
            }
            assertEquals(1, accepted);
        }
        assertEquals("verified", originalStart.get("verification"));
        assertEquals(originalStop, receipt(post(run, stop), 200));
        var changed = new LinkedHashMap<>(stop); changed.put("captureEnabled", false);
        var conflict = post(run, changed);
        assertEquals(409, conflict.statusCode());
        assertEquals("idempotency_conflict", fixture.body(conflict).get("reason"));

        var cookie = run.active().client().cookies().getCookieStore().getCookies().stream()
                .filter(value -> value.getName().equals("RHV_DEVICE_LOCAL")).findFirst().orElseThrow();
        var origin = URI.create("http://127.0.0.1:" + port);
        assertEquals(204, fixture.send(run.active().client(), "POST", "/api/auth/logout", null,
                fixture.csrf(run.active().client()), null).statusCode());
        var relogin = fixture.login("student");
        relogin.cookies().getCookieStore().add(origin, cookie);
        assertEquals(200, fixture.post(relogin, "/api/student-devices/" + run.active().device() + "/connect",
                map("facilityId", "facility", "studentId", "student", "requestId", UUID.randomUUID().toString(),
                    "expectedRegistrationRevision", 1)).statusCode());
        assertEquals(originalStart, receipt(fixture.post(relogin, ROUTE, start), 200));
        assertEquals(originalStop, receipt(fixture.post(relogin, ROUTE, stop), 200));

        var transfer = Timestamp.from(Instant.now());
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND membership_id IN ('membership-student','membership-other')", transfer);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','second-account-same-student','other','facility','student','student',?,NULL)", transfer);
        assertEquals(403, fixture.post(relogin, ROUTE, stop).statusCode());
        var other = fixture.login("other");
        other.cookies().getCookieStore().add(origin, cookie);
        var denied = fixture.post(other, ROUTE, stop);
        assertEquals(403, denied.statusCode(), denied.body());
        assertEquals(2, records());
        assertEquals(List.of("student"), jdbc.queryForList("SELECT DISTINCT account_id FROM rhv_capture_plan_event", String.class));
    }

    @Test void budgetIsAppliedAfterSameJobDayAndCutoffOverlap() throws Exception {
        new CapturePlanEventReportMysqlFixture(jdbc).verify(fixture.active());
    }

    @Test void nullClockAndCancellationAreFactsAndBeforeCommitMismatchRollsBack() throws Exception {
        var run = run();
        var cancel = event(run, "cancel", "stop", null, false);
        var receipt = receipt(post(run, cancel), 201);
        assertEquals("unverified", receipt.get("verification"));
        assertNull(receipt.get("occurredAt"));
        assertEquals(receipt, receipt(post(run, cancel), 200));
        var failed = event(run, "rolled-back", "stop", null, true);
        jdbc.execute("""
                CREATE TRIGGER plan_event_test_mismatch BEFORE INSERT ON rhv_capture_plan_event
                FOR EACH ROW SET NEW.receipt_json=JSON_SET(NEW.receipt_json,'$.receiptId','test-mismatch')
                """);
        try {
            var response = post(run, failed);
            assertEquals(503, response.statusCode(), response.body());
            assertEquals(map("status", "retryable_error", "reason", "dependency_failure"), fixture.body(response));
            assertEquals(1, records());
        } finally {
            jdbc.execute("DROP TRIGGER plan_event_test_mismatch");
        }
        assertEquals("unverified", receipt(post(run, failed), 201).get("verification"));
        assertEquals(2, records());
    }
}
