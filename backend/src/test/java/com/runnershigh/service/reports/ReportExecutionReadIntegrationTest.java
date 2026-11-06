package com.runnershigh.service.reports;

import com.runnershigh.service.evidence.EvidenceSelectionAuthority;
import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;

import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
        "rhv.auth.login-max-attempts=100", "rhv.auth.login-window=1m",
        "rhv.auth.login-max-tracked-origins=100", "rhv.auth.login-max-concurrent=2"
})
class ReportExecutionReadIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("report_execution").withUsername("test").withPassword("test");
    private static final String PASSWORD = "synthetic-report-test-password";
    private static final String PATH = "/api/reports/facility-a/2026-11-03";
    private static final Instant FIRST = Instant.parse("2026-11-03T13:00:00Z");
    private static final Instant SECOND = Instant.parse("2026-11-03T17:00:00Z");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MysqlObservationRepository observations;
    @Autowired PasswordEncoder passwords;
    @Autowired Environment environment;
    @Autowired ApplicationContext context;

    @BeforeEach
    void seedDirectory() {
        var since = Timestamp.from(Instant.parse("2026-11-01T00:00:00Z"));
        String hash = passwords.encode(PASSWORD);
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility-a','보고서 학습관','active'),('facility-b','다른 학습관','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility-a','학생 가','active'),('student-b','facility-a','학생 나','active')");
        for (String id : List.of("teacher", "student")) {
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)", id, id, hash, since);
        }
        jdbc.update("INSERT INTO rhv_membership VALUES ('teacher-membership','teacher','facility-a','teacher',NULL,?,NULL)", since);
        jdbc.update("INSERT INTO rhv_membership VALUES ('student-membership','student','facility-a','student','student-a',?,NULL)", since);
        jdbc.update("INSERT INTO rhv_teacher_assignment VALUES ('assignment-a','teacher','facility-a','student-a',?,NULL)", since);
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                new MysqlRosterHistoryRepository(jdbc).beforeMutation(1, Instant.parse("2026-11-02T00:00:00Z")));
    }

    @AfterEach
    void resetData() {
        for (String table : List.of("rhv_report_evidence_intent", "rhv_report_evidence_selection", "rhv_report_slot",
                "rhv_report_student", "rhv_report_bundle", "rhv_report_day", "rhv_report_roster_history", "SPRING_SESSION",
                "rhv_teacher_assignment", "rhv_membership", "rhv_student", "rhv_facility", "rhv_account")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("UPDATE rhv_directory_version SET revision=1 WHERE singleton=1");
    }

    @Test
    void explicitCommandUsesKstBoundariesAndRealStorageWithDuplicateAndUnchangedSlots() throws Exception {
        assertTrue(context.getBeansOfType(ReportDevelopmentCommand.class).isEmpty());
        var interactiveRepository = context.getBean(MysqlReportPublicationRepository.class);
        assertSame(interactiveRepository, context.getBean(EvidenceSelectionAuthority.class));
        assertThrows(IllegalStateException.class, () -> interactiveRepository.getLatest("facility-a", "2026-11-03"));
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            String config = developmentConfig(fixture);
            var command = new ReportDevelopmentCommand(jdbc, transactions, observations, fixture.clock, environment);
            assertThrows(IllegalArgumentException.class, () -> command.run(new DefaultApplicationArguments()));
            assertThrows(IllegalArgumentException.class, () -> command.execute("first_22", null));
            fixture.clock.at = FIRST.minusMillis(1);
            assertEquals("not_due", command.execute("first_22", config).get("status"));
            assertEquals(0, countRows("rhv_report_bundle"));
            fixture.clock.at = FIRST;
            assertEquals("published", command.execute("first_22", config).get("status"));
            assertEquals("duplicate", command.execute("first_22", config).get("status"));
            fixture.clock.at = SECOND.minusMillis(1);
            assertEquals("not_due", command.execute("supplement_02", config).get("status"));
            fixture.clock.at = SECOND;
            assertEquals("unchanged", command.execute("supplement_02", config).get("status"));
            assertEquals("unchanged", command.execute("supplement_02", config).get("status"));
            assertEquals(1, countRows("rhv_report_bundle"));
            assertEquals(2, countRows("rhv_report_slot"));

            var teacher = login("teacher");
            var result = get(teacher, PATH + "?studentId=student-a");
            assertEquals(200, result.statusCode(), result.body());
            var report = object(body(result).get("report"));
            assertEquals("first_22", report.get("publicationSlot"));
            assertEquals(fixture.schedule.get("period"), report.get("period"));
            assertEquals("2026-11-03T13:00:00.000Z", report.get("publishedAt"));
            assertEquals(fixture.schedule.get("firstDataCutoff"), report.get("dataCutoff"));
        }
    }

    @Test
    void loggedInTeacherReadsOnlyAssignedTimelineAndExactReportWithEvidenceIdentity() throws Exception {
        var sample = ReportLedgerTest.samples().stream()
                .filter(candidate -> !candidate.intents().isEmpty())
                .filter(candidate -> records(candidate.bundle().get("reports")).stream().anyMatch(report -> {
                    var facts = object(report.get("facts"));
                    return "student-a".equals(facts.get("studentId")) && !records(facts.get("episodes")).isEmpty();
                }))
                .findFirst().orElseThrow();
        persist(repositoryFor(sample), sample);
        assertEquals(401, get(client(), PATH).statusCode());
        assertEquals(403, get(login("student"), PATH).statusCode());
        var teacher = login("teacher");
        var latest = get(teacher, PATH);
        assertEquals(200, latest.statusCode(), latest.body());
        assertTrue(latest.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
        assertFalse(latest.body().contains("student-b"));
        assertFalse(latest.body().contains("teacherAccountIds"));
        var report = object(body(latest).get("report"));
        var document = records(report.get("reports")).getFirst();
        var facts = object(document.get("facts"));
        assertEquals("student-a", facts.get("studentId"));
        assertEquals("Asia/Seoul", object(report.get("period")).get("timezone"));
        var storedStudent = records(sample.bundle().get("reports")).stream()
                .filter(value -> "student-a".equals(object(value.get("facts")).get("studentId")))
                .findFirst().orElseThrow();
        assertEquals(records(object(storedStudent.get("facts")).get("episodes")), records(facts.get("episodes")));
        assertFalse(records(document.get("evidenceRefs")).isEmpty());
        var firstEvidence = records(document.get("evidenceRefs")).getFirst();
        assertTrue(id(firstEvidence.get("evidenceId")));
        assertTrue(hash(firstEvidence.get("contentHash")));

        String detail = PATH + "/students/student-a/" + document.get("reportId") + "/revisions/";
        var exact = get(teacher, detail + document.get("revision"));
        assertEquals(200, exact.statusCode(), exact.body());
        assertEquals(document, records(object(body(exact).get("report")).get("reports")).getFirst());
        assertEquals(200, get(teacher, PATH + "?facilityRevision=1").statusCode());
        assertEquals(404, get(teacher, detail + "99").statusCode());
        assertEquals(404, get(teacher, PATH + "/students/student-a/wrong-id/revisions/1").statusCode());
        assertEquals(403, get(teacher, detail.replace("/student-a/", "/student-b/") + "1").statusCode());
        assertEquals(403, get(teacher, PATH + "?studentId=student-b").statusCode());
        assertEquals(403, get(teacher, PATH.replace("facility-a", "facility-b")).statusCode());
        assertEquals(400, get(teacher, PATH + "?facilityRevision=1&facilityRevision=2").statusCode());
        assertEquals(400, get(teacher, PATH + "?role=facility_admin").statusCode());
        assertEquals(400, get(teacher, detail + "0").statusCode());
        jdbc.update("UPDATE rhv_teacher_assignment SET valid_until=? WHERE assignment_id='assignment-a'",
                Timestamp.from(Instant.now().minusSeconds(1)));
        try {
            assertEquals(403, get(teacher, detail + document.get("revision")).statusCode());
            assertEquals(403, get(teacher, PATH + "?studentId=student-a").statusCode());
        } finally {
            jdbc.update("UPDATE rhv_teacher_assignment SET valid_until=NULL WHERE assignment_id='assignment-a'");
        }
    }

    @Test
    void afterCutoffRosterChangePublishesAnActualSupplementAndPreservesTheFirstRevision() throws Exception {
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            String config = developmentConfig(fixture);
            var command = new ReportDevelopmentCommand(jdbc, transactions, observations, fixture.clock, environment);
            fixture.clock.at = FIRST;
            assertEquals("published", command.execute("first_22", config).get("status"));
            var teacher = login("teacher");
            var firstResponse = get(teacher, PATH);
            assertEquals(200, firstResponse.statusCode(), firstResponse.body());
            var first = object(body(firstResponse).get("report"));
            var oldDocument = records(first.get("reports")).getFirst();

            fixture.clock.at = FIRST.plusSeconds(60);
            recordNewRosterStudent(fixture.clock.instant());
            fixture.clock.at = SECOND;
            assertEquals("published", command.execute("supplement_02", config).get("status"));
            assertEquals("duplicate", command.execute("supplement_02", config).get("status"));
            assertEquals(2, countRows("rhv_report_bundle"));
            assertEquals(2, countRows("rhv_report_slot"));

            var latestResponse = get(teacher, PATH);
            assertEquals(200, latestResponse.statusCode(), latestResponse.body());
            var latest = object(body(latestResponse).get("report"));
            assertEquals(2L, countValue(latest.get("revision")));
            assertEquals("supplement", latest.get("publicationKind"));
            assertEquals(1L, countValue(object(latest.get("supersedes")).get("revision")));
            assertEquals(fixture.schedule.get("supplementDataCutoff"), latest.get("dataCutoff"));
            assertEquals(List.of("student-a", "student-c"), records(latest.get("students")).stream()
                    .map(student -> student.get("studentId")).toList());
            assertEquals(first, object(body(get(teacher, PATH + "?facilityRevision=1")).get("report")));
            var path = PATH + "/students/student-a/" + oldDocument.get("reportId") + "/revisions/" + oldDocument.get("revision");
            var response = get(teacher, path);
            assertEquals(200, response.statusCode(), response.body());
            assertEquals(oldDocument, records(object(body(response).get("report")).get("reports")).getFirst());
        }
    }

    private void recordNewRosterStudent(Instant at) {
        var history = new MysqlRosterHistoryRepository(jdbc);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            history.beforeMutation(1, at);
            jdbc.update("INSERT INTO rhv_student VALUES ('student-c','facility-a','학생 다','active')");
            jdbc.update("INSERT INTO rhv_teacher_assignment VALUES ('assignment-c','teacher','facility-a','student-c',?,NULL)",
                    Timestamp.from(at));
            jdbc.update("UPDATE rhv_directory_version SET revision=2 WHERE singleton=1");
            history.afterMutation(2, at);
        });
    }

    private String developmentConfig(ReportPublicationEngineTest.Fixture fixture) {
        var policy = ReportPublicationEngineTest.change(object(fixture.input.get("policy")), "mode", "research",
                "modelQuality", "unverified", "qualityEvidenceRef", null, "attention", null, "focus", null);
        return encode(map("schedule", fixture.schedule, "aggregationPolicy", policy, "jobId", "test-report-job",
                "validFrom", "2026-11-03T12:00:00.000Z", "validUntil", "2026-11-04T00:00:00.000Z",
                "maxCaptureBindings", 20, "maxSessionIds", 20, "maxJdbcRows", 1000));
    }

    private MysqlReportPublicationRepository repositoryFor(ReportLedgerTest.Sample sample) {
        var policyHash = object(sample.bundle().get("metadata")).get("policyHash");
        var registry = new ReportJobRegistry("test", List.of(map("jobId", "test-job", "facilityId", "facility-a",
                "serviceDate", "2026-11-03", "policyHash", policyHash,
                "validFrom", "2026-11-03T12:00:00.000Z", "validUntil", "2026-11-04T00:00:00.000Z")));
        var jobs = new ReportJobTransactions(jdbc, transactions, Clock.fixed(SECOND, ZoneOffset.UTC), () -> registry);
        return new MysqlReportPublicationRepository(jdbc, jobs);
    }

    private void persist(MysqlReportPublicationRepository repository, ReportLedgerTest.Sample sample) {
        repository.transaction("facility-a", "2026-11-03", tx -> {
            tx.putBundle(sample.bundle(), sample.intents());
            if (sample.selection() != null) tx.putEvidenceSelection(sample.selection());
            tx.putSlot(sample.slot());
            return null;
        });
    }

    private int countRows(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpClient login(String username) throws Exception {
        var client = client();
        var csrf = get(client, "/api/auth/csrf");
        assertEquals(200, csrf.statusCode());
        var result = client.send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-CSRF-TOKEN", (String) body(csrf).get("token"))
                .POST(HttpRequest.BodyPublishers.ofString("username=" + username + "&password=" + PASSWORD)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, result.statusCode(), result.body());
        return client;
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
    }

    private Map<String,Object> body(HttpResponse<String> response) {
        return object(json(response.body()));
    }
}
