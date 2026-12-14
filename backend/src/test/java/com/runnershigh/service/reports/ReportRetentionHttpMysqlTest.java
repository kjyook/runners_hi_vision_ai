package com.runnershigh.service.reports;

import com.runnershigh.service.retention.StudyRetentionJob;
import static com.runnershigh.service.retention.RetentionPollFixture.pollFacility;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@Import(ReportRetentionHttpMysqlTest.TimeConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.target=44",
    "rhv.study-retention.enabled=true", "rhv.study-retention.poll-delay=PT1H",
    // Spring Session writes its JDBC idle expiry with the wall clock. The app clock advances past 90 days.
    "spring.session.timeout=365d", "server.servlet.session.timeout=365d",
    "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=100", "rhv.auth.login-window=1m",
    "rhv.auth.login-max-tracked-origins=100", "rhv.auth.login-max-concurrent=2"
})
class ReportRetentionHttpMysqlTest {
    private static final String FACILITY = "facility-a";
    private static final String DATE = "2026-11-03";
    private static final String STUDENT = "student-a";
    private static final String PASSWORD = "retention-fixture-password";
    private static final Instant INITIAL = Instant.parse("2026-11-03T17:30:00Z");
    private static final Instant DETAIL_EXPIRY = Instant.parse("2026-12-03T17:00:00Z");
    private static final Instant REPORT_EXPIRY = Instant.parse("2027-02-01T17:00:00Z");

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("report_retention_http").withUsername("test").withPassword("test-only");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeConfiguration {
        @Bean @Primary RetentionTestClock retentionTestClock() { return new RetentionTestClock(); }
    }

    static final class RetentionTestClock extends Clock {
        volatile Instant current = INITIAL;
        @Override public Instant instant() { return current; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(current, zone); }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired PasswordEncoder passwords;
    @Autowired RetentionTestClock clock;
    @Autowired StudyRetentionJob retention;
    @Value("${local.server.port}") int port;

