package com.runnershigh.service.reports;

import com.runnershigh.service.observations.CapturePlanEventRead;
import com.runnershigh.service.observations.CapturePlanEventWire;
import com.runnershigh.service.observations.MysqlCapturePlanEventRepository;
import com.runnershigh.service.study.MysqlStudyRepository;
import com.runnershigh.service.study.StudyTransition;
import com.runnershigh.service.study.StudyWire;
import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.observations.ObservationWire;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.io.TempDir;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;

import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.reports.ReportPublicationEngineTest.change;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@ActiveProfiles("report-publication-development")
@Import(ReportTimelineMysqlIntegrationTest.JobFixture.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.target=44",
        "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
        "rhv.auth.login-max-attempts=100", "rhv.auth.login-window=1m",
        "rhv.auth.login-max-tracked-origins=100", "rhv.auth.login-max-concurrent=2",
        "rhv.report-publication-development.enabled=true", "rhv.report-publication-development.retry-delay=1s",
        "rhv.capture-plan-events.enabled=true", "rhv.capture-plan-events.max-records=100",
        "rhv.capture-plan-events.max-report-rows=40",
        "rhv.capture-plan-policies.enabled=true", "rhv.capture-plan-policies.max-json-bytes=4096",
        "rhv.capture-plan-policies.max-concurrent-requests=8", "rhv.capture-plan-policies.request-timeout=5s",
        "rhv.capture-plan-policies.max-policies=100", "rhv.capture-plan-policies.max-requests=100",
        "rhv.evidence.enabled=true", "rhv.evidence.max-image-bytes=4096",
        "rhv.evidence.max-concurrent-uploads=2", "rhv.evidence.request-timeout=5s",
        "rhv.evidence.max-metadata-bytes=4096", "rhv.evidence.max-concurrent-metadata-requests=2",
        "rhv.evidence.server-retention-policy-version=timeline-fixture", "rhv.evidence.request-ttl=1h"
})
class ReportTimelineMysqlIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("report_timeline").withUsername("test").withPassword("test");
    private static final String DATE = "2026-11-03";
    private static final String PATH = "/api/reports/facility-a/" + DATE;
    private static final String STUDENT = "student-a";
    private static final String DEVICE = "fixture-device-a";
    private static final String SESSION = "fixture-study-a";
    private static final String PASSWORD = "timeline-fixture-password";
    private static final String FIRST = "2026-11-03T13:00:00.000Z";
    private static final String SECOND = "2026-11-03T17:00:00.000Z";
    private static final String STREAM = "fixture-stream-a";
    private static final Map<String,Object> EVIDENCE_POLICY = map("version","timeline-fixture",
            "strategy","finding_order_round_robin","maxPerStudent",0,"maxPerReport",0,
            "maxBytesPerReport",0,"maxBytesPerImage",0,"metadataTimeoutMs",500,"dispatchTimeoutMs",500);

    @TempDir static Path temp;

    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("rhv.capture-settings.registry-json", () -> System.getProperty("rhv.capture-settings.registry-json")
                .replace("\"facility\"", "\"facility-a\""));
        properties.add("rhv.evidence.private-root", () -> {
            try {
                return temp.toRealPath().resolve("private-evidence").toString();
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        });
        properties.add("rhv.report-publication-development.job-json", () -> {
            try (var f = new ReportPublicationEngineTest.Fixture()) {
                return encode(map("schedule",f.schedule,"aggregationPolicy",policy(f),"evidencePolicy",EVIDENCE_POLICY,
                        "jobId","timeline-test","validFrom","2026-11-03T12:00:00.000Z",
                        "validUntil","2026-11-03T20:00:00.000Z",
                        "maxCaptureBindings",20,"maxSessionIds",20,"maxJdbcRows",2000));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JobFixture {
        @Bean @Primary ReportPublicationEngineTest.MutableClock timelineClock() {
            var clock = new ReportPublicationEngineTest.MutableClock();
            clock.at = Instant.parse(FIRST).minusMillis(1);
            return clock;
        }

        @Bean ReportDevelopmentPublicationJobIntegrationTest.CapturedScheduler taskScheduler() {
            return new ReportDevelopmentPublicationJobIntegrationTest.CapturedScheduler();
        }
    }

    private static Map<String,Object> policy(ReportPublicationEngineTest.Fixture f) {
        return change(object(f.input.get("policy")),"focus",null);
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MysqlObservationRepository observations;
    @Autowired PasswordEncoder passwords;
    @Autowired ApplicationContext context;
    private ReportPublicationEngineTest.Fixture fixture;
    @Autowired ReportPublicationEngineTest.MutableClock clock;
    @Autowired ReportDevelopmentPublicationJob job;
    @Autowired ReportDevelopmentPublicationJobIntegrationTest.CapturedScheduler scheduler;

    @BeforeEach void seed() throws Exception {
        fixture = new ReportPublicationEngineTest.Fixture();

        var since = Timestamp.from(Instant.parse("2026-11-01T00:00:00Z"));
        var expiry = Timestamp.from(Instant.parse("2026-11-11T00:00:00Z"));
        var passwordHash = passwords.encode(PASSWORD);
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility-a','타임라인 학습관','active'),('foreign','다른 학습관','active')");
        jdbc.update("""
                INSERT INTO rhv_student VALUES ('student-a','facility-a','학생 가','active'),
                    ('student-b','facility-a','학생 나','active'),('foreign-student','foreign','다른 학생','active')
                """);
        for (String account : List.of("teacher", "unassigned", "student")) {
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)", account, account, passwordHash, since);
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,'facility-a',?,?,?,NULL)", account + "-membership",
                    account, account.equals("student") ? "student" : "teacher", account.equals("student") ? STUDENT : null, since);
        }
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assigned','teacher','facility-a','student-a',?,NULL)", since);
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES ('fixture-enrollment',?,?,?,NULL)", "a".repeat(64), since, expiry);
        jdbc.update("""
                INSERT INTO rhv_device_registration
                VALUES (?,'fixture-enrollment','student','facility-a','student-a','fixture-registration',1,?,?,NULL)
                """, DEVICE, since, expiry);
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                new MysqlRosterHistoryRepository(jdbc).beforeMutation(1, Instant.parse("2026-11-02T00:00:00Z")));
    }

    @AfterEach void clear() {
        fixture.close();
        for (String table : List.of("rhv_report_evidence_intent", "rhv_report_evidence_selection", "rhv_report_slot",
                "rhv_report_student_detail", "rhv_report_student", "rhv_report_bundle", "rhv_report_day", "rhv_report_roster_history WHERE directory_revision>0",
                "rhv_capture_plan_event", "rhv_capture_stream_binding",
                "rhv_intake_event_commit", "rhv_study_event", "rhv_study_session",
                "rhv_observation_state", "rhv_observation", "rhv_observation_key", "rhv_capture",
                "rhv_device_registration", "rhv_device_enrollment", "SPRING_SESSION", "rhv_access_grant WHERE grant_kind='student_assignment'",
                "rhv_access_grant WHERE grant_kind='membership'", "rhv_student", "rhv_facility", "rhv_account")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("UPDATE rhv_intake_revision SET revision=0 WHERE singleton=1");
    }

    @Test void lateEnabledStopChangesAggregationAndTimelineButPreservesFirstBytesAndCurrentReadAuthority() throws Exception {
        storeStudyInputs();
        assertInstanceOf(MysqlCapturePlanEventRepository.class, context.getBean(CapturePlanEventRead.class));
        clock.at = Instant.parse(FIRST);
        scheduler.cron.run();
        assertEquals(1, rows("rhv_report_bundle"));
        String firstBytes = savedBundle();
        String firstStudentBytes = savedStudent();
        var teacher = login("teacher");
        var first = read(teacher, PATH);
        var doc = document(first);
        var firstTimeline = object(doc.get("timeline"));
        assertEquals("available", firstTimeline.get("status"));
        assertEquals("recorded", firstTimeline.get("sessionStatus"));
        assertEquals(List.of("capture-0","capture-1"), entries(firstTimeline,"observation").stream()
                .map(e -> e.get("captureId")).toList());
        assertEquals(1, entries(firstTimeline,"empty_seat").size());
        assertEquals(1, entries(firstTimeline,"analysis_failed").size());
        assertEquals(1, entries(firstTimeline,"analysis_not_received").size());
        assertEquals(1, entries(firstTimeline,"study_pause").size());
        assertEquals(1, entries(firstTimeline,"study_resume").size());
        assertEquals(1, entries(firstTimeline,"capture_end_unknown").size());
        assertEquals(1, entries(firstTimeline,"capture_cancelled").size());
        assertEquals(0, entries(firstTimeline,"capture_stop").size());
        assertEquals(0, entries(firstTimeline,"scheduled_capture_missing").size());
        assertFalse(firstTimeline.toString().contains("stop-only"));
        assertFalse(firstTimeline.toString().contains("next-day"));
        assertEquals(1, records(first.get("reports")).size());

        var noStudy = object(json(jdbc.queryForObject(
                "SELECT record_json FROM rhv_report_student WHERE student_id='student-b' AND revision=1", String.class)));
        assertEquals("no_study_start_record", object(noStudy.get("timeline")).get("sessionStatus"));

        clock.at = Instant.parse(SECOND);
        scheduler.cron.run();
        assertEquals(2, rows("rhv_report_bundle"));
        var second = read(teacher, PATH);
        var secondTimeline = object(document(second).get("timeline"));
        assertEquals(2L, countValue(second.get("revision")));
        var firstCounts = object(object(object(doc.get("content")).get("supportingFacts")).get("counts"));
        var secondCounts = object(object(object(document(second).get("content")).get("supportingFacts")).get("counts"));
        assertEquals(0L,countValue(firstCounts.get("missingExpected")));
        assertTrue(countValue(secondCounts.get("missingExpected")) >= 1,
                "The aggregation must use the now-verified execution as well as the timeline");
        assertEquals(first.get("counts"), second.get("counts"));
        assertEquals("2026-11-03T00:05:00.000Z", entries(secondTimeline,"capture_stop").getFirst().get("at"));
        assertEquals(List.of("plan-a_1"), entries(secondTimeline,"scheduled_capture_missing").stream()
                .map(e -> e.get("slotId")).toList());
        assertEquals(0, entries(secondTimeline,"capture_end_unknown").size());
        assertEquals(firstBytes, savedBundle());
        assertEquals(firstStudentBytes, savedStudent());
        String exact = PATH + "/students/student-a/" + doc.get("reportId") + "/revisions/1";
        assertEquals(firstTimeline, document(read(teacher, exact)).get("timeline"));
        clock.at = Instant.parse(SECOND).plusSeconds(30);
        scheduler.retry.run();
        assertEquals(2, rows("rhv_report_bundle"));

        assertEquals(403, get(login("unassigned"), exact).statusCode());
        assertEquals(403, get(login("student"), exact).statusCode());
        assertEquals(403, get(teacher, "/api/reports/foreign/" + DATE).statusCode());
        jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id='assigned'");
        assertEquals(403, get(teacher, exact).statusCode());

        var output = Path.of("build", "timeline-ui-fixture.json");
        Files.createDirectories(output.getParent());
        Files.writeString(output, encode(map("first",firstTimeline,"supplement",secondTimeline,
                "legacy",map("schemaVersion",1,"status","not_stored"))) + System.lineSeparator());
    }

    @Test void lateCancellationPublishesOnlyATimelineChangeWithoutChangingAggregation() throws Exception {
        appendStudy(at("00:00:00"),"00:05:30",true);
        insertPlan("late-cancel","start",at("00:00:10"),at("00:00:10"),null);
        insertPlan("late-cancel","stop",at("00:00:11"),at("14:00:00"),false);

        clock.at = Instant.parse(FIRST);
        scheduler.cron.run();
        assertEquals(1,rows("rhv_report_bundle"));
        var teacher = login("teacher");
        var initial = read(teacher,PATH);
        var first = document(initial);
        var initialTimeline = object(first.get("timeline"));
        assertEquals(List.of("late-cancel"),entries(initialTimeline,"capture_end_unknown").stream()
                .map(entry -> entry.get("planId")).toList());
        assertTrue(entries(initialTimeline,"capture_cancelled").isEmpty());
        String initialBytes = savedStudent();

        clock.at = Instant.parse(SECOND);
        scheduler.cron.run();
        assertEquals(2,rows("rhv_report_bundle"));
        var latest = read(teacher,PATH);
        var supplement = document(latest);
        var updated = object(supplement.get("timeline"));
        assertEquals(2L,countValue(latest.get("revision")));
        assertEquals(initial.get("counts"),latest.get("counts"));
        assertEquals(first.get("content"),supplement.get("content"));
        assertTrue(entries(updated,"capture_end_unknown").isEmpty());
        assertTrue(entries(updated,"scheduled_capture_missing").isEmpty());
        assertEquals(List.of("late-cancel"),entries(updated,"capture_cancelled").stream()
                .map(entry -> entry.get("planId")).toList());
        assertEquals(initialBytes,savedStudent());
    }

    @Test void missingTimelineOnLegacyIsExplicitAndNewTimelineRollsBackWithItsReport() throws Exception {
        storeStudyInputs();
        clock.at = Instant.parse(FIRST);
        assertEquals("published", runLegacy().get("status"));
        String original = savedStudent();
        var teacher = login("teacher");
        var legacy = document(read(teacher, PATH));
        assertEquals("not_stored", object(legacy.get("timeline")).get("status"));
        assertFalse(object(json(original)).containsKey("timeline"));
        clock.at = Instant.parse(SECOND);
        jdbc.execute("""
                CREATE TRIGGER fail_timeline_publish BEFORE INSERT ON rhv_report_publication
                FOR EACH ROW BEGIN IF NEW.slot IS NOT NULL AND NEW.job_id IS NULL AND NEW.revision IS NULL THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='timeline fixture failure'; END IF; END
                """);
        try {
            assertEquals("retryable_error", job.runDue().get("status"));
            assertEquals(1, rows("rhv_report_bundle"));
            assertEquals(2, rows("rhv_report_student"));
            assertEquals(1, rows("rhv_report_slot"));
            assertEquals("not_stored", object(document(read(teacher, PATH)).get("timeline")).get("status"));
        } finally {
            jdbc.execute("DROP TRIGGER fail_timeline_publish");
        }
        assertEquals("published", job.runDue().get("status"));
        assertEquals("available", object(document(read(teacher, PATH)).get("timeline")).get("status"));
        assertEquals(original, savedStudent());
    }

    @Test void cancellationAtExclusiveDayEndClosesThePlanWithoutCreatingAnInDayStopRow() throws Exception {
        appendStudy(at("12:00:00"),"14:00:00",false);
        insertPlan("day-end-cancel","start",at("12:59:58"),at("12:59:58"),null);
        insertPlan("day-end-cancel","stop",at("13:00:00"),at("14:00:01"),false);
        clock.at = Instant.parse(FIRST);
        scheduler.cron.run();
        var teacher = login("teacher");
        var initial = object(document(read(teacher,PATH)).get("timeline"));
        assertEquals(List.of("day-end-cancel"),entries(initial,"capture_end_unknown").stream()
                .map(entry -> entry.get("planId")).toList());

        clock.at = Instant.parse(SECOND);
        scheduler.cron.run();
        var result = read(teacher,PATH);
        assertEquals(2L,countValue(result.get("revision")));
        var updated = object(document(result).get("timeline"));
        assertEquals(List.of("day-end-cancel"),entries(updated,"capture_start").stream()
                .map(entry -> entry.get("planId")).toList());
        assertTrue(entries(updated,"capture_end_unknown").isEmpty());
        assertTrue(entries(updated,"capture_cancelled").isEmpty());
        assertTrue(entries(updated,"scheduled_capture_missing").isEmpty());
    }

    @Test void savedRangesPreserveTheOriginalOrdinalAcrossBothDayBoundaries() throws Exception {
        appendStudy("2026-11-02T23:55:00.000Z","14:00:00",false);
        insertPlan("carry-in","start","2026-11-02T23:58:30.000Z","2026-11-02T23:58:30.000Z",null);
        insertPlan("carry-in","stop",at("00:02:00"),at("00:02:00"),true);
        insertPlan("carry-out","start",at("12:58:30"),at("12:58:30"),null);
        insertPlan("carry-out","stop",at("13:02:30"),at("13:02:30"),true);
        clock.at = Instant.parse(FIRST);
        scheduler.cron.run();
        var teacher = login("teacher");
        var first = object(document(read(teacher,PATH)).get("timeline"));
        assertEquals("session_end_unknown",first.get("sessionStatus"));
        assertEquals(List.of("carry-in_2","carry-in_3"), entries(first,"scheduled_capture_missing").stream()
                .map(e -> e.get("slotId")).toList());
        assertEquals(List.of("carry-out"), entries(first,"capture_end_unknown").stream().map(e -> e.get("planId")).toList());
        clock.at = Instant.parse(SECOND);
        scheduler.cron.run();
        var latest = object(document(read(teacher,PATH)).get("timeline"));
        assertEquals(List.of("carry-in_2","carry-in_3","carry-out_0","carry-out_1"),
                entries(latest,"scheduled_capture_missing").stream().map(e -> e.get("slotId")).toList());
        assertEquals(List.of("carry-in"), entries(latest,"capture_stop").stream().map(e -> e.get("planId")).toList());
        assertTrue(entries(latest,"capture_end_unknown").isEmpty());
    }

    private Map<String,Object> runLegacy() {
        var inputConfig = new ReportInputConfiguration(fixture.schedule,policy(fixture),EVIDENCE_POLICY);
        var registry = new ReportJobRegistry("timeline-test-v1",List.of(map(
                "jobId","timeline-test","facilityId","facility-a","serviceDate",DATE,
                "policyHash",inputConfig.policyHash(),"validFrom","2026-11-03T12:00:00.000Z",
                "validUntil","2026-11-03T20:00:00.000Z")));
        var jobs = new ReportJobTransactions(jdbc,transactions,clock,() -> registry);
        var input = new MysqlReportInput(jobs,new MysqlRosterHistoryRepository(jdbc),observations,inputConfig,
                new MysqlObservationRepository.BatchLimits(20,20,2000),(ctx,day,cutoff) ->
                new MysqlReportInput.AuxiliarySnapshot(null,List.of(),null,List.of()));
        var repository = new MysqlReportPublicationRepository(jdbc,jobs);
        var unused = new ReportPublicationEngine.Evidence() {
            public Object resolveMetadata(List<Map<String,Object>> candidates,ReportEvidenceCalls.Cancellation token) {
                return List.of();
            }
            public Object dispatch(List<Map<String,Object>> intents,ReportEvidenceCalls.Cancellation token) {
                return List.of();
            }
        };
        try (var calls = new ReportEvidenceCalls(1)) {
            return new ReportPublicationEngine(new ReportPublicationEngine.Ports(clock,input,repository,unused),calls)
                    .run(map("schedule",fixture.schedule,"slot","first_22","evidencePolicy",EVIDENCE_POLICY));
        }
    }

    private void appendStudy(String start,String endTime,boolean pause) {
        var repository = new MysqlStudyRepository(jdbc);
        var owner = map("facilityId","facility-a","studentId",STUDENT,"deviceId",DEVICE,"clientInstanceId","tab");
        var times = new LinkedHashMap<String,String>();
        times.put("start",start);
        if (pause) {
            times.put("pause",at("00:04:10"));
            times.put("resume",at("00:04:20"));
        }
        times.put("end",at(endTime));
        new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
            var current = StudyWire.initial(owner);
            for (var entry : times.entrySet()) {
                var kind = entry.getKey();
                var command = change(owner,"schemaVersion",1,"kind",kind,"commandId","command-" + kind,
                        "expectedRevision",current.get("revision"),"sessionId","start".equals(kind) ? null : SESSION);
                var result = StudyTransition.apply(current,command,entry.getValue(),SESSION,"event-" + kind);
                assertTrue(result.applied());
                repository.append(result.state(),result.event(),map("accountId","student","command",command,"receipt",result.receipt()));
                current = result.state();
            }
        });
        jdbc.update("""
                INSERT INTO rhv_capture_stream_binding
                (capture_stream_id,binding_revision,account_id,request_id,facility_id,student_id,device_id,session_id,session_revision,
                 membership_id,connection_id,connection_revision,opening_command_id,opening_event_id,opening_event_revision,
                 issued_at_ms,valid_until_ms,record_json)
                VALUES (?,'binding-v1','student','stream-request','facility-a',?,?,?,1,
                    'student-membership','history-connection',1,'command-start','event-start',1,?,?,?)
                """,STREAM,STUDENT,DEVICE,SESSION,ms(start),ms(start)+60_000,
                encode(map("binding",map("captureStreamId",STREAM),"accountId","student","request",map("requestId","stream-request"))));
    }

    private void insertPlan(String plan,String kind,String occurred,String received,Boolean enabled) {
        var event = map("schemaVersion",1,"kind",kind,"planId",plan,"facilityId","facility-a",
                "studentId",STUDENT,"deviceId",DEVICE,"sessionId",SESSION,"sessionRevision",1,
                "clientInstanceId","tab","captureStreamId",STREAM,"bindingRevision","binding-v1",
                "settingsVersion","settings","policyReceiptId","policy","policyHash","a".repeat(64),
                "samplingPolicyVersion","fixture-sampling-v1","analysisScheduleVersion","fixture-schedule-v1",
                "cadenceMs",60_000,"reading",map("capturedAt",occurred,"generation","generation",
                        "observedMonotonicMs",200,"clockSyncId","clock","clockUncertaintyMs",20));
        if (enabled != null) event = change(event,"reason","user_stopped","captureEnabled",enabled);
        String receiptId = plan + "-" + kind;
        var receipt = CapturePlanEventWire.receipt(map("schemaVersion",1,"kind",kind,"planId",plan,"receiptId",receiptId,
                "receivedAt",received,"verification","verified","occurredAt",occurred));
        jdbc.update("INSERT INTO rhv_capture_plan_event (plan_id,event_kind,receipt_id,account_id,facility_id,student_id,device_id,session_id,capture_stream_id,received_at_ms,occurred_at_ms,submission_json,receipt_json) VALUES (?,?,?,'student','facility-a',?,?,?,?,?,?,?,?)",
                plan,kind,receiptId,STUDENT,DEVICE,SESSION,STREAM,ms(received),ms(occurred),
                encode(CapturePlanEventWire.submission(event)),encode(receipt));
    }

    private void storeStudyInputs() {
        var captures = records(fixture.input.get("captures"));
        var analyses = records(fixture.input.get("observations"));
        long revision = 0;
        for (int i = 0; i < captures.size(); i++) {
            var original = captures.get(i);
            var capture = change(object(original.get("submission")),"analysisSlotId","plan-a_" + (i == 1 ? 0 : i));
            if (i == 1) capture = change(capture,"capturedAt",at("00:00:20"));
            original = change(original,"submission",capture);
            if (i == 1) original = change(original,"receivedAt",at("00:00:21"));
            jdbc.update("""
                    INSERT INTO rhv_capture
                    (capture_id,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json)
                    VALUES (?,'student','facility-a','student-a',?,?,?,?)
                    """, capture.get("captureId"),DEVICE,ms(original.get("receivedAt")),++revision,
                    encode(ObservationWire.storedCapture(original)));
            if (i == 4) continue;
            var analysis = analyses.get(i);
            var stored = object(analysis.get("revision"));
            var sub = change(object(stored.get("submission")),"focus",null);
            if (i == 1) {
                sub = change(sub,"analyzedAt",at("00:00:22"));
                stored = change(stored,"receivedAt",at("00:00:23"));
            } else if (i == 2) {
                sub = change(sub,"factors",map("person_visible","no","head_down","no","phone_interaction","no",
                        "reading_or_writing","no","desk_resting","no"));
            } else if (i == 3) {
                sub = change(sub,"inferenceStatus","failed","failureReason","model_error","factors",null);
            }
            var value = change(analysis,"revision",change(stored,"submission",sub),"captureReceivedAt",original.get("receivedAt"));
            var id = sub.get("observationId");
            long receipt = ms(stored.get("receivedAt"));
            jdbc.update("INSERT INTO rhv_observation_key VALUES (?,?,'canonical')",id,sub.get("captureId"));
            jdbc.update("""
                    INSERT INTO rhv_observation
                    (observation_id,capture_id,analysis_revision,account_id,facility_id,student_id,device_id,
                     received_at_ms,commit_revision,record_json,latest_state_revision,latest_state_order,state_count)
                    VALUES (?,?,1,'student','facility-a','student-a',?,?,?,?,?,1,1)
                    """,id,sub.get("captureId"),DEVICE,receipt,++revision,
                    encode(ObservationWire.scopedObservation(value)),revision);
            jdbc.update("INSERT INTO rhv_observation_state VALUES (?,?,1,?,'linked',?)",
                    id,revision,receipt,ms(original.get("receivedAt")));
        }
        appendStudy(at("00:00:00"),"00:05:30",true);
        insertPlan("plan-a","start",at("00:00:00"),at("00:00:00"),null);
        insertPlan("plan-a","stop",at("00:05:00"),at("14:00:00"),true);
        insertPlan("stop-only","stop",at("00:00:40"),at("00:00:40"),true);
        insertPlan("cancelled","start",at("00:00:10"),at("00:00:10"),null);
        insertPlan("cancelled","stop",at("00:00:11"),at("00:00:11"),false);
        insertPlan("next-day","start",at("15:00:00"),at("15:00:00"),null);
        jdbc.update("UPDATE rhv_intake_revision SET revision=? WHERE singleton=1",revision);
    }

    private int rows(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table,Integer.class);
    }

    private String savedBundle() {
        return jdbc.queryForObject("SELECT record_json FROM rhv_report_bundle WHERE revision=1",String.class);
    }

    private String savedStudent() {
        return jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id='student-a' AND revision=1",String.class);
    }

    private static String at(String time) {
        return DATE + "T" + time + ".000Z";
    }

    private static long ms(Object value) {
        return Instant.parse((String)value).toEpochMilli();
    }

    private static List<Map<String,Object>> entries(Map<String,Object> timeline,String kind) {
        return records(timeline.get("entries")).stream().filter(e -> kind.equals(e.get("kind"))).toList();
    }

    private static Map<String,Object> document(Map<String,Object> report) {
        return records(report.get("reports")).getFirst();
    }

    private HttpClient login(String user) throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
        var csrf = object(json(get(client,"/api/auth/csrf").body())).get("token");
        var login = client.send(request("/api/auth/login").header("X-CSRF-TOKEN",(String)csrf)
                .header("Content-Type","application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=" + user + "&password=" + PASSWORD)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204,login.statusCode(),login.body());
        return client;
    }

    private Map<String,Object> read(HttpClient client,String url) throws Exception {
        var response = get(client,url);
        assertEquals(200,response.statusCode(),response.body());
        return object(object(json(response.body())).get("report"));
    }

    private HttpResponse<String> get(HttpClient client,String url) throws Exception {
        return client.send(request(url).GET().build(),HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String url) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + url));
    }
}
