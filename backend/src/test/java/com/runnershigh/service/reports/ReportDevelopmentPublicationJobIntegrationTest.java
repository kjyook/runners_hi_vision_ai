package com.runnershigh.service.reports;

import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import com.runnershigh.service.shared.ServiceTime;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.SimpleTriggerContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;

import static com.runnershigh.service.aggregation.AggregationSupport.manifestHash;
import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.reports.ReportPublicationEngineTest.change;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@Testcontainers
@ActiveProfiles("report-publication-development")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@Import(ReportDevelopmentPublicationJobIntegrationTest.FixtureConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.target=44",
        "server.servlet.session.cookie.secure=false", "server.servlet.session.timeout=30d", "rhv.bootstrap.enabled=false",
        "rhv.auth.login-max-attempts=100", "rhv.auth.login-window=1m",
        "rhv.auth.login-max-tracked-origins=100", "rhv.auth.login-max-concurrent=2",
        "rhv.report-publication-development.enabled=true", "rhv.report-publication-development.retry-delay=1s",
        "rhv.evidence.enabled=true",
        "rhv.evidence.max-image-bytes=4096", "rhv.evidence.max-concurrent-uploads=2",
        "rhv.evidence.request-timeout=5s", "rhv.evidence.max-metadata-bytes=4096",
        "rhv.evidence.max-concurrent-metadata-requests=2",
        "rhv.evidence.server-retention-policy-version=server-test-v1", "rhv.evidence.request-ttl=1h"
})
class ReportDevelopmentPublicationJobIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("report_dev_job").withUsername("test").withPassword("test");
    private static final String PASSWORD = "synthetic-report-job-password";
    private static final String FACILITY = "facility";
    private static final String STUDENT = "student-a";
    private static final String DEVICE = "fixture-device-a";
    private static final String ENROLLMENT = "00000000-0000-4000-8000-000000000001";
    private static final String PROOF = ENROLLMENT + "." + "A".repeat(43);
    private static final AtomicInteger AUXILIARY_READS = new AtomicInteger();
    private static final String DAY = "2026-11-03";
    private static final String REPORT = "/api/reports/" + FACILITY + "/" + DAY + "?studentId=" + STUDENT;
    private static final Instant FIRST = Instant.parse("2026-11-03T13:00:00Z");
    private static final Instant SECOND = Instant.parse("2026-11-03T17:00:00Z");
    private static final Map<String,Object> OWNER = map("facilityId", FACILITY, "studentId", STUDENT, "deviceId", DEVICE);
    private static final byte[] PHOTO = jpeg();
    private static final String HASH = sha256(PHOTO);
    private static final Map<String,Object> BINDING = change(OWNER, "captureId", "capture-0", "evidenceId", "evidence-0",
            "contentHash", HASH);

    @TempDir static Path temp;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", MYSQL::getJdbcUrl);
        p.add("spring.datasource.username", MYSQL::getUsername);
        p.add("spring.datasource.password", MYSQL::getPassword);
        p.add("rhv.evidence.private-root", new java.util.function.Supplier<Object>() {
            private String root;

            @Override public synchronized String get() {
                if (root != null) return root;
                try {
                    root = java.nio.file.Files.createTempDirectory(temp.toRealPath(), "private-evidence-").toString();
                    return root;
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            }
        });
        p.add("rhv.report-publication-development.job-json", () -> {
            try (var f = new ReportPublicationEngineTest.Fixture()) {
                return encode(map("schedule", adapt(f.schedule),
                        "aggregationPolicy", change(object(f.input.get("policy")), "focus", null),
                        "evidencePolicy", change(f.evidencePolicy, "maxPerStudent", 1, "maxPerReport", 1,
                                "maxBytesPerImage", 4096, "maxBytesPerReport", 8192,
                                "metadataTimeoutMs", 5000, "dispatchTimeoutMs", 5000),
                        "jobId", "development-report-test", "validFrom", "2026-11-03T12:00:00.000Z",
                        "validUntil", "2026-11-03T20:00:00.000Z",
                        "maxCaptureBindings", 20, "maxSessionIds", 20, "maxJdbcRows", 1000));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixtureConfiguration {
        @Bean @Primary ReportPublicationEngineTest.MutableClock jobClock() {
            var clock = new ReportPublicationEngineTest.MutableClock();
            clock.at = FIRST.minusMillis(1);
            return clock;
        }

        @Bean CapturedScheduler taskScheduler() {
            return new CapturedScheduler();
        }

        @Bean MysqlReportInput.AuxiliarySource controlledTimeline() throws Exception {
            try (var f = new ReportPublicationEngineTest.Fixture()) {
                var snapshot = new MysqlReportInput.AuxiliarySnapshot(records(adapt(f.input).get("plans")),
                        List.of(), "2026-11-03T00:00:00.000Z", List.of());
                return (context, period, cutoff) -> {
                    AUXILIARY_READS.incrementAndGet();
                    return snapshot;
                };
            }
        }
    }

    static final class CapturedScheduler extends ThreadPoolTaskScheduler {
        Runnable cron;
        Runnable retry;
        Trigger trigger;
        Duration delay;

        @Override public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            this.cron = task;
            this.trigger = trigger;
            return mock(ScheduledFuture.class);
        }

        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant start, Duration delay) {
            return scheduleWithFixedDelay(task, delay);
        }

        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            this.retry = task;
            this.delay = delay;
            return mock(ScheduledFuture.class);
        }
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired PasswordEncoder passwords;
    @Autowired ReportPublicationEngineTest.MutableClock clock;
    @Autowired ReportDevelopmentPublicationJob job;
    @Autowired MysqlObservationRepository observations;
    @Autowired DevelopmentReportEvidence evidenceProvider;
    @Autowired ObjectProvider<MysqlReportInput.AuxiliarySource> auxiliarySource;
    @Autowired Environment environment;
    @Autowired CapturedScheduler scheduler;

    @BeforeEach void seed() {
        clock.at = FIRST.minusMillis(1);
        var since = Timestamp.from(Instant.parse("2026-11-01T00:00:00Z"));
        var until = Timestamp.from(Instant.parse("2026-11-11T00:00:00Z"));
        var passwordHash = passwords.encode(PASSWORD);
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','보고 학습관','active'),('foreign','다른 학습관','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility','학생 가','active'),('foreign-student','foreign','다른 학생','active')");
        for (String account : List.of("teacher", "student")) {
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)", account, account, passwordHash, since);
        }
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','teacher-membership','teacher','facility','teacher',NULL,?,NULL)", since);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','student-membership','student','facility','student','student-a',?,NULL)", since);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assignment-a','teacher','facility','student-a',?,NULL)", since);
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES (?,?,?,?,NULL)",
                ENROLLMENT, sha256(PROOF.getBytes(StandardCharsets.UTF_8)), since, until);
        jdbc.update("""
                INSERT INTO rhv_device_registration
                VALUES (?,?,'student','facility','student-a','fixture-registration',1,?,?,NULL)
                """, DEVICE, ENROLLMENT, since, until);
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                new MysqlRosterHistoryRepository(jdbc).beforeMutation(1, Instant.parse("2026-11-02T00:00:00Z")));
    }

    @AfterEach void clear() {
        for (String table : List.of("rhv_report_evidence_intent", "rhv_report_evidence_selection", "rhv_report_slot",
                "rhv_report_student_detail", "rhv_report_student", "rhv_report_bundle", "rhv_report_day", "rhv_report_roster_history WHERE directory_revision>0",
                "rhv_evidence_request", "rhv_evidence_asset", "rhv_evidence_local", "rhv_intake_event_commit",
                "rhv_study_event", "rhv_study_session", "rhv_observation_state", "rhv_observation",
                "rhv_observation_key", "rhv_capture", "rhv_device_receipt", "rhv_device_connection_version", "rhv_device_registration", "rhv_device_enrollment", "SPRING_SESSION",
                "rhv_access_grant WHERE grant_kind='student_assignment'", "rhv_access_grant WHERE grant_kind='membership'", "rhv_student", "rhv_facility", "rhv_account")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");
        jdbc.update("UPDATE rhv_intake_revision SET revision=0 WHERE singleton=1");
    }

    @Test void schedulerRequiresOptInAndDoesNotCompeteWithTheManualProfile() {
        var contexts = new ApplicationContextRunner().withUserConfiguration(ReportDevelopmentPublicationJob.class);
        contexts.withPropertyValues("rhv.report-publication-development.enabled=true")
                .run(ctx -> assertFalse(ctx.containsBean("reportDevelopmentPublicationJob")));
        contexts.withPropertyValues("spring.profiles.active=report-publication-development")
                .run(ctx -> assertFalse(ctx.containsBean("reportDevelopmentPublicationJob")));
        contexts.withPropertyValues("spring.profiles.active=report-publication-development,report-development",
                "rhv.report-publication-development.enabled=true")
                .run(ctx -> assertFalse(ctx.containsBean("reportDevelopmentPublicationJob")));
    }

    @Test void focusResearchRequiresItsOwnProfileAndRejectsFieldPolicy() throws Exception {
        var config = object(json(environment.getRequiredProperty("rhv.report-publication-development.job-json")));
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            var focusPolicy = object(fixture.input.get("policy"));
            var enabled = change(config, "aggregationPolicy", focusPolicy);
            assertThrows(IllegalArgumentException.class, () -> researchJob(enabled, environment));

            var research = new MockEnvironment();
            research.setActiveProfiles("report-publication-development", "report-focus-research");
            var field = change(focusPolicy, "mode", "validated", "modelQuality", "field_validated");
            assertThrows(IllegalArgumentException.class, () -> researchJob(change(config, "aggregationPolicy", field), research));
        }
    }

    @Test void scheduledResearchFocusUsesCutoffAndPublishesAnImmutableSupplement() throws Exception {
        var config = object(json(environment.getRequiredProperty("rhv.report-publication-development.job-json")));
        var research = new MockEnvironment();
        research.setActiveProfiles("report-publication-development", "report-focus-research");
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            var policy = object(fixture.input.get("policy"));
            var focus = change(object(policy.get("focus")), "minScoreCoverage", 1);
            var scoredJob = researchJob(change(config, "aggregationPolicy", change(policy, "focus", focus)), research);
            seedInputs(false, true);

            clock.at = FIRST;
            assertEquals("published", scoredJob.runDue().get("status"));
            var teacher = login("teacher");
            var first = read(teacher, REPORT);
            var firstFocus = readFocus(first);
            assertNull(firstFocus.get("value"));
            assertEquals(4L, countValue(firstFocus.get("seatedEligibleObservations")));
            assertTrue(selectedObservations(first).contains("observation-4"));
            assertTrue(((List<?>) firstFocus.get("withheldReasons")).contains("insufficient_coverage"));
            assertTrue(focusSentence(first).contains("관찰 범위 또는 판독 자료 부족"));
            var savedFirst = savedReport();

            clock.at = SECOND;
            assertEquals("published", scoredJob.runDue().get("status"));
            var supplement = read(teacher, REPORT);
            var supplementFocus = readFocus(supplement);
            assertEquals("supplement", supplement.get("publicationKind"));
            assertEquals(5L, countValue(supplementFocus.get("seatedEligibleObservations")));
            assertTrue(selectedObservations(supplement).contains("observation-4-with-focus"));
            assertEquals(80.0, ((Number) supplementFocus.get("value")).doubleValue(), 1e-9);
            assertTrue(focusSentence(supplement).contains("집중 추정 참고 지수(실험값)는 80점"));
            assertEquals("duplicate", scoredJob.runDue().get("status"));
            assertEquals(2, rows("rhv_report_bundle"));
            assertEquals(savedFirst, savedReport());
            assertEquals(first, read(teacher, REPORT + "&facilityRevision=1"));
        }
    }

    private ReportDevelopmentPublicationJob researchJob(Map<String,Object> config, Environment profiles) {
        return new ReportDevelopmentPublicationJob(jdbc, transactions, observations, Optional.of(evidenceProvider),
                auxiliarySource, clock, profiles, encode(config), Duration.ofSeconds(1));
    }

    private static Map<String,Object> readFocus(Map<String,Object> report) {
        return object(object(records(report.get("reports")).getFirst().get("facts")).get("focus"));
    }

    private static String focusSentence(Map<String,Object> report) {
        var content = object(records(report.get("reports")).getFirst().get("content"));
        return (String) records(content.get("sentences")).stream().filter(row -> "focus".equals(row.get("kind")))
                .findFirst().orElseThrow().get("text");
    }

    @Test void localOnlySchedulerPublishesAndRetriesWithoutAnyLegacyEvidenceBeans() throws Exception {
        seedInputs(true);
        var localOnly = new ReportDevelopmentPublicationJob(jdbc, transactions, observations, Optional.empty(),
                auxiliarySource, clock, environment,
                environment.getRequiredProperty("rhv.report-publication-development.job-json"), Duration.ofSeconds(1));

        clock.at = FIRST;
        assertEquals("published", localOnly.runDue().get("status"));
        assertEquals("duplicate", localOnly.runDue().get("status"));
        var original = savedReport();

        clock.at = SECOND;
        assertEquals("published", localOnly.runDue().get("status"));
        assertEquals("duplicate", localOnly.runDue().get("status"));
        assertEquals(2, rows("rhv_report_bundle"));
        assertEquals(original, savedReport());
        assertEquals(0, rows("rhv_evidence_request"));
        assertEquals(0, rows("rhv_evidence_asset"));
        assertEquals(0, rows("rhv_report_evidence_intent"));
    }

    @Test void firstIsAtomicUnderConcurrentJobsAndUnchangedSupplementAddsNoRevision() throws Exception {
        assertEquals("not_due", job.runDue().get("status"));
        assertEquals(0, rows("rhv_report_bundle"));
        clock.at = FIRST;
        try (var pool = Executors.newFixedThreadPool(3)) {
            var start = new CountDownLatch(1);
            var futures = new ArrayList<Future<Object>>();
            for (int i = 0; i < 3; i++) futures.add(pool.submit(() -> {
                start.await();
                return job.runDue().get("status");
            }));
            start.countDown();
            var statuses = new ArrayList<Object>();
            for (var future : futures) statuses.add(future.get(20, TimeUnit.SECONDS));
            assertEquals(1, Collections.frequency(statuses, "published"), statuses.toString());
            assertEquals(2, Collections.frequency(statuses, "duplicate"), statuses.toString());
        }
        assertEquals(1, rows("rhv_report_bundle"));
        var body = savedReport();
        clock.at = SECOND.minusMillis(1);
        assertEquals("duplicate", job.runDue().get("status"));
        clock.at = SECOND;
        assertEquals("unchanged", job.runDue().get("status"));
        assertEquals("unchanged", job.runDue().get("status"));
        assertEquals(2, rows("rhv_report_slot"));
        assertEquals(1, rows("rhv_report_bundle"));
        assertEquals(body, savedReport());
        assertEquals(1, jdbc.update("""
                UPDATE rhv_report_slot SET record_json=JSON_SET(record_json,'$.inputSemanticHash',?)
                WHERE facility_id=? AND service_date=? AND slot='supplement_02'
                """, "e".repeat(64), FACILITY, DAY));
        assertEquals("retryable_error", job.runDue().get("status"));
        assertEquals(body, savedReport());
        clock.at = Instant.parse("2026-11-03T20:00:00Z");
        assertEquals("inactive", job.runDue().get("status"));
    }

    @Test void failedFirstRollsBackAndTwoOClockCallbackRecoversWithPreviousDayLateDataOnly() throws Exception {
        seedInputs(true);
        clock.at = FIRST;
        failInserts("rhv_report_slot");
        try {
            assertEquals("retryable_error", job.runDue().get("status"));
        } finally {
            restoreWrites();
        }
        for (String table : List.of("rhv_report_bundle", "rhv_report_student", "rhv_report_slot",
                "rhv_report_evidence_selection", "rhv_report_evidence_intent", "rhv_evidence_request")) {
            assertEquals(0, rows(table), table);
        }
        assertEquals(404, get(login("teacher"), REPORT).statusCode());
        clock.at = SECOND;
        scheduler.cron.run();
        assertEquals(2, rows("rhv_report_bundle"));
        assertEquals(2, rows("rhv_report_slot"));
        var teacher = login("teacher");
        var first = read(teacher, REPORT + "&facilityRevision=1");
        var second = read(teacher, REPORT);
        assertEquals("delayed_first", first.get("publicationKind"));
        assertEquals(ServiceTime.format(FIRST), first.get("dataCutoff"));
        assertEquals("supplement", second.get("publicationKind"));
        assertEquals(ServiceTime.format(SECOND), second.get("dataCutoff"));
        assertFalse(selectedObservations(first).contains("observation-4"));
        assertTrue(selectedObservations(second).contains("observation-4"), second.toString());
        assertFalse(selectedObservations(second).contains("next-day-observation"));
        assertEquals(403, get(teacher, "/api/reports/foreign/" + DAY).statusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_day WHERE facility_id='foreign'", Integer.class));
    }

    @Test void latestDayReadDistinguishesRosterFailureUntilARealRetryPublishes() throws Exception {
        String dayReport="/api/reports/" + FACILITY + "/" + DAY;
        var teacher=login("teacher");
        assertEquals(404,get(teacher,dayReport).statusCode());
        jdbc.update("INSERT INTO rhv_report_day (facility_id,service_date) VALUES (?,?)",FACILITY,"2026-11-04");
        jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");

        clock.at=FIRST;
        assertEquals("roster_unavailable",job.runDue().get("status"));
        assertEquals("roster_unavailable",job.runDue().get("status"));
        var unavailable=get(teacher,dayReport);
        assertEquals(200,unavailable.statusCode());
        assertEquals(map("status","roster_unavailable"),body(unavailable));
        assertEquals("private, no-store",unavailable.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_report_day WHERE facility_id=? AND service_date=?
                AND latest_revision=0 AND roster_unavailable=TRUE
                """,Integer.class,FACILITY,DAY));
        for (String table : List.of("rhv_report_bundle","rhv_report_student","rhv_report_slot",
                "rhv_report_evidence_selection","rhv_report_evidence_intent","rhv_evidence_request")) {
            assertEquals(0,rows(table),table);
        }
        for (String path : List.of(dayReport + "?facilityRevision=1", REPORT,
                dayReport + "/students/" + STUDENT + "/not-published/revisions/1",
                "/api/reports/" + FACILITY + "/2026-11-04",
                "/api/reports/" + FACILITY + "/2026-11-05")) {
            var missing=get(teacher,path);
            assertEquals(404,missing.statusCode(),path);
            assertEquals(map("status","not_found"),body(missing),path);
        }
        assertEquals(403,get(teacher,"/api/reports/foreign/" + DAY).statusCode());
        assertEquals(403,get(login("student"),dayReport).statusCode());
        assertEquals(401,get(HttpClient.newHttpClient(),dayReport).statusCode());
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='student_assignment' AND assignment_id='assignment-a'",
                Timestamp.from(FIRST));
        assertEquals(403,get(teacher,REPORT).statusCode());
        // The existing role policy still permits the facility-level list with no assigned students.
        assertEquals(map("status","roster_unavailable"),body(get(teacher,dayReport)));
        jdbc.update("UPDATE rhv_access_grant SET valid_until=NULL WHERE grant_kind='student_assignment' AND assignment_id='assignment-a'");
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND membership_id='teacher-membership'",
                Timestamp.from(FIRST));
        assertEquals(403,get(teacher,dayReport).statusCode());
        jdbc.update("UPDATE rhv_access_grant SET valid_until=NULL WHERE grant_kind='membership' AND membership_id='teacher-membership'");

        // Restore a real roster at the first cutoff, so the same slot can retry without a fake revision.
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                new MysqlRosterHistoryRepository(jdbc).beforeMutation(1,clock.instant()));
        clock.at=FIRST.plusSeconds(1);
        assertEquals("published",job.runDue().get("status"));
        var first=read(teacher,dayReport);
        assertEquals(1L,countValue(first.get("revision")));
        assertEquals(1,rows("rhv_report_bundle"));
        assertEquals(1,rows("rhv_report_slot"));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_day WHERE roster_unavailable=TRUE",
                Integer.class));

        // Later missing roster input cannot replace an existing genuine report or complete the supplement.
        jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");
        clock.at=SECOND;
        assertEquals("roster_unavailable",job.runDue().get("status"));
        assertEquals(first,read(teacher,dayReport));
        assertEquals(1,rows("rhv_report_slot"));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_day WHERE roster_unavailable=TRUE",
                Integer.class));
    }

    @Test void registeredRetryRecoversFirstBeforeTwoWithoutRestart() throws Exception {
        seedInputs(true);
        assertEquals(Duration.ofSeconds(1), scheduler.delay);
        assertEquals(FIRST, scheduler.trigger.nextExecution(
                new SimpleTriggerContext(Clock.fixed(FIRST.minusSeconds(1), ZoneOffset.UTC))));
        assertEquals(SECOND, scheduler.trigger.nextExecution(
                new SimpleTriggerContext(Clock.fixed(FIRST.plusSeconds(1), ZoneOffset.UTC))));
        clock.at = FIRST;
        failInserts("rhv_report_slot");
        try {
            scheduler.cron.run();
            assertEquals(0, rows("rhv_report_bundle"));
        } finally {
            restoreWrites();
        }
        clock.at = FIRST.plusSeconds(1);
        scheduler.retry.run();
        assertEquals(1, rows("rhv_report_bundle"));
        assertEquals(1, rows("rhv_report_slot"));
        var teacher = login("teacher");
        var first = read(teacher, REPORT + "&facilityRevision=1");
        assertEquals("delayed_first", first.get("publicationKind"));
        assertFalse(selectedObservations(first).contains("observation-4"));
        String immutable = savedReport();
        clock.at = SECOND;
        scheduler.cron.run();
        assertEquals(2, rows("rhv_report_bundle"));
        assertEquals("supplement", read(teacher, REPORT).get("publicationKind"));
        assertTrue(selectedObservations(read(teacher, REPORT)).contains("observation-4"));
        assertEquals(immutable, savedReport());
        assertEquals(first, read(teacher, REPORT + "&facilityRevision=1"));
        int reads = AUXILIARY_READS.get();
        scheduler.retry.run();
        assertEquals(reads, AUXILIARY_READS.get());
        clock.at = FIRST.plus(Duration.ofDays(8));
        scheduler.retry.run();
        assertEquals(reads, AUXILIARY_READS.get());
        // No local metadata or agreed acquisition deadline has been supplied for this candidate.
        assertEquals("pending", evidenceStatus(read(login("teacher"), REPORT)));
        assertEquals(0, rows("rhv_evidence_request"));
    }

    @Test void pendingPhotoAndFailedDispatchRecoverWithoutChangingPublishedReport() throws Exception {
        seedInputs(false);
        clock.at = FIRST;
        scheduler.cron.run();
        assertEquals(0, rows("rhv_evidence_request"));
        clock.at = SECOND;
        scheduler.cron.run();
        assertEquals(2, rows("rhv_report_slot"));
        var teacher = login("teacher");
        var pending = read(teacher, REPORT);
        assertEquals("pending", evidenceStatus(pending));
        var immutable = savedReport();

        var student = connectedStudent();
        registerLocal(student, "stored");

        int reads = AUXILIARY_READS.get();
        failInserts("rhv_evidence_request");
        try {
            scheduler.retry.run();
            assertEquals(1, rows("rhv_report_evidence_intent"));
            assertEquals(0, rows("rhv_evidence_request"));
            assertEquals("pending", evidenceStatus(read(teacher, REPORT)));
        } finally {
            restoreWrites();
        }
        clock.at = SECOND.plusSeconds(1);
        failWrites("UPDATE", "rhv_report_evidence_intent");
        try {
            scheduler.retry.run();
            assertEquals(1, rows("rhv_evidence_request"));
            assertEquals("pending", jdbc.queryForObject("SELECT state FROM rhv_report_evidence_intent", String.class));
        } finally {
            restoreWrites();
        }
        registerLocal(student, "storage_error");
        assertEquals(List.of(), body(post(student, "/api/evidence/requests", OWNER)).get("value"));
        assertEquals("failed", jdbc.queryForObject("SELECT state FROM rhv_evidence_request", String.class));
        String firstRequest = jdbc.queryForObject("SELECT request_id FROM rhv_evidence_request", String.class);
        var firstRequester = requestRecord(firstRequest).get("requesterScope");
        var config = object(json(environment.getRequiredProperty("rhv.report-publication-development.job-json")));
        var replacement = new ReportDevelopmentPublicationJob(jdbc, transactions, observations, Optional.of(evidenceProvider),
                auxiliarySource, clock, environment, encode(change(config, "jobId", "replacement-report-job")), Duration.ofSeconds(1));
        replacement.runScheduled();
        scheduler.retry.run();
        assertEquals(reads, AUXILIARY_READS.get());
        assertEquals(firstRequest, jdbc.queryForObject("SELECT request_id FROM rhv_evidence_request", String.class));
        assertEquals(firstRequest, jdbc.queryForObject("SELECT request_id FROM rhv_report_evidence_intent", String.class));
        assertEquals(firstRequester, requestRecord(firstRequest).get("requesterScope"));
        assertEquals(immutable, savedReport());
        assertEquals(1, rows("rhv_evidence_request"));
        assertEquals(0, rows("rhv_evidence_asset"));
        assertEquals("request_registered", jdbc.queryForObject("SELECT state FROM rhv_report_evidence_intent", String.class));
        assertEquals("pending", evidenceStatus(read(teacher, REPORT)));
        clock.at = SECOND.plusSeconds(2);
        registerLocal(student, "missing");
        assertEquals("unavailable", evidenceStatus(read(teacher, REPORT)));
        clock.at = SECOND.plusSeconds(3);
        registerLocal(student, "stored");
        assertEquals("pending", evidenceStatus(read(teacher, REPORT)));

        var poll = post(student, "/api/evidence/requests", OWNER);
        assertEquals(200, poll.statusCode(), poll.body());
        var request = records(body(poll).get("value")).getFirst();
        var selection = records(pending.get("evidenceAvailability")).stream()
                .filter(row -> "evidence-0".equals(row.get("evidenceId"))).findFirst().orElseThrow();
        assertEquals("report_evidence", request.get("purpose"));
        assertEquals(selection.get("reportId"), object(request.get("targetRef")).get("reportId"));
        assertEquals(selection.get("reportRevision"), object(request.get("targetRef")).get("revision"));
        assertEquals("evidence-0", request.get("evidenceId"));
        assertEquals(HASH, request.get("expectedHash"));
        assertEquals("development-report-test", object(request.get("requesterScope")).get("jobId"));

        byte[] wrong = PHOTO.clone();
        wrong[wrong.length - 1] ^= 1;
        assertTrue(upload(student, (String) request.get("requestId"), wrong).statusCode() >= 400);
        assertEquals(0, rows("rhv_evidence_asset"));
        failInserts("rhv_evidence_asset");
        try {
            assertEquals(503, upload(student, (String) request.get("requestId"), PHOTO).statusCode());
            assertEquals(0, rows("rhv_evidence_asset"));
            assertEquals("pending", evidenceStatus(read(teacher, REPORT)));
            assertEquals(immutable, savedReport());
        } finally {
            restoreWrites();
        }
        clock.at = SECOND.plusSeconds(4);
        var uploaded = upload(student, (String) request.get("requestId"), PHOTO);
        assertEquals(200, uploaded.statusCode(), uploaded.body());
        assertEquals(ServiceTime.format(SECOND.plusSeconds(3)), object(body(uploaded).get("value")).get("storedAt"));
        replacement.runScheduled();
        assertEquals(1, rows("rhv_evidence_request"));
        assertEquals(1, rows("rhv_evidence_asset"));
        assertEquals(firstRequester, requestRecord(firstRequest).get("requesterScope"));
        var available = read(teacher, REPORT);
        assertEquals("available", evidenceStatus(available));
        assertEquals(pending.get("reports"), available.get("reports"));
        assertEquals(pending.get("counts"), available.get("counts"));
        assertEquals(pending.get("revision"), available.get("revision"));
        assertEquals(immutable, savedReport());
        assertEquals(1, rows("rhv_report_bundle"));

        // The original has expired, but server retention starts at server storage.
        clock.at = Instant.parse("2026-11-10T00:00:00Z");
        assertEquals("available", evidenceStatus(read(login("teacher"), REPORT)));
        clock.at = SECOND.plus(Duration.ofDays(7)).plusSeconds(3);
        assertEquals("unavailable", evidenceStatus(read(login("teacher"), REPORT)));
        assertEquals(immutable, savedReport());
    }

    @Test void requestDeadlineEndsAvailabilityEvenWhileLocalOriginalIsStillStored() throws Exception {
        seedInputs(false);
        var student = connectedStudent();
        registerLocal(student, "stored");
        var disconnected = post(student, "/api/student-devices/" + DEVICE + "/disconnect", map(
                "facilityId", FACILITY, "studentId", STUDENT, "requestId", "before-first-report",
                "expectedRegistrationRevision", 1, "expectedConnectionRevision", 1));
        assertEquals(200, disconnected.statusCode(), disconnected.body());
        assertEquals("disconnected", body(disconnected).get("status"));
        clock.at = FIRST;
        scheduler.cron.run();
        assertEquals(1, rows("rhv_evidence_request"));
        assertEquals(0, rows("rhv_evidence_asset"));
        var teacher = login("teacher");
        var pending = read(teacher, REPORT);
        assertEquals("pending", evidenceStatus(pending));
        var immutable = savedReport();
        clock.at = FIRST.plus(Duration.ofHours(1));
        scheduler.retry.run();
        assertEquals("stored", jdbc.queryForObject("SELECT state FROM rhv_evidence_local", String.class));
        var unavailable = read(teacher, REPORT);
        assertEquals("unavailable", evidenceStatus(unavailable));
        assertEquals(pending.get("reports"), unavailable.get("reports"));
        assertEquals(pending.get("counts"), unavailable.get("counts"));
        assertEquals(pending.get("revision"), unavailable.get("revision"));
        assertEquals(immutable, savedReport());

        // An existing terminal selection remains unavailable even with a stored local source.
        assertEquals(1, jdbc.update("""
                UPDATE rhv_report_evidence_intent SET state='unavailable',request_id=NULL
                WHERE facility_id=? AND service_date=? AND report_revision=1
                """, FACILITY, DAY));
        scheduler.retry.run();
        assertEquals("unavailable", jdbc.queryForObject("SELECT state FROM rhv_report_evidence_intent", String.class));
        assertNull(jdbc.queryForObject("SELECT request_id FROM rhv_report_evidence_intent", String.class));
        assertEquals("unavailable", evidenceStatus(read(teacher, REPORT)));
        assertEquals(1, rows("rhv_evidence_request"));
        assertEquals(immutable, savedReport());
    }

    @Test void replacementJobRecoversPreviouslyStoredAssetAfterLinkWriteFails() throws Exception {
        seedInputs(false);
        var student = connectedStudent();
        registerLocal(student, "stored");
        clock.at = FIRST;
        scheduler.cron.run();
        assertEquals(1, rows("rhv_report_evidence_intent"));
        var firstIntent = object(json(jdbc.queryForObject(
                "SELECT record_json FROM rhv_report_evidence_intent WHERE report_revision=1", String.class)));
        String firstRequest = jdbc.queryForObject(
                "SELECT request_id FROM rhv_report_evidence_intent WHERE report_revision=1", String.class);
        var poll = post(student, "/api/evidence/requests", OWNER);
        assertEquals(200, poll.statusCode(), poll.body());
        assertEquals(firstRequest, records(body(poll).get("value")).getFirst().get("requestId"));
        clock.at = FIRST.plusSeconds(1);
        var stored = upload(student, firstRequest, PHOTO);
        assertEquals(200, stored.statusCode(), stored.body());
        var firstRecord = requestRecord(firstRequest);
        var immutable = savedReport();

        // A roster change creates revision 2 while leaving the selected photo itself unchanged.
        var history = new MysqlRosterHistoryRepository(jdbc);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            history.beforeMutation(1, clock.instant());
            jdbc.update("INSERT INTO rhv_student VALUES ('student-b','facility','학생 나','active')");
            jdbc.update("UPDATE rhv_report_roster_history SET current_revision=2 WHERE directory_revision=0");
            history.afterMutation(2, clock.instant());
        });

        var teacher = login("teacher");
        clock.at = SECOND;
        failWrites("UPDATE", "rhv_evidence_request");
        try {
            scheduler.cron.run();
            assertEquals(2, rows("rhv_report_bundle"));
            assertEquals(2, rows("rhv_evidence_request"));
            assertEquals(1, rows("rhv_evidence_asset"));
            assertEquals("pending", jdbc.queryForObject(
                    "SELECT state FROM rhv_report_evidence_intent WHERE report_revision=2", String.class));
        } finally {
            restoreWrites();
        }
        var previous = object(json(jdbc.queryForObject("""
                SELECT record_json FROM rhv_evidence_request WHERE request_id <> ?
                """, String.class, firstRequest)));
        assertEquals("requested", previous.get("status"));
        assertNull(previous.get("assetId"));
        var config = object(json(environment.getRequiredProperty("rhv.report-publication-development.job-json")));
        var replacement = new ReportDevelopmentPublicationJob(jdbc, transactions, observations, Optional.of(evidenceProvider),
                auxiliarySource, clock, environment, encode(change(config, "jobId", "replacement-report-job")), Duration.ofSeconds(1));
        replacement.runScheduled();
        replacement.runScheduled();
        String secondRequest = jdbc.queryForObject(
                "SELECT request_id FROM rhv_report_evidence_intent WHERE report_revision=2", String.class);
        assertEquals(previous.get("requestId"), secondRequest);
        var recovered = requestRecord(secondRequest);
        assertEquals(previous.get("requesterScope"), recovered.get("requesterScope"));
        assertEquals("ready", recovered.get("status"));
        assertEquals(firstRecord.get("assetId"), recovered.get("assetId"));
        assertEquals(firstRecord, requestRecord(firstRequest));
        assertEquals(immutable, savedReport());
        assertEquals(2, rows("rhv_evidence_request"));
        assertEquals(1, rows("rhv_evidence_asset"));
        assertEquals("available", evidenceStatus(read(teacher, REPORT)));
    }

    @Test void selectionRequestIsBoundToItsReportRevisionAndStudent() throws Exception {
        seedInputs(false);
        var student = connectedStudent();
        registerLocal(student, "stored");
        clock.at = FIRST;
        scheduler.cron.run();
        assertEquals(1, rows("rhv_report_evidence_intent"));
        var firstIntent = object(json(jdbc.queryForObject(
                "SELECT record_json FROM rhv_report_evidence_intent WHERE report_revision=1", String.class)));
        String firstRequest = jdbc.queryForObject(
                "SELECT request_id FROM rhv_report_evidence_intent WHERE report_revision=1", String.class);
        var poll = post(student, "/api/evidence/requests", OWNER);
        assertEquals(200, poll.statusCode(), poll.body());
        assertEquals(firstRequest, records(body(poll).get("value")).getFirst().get("requestId"));
        clock.at = FIRST.plusSeconds(1);
        var stored = upload(student, firstRequest, PHOTO);
        assertEquals(200, stored.statusCode(), stored.body());
        var firstRecord = requestRecord(firstRequest);
        var immutable = savedReport();

        // A roster change creates revision 2 while leaving the selected photo itself unchanged.
        var history = new MysqlRosterHistoryRepository(jdbc);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            history.beforeMutation(1, clock.instant());
            jdbc.update("INSERT INTO rhv_student VALUES ('student-b','facility','학생 나','active')");
            jdbc.update("UPDATE rhv_report_roster_history SET current_revision=2 WHERE directory_revision=0");
            history.afterMutation(2, clock.instant());
        });
        var config = object(json(environment.getRequiredProperty("rhv.report-publication-development.job-json")));
        var policy = new ReportInputConfiguration(config.get("schedule"), config.get("aggregationPolicy"), config.get("evidencePolicy"));
        var registry = new ReportJobRegistry("replacement-grant", List.of(map("jobId", "replacement-report-job",
                "facilityId", FACILITY, "serviceDate", DAY, "policyHash", policy.policyHash(),
                "validFrom", config.get("validFrom"), "validUntil", config.get("validUntil"))));
        var jobs = new ReportJobTransactions(jdbc, transactions, clock, () -> registry);
        var provider = evidenceProvider.forReport(FACILITY, DAY, jobs, observations,
                new MysqlReportPublicationRepository(jdbc, jobs));
        var wrongStudent = change(firstIntent, "studentId", "student-b",
                "reportId", "student-report-" + manifestHash(List.of(FACILITY, DAY, "student-b")));
        // A syntactically valid intent for another student still has no matching durable selection.
        wrongStudent = change(wrongStudent, "intentId", "report-evidence-" + manifestHash(List.of(
                wrongStudent.get("reportId"), wrongStudent.get("reportRevision"),
                ReportRecords.candidateKey(wrongStudent), wrongStudent.get("policyVersion"))));
        var unselected = ReportRecords.intent(wrongStudent);
        try (var calls = new ReportEvidenceCalls(1)) {
            var outcome = records(calls.run(5000, token -> provider.dispatch(List.of(unselected), token))).getFirst();
            assertEquals("pending", outcome.get("status"));
            assertNull(outcome.get("requestId"));
        }
        assertEquals(1, rows("rhv_evidence_request"));
        assertEquals(firstRecord, requestRecord(firstRequest));

        clock.at = SECOND;
        scheduler.cron.run();
        String secondRequest = jdbc.queryForObject(
                "SELECT request_id FROM rhv_report_evidence_intent WHERE report_revision=2", String.class);
        assertNotNull(secondRequest);
        assertNotEquals(firstRequest, secondRequest);
        var secondRecord = requestRecord(secondRequest);
        assertEquals(firstRecord.get("evidenceId"), secondRecord.get("evidenceId"));
        assertEquals(firstRecord.get("expectedHash"), secondRecord.get("expectedHash"));
        assertEquals(1L, countValue(object(firstRecord.get("targetRef")).get("revision")));
        assertEquals(2L, countValue(object(secondRecord.get("targetRef")).get("revision")));
        assertEquals(firstRecord.get("assetId"), secondRecord.get("assetId"));
        assertEquals(2, rows("rhv_evidence_request"));
        assertEquals(1, rows("rhv_evidence_asset"));
        assertEquals(firstRecord, requestRecord(firstRequest));
        assertEquals(immutable, savedReport());
    }

    private Map<String,Object> requestRecord(String id) {
        return object(json(jdbc.queryForObject("SELECT record_json FROM rhv_evidence_request WHERE request_id=?", String.class, id)));
    }

    private HttpClient connectedStudent() throws Exception {
        var student = login("student");
        var connected = post(student, "/api/student-devices/" + DEVICE + "/connect",
                map("facilityId", FACILITY, "studentId", STUDENT, "requestId", "fixture-connect",
                        "expectedRegistrationRevision", 1));
        assertEquals(200, connected.statusCode(), connected.body());
        return student;
    }

    private void registerLocal(HttpClient student, String state) throws Exception {
        var local = post(student, "/api/evidence/local",
                change(localMetadata(), "localState", state, "lastConfirmedAt", ServiceTime.format(clock.instant())));
        assertEquals(200, local.statusCode(), local.body());
    }

    private void seedInputs(boolean late) throws Exception {
        seedInputs(late, false);
    }

    private void seedInputs(boolean late, boolean lateFocus) throws Exception {
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            var input = adapt(fixture.input);
            var captures = records(input.get("captures"));
            var observations = records(input.get("observations"));
            long revision = 0;
            for (var capture : captures) insertCapture(capture, ++revision);
            for (var observation : observations) {
                var submission = object(object(observation.get("revision")).get("submission"));
                if (late && "observation-4".equals(submission.get("observationId"))) {
                    observation = change(observation, "revision", change(object(observation.get("revision")),
                            "receivedAt", "2026-11-03T15:20:00.000Z"));
                }
                if (lateFocus && "observation-4".equals(submission.get("observationId"))) {
                    var original = object(observation.get("revision"));
                    var aOnly = change(original, "submission", change(submission, "focus", null));
                    insertObservation(change(observation, "revision", aOnly), ++revision);
                    var enriched = change(submission, "observationId", "observation-4-with-focus", "analysisRevision", 2);
                    var later = change(original, "submission", enriched, "receivedAt", "2026-11-03T15:20:00.000Z");
                    insertObservation(change(observation, "revision", later), ++revision);
                } else {
                    insertObservation(observation, ++revision);
                }
            }
            for (var event : records(object(input.get("sessions")).get("events"))) {
                jdbc.update("""
                        INSERT INTO rhv_study_session (session_id,facility_id,student_id)
                        VALUES (?,'facility','student-a') ON DUPLICATE KEY UPDATE session_id=session_id
                        """, event.get("sessionId"));
                jdbc.update("""
                        INSERT INTO rhv_study_event
                            (event_id,event_revision,session_id,sequence,facility_id,student_id,device_id,provenance,
                             occurred_at_ms,received_at_ms,record_json)
                        VALUES (?,1,?,?,'facility','student-a',?,'observation_intake',?,?,?)
                        """, event.get("eventId"), event.get("sessionId"), event.get("sequence"), DEVICE,
                        ms(event.get("occurredAt")), ms(event.get("receivedAt")), encode(event));
                jdbc.update("INSERT INTO rhv_intake_event_commit VALUES (?,1,?,?,'student')",
                        event.get("eventId"), event.get("sessionId"), ++revision);
            }
            if (late) {
                String next = "2026-11-03T15:10:00.000Z";
                var capture = change(object(captures.getFirst().get("submission")), "captureId", "next-day-capture",
                        "captureSequence", 99, "capturedAt", next, "analysisSlotId", "next-day-slot", "imageRef", null);
                insertCapture(change(captures.getFirst(), "submission", capture, "receivedAt", next), ++revision);
                var original = object(observations.getFirst().get("revision"));
                var observation = change(object(original.get("submission")), "captureId", "next-day-capture",
                        "observationId", "next-day-observation", "analyzedAt", next, "focus", null);
                insertObservation(change(observations.getFirst(), "captureReceivedAt", next, "revision",
                        change(original, "submission", observation, "receivedAt", next)), ++revision);
            }
            jdbc.update("UPDATE rhv_intake_revision SET revision=? WHERE singleton=1", revision);
        }
    }

    private void insertCapture(Map<String,Object> capture, long revision) {
        jdbc.update("""
                INSERT INTO rhv_capture
                (capture_id,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json)
                VALUES (?,'student','facility','student-a',?,?,?,?)
                """, object(capture.get("submission")).get("captureId"), DEVICE, ms(capture.get("receivedAt")),
                revision, encode(capture));
    }

    private void insertObservation(Map<String,Object> observation, long revision) {
        var stored = object(observation.get("revision"));
        var sub = object(stored.get("submission"));
        var id = sub.get("observationId");
        long received = ms(stored.get("receivedAt"));
        jdbc.update("INSERT INTO rhv_observation_key VALUES (?,?,'canonical')", id, sub.get("captureId"));
        jdbc.update("""
                INSERT INTO rhv_observation
                (observation_id,capture_id,analysis_revision,account_id,facility_id,student_id,device_id,
                 received_at_ms,commit_revision,record_json,latest_state_revision,latest_state_order,state_count)
                VALUES (?,?,?,'student','facility','student-a',?,?,?,?,?,1,1)
                """, id, sub.get("captureId"), sub.get("analysisRevision"), DEVICE, received, revision, encode(observation), revision);
        jdbc.update("INSERT INTO rhv_observation_state VALUES (?,?,1,?,'linked',?)", id, revision, received,
                ms(observation.get("captureReceivedAt")));
    }

    private static Map<String,Object> adapt(Map<String,Object> input) {
        return object(json(encode(input).replace("\"facility-a\"", "\"facility\"")
                .replace("\"" + "c".repeat(64) + "\"", "\"" + HASH + "\"")));
    }

    private static Map<String,Object> localMetadata() {
        String captured = "2026-11-03T00:00:00.000Z";
        return change(BINDING, "schemaVersion", 1, "capturedAt", captured, "captureTimeTrust", "verified",
                "retentionAnchor", map("basis", "verified_capture", "reason", "verified_capture_time", "startedAt", captured),
                "mimeType", "image/jpeg", "byteSize", PHOTO.length, "localState", "stored",
                "lastConfirmedAt", ServiceTime.format(FIRST), "localExpiresAt", "2026-11-10T00:00:00.000Z",
                "retentionPolicyVersion", "retention-test-v1");
    }

    private static long ms(Object value) {
        return Instant.parse((String) value).toEpochMilli();
    }

    private static byte[] jpeg() {
        try (var bytes = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "jpeg", bytes);
            return bytes.toByteArray();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static List<Object> selectedObservations(Map<String,Object> report) {
        var facts = object(records(report.get("reports")).getFirst().get("facts"));
        return records(object(facts.get("input")).get("selected")).stream().map(row -> row.get("observationId")).toList();
    }

    private static Object evidenceStatus(Map<String,Object> report) {
        return records(report.get("evidenceAvailability")).stream()
                .filter(row -> "evidence-0".equals(row.get("evidenceId"))).findFirst().orElseThrow().get("status");
    }

    private int rows(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private String savedReport() {
        return jdbc.queryForObject("SELECT record_json FROM rhv_report_bundle WHERE revision=1", String.class);
    }

    private void failInserts(String table) {
        failWrites("INSERT", table);
    }

    private void failWrites(String operation, String table) {
        String failure = "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture failure'";
        if ("rhv_report_slot".equals(table)) {
            table = "rhv_report_publication";
            failure = "BEGIN IF NEW.slot IS NOT NULL AND NEW.job_id IS NULL AND NEW.revision IS NULL THEN "
                    + failure + "; END IF; END";
        }
        jdbc.execute("CREATE TRIGGER fail_job_write BEFORE " + operation + " ON " + table
                + " FOR EACH ROW " + failure);
    }

    private void restoreWrites() {
        jdbc.execute("DROP TRIGGER fail_job_write");
    }

    private HttpClient login(String username) throws Exception {
        var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        if ("student".equals(username)) {
            var proof = new HttpCookie("RHV_DEVICE_LOCAL", PROOF);
            proof.setVersion(0);
            proof.setPath("/");
            cookies.getCookieStore().add(URI.create("http://127.0.0.1:" + port), proof);
        }
        var client = HttpClient.newBuilder().cookieHandler(cookies).build();
        var response = send(client, request("/api/auth/login").header("X-CSRF-TOKEN", csrf(client))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=" + username + "&password=" + PASSWORD)));
        assertEquals(204, response.statusCode(), response.body());
        return client;
    }

    private String csrf(HttpClient client) throws Exception {
        return (String) body(get(client, "/api/auth/csrf")).get("token");
    }

    private HttpResponse<String> upload(HttpClient client, String requestId, byte[] bytes) throws Exception {
        return send(client, request("/api/evidence/content").header("X-CSRF-TOKEN", csrf(client))
                .header("Content-Type", "image/jpeg").header("X-RHV-Facility", FACILITY)
                .header("X-RHV-Student", STUDENT).header("X-RHV-Device", DEVICE)
                .header("X-RHV-Evidence-Request", requestId).POST(HttpRequest.BodyPublishers.ofByteArray(bytes)));
    }

    private Map<String,Object> read(HttpClient client, String path) throws Exception {
        var response = get(client, path);
        assertEquals(200, response.statusCode(), response.body());
        return object(body(response).get("report"));
    }

    private HttpResponse<String> post(HttpClient client, String path, Object value) throws Exception {
        return send(client, request(path).header("X-CSRF-TOKEN", csrf(client)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(encode(value))));
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return send(client, request(path).GET());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
    }

    private static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String,Object> body(HttpResponse<String> response) {
        return object(json(response.body()));
    }
}