    @Test
    @org.springframework.test.context.jdbc.Sql("/db/migration/V50__facility_retention_work.sql")
    void preexistingRevisionsAndConfirmationKeepTheirIdentityUntilTheirOwnDeadline() throws Exception {
        var cutoffs = existingReports();
        String firstPath = reportPath(cutoffs.getFirst());
        String secondPath = reportPath(cutoffs.getLast());
        String firstConfirmation = confirmPath(cutoffs.getFirst());
        String secondConfirmation = confirmPath(cutoffs.getLast());

        Map<String, Object> first;
        Map<String, Object> second;
        Map<String, Object> firstReceipt;
        Map<String, Object> secondReceipt;
        try (var teacher = login("teacher")) {
            first = report(teacher, firstPath);
            second = report(teacher, secondPath);
            firstReceipt = postConfirmation(teacher, firstConfirmation);
            secondReceipt = postConfirmation(teacher, secondConfirmation);
            assertNotEquals(firstReceipt, secondReceipt);
            assertEquals("available", object(first.get("timeline")).get("status"));
        }

        clock.current = DETAIL_EXPIRY.minusMillis(1);
        assertTrue(pollFacility(retention, FACILITY).failedPhases().isEmpty());
        try (var teacher = login("teacher")) {
            assertEquals(first, report(teacher, firstPath));
            assertEquals(second, report(teacher, secondPath));
            assertEquals(firstReceipt, get(teacher, firstConfirmation, 200));
            assertEquals(secondReceipt, get(teacher, secondConfirmation, 200));
        }
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student_detail", Long.class) > 0);

        clock.current = DETAIL_EXPIRY;
        try (var teacher = login("teacher")) {
            assertExpiredDetail(first, report(teacher, firstPath));
            assertExpiredDetail(second, report(teacher, secondPath));
            assertEquals(firstReceipt, get(teacher, firstConfirmation, 200));
            assertEquals(secondReceipt, postConfirmation(teacher, secondConfirmation));
        }
        assertTrue(pollFacility(retention, FACILITY).failedPhases().isEmpty());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student_detail", Long.class));
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_confirmation", Long.class));
        assertEquals(0L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_report_student
                WHERE JSON_CONTAINS_PATH(record_json, 'one', '$.timeline')
                """, Long.class));

        clock.current = REPORT_EXPIRY.minusMillis(1);
        try (var teacher = login("teacher"); var unassigned = login("unassigned")) {
            assertExpiredDetail(first, report(teacher, firstPath));
            assertEquals(firstReceipt, get(teacher, firstConfirmation, 200));
            get(unassigned, firstPath, 403);
            get(unassigned, firstConfirmation, 403);
        }

        clock.current = REPORT_EXPIRY;
        try (var teacher = login("teacher")) {
            get(teacher, firstPath, 404);
            get(teacher, secondPath, 404);
            get(teacher, firstConfirmation, 404);
            get(teacher, secondConfirmation, 404);
            var response = request(teacher, secondConfirmation, "POST", csrf(teacher));
            assertEquals(404, response.statusCode(), response.body());
        }
        assertTrue(pollFacility(retention, FACILITY).failedPhases().isEmpty());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_confirmation", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle", Long.class));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_day WHERE facility_id='other'", Long.class));
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account", Long.class));
    }

    private List<Map<String, Object>> existingReports() throws Exception {
        var since = Timestamp.from(INITIAL.minusSeconds(86_400));
        String hash = passwords.encode(PASSWORD);
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility-a','Fixture','active'),('other','Other','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility-a','Fixture A','active'),('student-b','facility-a','Fixture B','active')");
        for (String account : List.of("teacher", "unassigned")) {
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)", account, account, hash, since);
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,'facility-a','teacher',NULL,?,NULL)", "member-" + account, account, since);
        }
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assigned','teacher','facility-a','student-a',?,NULL)", since);
        jdbc.update("INSERT INTO rhv_report_day (facility_id,service_date,latest_revision) VALUES ('other','2027-02-01',0)");

        var fixture = ReportRepositoryTest.supplementFixture();
        Object policyHash = object(fixture.first().bundle().get("metadata")).get("policyHash");
        var registry = new ReportJobRegistry("retention-fixture", List.of(map("jobId","retention-fixture",
                "facilityId",FACILITY,"serviceDate",DATE,"policyHash",policyHash,
                "validFrom","2026-11-03T12:00:00.000Z","validUntil","2026-11-04T00:00:00.000Z")));
        // The earlier writer intentionally has no active retention policy.
        var jobs = new ReportJobTransactions(jdbc, transactions, Clock.fixed(INITIAL, ZoneOffset.UTC), () -> registry);
        var originalWriter = new MysqlReportPublicationRepository(jdbc, jobs);
        return List.of(fixture.first(), fixture.next()).stream().map(sample -> {
            var bundle = new LinkedHashMap<>(sample.bundle());
            var documents = records(bundle.get("reports")).stream().map(source -> {
                var report = new LinkedHashMap<>(source);
                var period = object(object(source.get("facts")).get("period"));
                var start = map("kind","study_start","at",period.get("start"),"sessionId","retention-session",
                        "eventId","retention-start","eventRevision",1);
                report.put("timeline", map("schemaVersion",1,"status","available",
                        "sessionStatus","recorded","entries",List.of(start)));
                return report;
            }).toList();
            bundle.put("reports",documents);
            originalWriter.transaction(FACILITY, DATE, tx -> {
                tx.putBundle(bundle, sample.intents());
                if (sample.selection() != null) tx.putEvidenceSelection(sample.selection());
                tx.putSlot(sample.slot());
                return null;
            });
            return documents.stream().filter(report -> STUDENT.equals(object(report.get("facts")).get("studentId")))
                    .findFirst().map(report -> pick(report,"reportId","revision")).orElseThrow();
        }).toList();
    }

    private HttpClient login(String user) throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        var login = HttpRequest.newBuilder(uri("/api/auth/login")).header("X-CSRF-TOKEN",csrf(client))
                .header("Content-Type","application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=" + user + "&password=" + PASSWORD)).build();
        var result = client.send(login,HttpResponse.BodyHandlers.ofString());
        assertEquals(204,result.statusCode(),result.body());
        return client;
    }

    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }
    private static String pathSuffix(Map<String, Object> target) { return target.get("reportId") + "/revisions/" + target.get("revision"); }
    private static String reportPath(Map<String, Object> target) { return "/api/reports/" + FACILITY + "/" + DATE + "/students/" + STUDENT + "/" + pathSuffix(target); }
    private static String confirmPath(Map<String, Object> target) { return "/api/reports/" + FACILITY + "/students/" + STUDENT + "/" + pathSuffix(target) + "/confirmation"; }

    private HttpResponse<String> request(HttpClient client, String path, String method, String csrf) throws Exception {
        var req = HttpRequest.newBuilder(uri(path));
        if (csrf != null) req.header("X-CSRF-TOKEN",csrf);
        return client.send(req.method(method,HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
    }

    private Map<String,Object> get(HttpClient client, String path, int expected) throws Exception {
        var response = request(client,path,"GET",null);
        assertEquals(expected,response.statusCode(),response.body());
        return object(json(response.body()));
    }

    private String csrf(HttpClient client) throws Exception { return (String)get(client,"/api/auth/csrf",200).get("token"); }
    private Map<String,Object> postConfirmation(HttpClient client, String path) throws Exception {
        var response = request(client,path,"POST",csrf(client));
        assertEquals(200,response.statusCode(),response.body());
        return object(json(response.body()));
    }

    private Map<String,Object> report(HttpClient client, String path) throws Exception {
        var response = get(client,path,200);
        assertEquals("available",response.get("status"));
        return records(object(response.get("report")).get("reports")).getFirst();
    }

    private static void assertExpiredDetail(Map<String,Object> original, Map<String,Object> retained) {
        assertEquals("expired",object(retained.get("timeline")).get("status"));
        assertEquals(original.get("reportId"),retained.get("reportId"));
        assertEquals(original.get("revision"),retained.get("revision"));
        assertEquals(original.get("summary"),retained.get("summary"));
        assertEquals(original.get("findings"),retained.get("findings"));
        assertEquals(original.get("publishedAt"),retained.get("publishedAt"));
    }
}
