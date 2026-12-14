package com.runnershigh.service.reports;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.DirectoryTransactions;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.reports.MysqlReportConfirmationRepository.*;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class ReportConfirmationMysqlTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("report_confirmation")
            .withUsername("test").withPassword("test-only");
    private static final String TEACHER = "teacher-confirmation-a";
    private static final String OTHER_TEACHER = "teacher-confirmation-b";
    private static final Instant FIRST_TIME = Instant.parse("2026-11-04T01:00:00.123456Z");
    private static final Instant RETRY_TIME = FIRST_TIME.plusSeconds(5);
    private static HikariDataSource data;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private static MysqlReportConfirmationRepository store;
    private static Target first, supplement;
    private static List<Map<String,Object>> reportRowsBeforeConfirmation;

    @BeforeAll
    static void setup() throws Exception {
        var pool = new HikariConfig();
        pool.setJdbcUrl(MYSQL.getJdbcUrl());
        pool.setUsername(MYSQL.getUsername());
        pool.setPassword(MYSQL.getPassword());
        pool.setMaximumPoolSize(4);
        data = new HikariDataSource(pool);
        jdbc = new JdbcTemplate(data);
        var manager = new DataSourceTransactionManager(data);
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        Flyway.configure().dataSource(data).target("14").load().migrate();

        var reports = ReportRepositoryTest.supplementFixture();
        var period = ReportLedger.period(reports.first().bundle());
        String facility = (String) period.get("facilityId");
        String day = (String) period.get("serviceDate");
        jdbc.update("INSERT INTO rhv_facility VALUES (?, 'Confirmation fixture', 'active')", facility);
        for (String account : List.of(TEACHER, OTHER_TEACHER)) {
            jdbc.update("INSERT INTO rhv_account VALUES (?, ?, 'fixture-hash', 'active', 1, ?)",
                    account, account, Timestamp.from(FIRST_TIME.minusSeconds(86400)));
        }
        seedV14ReportRows(facility, day, List.of(reports.first(), reports.next()));
        first = target(reports.first(), facility, "student-a");
        supplement = target(reports.next(), facility, first.studentId());
        assertEquals(first.reportId(), supplement.reportId());
        assertNotEquals(first.revision(), supplement.revision());
        var historicalReportRows = reportRows();

        var flyway = Flyway.configure().dataSource(data).target("15").load();
        assertEquals(1, flyway.migrate().migrationsExecuted);
        assertEquals("15", flyway.info().current().getVersion().getVersion());
        assertEquals(0, flyway.migrate().migrationsExecuted);
        assertEquals(historicalReportRows, reportRows());

        // Preserve the V14 -> V15 historical assertion, then exercise the current
        // repository against its current schema. Added metadata must not rewrite
        // any original report column, including the exact immutable JSON body.
        var currentSchema = Flyway.configure().dataSource(data).target("19").load();
        assertEquals(4, currentSchema.migrate().migrationsExecuted);
        assertEquals("19", currentSchema.info().current().getVersion().getVersion());
        assertEquals(0, currentSchema.migrate().migrationsExecuted);
        assertEquals(historicalReportRows, jdbc.queryForList("""
                SELECT report_id,revision,facility_id,service_date,facility_revision,student_id,record_json
                FROM rhv_report_student ORDER BY report_id,revision
                """));
        reportRowsBeforeConfirmation = reportRows();
        store = new MysqlReportConfirmationRepository(jdbc);
    }

    @AfterAll
    static void closePool() {
        if (data != null) data.close();
    }

    @BeforeEach
    void clearConfirmations() {
        assertEquals(reportRowsBeforeConfirmation, reportRows());
        jdbc.update("DELETE FROM rhv_report_confirmation");
    }

    @AfterEach
    void checkReportImmutability() {
        assertEquals(reportRowsBeforeConfirmation, reportRows());
    }

    @Test
    void oldReportCanBeConfirmedAndRetriesKeepFirstIdAndServerTime() {
        assertSame(Missing.UNCONFIRMED, read(TEACHER, first));
        var saved = assertInstanceOf(Confirmed.class, confirm(TEACHER, first, FIRST_TIME));
        assertEquals(1, saved.confirmation().schemaVersion());
        assertEquals(first, saved.confirmation().target());
        assertEquals(TEACHER, saved.confirmation().confirmedByAccountId());
        assertEquals("2026-11-04T01:00:00.123Z", saved.confirmation().confirmedAt());
        assertEquals(saved, confirm(TEACHER, first, RETRY_TIME));
        assertEquals(saved, read(TEACHER, first));
        assertEquals(1, confirmationCount());
    }

    @Test
    void confirmationIsSeparateForEachAccountAndEachReportRevision() {
        var original = confirm(TEACHER, first, FIRST_TIME);
        assertSame(Missing.UNCONFIRMED, read(OTHER_TEACHER, first));
        assertSame(Missing.UNCONFIRMED, read(TEACHER, supplement));
        var other = confirm(OTHER_TEACHER, first, RETRY_TIME);
        var revised = confirm(TEACHER, supplement, RETRY_TIME);
        assertNotEquals(original, other);
        assertNotEquals(original, revised);
        assertEquals(original, read(TEACHER, first));
        assertEquals(other, read(OTHER_TEACHER, first));
        assertEquals(revised, read(TEACHER, supplement));
        assertSame(Missing.UNCONFIRMED, read(OTHER_TEACHER, supplement));
        assertEquals(3, confirmationCount());
    }

    @Test
    void wrongGrantCannotAccessStorageAndAuthorizedWrongTargetIsMissing() {
        var wrongFacility = new Target("facility-other", first.studentId(), first.reportId(), first.revision());
        var wrongStudent = new Target(first.facilityId(), "student-b", first.reportId(), first.revision());
        var wrongRevision = new Target(first.facilityId(), first.studentId(), first.reportId(), 99);
        assertThrows(AccessDeniedException.class, () -> tx.execute(ignored ->
                store.confirm(context("review.write", TEACHER, first, FIRST_TIME), wrongFacility)));
        assertThrows(AccessDeniedException.class, () -> tx.execute(ignored ->
                store.read(context("report.read", TEACHER, first, FIRST_TIME), wrongStudent)));
        assertThrows(AccessDeniedException.class, () -> tx.execute(ignored ->
                store.confirm(context("report.read", TEACHER, first, FIRST_TIME), first)));
        for (Target wrong : List.of(wrongFacility, wrongStudent, wrongRevision)) {
            assertSame(Missing.TARGET_NOT_FOUND, confirm(TEACHER, wrong, FIRST_TIME));
            assertSame(Missing.TARGET_NOT_FOUND, read(TEACHER, wrong));
        }
        assertEquals(0, confirmationCount());
    }

    @Test
    void concurrentDuplicateWaitsAndReturnsTheFirstRecord() throws Exception {
        var inserted = new CountDownLatch(1);
        var retryStarted = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var firstWrite = executor.submit(() -> tx.execute(ignored -> {
                var result = store.confirm(context("review.write", TEACHER, first, FIRST_TIME), first);
                inserted.countDown();
                await(commit);
                return result;
            }));
            try {
                await(inserted);
                var retry = executor.submit(() -> tx.execute(ignored -> {
                    var context = context("review.write", TEACHER, first, RETRY_TIME);
                    retryStarted.countDown();
                    return store.confirm(context, first);
                }));
                await(retryStarted);
                assertThrows(TimeoutException.class, () -> retry.get(150, MILLISECONDS));
                commit.countDown();
                var saved = assertInstanceOf(Confirmed.class, firstWrite.get(10, SECONDS));
                assertEquals(saved, retry.get(10, SECONDS));
                assertEquals("2026-11-04T01:00:00.123Z", saved.confirmation().confirmedAt());
                assertEquals(1, confirmationCount());
            } finally {
                commit.countDown();
            }
        }
    }

    @Test
    void writeFailureRollsBackTheEntireCallerTransactionAndCanBeRetried() {
        assertThrows(DataIntegrityViolationException.class, () -> tx.executeWithoutResult(ignored -> {
            assertInstanceOf(Confirmed.class, store.confirm(context("review.write", TEACHER, first, FIRST_TIME), first));
            // The fixture grant can name a nonexistent account. MySQL must still reject the write.
            store.confirm(context("review.write", "missing-account", first, FIRST_TIME), first);
        }));
        assertEquals(0, confirmationCount());
        assertSame(Missing.UNCONFIRMED, read(TEACHER, first));
        var retry = assertInstanceOf(Confirmed.class, confirm(TEACHER, first, RETRY_TIME));
        assertEquals("2026-11-04T01:00:05.123Z", retry.confirmation().confirmedAt());
    }

    @Test
    void storageRequiresTheLiveJdbcTransaction() {
        var outside = context("review.write", TEACHER, first, FIRST_TIME);
        assertThrows(IllegalStateException.class, () -> store.confirm(outside, first));
        var ended = tx.execute(ignored -> context("report.read", TEACHER, first, FIRST_TIME));
        assertThrows(IllegalStateException.class, () -> store.read(ended, first));
        assertEquals(0, confirmationCount());
    }

    private static void seedV14ReportRows(String facility, String day, List<ReportLedgerTest.Sample> samples) {
        // The fixture represents reports that were already present when V15 was installed.
        long latestRevision = countValue(object(samples.getLast().bundle().get("facility")).get("revision"));
        tx.executeWithoutResult(ignored -> {
            jdbc.update("INSERT INTO rhv_report_day (facility_id, service_date, latest_revision) VALUES (?, ?, ?)",
                    facility, day, latestRevision);
            for (var sample : samples) {
                var bundle = sample.bundle();
                var reportDay = object(bundle.get("facility"));
                var metadata = object(bundle.get("metadata"));
                var revision = reportDay.get("revision");
                jdbc.update("""
                        INSERT INTO rhv_report_bundle
                            (facility_id, service_date, revision, facility_report_id, policy_hash, semantic_hash,
                             data_cutoff_ms, published_at_ms, record_json)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, facility, day, revision, reportDay.get("facilityReportId"), metadata.get("policyHash"),
                        metadata.get("inputSemanticHash"), ReportLedger.epoch(reportDay.get("dataCutoff")),
                        ReportLedger.epoch(reportDay.get("publishedAt")), encode(bundle));
                for (var report : records(bundle.get("reports"))) {
                    jdbc.update("""
                            INSERT INTO rhv_report_student
                                (report_id, revision, facility_id, service_date, facility_revision, student_id, record_json)
                            VALUES (?, ?, ?, ?, ?, ?, ?)
                            """, report.get("reportId"), report.get("revision"), facility, day, revision,
                            object(report.get("facts")).get("studentId"), encode(report));
                }
            }
        });
    }

    private static Target target(ReportLedgerTest.Sample sample, String facility, String student) {
        var report = records(sample.bundle().get("reports")).stream()
                .filter(row -> student.equals(object(row.get("facts")).get("studentId"))).findFirst().orElseThrow();
        return new Target(facility, student, (String) report.get("reportId"), countValue(report.get("revision")));
    }

    private static List<Map<String,Object>> reportRows() {
        return jdbc.queryForList("SELECT * FROM rhv_report_student ORDER BY report_id, revision");
    }

    private static int confirmationCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_confirmation", Integer.class);
    }

    private static State confirm(String account, Target target, Instant at) {
        return tx.execute(ignored -> store.confirm(context("review.write", account, target, at), target));
    }

    private static State read(String account, Target target) {
        return tx.execute(ignored -> store.read(context("report.read", account, target, RETRY_TIME), target));
    }

    // Supplies only a fixture grant. The context still captures the real JDBC transaction.
    private static SessionBoundTransactions.Context context(String action, String account, Target target, Instant at) {
        var allowed = (AccessDecision.Allowed) AccessDecision.students(account, "directory-v1",
                target.facilityId(), List.of(target.studentId()));
        var outer = new SessionBoundTransactions(null, null, null, null, jdbc, Clock.fixed(at, ZoneOffset.UTC));
        try {
            var validation = Class.forName("com.runnershigh.service.access.SessionBoundTransactions$Validation")
                    .getDeclaredConstructors()[0];
            validation.setAccessible(true);
            var constructor = SessionBoundTransactions.Context.class.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            return (SessionBoundTransactions.Context) constructor.newInstance(outer,
                    new DirectoryTransactions.Context(1, at, allowed), "a".repeat(64), action,
                    validation.newInstance(at.plusSeconds(600), allowed));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, SECONDS), "fixture did not reach the expected transaction phase");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
