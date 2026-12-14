package com.runnershigh.service.reports;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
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

import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.reports.ReportLedger.epoch;
import static java.net.http.HttpRequest.BodyPublishers.noBody;
import static java.net.http.HttpRequest.BodyPublishers.ofString;
import static java.net.http.HttpResponse.BodyHandlers.ofString;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
        "rhv.auth.login-max-attempts=100", "rhv.auth.login-window=1m",
        "rhv.auth.login-max-tracked-origins=100", "rhv.auth.login-max-concurrent=2"
})
class ReportConfirmationHttpIntegrationTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("report_confirmation_http")
            .withUsername("test").withPassword("test-only");

    private static final String PASSWORD = "confirmation-http-fixture-password";
    private static final List<String> REPORT_TABLES = List.of(
            "rhv_report_slot", "rhv_report_student_detail", "rhv_report_student", "rhv_report_bundle", "rhv_report_day");
    private static final String EXACT_REPORT = "/api/reports/facility-a/2026-11-03/students/student-a/";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;

    private String first, supplement, otherReport;
    private List<Set<Map<String,Object>>> beforeReports;

    @BeforeEach
    void seed() throws Exception {
        var since = Timestamp.from(Instant.now().minusSeconds(3600));
        String hash = passwords.encode(PASSWORD);
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility-a','Fixture A','active'),('facility-b','Fixture B','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility-a','Fixture A','active'),('student-b','facility-a','Fixture B','active')");
        for (String account : List.of("teacher-a", "teacher-b", "student-account")) {
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)", account, account, hash, since);
        }
        for (String teacher : List.of("teacher-a", "teacher-b")) {
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,'facility-a','teacher',NULL,?,NULL)",
                    "member-" + teacher, teacher, since);
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment',?,?,'facility-a','student-a',?,NULL)",
                    "assignment-" + teacher, teacher, since);
        }
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','member-student','student-account','facility-a','student','student-a',?,NULL)", since);

        var fixture = ReportRepositoryTest.supplementFixture();
        for (var sample : List.of(fixture.first(), fixture.next())) insertPublishedData(sample);
        first = identity(fixture.first(), "student-a");
        supplement = identity(fixture.next(), "student-a");
        otherReport = identity(fixture.first(), "student-b");
        beforeReports = reportRows();
    }

    @AfterEach
    void clear() {
        try {
            if (beforeReports != null) assertEquals(beforeReports, reportRows(), "published report rows");
        } finally {
            jdbc.update("DELETE FROM rhv_report_confirmation");
            for (String table : REPORT_TABLES) jdbc.update("DELETE FROM " + table);
            for (String table : List.of("SPRING_SESSION", "rhv_access_grant WHERE grant_kind='student_assignment'", "rhv_access_grant WHERE grant_kind='membership'",
                    "rhv_student", "rhv_facility", "rhv_account")) jdbc.update("DELETE FROM " + table);
        }
    }

    @Test
    void legacyReportAndConfirmationOpenAfterEvidenceTransferStorageIsRetired() throws Exception {
        for (String table : REPORT_TABLES) jdbc.update("DELETE FROM " + table);
        var legacy = ReportLedgerTest.sample();
        assertNotNull(object(legacy.bundle().get("metadata")).get("evidencePolicy"));
        insertPublishedData(legacy);
        beforeReports = reportRows();
        String exact = identity(legacy, "student-a");
        String reportId = exact.split("/")[0];
        jdbc.update("""
                INSERT INTO rhv_report_confirmation (report_id,report_revision,confirmed_by_account_id,confirmation_id,confirmed_at_ms)
                VALUES (?,1,'teacher-a','00000000-0000-0000-0000-000000000001',1760000000000)
                """, reportId);
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='rhv_report_evidence_selection'
                """, Integer.class));

        var teacher = login("teacher-a");
        for (String path : List.of("/api/reports/facility-a/2026-11-03", EXACT_REPORT + exact)) {
            var response = get(teacher, path);
            assertEquals(200, response.statusCode(), response.body());
            var report = object(body(response).get("report"));
            assertEquals(List.of(), report.get("evidenceAvailability"));
            var document = records(report.get("reports")).getFirst();
            assertEquals(reportId, document.get("reportId"));
            assertFalse(records(document.get("evidenceRefs")).isEmpty());
        }
        assertEquals("00000000-0000-0000-0000-000000000001",
                confirmed(get(teacher, endpoint("facility-a", "student-a", exact))).get("confirmationId"));
    }

    private void insertPublishedData(ReportLedgerTest.Sample sample) {
        var bundle = sample.bundle();
        var facility = object(bundle.get("facility"));
        var metadata = object(bundle.get("metadata"));
        var revision = facility.get("revision");
        jdbc.update("""
                INSERT INTO rhv_report_day (facility_id,service_date,latest_revision) VALUES ('facility-a','2026-11-03',?)
                ON DUPLICATE KEY UPDATE latest_revision=?
                """, revision, revision);
        jdbc.update("""
                INSERT INTO rhv_report_bundle (facility_id,service_date,revision,facility_report_id,policy_hash,
                    semantic_hash,data_cutoff_ms,published_at_ms,record_json)
                VALUES ('facility-a','2026-11-03',?,?,?,?,?,?,?)
                """, revision, facility.get("facilityReportId"), metadata.get("policyHash"), metadata.get("inputSemanticHash"),
                epoch(facility.get("dataCutoff")), epoch(facility.get("publishedAt")), encode(bundle));
        for (var doc : records(bundle.get("reports"))) jdbc.update("""
                INSERT INTO rhv_report_student (report_id,revision,facility_id,service_date,facility_revision,student_id,record_json)
                VALUES (?,?,'facility-a','2026-11-03',?,?,?)
                """, doc.get("reportId"), doc.get("revision"), revision, object(doc.get("facts")).get("studentId"), encode(doc));
        jdbc.update("""
                INSERT INTO rhv_report_slot (facility_id,service_date,slot,facility_revision,record_json)
                VALUES ('facility-a','2026-11-03',?,?,?)
                """, sample.slot().get("slot"), revision, encode(sample.slot()));
    }

    @Test
    void concurrentClicksAndRetryKeepOneReceiptWhileAnotherAccountAndRevisionAreSeparate() throws Exception {
        var teacher = login("teacher-a");
        String path = endpoint("facility-a", "student-a", first);
        var published = get(teacher, EXACT_REPORT + first);
        assertEquals(200, published.statusCode(), published.body());

        var unread = get(teacher, path);
        assertEquals(200, unread.statusCode());
        assertEquals(Map.of("status", "unconfirmed"), body(unread));
        assertEquals("private, no-store", unread.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(0, count());

        String token = csrf(teacher);
        var before = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var left = teacher.sendAsync(post(path, token), ofString());
        var right = teacher.sendAsync(post(path, token), ofString());
        var receipt = confirmed(left.get(15, SECONDS));
        assertEquals(receipt, confirmed(right.get(15, SECONDS)));
        assertEquals(receipt, confirmed(teacher.send(post(path, token), ofString())));
        assertEquals(receipt, confirmed(get(teacher, path)));
        assertEquals(1, count());
        assertEquals(Set.of("schemaVersion", "confirmationId", "target", "confirmedByAccountId", "confirmedAt"),
                receipt.keySet());
        assertEquals(1, countValue(receipt.get("schemaVersion")));
        assertEquals("teacher-a", receipt.get("confirmedByAccountId"));
        var target = object(receipt.get("target"));
        assertEquals(Set.of("facilityId", "studentId", "reportId", "revision"), target.keySet());
        assertEquals("facility-a", target.get("facilityId"));
        assertEquals("student-a", target.get("studentId"));
        assertEquals(first, target.get("reportId") + "/revisions/" + target.get("revision"));
        assertTrue(id(receipt.get("confirmationId")));
        assertTrue(instant(receipt.get("confirmedAt")));
        var at = Instant.parse((String) receipt.get("confirmedAt"));
        assertFalse(at.isBefore(before) || at.isAfter(Instant.now()));
        assertEquals(body(published), body(get(teacher, EXACT_REPORT + first)));

        String nextPath = endpoint("facility-a", "student-a", supplement);
        var colleague = login("teacher-b");
        assertEquals("unconfirmed", body(get(teacher, nextPath)).get("status"));
        assertEquals("unconfirmed", body(get(colleague, path)).get("status"));
        var colleagueReceipt = confirmed(colleague.send(post(path, csrf(colleague)), ofString()));
        var nextReceipt = confirmed(teacher.send(post(nextPath, token), ofString()));
        assertEquals("teacher-b", colleagueReceipt.get("confirmedByAccountId"));
        assertNotEquals(receipt.get("confirmationId"), colleagueReceipt.get("confirmationId"));
        assertNotEquals(receipt.get("confirmationId"), nextReceipt.get("confirmationId"));
        assertEquals("unconfirmed", body(get(colleague, nextPath)).get("status"));
        assertEquals(3, count());
    }

    @Test
    void cookieCsrfAndCurrentGrantHideForeignTargetsAndRevokeBothMethods() throws Exception {
        var teacher = login("teacher-a");
        var anonymous = client();
        String path = endpoint("facility-a", "student-a", first);
        String token = csrf(teacher);
        assertEquals(401, get(anonymous, path).statusCode());
        assertEquals(401, anonymous.send(post(path, csrf(anonymous)), ofString()).statusCode());
        var noCsrf = teacher.send(request(path).POST(noBody()).build(), ofString());
        assertEquals(403, noCsrf.statusCode());
        assertEquals("csrf_rejected", body(noCsrf).get("code"));
        var student = login("student-account");
        assertEquals(403, get(student, path).statusCode());
        assertEquals(403, student.send(post(path, csrf(student)), ofString()).statusCode());

        String missing = endpoint("facility-a", "student-a", "not-a-report/revisions/1");
        String wrongOwner = endpoint("facility-a", "student-a", otherReport);
        var absent = get(teacher, missing);
        assertEquals(404, absent.statusCode());
        assertEquals(Map.of("status", "target_not_found"), body(absent));
        assertEquals(404, get(teacher, wrongOwner).statusCode());
        assertEquals(404, teacher.send(post(wrongOwner, token), ofString()).statusCode());
        assertEquals(404, get(teacher, endpoint("facility-a", "student-a", first.split("/")[0] + "/revisions/99")).statusCode());

        String foreignPath = endpoint("facility-b", "student-a", first);
        String nonexistentPath = endpoint("no-facility", "student-a", first);
        var foreign = get(teacher, foreignPath);
        var nonexistent = get(teacher, nonexistentPath);
        assertEquals(403, foreign.statusCode());
        assertEquals(foreign.statusCode(), nonexistent.statusCode());
        assertEquals(body(foreign), body(nonexistent));
        var foreignWrite = teacher.send(post(foreignPath, token), ofString());
        var nonexistentWrite = teacher.send(post(nonexistentPath, token), ofString());
        assertEquals(403, foreignWrite.statusCode());
        assertEquals(foreignWrite.statusCode(), nonexistentWrite.statusCode());
        assertEquals(body(foreignWrite), body(nonexistentWrite));
        assertEquals(403, teacher.send(post(endpoint("facility-a", "student-b", otherReport), token), ofString()).statusCode());
        assertEquals(0, count());

        var original = confirmed(teacher.send(post(path, token), ofString()));
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='student_assignment' AND assignment_id='assignment-teacher-a'",
                Timestamp.from(Instant.now().minusSeconds(1)));
        assertEquals(403, get(teacher, path).statusCode());
        assertEquals(403, teacher.send(post(path, token), ofString()).statusCode());
        assertEquals(original.get("confirmationId"), jdbc.queryForObject(
                "SELECT confirmation_id FROM rhv_report_confirmation", String.class));
        assertEquals(1, count());
    }

    @Test
    void adminCanReadButOnlyTheAssignedTeacherCanWriteConfirmation() throws Exception {
        var since = Timestamp.from(Instant.now().minusSeconds(3600));
        jdbc.update("INSERT INTO rhv_account VALUES ('admin','admin',?,'active',1,?)", passwords.encode(PASSWORD), since);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','member-admin','admin','facility-a','facility_admin',NULL,?,NULL)", since);

        var admin = login("admin");
        String path = endpoint("facility-a", "student-a", first);
        String token = csrf(admin);
        assertEquals(200, get(admin, EXACT_REPORT + first).statusCode());
        var unread = get(admin, path);
        assertEquals(200, unread.statusCode(), unread.body());
        assertEquals(Map.of("status", "unconfirmed"), body(unread));
        assertConfirmationWriteForbidden(admin, path, token);
        assertEquals(0, count());

        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','member-admin-teacher','admin','facility-a','teacher',NULL,?,NULL)", since);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assignment-admin-b','admin','facility-a','student-b',?,NULL)", since);
        assertConfirmationWriteForbidden(admin, path, token);
        assertEquals(0, count());

        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assignment-admin-a','admin','facility-a','student-a',?,NULL)", since);
        assertEquals(Map.of("status", "unconfirmed"), body(get(admin, path)));
        var original = confirmed(admin.send(post(path, token), ofString()));
        assertEquals("admin", original.get("confirmedByAccountId"));
        assertEquals(original, confirmed(get(admin, path)));

        var expired = Timestamp.from(Instant.now().minusSeconds(1));
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND membership_id='member-admin-teacher'", expired);
        assertConfirmationWriteForbidden(admin, path, token);
        jdbc.update("UPDATE rhv_access_grant SET valid_until=NULL WHERE grant_kind='membership' AND membership_id='member-admin-teacher'");
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='student_assignment' AND assignment_id='assignment-admin-a'", expired);
        assertEquals(200, get(admin, EXACT_REPORT + first).statusCode());
        assertEquals(original, confirmed(get(admin, path)));
        assertConfirmationWriteForbidden(admin, path, token);
        assertEquals(original.get("confirmationId"), jdbc.queryForObject(
                "SELECT confirmation_id FROM rhv_report_confirmation", String.class));
        assertEquals(1, count());
    }

    @Test
    void failedInsertReturnsUnavailableAndDoesNotPretendToConfirm() throws Exception {
        var teacher = login("teacher-a");
        String path = endpoint("facility-a", "student-a", first);
        String token = csrf(teacher);
        var forged = request(path).header("X-CSRF-TOKEN", token).header("Content-Type", "application/json")
                .POST(ofString("{\"confirmedByAccountId\":\"teacher-b\"}")).build();
        assertEquals(400, teacher.send(forged, ofString()).statusCode());
        assertEquals(400, get(teacher, path + "?confirmedByAccountId=teacher-b").statusCode());
        assertEquals(400, get(teacher, endpoint("facility-a", "student-a", first.split("/")[0] + "/revisions/0")).statusCode());

        jdbc.execute("""
                CREATE TRIGGER confirmation_http_failure BEFORE INSERT ON rhv_report_confirmation
                FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'synthetic_confirmation_failure'
                """);
        try {
            var failed = teacher.send(post(path, token), ofString());
            assertEquals(503, failed.statusCode(), failed.body());
            assertEquals(Map.of("status", "retryable_error", "reason", "dependency_failure"), body(failed));
            assertEquals(0, count());
            assertEquals("unconfirmed", body(get(teacher, path)).get("status"));
        } finally {
            jdbc.execute("DROP TRIGGER confirmation_http_failure");
        }
        confirmed(teacher.send(post(path, token), ofString()));
        assertEquals(1, count());
    }

    private static String identity(ReportLedgerTest.Sample report, String student) {
        var document = records(report.bundle().get("reports")).stream()
                .filter(row -> student.equals(object(row.get("facts")).get("studentId"))).findFirst().orElseThrow();
        return document.get("reportId") + "/revisions/" + document.get("revision");
    }

    private static String endpoint(String facility, String student, String report) {
        return "/api/reports/" + facility + "/students/" + student + "/" + report + "/confirmation";
    }

    private List<Set<Map<String,Object>>> reportRows() {
        return REPORT_TABLES.stream().map(table -> Set.copyOf(jdbc.queryForList("SELECT * FROM " + table))).toList();
    }

    private int count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_confirmation", Integer.class);
    }

    private HttpClient login(String username) throws Exception {
        var client = client();
        var result = client.send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", csrf(client))
                .POST(ofString("username=" + username + "&password=" + PASSWORD)).build(), ofString());
        assertEquals(204, result.statusCode(), result.body());
        return client;
    }

    private HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private String csrf(HttpClient client) throws Exception {
        var response = get(client, "/api/auth/csrf");
        assertEquals(200, response.statusCode(), response.body());
        return (String) body(response).get("token");
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(request(path).GET().build(), ofString());
    }

    private HttpRequest post(String path, String token) {
        return request(path).header("X-CSRF-TOKEN", token).POST(noBody()).build();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
    }

    private void assertConfirmationWriteForbidden(HttpClient client, String path, String token) throws Exception {
        var response = client.send(post(path, token), ofString());
        assertEquals(403, response.statusCode(), response.body());
        assertEquals(Map.of("status", "forbidden", "reason", "forbidden"), body(response));
    }

    private static Map<String,Object> confirmed(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("confirmed", body(response).get("status"));
        return object(body(response).get("confirmation"));
    }

    private static Map<String,Object> body(HttpResponse<String> response) {
        return object(json(response.body()));
    }
}
