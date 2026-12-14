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
import static com.runnershigh.service.reports.ReportPublicationEngineTest.change;
import static com.runnershigh.service.reports.ReportPublicationEngineTest.same;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.target=44",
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
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','teacher-membership','teacher','facility-a','teacher',NULL,?,NULL)", since);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','student-membership','student','facility-a','student','student-a',?,NULL)", since);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assignment-a','teacher','facility-a','student-a',?,NULL)", since);
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                new MysqlRosterHistoryRepository(jdbc).beforeMutation(1, Instant.parse("2026-11-02T00:00:00Z")));
    }

    @AfterEach
    void resetData() {
        for (String table : List.of("rhv_report_evidence_intent", "rhv_report_evidence_selection", "rhv_report_slot",
                "rhv_report_student_detail", "rhv_report_student", "rhv_report_bundle", "rhv_report_day", "rhv_report_roster_history WHERE directory_revision>0", "SPRING_SESSION",
                "rhv_evidence_request", "rhv_evidence_asset", "rhv_evidence_local", "rhv_intake_event_commit", "rhv_study_event", "rhv_study_session",
                "rhv_observation_state", "rhv_observation", "rhv_observation_key", "rhv_capture",
                "rhv_device_registration", "rhv_device_enrollment",
                "rhv_access_grant WHERE grant_kind='student_assignment'", "rhv_access_grant WHERE grant_kind='membership'", "rhv_student", "rhv_facility", "rhv_account")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");
        jdbc.update("UPDATE rhv_intake_revision SET revision=0 WHERE singleton=1");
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
        var repository = repositoryFor(sample);
        persist(repository, sample);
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
        var evidence = records(report.get("evidenceAvailability"));
        var intent = sample.intents().stream().filter(row -> "student-a".equals(row.get("studentId"))).findFirst().orElseThrow();
        var expectedEvidence = change(pick(intent, "reportId", "reportRevision", "evidenceId", "contentHash"), "status", "pending");
        same(expectedEvidence, evidenceStatus(evidence, intent));
        assertTrue(evidence.stream().allMatch(row -> document.get("reportId").equals(row.get("reportId"))));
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
        var exactReport = object(body(exact).get("report"));
        assertEquals(document, records(exactReport.get("reports")).getFirst());
        assertEquals(evidence, records(exactReport.get("evidenceAvailability")));
        jdbc.update("""
                INSERT INTO rhv_evidence_local
                (binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,state,expires_at_ms,record_json)
                VALUES (?,?,?,?,?,?,?,'expired',?,'{}')
                """, "a".repeat(64), intent.get("facilityId"), intent.get("studentId"), intent.get("deviceId"),
                intent.get("captureId"), intent.get("evidenceId"), intent.get("contentHash"), Instant.now().minusSeconds(1).toEpochMilli());
        var expired = object(body(get(teacher, detail + document.get("revision"))).get("report"));
        assertEquals(document, records(expired.get("reports")).getFirst());
        same(change(expectedEvidence, "status", "unavailable"),
                evidenceStatus(records(expired.get("evidenceAvailability")), intent));
        assertEquals(1, jdbc.update("DELETE FROM rhv_evidence_local WHERE binding_key=?", "a".repeat(64)));
        String attemptedAt = serviceTime(SECOND);
        repository.recordEvidenceDispatch("facility-a", "2026-11-03", List.of(
                map("intentId", intent.get("intentId"), "attemptedAt", attemptedAt,
                        "status", "unavailable", "requestId", null)));
        assertEvidenceRead(teacher, detail + document.get("revision"), document, intent, "unavailable");

        var acquired = sample.intents().stream().filter(row -> "student-a".equals(row.get("studentId")))
                .filter(row -> !intent.get("intentId").equals(row.get("intentId"))).findFirst().orElseThrow();
        var future = Instant.now().plusSeconds(3600).toEpochMilli();
        seedReadyEvidence(acquired, future);
        repository.recordEvidenceDispatch("facility-a", "2026-11-03", List.of(
                map("intentId", acquired.get("intentId"), "attemptedAt", attemptedAt,
                        "status", "request_registered", "requestId", "ready-request")));
        assertEvidenceRead(teacher, detail + document.get("revision"), document, acquired, "unavailable");
        assertEquals(1, jdbc.update("""
                UPDATE rhv_evidence_request SET record_json=JSON_SET(record_json,'$.targetRef.revision',?)
                WHERE request_id='ready-request'
                """, countValue(acquired.get("reportRevision"))));
        assertEvidenceRead(teacher, detail + document.get("revision"), document, acquired, "available");
        assertEquals(1, jdbc.update("UPDATE rhv_evidence_asset SET expires_at_ms=? WHERE asset_id='ready-asset'",
                Instant.now().minusSeconds(1).toEpochMilli()));
        assertEvidenceRead(teacher, detail + document.get("revision"), document, acquired, "unavailable");
        assertEquals(200, get(teacher, PATH + "?facilityRevision=1").statusCode());
        assertEquals(404, get(teacher, detail + "99").statusCode());
        assertEquals(404, get(teacher, PATH + "/students/student-a/wrong-id/revisions/1").statusCode());
        assertEquals(403, get(teacher, detail.replace("/student-a/", "/student-b/") + "1").statusCode());
        assertEquals(403, get(teacher, PATH + "?studentId=student-b").statusCode());
        assertEquals(403, get(teacher, PATH.replace("facility-a", "facility-b")).statusCode());
        assertEquals(400, get(teacher, PATH + "?facilityRevision=1&facilityRevision=2").statusCode());
        assertEquals(400, get(teacher, PATH + "?role=facility_admin").statusCode());
        assertEquals(400, get(teacher, detail + "0").statusCode());
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='student_assignment' AND assignment_id='assignment-a'",
                Timestamp.from(Instant.now().minusSeconds(1)));
        try {
            assertEquals(403, get(teacher, detail + document.get("revision")).statusCode());
            assertEquals(403, get(teacher, PATH + "?studentId=student-a").statusCode());
        } finally {
            jdbc.update("UPDATE rhv_access_grant SET valid_until=NULL WHERE grant_kind='student_assignment' AND assignment_id='assignment-a'");
        }
    }

    private void assertEvidenceRead(HttpClient teacher, String path, Map<String,Object> document,
            Map<String,Object> intent, String status) throws Exception {
        var response = get(teacher, path);
        assertEquals(200, response.statusCode(), response.body());
        var report = object(body(response).get("report"));
        assertEquals(document, records(report.get("reports")).getFirst());
        var expected = change(pick(intent, "reportId", "reportRevision", "evidenceId", "contentHash"), "status", status);
        same(expected, evidenceStatus(records(report.get("evidenceAvailability")), intent));
    }

    private void seedReadyEvidence(Map<String,Object> intent, long expires) {
        String binding = "b".repeat(64);
        jdbc.update("""
                INSERT INTO rhv_evidence_asset
                (binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,asset_id,
                storage_key,state,expires_at_ms,record_json,blob_json)
                VALUES (?,?,?,?,?,?,?,'ready-asset',?,'available',?,'{}','{}')
                """, binding, intent.get("facilityId"), intent.get("studentId"), intent.get("deviceId"),
                intent.get("captureId"), intent.get("evidenceId"), intent.get("contentHash"), "c".repeat(64), expires);
        var target = map("kind", "report", "reportId", intent.get("reportId"),
                "revision", countValue(intent.get("reportRevision")) + 1);
        jdbc.update("""
                INSERT INTO rhv_evidence_request
                (binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,request_id,
                deduplication_key,state,expires_at_ms,asset_id,server_retention_ms,server_policy_version,record_json)
                VALUES (?,?,?,?,?,?,?,'ready-request',?,'ready',?,'ready-asset',604800000,'test',?)
                """, binding, intent.get("facilityId"), intent.get("studentId"), intent.get("deviceId"),
                intent.get("captureId"), intent.get("evidenceId"), intent.get("contentHash"), "d".repeat(64), expires,
                encode(map("purpose", "report_evidence", "targetRef", target)));
    }

    private static Map<String,Object> evidenceStatus(List<Map<String,Object>> statuses, Map<String,Object> intent) {
        return statuses.stream().filter(row -> intent.get("evidenceId").equals(row.get("evidenceId")))
                .findFirst().orElseThrow();
    }

    @Test
    void afterCutoffRosterChangePublishesAnActualSupplementAndPreservesTheFirstRevision() throws Exception {
        var beforeFirst=FIRST.minusSeconds(60);
        mutateRoster(1, beforeFirst, () -> {
            String passwordHash = passwords.encode(PASSWORD);
            for (String account : List.of("other-teacher", "admin")) {
                jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",
                        account, account, passwordHash, Timestamp.from(beforeFirst));
            }
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','other-teacher-membership','other-teacher','facility-a','teacher',NULL,?,NULL)",
                    Timestamp.from(beforeFirst));
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','admin-membership','admin','facility-a','facility_admin',NULL,?,NULL)",
                    Timestamp.from(beforeFirst));
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assignment-b','other-teacher','facility-a','student-b',?,NULL)",
                    Timestamp.from(beforeFirst));
            jdbc.update("INSERT INTO rhv_student VALUES ('foreign-student','facility-b','다른 학습관 학생','active')");
        });
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            String config = developmentConfig(fixture);
            var command = new ReportDevelopmentCommand(jdbc, transactions, observations, fixture.clock, environment);
            fixture.clock.at = FIRST;
            assertEquals("published", command.execute("first_22", config).get("status"));
            var teacher = login("teacher");
            var otherTeacher = login("other-teacher");
            var admin = login("admin");
            var firstResponse = get(teacher, PATH);
            assertEquals(200, firstResponse.statusCode(), firstResponse.body());
            var first = object(body(firstResponse).get("report"));
            var oldDocument = records(first.get("reports")).getFirst();
            assertEquals(map("student-a", "학생 가"), first.get("studentLabels"));
            assertEquals(map("student-b", "학생 나"), labels(otherTeacher, PATH));
            assertEquals(map("student-a", "학생 가", "student-b", "학생 나"), labels(admin, PATH));

            fixture.clock.at = FIRST.plusSeconds(60);
            var afterFirst = fixture.clock.instant();
            mutateRoster(2, afterFirst, () -> {
                jdbc.update("UPDATE rhv_student SET display_name=? WHERE student_id='student-a'", "이름 변경 학생");
                jdbc.update("INSERT INTO rhv_student VALUES ('student-c','facility-a','학생 다','active')");
                jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assignment-c','teacher','facility-a','student-c',?,NULL)",
                        Timestamp.from(afterFirst));
            });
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
            assertEquals(map("student-a", "이름 변경 학생", "student-c", "학생 다"), latest.get("studentLabels"));
            assertEquals(map("student-b", "학생 나"), labels(otherTeacher, PATH));
            assertEquals(map("student-a", "이름 변경 학생", "student-b", "학생 나", "student-c", "학생 다"), labels(admin, PATH));
            assertEquals(first, object(body(get(teacher, PATH + "?facilityRevision=1")).get("report")));
            assertEquals(map("student-b", "학생 나"), labels(otherTeacher, PATH + "?facilityRevision=1"));
            assertEquals(map("student-a", "학생 가", "student-b", "학생 나"), labels(admin, PATH + "?facilityRevision=1"));
            var path = PATH + "/students/student-a/" + oldDocument.get("reportId") + "/revisions/";
            var response = get(teacher, path + oldDocument.get("revision"));
            assertEquals(200, response.statusCode(), response.body());
            var historicalDetail = object(body(response).get("report"));
            assertEquals(oldDocument, records(historicalDetail.get("reports")).getFirst());
            assertEquals(map("student-a", "학생 가"), historicalDetail.get("studentLabels"));
            assertEquals(map("student-a", "학생 가"), labels(admin, path + oldDocument.get("revision")));
            assertEquals(map("student-a", "이름 변경 학생"), labels(teacher, path + "2"));
            assertEquals(403, get(otherTeacher, path + "1").statusCode());
            assertEquals(403, get(otherTeacher, PATH + "?studentId=student-a").statusCode());
            assertEquals(403, get(admin, PATH.replace("facility-a", "facility-b")).statusCode());
        }
    }

    @Test
    void manualRecoveryPublishesLateAReceiptWithoutChangingTheFirstBodyOrReleasingScores() throws Exception {
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            seedAIntake(fixture);
            String config = developmentConfig(fixture);
            var command = new ReportDevelopmentCommand(jdbc, transactions, observations, fixture.clock, environment);
            fixture.clock.at = FIRST;
            jdbc.execute("""
                    CREATE TRIGGER fail_first_slot BEFORE INSERT ON rhv_report_publication FOR EACH ROW
                    BEGIN IF NEW.slot IS NOT NULL AND NEW.job_id IS NULL AND NEW.revision IS NULL THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='first slot failure'; END IF; END
                    """);
            try {
                assertEquals("retryable_error", command.execute("first_22", config).get("status"));
                assertEquals(0, countRows("rhv_report_bundle"));
                assertEquals(0, countRows("rhv_report_student"));
            } finally {
                jdbc.execute("DROP TRIGGER fail_first_slot");
            }
            fixture.clock.at = SECOND;
            assertEquals("published", command.execute("supplement_02", config).get("status"));
            assertEquals("duplicate", command.execute("supplement_02", config).get("status"));
            assertEquals(2, countRows("rhv_report_bundle"));
            assertEquals(2, countRows("rhv_report_slot"));
            assertEquals(0, countRows("rhv_evidence_request"));

            var teacher = login("teacher");
            var first = object(body(get(teacher, PATH + "?facilityRevision=1")).get("report"));
            var second = object(body(get(teacher, PATH + "?facilityRevision=2")).get("report"));
            assertEquals("delayed_first", first.get("publicationKind"));
            assertEquals(fixture.schedule.get("firstDataCutoff"), first.get("dataCutoff"));
            assertEquals("supplement", second.get("publicationKind"));
            assertEquals(1L, countValue(object(second.get("supersedes")).get("revision")));
            var original = records(first.get("reports")).getFirst();
            var supplement = records(second.get("reports")).getFirst();
            assertEquals(List.of("observation-0"), observationIds(original));
            assertEquals(List.of("observation-0", "observation-1"), observationIds(supplement));
            assertNoFocusScore(original);
            assertNoFocusScore(supplement);
            assertNotEquals(original.get("content"), supplement.get("content"));
            String revision1 = PATH + "/students/student-a/" + original.get("reportId") + "/revisions/1";
            assertEquals(original, records(object(body(get(teacher, revision1)).get("report")).get("reports")).getFirst());
        }
    }

    private static List<Object> observationIds(Map<String,Object> report) {
        return records(object(object(report.get("facts")).get("input")).get("selected"))
                .stream().map(row -> row.get("observationId")).toList();
    }

    private static void assertNoFocusScore(Map<String,Object> report) {
        var focus = object(object(report.get("facts")).get("focus"));
        assertTrue(focus.containsKey("value"));
        assertNull(focus.get("value"));
        assertNull(focus.get("seatedMean"));
        var sentences = records(object(report.get("content")).get("sentences"));
        assertTrue(sentences.stream().anyMatch(row -> ((String) row.get("text")).contains("산출하지 않았습니다.")));
        assertFalse(sentences.stream().anyMatch(row -> ((String) row.get("text")).matches(".*집중.*[0-9]+점.*")));
    }

    private void seedAIntake(ReportPublicationEngineTest.Fixture fixture) {
        String device = (String) object(records(fixture.input.get("captures")).getFirst().get("submission")).get("deviceId");
        String enrollment = "00000000-0000-0000-0000-000000000003";
        var start = Timestamp.from(FIRST.minus(Duration.ofDays(2)));
        var end = Timestamp.from(SECOND.plus(Duration.ofDays(2)));
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES (?,?,?,?,NULL)", enrollment, "b".repeat(64), start, end);
        jdbc.update("""
                INSERT INTO rhv_device_registration
                VALUES (?,?,'student','facility-a','student-a','fixture-registration',1,?,?,NULL)
                """, device, enrollment, start, end);
        long commit = 0;
        // The third capture is received before the supplement cutoff but taken the next KST day.
        Instant nextDay = SECOND.minus(Duration.ofHours(1));
        for (var rawCapture : records(fixture.input.get("captures")).subList(0, 3)) {
            var capture = rawCapture;
            var submission = object(capture.get("submission"));
            if ("capture-2".equals(submission.get("captureId"))) {
                submission = change(submission, "capturedAt", serviceTime(nextDay));
                capture = change(capture, "submission", submission, "receivedAt", serviceTime(nextDay.plusSeconds(1)));
            }
            jdbc.update("""
                    INSERT INTO rhv_capture
                    (capture_id,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json)
                    VALUES (?,'student','facility-a','student-a',?,?,?,?)
                    """, submission.get("captureId"), device, epoch(capture.get("receivedAt")), ++commit, encode(capture));
        }
        for (var rawObservation : records(fixture.input.get("observations")).subList(0, 3)) {
            var observation = rawObservation;
            var stored = object(observation.get("revision"));
            var submission = change(object(stored.get("submission")), "focus", null);
            String observationId = (String) submission.get("observationId");
            if ("observation-2".equals(observationId)) {
                submission = change(submission, "analyzedAt", serviceTime(nextDay.plusSeconds(1)));
                observation = change(observation, "captureReceivedAt", serviceTime(nextDay.plusSeconds(1)));
            }
            long received = switch (observationId) {
                case "observation-1" -> FIRST.plusSeconds(60).toEpochMilli();
                case "observation-2" -> nextDay.plusSeconds(2).toEpochMilli();
                default -> epoch(stored.get("receivedAt"));
            };
            var revised = change(observation, "revision", change(stored, "submission", submission,
                    "receivedAt", serviceTime(Instant.ofEpochMilli(received))));
            Object id = submission.get("observationId");
            Object capture = submission.get("captureId");
            jdbc.update("INSERT INTO rhv_observation_key VALUES (?,?,'canonical')", id, capture);
            jdbc.update("""
                    INSERT INTO rhv_observation
                    (observation_id,capture_id,analysis_revision,account_id,facility_id,student_id,device_id,
                    received_at_ms,commit_revision,record_json,latest_state_revision,latest_state_order,state_count)
                    VALUES (?,?,1,'student','facility-a','student-a',?,?,?,?,?,1,1)
                    """, id, capture, device, received, ++commit, encode(revised), commit);
            jdbc.update("INSERT INTO rhv_observation_state VALUES (?,?,1,?,'linked',?)", id, commit, received,
                    epoch(observation.get("captureReceivedAt")));
        }
        for (var event : records(object(fixture.input.get("sessions")).get("events"))) {
            jdbc.update("""
                    INSERT INTO rhv_study_session (session_id,facility_id,student_id)
                    VALUES (?,'facility-a','student-a') ON DUPLICATE KEY UPDATE session_id=session_id
                    """, event.get("sessionId"));
            jdbc.update("""
                    INSERT INTO rhv_study_event
                        (event_id,event_revision,session_id,sequence,facility_id,student_id,device_id,provenance,
                         occurred_at_ms,received_at_ms,record_json)
                    VALUES (?,1,?,?,'facility-a','student-a',?,'observation_intake',?,?,?)
                    """, event.get("eventId"), event.get("sessionId"), event.get("sequence"), device,
                    epoch(event.get("occurredAt")), epoch(event.get("receivedAt")), encode(event));
            jdbc.update("INSERT INTO rhv_intake_event_commit VALUES (?,1,?,?,'student')",
                    event.get("eventId"), event.get("sessionId"), ++commit);
        }
        jdbc.update("UPDATE rhv_intake_revision SET revision=? WHERE singleton=1", commit);
    }

    private static String serviceTime(Instant instant) {
        return com.runnershigh.service.shared.ServiceTime.format(instant);
    }

    private static long epoch(Object value) {
        return Instant.parse((String) value).toEpochMilli();
    }

    private void mutateRoster(long revision, Instant at, Runnable mutation) {
        var history = new MysqlRosterHistoryRepository(jdbc);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            history.beforeMutation(revision, at);
            mutation.run();
            jdbc.update("UPDATE rhv_report_roster_history SET current_revision=? WHERE directory_revision=0", revision + 1);
            history.afterMutation(revision + 1, at);
        });
    }

    private Map<String,Object> labels(HttpClient reader, String path) throws Exception {
        var response = get(reader, path);
        assertEquals(200, response.statusCode(), response.body());
        return object(object(body(response).get("report")).get("studentLabels"));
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
