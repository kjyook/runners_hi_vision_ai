package com.runnershigh.service.observations;

import com.runnershigh.service.reports.IntervalReportDevelopmentJob;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import com.runnershigh.service.shared.ServiceTime;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in actual Chrome, Spring and MySQL rehearsal with a synthetic camera and an advancing test clock. */
@Testcontainers
@EnabledIfEnvironmentVariable(named = "RHV_LOCAL_PHOTO_REHEARSAL", matches = "1")
@ActiveProfiles("interval-report-development")
@Import(LocalPhotoStudyRehearsalMysqlTest.Clocks.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.hikari.maximum-pool-size=5",
    "server.servlet.session.timeout=14d",
    "server.servlet.session.cookie.secure=false",
    "rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000",
    "rhv.auth.login-window=1m",
    "rhv.auth.login-max-tracked-origins=100",
    "rhv.auth.login-max-concurrent=5",
    "rhv.capture-clock.max-round-trip-ms=10000",
    "rhv.capture-clock.max-commit-delay-ms=10000",
    "rhv.capture-clock.max-uncertainty-ms=10000",
    "rhv.observation-intake.max-uncertainty-ms=20000",
    // The synthetic canvas may share CPUs with database test workers. The reported clock uncertainty still includes this budget.
    "rhv.observation-intake.frame-timing-budget-ms=40",
    "rhv.capture-plan-policies.enabled=true",
    "rhv.capture-plan-policies.max-json-bytes=4096",
    "rhv.capture-plan-policies.max-concurrent-requests=8",
    "rhv.capture-plan-policies.request-timeout=5s",
    "rhv.capture-plan-policies.max-policies=100",
    "rhv.capture-plan-policies.max-requests=100",
    "rhv.capture-plan-events.enabled=true",
    "rhv.capture-plan-events.max-records=200",
    "rhv.capture-plan-events.max-report-rows=200",
    "rhv.study-intervals.enabled=true",
    "rhv.study-intervals.max-json-bytes=1048576",
    "rhv.study-intervals.max-concurrent-requests=8",
    "rhv.study-intervals.request-timeout=5s",
    "rhv.study-intervals.max-intervals-per-day=500",
    "rhv.study-intervals.max-revisions-per-interval=20",
    "rhv.study-intervals.max-stored-bytes-per-day=8000000",
    "rhv.study-intervals.max-read-rows=500",
    "rhv.study-intervals.max-read-bytes=8000000",
    "rhv.study-intervals.max-recent-receipts-per-day=500",
    "rhv.evidence.enabled=false",
    "rhv.interval-evidence.enabled=false",
    "rhv.interval-report-publication.enabled=true",
    "rhv.interval-report-publication.poll-delay=1s"
})
class LocalPhotoStudyRehearsalMysqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin")
            .withDatabaseName("local_photo_rehearsal")
            .withUsername("test")
            .withPassword("fixture-only")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate DAY = LocalDate.now(ZoneOffset.UTC).plusDays(2);
    private static final Instant INITIAL = DAY.atTime(20, 23).atZone(KST).toInstant();
    private static final Instant FIRST = DAY.atTime(22, 0).atZone(KST).toInstant();
    private static final Instant SECOND = DAY.plusDays(1).atTime(2, 0).atZone(KST).toInstant();

    private static Path output() {
        return Path.of(Objects.requireNonNull(System.getenv("RHV_LOCAL_PHOTO_REHEARSAL_OUTPUT"))).toAbsolutePath();
    }

    private static Map<String, Object> read(String name) throws IOException {
        return object(json(Files.readString(output().resolve(name))));
    }

    private static Map<String, Object> input() {
        try {
            return read("fixture-input.json");
        } catch (IOException missing) {
            throw new IllegalStateException("Rehearsal runner did not prepare fixture-input.json", missing);
        }
    }

    private static Map<String, Object> registry() {
        var registry = IntervalEvidenceHttpMysqlTest.registry();
        var schedule = object(records(registry.get("entries")).getFirst().get("schedule"));
        var period = object(schedule.get("period"));
        period.put("serviceDate", DAY.toString());
        period.put("start", ServiceTime.format(DAY.atStartOfDay(KST).toInstant()));
        period.put("end", ServiceTime.format(FIRST));
        schedule.put("firstDataCutoff", ServiceTime.format(FIRST));
        schedule.put("supplementDataCutoff", ServiceTime.format(SECOND));
        return registry;
    }

    private static Map<String, Object> jobs() {
        var entry = records(registry().get("entries")).getFirst();
        var since = ServiceTime.format(INITIAL.minusSeconds(3600));
        return map("schemaVersion", 1, "version", "local-photo-rehearsal-jobs-v1",
                "limits", new IntervalReportSourceHttpMysqlTest().limits(),
                "entries", List.of(map(
                        "jobId", "local-photo-rehearsal-job",
                        "validFrom", since,
                        "validUntil", ServiceTime.format(SECOND.plusSeconds(3600)),
                        "schedule", entry.get("schedule"),
                        "aggregationPolicy", entry.get("aggregationPolicy"),
                        "evidencePolicy", null,
                        "sessionCatalogCompleteFrom", since)));
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("rhv.study-intervals.policy-registry-json", () -> encode(registry()));
        properties.add("rhv.observation-intake.model-registry-json", () -> encode(map(
                "schemaVersion", 1, "registryVersion", "local-photo-rehearsal-model-v1",
                "entries", List.of(map("model", input().get("model"), "compatibility", "compatible")))));
        properties.add("rhv.interval-report-publication.jobs-json", () -> encode(jobs()));
        // Explicit development-fixture values, applied with the same precedence as the test clock.
        properties.add("rhv.devices.connection-lease", () -> "1h");
        properties.add("rhv.capture-streams.binding-ttl", () -> "1h");
        properties.add("rhv.capture-clock.profile-validity", () -> "1h");
        properties.add("rhv.devices.enrollment-ttl", () -> "14d");
        properties.add("rhv.capture-settings.registry-json", () -> {
            var settings = StudyIntervalHttpMysqlTest.mutable(json(System.getProperty("rhv.capture-settings.registry-json")));
            var delivery = object(records(settings.get("facilities")).getFirst().get("delivery"));
            delivery.put("ackRetentionMs", Duration.ofDays(7).toMillis());
            delivery.put("retryDelayMs", 1500);
            return encode(settings);
        });
    }

    static final class RunningClock extends Clock {
        private Instant anchor = INITIAL;
        private long monotonicAnchor = System.nanoTime();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public synchronized Instant instant() {
            return anchor.plusNanos(System.nanoTime() - monotonicAnchor);
        }

        synchronized void advance(Instant at) {
            assertFalse(at.isBefore(instant()), "Test clock only advances after capture stops");
            anchor = at;
            monotonicAnchor = System.nanoTime();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Clocks {
        @Bean
        @Primary
        RunningClock rehearsalClock() {
            return new RunningClock();
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired RunningClock clock;
    @Autowired PlatformTransactionManager transactions;
    @Autowired IntervalReportDevelopmentJob scheduledJob;
    @Value("${local.server.port}") int port;

    @Test
    void publishesLocalPhotoReferencesOnlyAfterOfflineBatchReachesTheScheduledSupplement() throws Exception {
        assertNotNull(scheduledJob);
        seed();
        var fixture = new LinkedHashMap<>(input());
        long serverNow = clock.instant().toEpochMilli();
        fixture.putAll(map("day", DAY.toString(), "serverNow", serverNow,
                "wallOffsetMs", serverNow - System.currentTimeMillis(), "initial", ServiceTime.format(INITIAL),
                "firstCutoff", ServiceTime.format(FIRST), "secondCutoff", ServiceTime.format(SECOND),
                "labTtlMs", Duration.ofHours(1).toMillis(), "registry", registry()));
        write("fixture.json", fixture);

        var browser = launchBrowser();
        try {
            runPublicationRehearsal(browser);
        } finally {
            if (browser.isAlive()) {
                browser.destroy();
                if (!browser.waitFor(10, TimeUnit.SECONDS)) {
                    browser.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                }
            }
        }
    }

    private void seed() {
        var accounts = new CaptureClockHttpIntegrationTest();
        accounts.jdbc = jdbc;
        accounts.encoder = encoder;
        accounts.seed();
        Instant before = INITIAL.minusSeconds(60);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','local-photo-assignment','teacher','facility','student',?,NULL)",
                Timestamp.from(before));
        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                new MysqlRosterHistoryRepository(jdbc).beforeMutation(1, before));
    }

    private Process launchBrowser() throws IOException {
        Path repo = Path.of("..").toAbsolutePath().normalize();
        var builder = new ProcessBuilder(Objects.requireNonNull(System.getenv("RHV_CHROME_NODE")),
                repo.resolve("backend/src/test/browser/local-photo-study-rehearsal.mjs").toString(),
                repo.resolve("frontend").toString(), String.valueOf(port), output().toString());
        builder.environment().put("RHV_BROWSER_FIXTURE_PASSWORD", CaptureClockHttpIntegrationTest.PASSWORD);
        return builder.redirectErrorStream(true).redirectOutput(output().resolve("browser-process.log").toFile()).start();
    }

    private void runPublicationRehearsal(Process browser) throws Exception {
        awaitFile(browser, "folder-ready.json", Duration.ofMinutes(8));
        // Align before calibration and START. Chrome's monotonic timers run at normal speed across the quarter.
        long quarter = Duration.ofMinutes(15).toMillis();
        long boundaryMs = (Math.floorDiv(clock.instant().toEpochMilli() + Duration.ofMinutes(1).toMillis(), quarter) + 1) * quarter;
        Instant boundary = Instant.ofEpochMilli(boundaryMs);
        assertTrue(boundary.plusSeconds(180).isBefore(FIRST), "Capture must fit before the first cutoff");
        clock.advance(boundary.minusSeconds(45));
        write("capture-clock.json", map("serverNow", clock.instant().toEpochMilli(), "boundary", boundaryMs));
        var stopped = awaitFile(browser, "capture-stopped.json", Duration.ofMinutes(6));
        var planId = stopped.get("planId");
        assertTrue(id(planId));
        var late = records(stopped.get("late"));
        assertFalse(late.isEmpty(), "The actual browser must persist at least one unsent batch");
        assertTrue(count("SELECT COUNT(*) FROM rhv_capture_plan_event WHERE student_id='student' AND plan_id=? AND event_kind='start'"
                + " AND JSON_UNQUOTE(JSON_EXTRACT(receipt_json,'$.verification'))='verified'", planId) > 0);
        var restartedPlan = stopped.get("restartedPlan");
        assertTrue(id(restartedPlan));
        assertNotEquals(planId, restartedPlan);
        assertEquals(1L, count("SELECT COUNT(*) FROM rhv_capture_plan_event WHERE student_id='student' AND plan_id=? AND event_kind='stop'"
                + " AND JSON_UNQUOTE(JSON_EXTRACT(receipt_json,'$.verification'))='verified'", planId));
        assertEquals(1L, count("SELECT COUNT(*) FROM rhv_capture_plan_event WHERE student_id='student' AND plan_id=? AND event_kind='start'"
                + " AND JSON_UNQUOTE(JSON_EXTRACT(receipt_json,'$.verification'))='verified'", restartedPlan));
        assertEquals(1L, count("SELECT COUNT(*) FROM rhv_device_connection_version WHERE renewed_at_ms IS NOT NULL"));
        assertEquals(0L, count("SELECT COUNT(*) FROM rhv_report_slot"));
        for (var batch : late) {
            assertTrue(id(batch.get("batchId")) && hash(batch.get("contentHash")) && hash(batch.get("submissionSha256")));
            assertEquals(0L, count("SELECT COUNT(*) FROM rhv_study_interval_revision WHERE batch_id=?", batch.get("batchId")));
        }
        assertEquals(late.size(), new HashSet<>(late.stream().map(batch -> batch.get("batchId")).toList()).size());

        clock.advance(FIRST.plusSeconds(1));
        var first = awaitReport("first_22", 1, FIRST);
        for (var batch : late) {
            assertEquals(0L, count("SELECT COUNT(*) FROM rhv_study_interval_revision WHERE batch_id=?", batch.get("batchId")));
            assertFalse(selectedSources(first).stream().anyMatch(source -> sameBatch(batch, source)));
        }
        assertTrue(selectedSources(first).stream().anyMatch(source -> records(stopped.get("early")).stream()
                        .anyMatch(early -> sameBatch(early, source))),
                "The first report must include the earlier received contribution from this capture");
        String storedFirst = storedReport(1);
        write("first-published.json", map("serverNow", clock.instant().toEpochMilli(), "report", first));
        awaitFile(browser, "first-confirmed.json", Duration.ofMinutes(2));
        var originalConfirmations = confirmations();
        assertEquals(1, originalConfirmations.size());
        assertEquals(object(first.get("target")).get("reportId"), originalConfirmations.getFirst().get("report_id"));
        assertEquals(1L, countValue(originalConfirmations.getFirst().get("report_revision")));

        clock.advance(SECOND.minusSeconds(120));
        write("reconnect.json", map("serverNow", clock.instant().toEpochMilli()));
        var recovered = awaitFile(browser, "recovered.json", Duration.ofMinutes(3));
        var receipts = records(recovered.get("batches"));
        for (var batch : late) {
            assertEquals(1, receipts.stream().filter(receipt -> sameBatch(batch, receipt)).count(),
                    "Recovery must expose the persisted receipt for the original batch");
            assertReceivedInSupplementWindow(batch);
        }
        assertEquals(0L, count("SELECT COUNT(*) FROM rhv_report_slot WHERE slot='supplement_02'"));
        assertTrue(count("SELECT COUNT(*) FROM rhv_capture_plan_event WHERE student_id='student' AND plan_id=? AND event_kind='stop'", planId) > 0);

        clock.advance(SECOND.plusSeconds(1));
        var supplement = awaitReport("supplement_02", 2, SECOND);
        var lateSources = selectedSources(supplement).stream()
                .filter(source -> late.stream().anyMatch(batch -> sameBatch(batch, source))).toList();
        assertFalse(lateSources.isEmpty(), "The report must select a recovered batch");
        assertFalse(((List<?>) object(supplement.get("facts")).get("limitations")).contains("interval_gap"),
                "A verified short renewal gap must not turn the entire report into missing observations");
        assertTrue(lateSources.stream().anyMatch(source -> !records(source.get("candidates")).isEmpty()),
                "Replacement-plan evidence must remain eligible and belong to its own recovered input");

        var early = records(stopped.get("early"));
        var referencedIds = selectedSources(first).stream()
                .filter(source -> early.stream().anyMatch(batch -> sameBatch(batch, source)))
                .flatMap(source -> records(source.get("candidates")).stream())
                .map(candidate -> candidate.get("evidenceId")).distinct().toList();
        assertFalse(referencedIds.isEmpty(), "The original photo reference must remain attached to its received browser batch");
        assertTrue(referencedIds.stream().allMatch(ObservationValues::id));
        assertEquals(storedFirst, storedReport(1));
        assertEquals(originalConfirmations, confirmations());
        String storedSupplement = storedReport(2);
        assertNoServerPhotoRows();

        write("second-published.json", map("serverNow", clock.instant().toEpochMilli(), "report", supplement));
        awaitFile(browser, "second-checked.json", Duration.ofMinutes(2));
        long lastLocalExpiry = countValue(stopped.get("lastLocalExpiry"));
        long sevenDays = Duration.ofDays(7).toMillis();
        assertTrue(lastLocalExpiry >= INITIAL.toEpochMilli() + sevenDays && lastLocalExpiry <= FIRST.toEpochMilli() + sevenDays);
        clock.advance(Instant.ofEpochMilli(lastLocalExpiry).plusSeconds(1));
        write("expiry.json", map("serverNow", clock.instant().toEpochMilli()));
        awaitFile(browser, "expiry-checked.json", Duration.ofMinutes(4));

        assertTrue(browser.waitFor(60, TimeUnit.SECONDS), "Chrome witness did not finish");
        assertEquals(0, browser.exitValue(), "See browser-process.log");
        assertEquals(storedFirst, storedReport(1));
        assertEquals(storedSupplement, storedReport(2));
        assertEquals(originalConfirmations, confirmations());
        for (var batch : late) {
            assertReceivedInSupplementWindow(batch);
        }
        assertNoServerPhotoRows();
        write("server-result.json", map("status", "pass", "firstCutoff", ServiceTime.format(FIRST),
                "supplementCutoff", ServiceTime.format(SECOND), "lateBatchCount", late.size(),
                "referencedIds", referencedIds, "firstReportUnchanged", true, "supplementUnchanged", true,
                "firstConfirmationUnchanged", true, "rawRows", 0, "photoRows", 0));
    }

    private static boolean sameBatch(Map<String, Object> expected, Map<String, Object> actual) {
        return Objects.equals(expected.get("batchId"), actual.get("batchId"))
                && Objects.equals(expected.get("contentHash"), actual.get("contentHash"));
    }

    private void assertReceivedInSupplementWindow(Map<String, Object> batch) {
        var rows = jdbc.queryForList("""
                SELECT content_hash,received_at_ms FROM rhv_study_interval_revision
                WHERE batch_id=? AND facility_id='facility' AND student_id='student' AND service_date=?
                """, batch.get("batchId"), DAY.toString());
        assertEquals(1, rows.size(), "A retry must keep exactly one immutable interval revision");
        var row = rows.getFirst();
        assertEquals(batch.get("contentHash"), row.get("content_hash"));
        long receiptTime = countValue(row.get("received_at_ms"));
        assertTrue(receiptTime > FIRST.toEpochMilli() && receiptTime < SECOND.toEpochMilli(),
                "The batch must be received for the first time between report cutoffs");
    }

    private Map<String, Object> awaitReport(String slot, long revision, Instant cutoff) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (System.nanoTime() < deadline) {
            var slotRows = jdbc.queryForList("""
                    SELECT facility_revision,record_json FROM rhv_report_slot
                    WHERE facility_id='facility' AND service_date=? AND slot=?
                    """, DAY.toString(), slot);
            if (!slotRows.isEmpty()) {
                assertEquals(1, slotRows.size());
                assertEquals(revision, countValue(slotRows.getFirst().get("facility_revision")));
                var publication = object(json((String) slotRows.getFirst().get("record_json")));
                assertEquals("published", publication.get("outcome"));
                assertEquals(ServiceTime.format(cutoff), publication.get("dataCutoff"));
                var report = object(json(storedReport(revision)));
                assertEquals(revision, countValue(object(report.get("target")).get("revision")));
                assertEquals(ServiceTime.format(cutoff), object(report.get("sourceManifest")).get("dataCutoff"));
                return report;
            }
            TimeUnit.MILLISECONDS.sleep(100);
        }
        return fail("Scheduled slot did not publish " + slot + "; member states: " + jdbc.queryForList(
                "SELECT student_id,member_state,error_code FROM rhv_report_publication_member"));
    }

    private static List<Map<String, Object>> selectedSources(Map<String, Object> report) {
        return records(object(report.get("sourceManifest")).get("selected"));
    }

    private String storedReport(long revision) {
        return jdbc.queryForObject("""
                SELECT record_json FROM rhv_report_student
                WHERE facility_id='facility' AND student_id='student' AND service_date=? AND revision=?
                """, String.class, DAY.toString(), revision);
    }

    private List<Map<String, Object>> confirmations() {
        return jdbc.queryForList("SELECT * FROM rhv_report_confirmation ORDER BY report_id,report_revision,confirmed_by_account_id");
    }

    private void assertNoServerPhotoRows() {
        for (String table : List.of("rhv_capture", "rhv_observation", "rhv_evidence_local",
                "rhv_evidence_asset", "rhv_evidence_request", "rhv_interval_evidence_day", "rhv_interval_evidence_selection",
                "rhv_report_evidence_intent", "rhv_report_evidence_selection")) {
            assertEquals(0L, count("""
                    SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?
                    """, table), table);
        }
    }

    private long count(String sql, Object... args) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class, args));
    }

    private static Map<String, Object> awaitFile(Process browser, String name, Duration timeout)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Path path = output().resolve(name);
        while (!Files.isRegularFile(path) && browser.isAlive() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(100);
        }
        assertTrue(Files.isRegularFile(path), () -> "Expected " + name + "; check " + output().resolve("browser-process.log"));
        return read(name);
    }

    private static void write(String name, Object value) throws IOException {
        Path pending = output().resolve(name + ".tmp");
        Files.writeString(pending, encode(value));
        Files.move(pending, output().resolve(name), StandardCopyOption.ATOMIC_MOVE);
    }
}
