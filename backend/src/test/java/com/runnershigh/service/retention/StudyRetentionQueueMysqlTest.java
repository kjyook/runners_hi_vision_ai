package com.runnershigh.service.retention;

import com.runnershigh.service.observations.StudentNavIntervalReader;
import com.runnershigh.service.studentnav.DayStatsService;
import com.runnershigh.service.studentnav.NavFrameSource;
import com.runnershigh.service.studentnav.NavRepository;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class StudyRetentionQueueMysqlTest {
    private static final Instant CUTOFF = Instant.parse("2026-12-06T02:00:00Z");
    private static final String HASH = "0".repeat(64);
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin");

    static DriverManagerDataSource data;
    static JdbcTemplate jdbc;
    final TestClock clock = new TestClock();
    StudyRetentionJob job;

    static final class TestClock extends Clock {
        Instant now = CUTOFF;
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }

    @BeforeAll static void upgradeExistingSchema() {
        data = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(data);
        Flyway.configure().dataSource(data).target("49").load().migrate();
        facility("existing");
        Flyway.configure().dataSource(data).load().migrate();
        assertEquals(1, count("SELECT COUNT(*) FROM rhv_study_retention_work WHERE facility_id='existing'"));
        assertEquals(1, count("SELECT COUNT(*) FROM rhv_study_retention_work WHERE facility_id IS NULL"));
    }

    @BeforeEach void setup() {
        jdbc.execute("DROP TRIGGER IF EXISTS pause_or_fail_retention");
        jdbc.update("DELETE FROM rhv_report_student_detail");
        jdbc.update("DELETE FROM rhv_report_student_data");
        jdbc.update("DELETE FROM rhv_device_connection_version");
        jdbc.update("DELETE FROM rhv_facility");
        jdbc.update("UPDATE rhv_study_retention_work SET available_at_ms=0,turns=0,failures=0,verified_detail_cutoff=NULL");
        var manager = new DataSourceTransactionManager(data);
        var days = new DayStatsService(new NavRepository(jdbc), new NavFrameSource(new StudentNavIntervalReader(jdbc)), clock);
        job = new StudyRetentionJob(new StudyRetentionQueue(jdbc, manager), new StudyRetentionCleanup(jdbc, 20, days),
                new StudyRetentionPolicy(true), clock);
    }

    @ParameterizedTest
    @CsvSource(value = {"DEFAULT,500", "7,7"}, nullValues = "DEFAULT")
    void configuredReportBatchAppliesToARealCleanupStep(String override, int expected) {
        var manager = new DataSourceTransactionManager(data);
        var transaction = new TransactionTemplate(manager);
        facility("batch");
        transaction.executeWithoutResult(status -> {
            for (int i = 0; i < 501; i++) report("batch", "expired-" + i, "2026-08-01");
            report("batch", "current", "2026-12-05");
        });
        var contexts = new ApplicationContextRunner()
                .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
                .withUserConfiguration(StudyRetentionConfiguration.class)
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(DataSourceTransactionManager.class, () -> manager)
                .withBean(Clock.class, () -> clock)
                .withBean(DayStatsService.class, () -> new DayStatsService(new NavRepository(jdbc),
                        new NavFrameSource(new StudentNavIntervalReader(jdbc)), clock))
                .withPropertyValues("rhv.study-retention.enabled=true", "rhv.study-retention.poll-delay=PT24H");
        if (override != null) contexts = contexts.withPropertyValues("rhv.study-retention.batch-size=" + override);

        contexts.run(context -> {
            var cleanup = context.getBean(StudyRetentionCleanup.class);
            int changed = transaction.execute(status -> cleanup.expireReports("batch", "2026-08-01"));
            assertEquals(expected, changed);
            assertEquals(501 - expected, count("SELECT COUNT(*) FROM rhv_report_student WHERE service_date='2026-08-01'"));
            assertEquals(1, reportCount("current"));
        });
    }

    @Test void blockedDeleteSkipsToAnotherFacilityAndLostConnectionCanBeReclaimed() throws Exception {
        facility("a"); facility("b");
        report("a", "a-old", "2026-08-01"); report("b", "b-old", "2026-08-01");
        report("a", "a-fresh", "2026-12-05"); report("b", "b-fresh", "2026-12-05");
        jdbc.update("INSERT INTO rhv_account VALUES ('loss-reviewer','loss-reviewer','unused','active',1,'2026-08-01')");
        jdbc.update("INSERT INTO rhv_report_confirmation VALUES ('a-old',1,'loss-reviewer','before-loss',1)");
        jdbc.update("INSERT INTO rhv_report_student_detail VALUES ('a-old',1,'{}')");
        // The named 'entered' lock identifies the actual connection executing A's DELETE.
        jdbc.execute("""
                CREATE TRIGGER pause_or_fail_retention BEFORE DELETE ON rhv_report_student_data FOR EACH ROW
                BEGIN
                  IF OLD.report_id='a-old' AND OLD.record_kind='student' THEN
                    SET @entered = GET_LOCK('retention-a-entered',0);
                    SET @released = GET_LOCK('retention-a-release',30);
                    IF @released=0 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test gate timeout'; END IF;
                    SET @released = RELEASE_LOCK('retention-a-release');
                    SET @entered = RELEASE_LOCK('retention-a-entered');
                  END IF;
                END
                """);

        try (var gate = data.getConnection(); var pool = Executors.newFixedThreadPool(2)) {
            assertEquals(1, scalar(gate, "SELECT GET_LOCK('retention-a-release',0)"));
            var a = pool.submit(job::runOnce);
            try {
                int connection = waitForOwner();
                var b = pool.submit(job::runOnce).get(5, TimeUnit.SECONDS);
                assertEquals("b", b.facilityId());
                assertEquals(StudyRetentionJob.Outcome.PROGRESSED, b.outcome());
                assertEquals(0, reportCount("b-old"));
                assertEquals(1, reportCount("a-old"));
                assertFalse(a.isDone(), "B commits while A is still inside its actual DELETE");
                for (int i=0; i<2; i++) assertEquals(StudyRetentionJob.Outcome.SCOPE_DRAINED,job.runOnce().outcome());
                assertEquals(StudyRetentionJob.Outcome.IDLE,job.runOnce().outcome());
                var busy = job.inspect(CUTOFF);
                assertFalse(busy.complete());
                assertEquals(1,busy.busyOrChangedScopes());
                assertEquals(1,busy.residualScopes());
                jdbc.execute("KILL CONNECTION " + connection);
                assertEquals(StudyRetentionJob.Outcome.RETRY, a.get(10,TimeUnit.SECONDS).outcome());
                assertEquals(1, reportCount("a-old"), "connection loss rolls back the unfinished facility");
                assertEquals(1, count("SELECT COUNT(*) FROM rhv_report_confirmation WHERE confirmation_id='before-loss'"));
                assertEquals(1, count("SELECT COUNT(*) FROM rhv_report_student_detail WHERE report_id='a-old'"));
            } finally {
                scalar(gate,"SELECT RELEASE_LOCK('retention-a-release')");
            }
        }
        clock.now = CUTOFF.plusSeconds(5);
        drain();
        assertEquals(0,reportCount("a-old"));
        assertEquals(0,count("SELECT COUNT(*) FROM rhv_report_confirmation WHERE confirmation_id='before-loss'"));
        assertEquals(0,count("SELECT COUNT(*) FROM rhv_report_student_detail WHERE report_id='a-old'"));
        assertEquals(1,reportCount("a-fresh"));
        assertEquals(1,reportCount("b-fresh"));
        assertTrue(job.inspect(CUTOFF).complete());

        try (var connection = data.getConnection()) {
            connection.setAutoCommit(false);
            try (var stmt=connection.createStatement()) {
                stmt.executeQuery("SELECT work_id FROM rhv_study_retention_work WHERE facility_id='b' FOR UPDATE").close();
                assertEquals(0,job.inspect(CUTOFF).residualScopes());
                assertFalse(job.inspect(CUTOFF).complete(), "empty DB with an active claim is still busy");
            } finally { connection.rollback(); }
        }
    }

    @Test void failedReportDeleteRestoresItsConfirmationsBeforeRetry() {
        facility("rollback");
        report("rollback", "confirmed", "2026-08-01");
        jdbc.update("INSERT INTO rhv_account VALUES ('reviewer','reviewer','unused','active',1,'2026-08-01')");
        jdbc.update("INSERT INTO rhv_report_confirmation VALUES ('confirmed',1,'reviewer','confirmation',1)");
        jdbc.execute("""
                CREATE TRIGGER pause_or_fail_retention BEFORE DELETE ON rhv_report_student_data FOR EACH ROW
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fail after deleting confirmations'
                """);
        var failed = RetentionPollFixture.pollFacility(job, "rollback");
        assertTrue(failed.failedPhases().contains("reports"), failed::toString);
        assertEquals(1, reportCount("confirmed"));
        assertEquals(1, count("SELECT COUNT(*) FROM rhv_report_confirmation WHERE confirmation_id='confirmation'"));

        jdbc.execute("DROP TRIGGER pause_or_fail_retention");
        clock.now = CUTOFF.plusSeconds(5);
        drain();
        assertEquals(0, reportCount("confirmed"));
        assertEquals(0, count("SELECT COUNT(*) FROM rhv_report_confirmation WHERE confirmation_id='confirmation'"));
    }

    @Test void failedFacilityBacksOffWhileOthersFinishAndRestoredRowsInvalidateTheAudit() {
        facility("failing"); facility("healthy");
        report("failing","bad","2026-08-01"); report("healthy","good","2026-08-01");
        jdbc.execute("""
                CREATE TRIGGER pause_or_fail_retention BEFORE DELETE ON rhv_report_student_data FOR EACH ROW
                BEGIN
                  IF OLD.report_id='bad' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test facility failure'; END IF;
                END
                """);
        assertEquals(StudyRetentionJob.Outcome.RETRY, job.runOnce().outcome());
        assertEquals("healthy",job.runOnce().facilityId());
        assertEquals(0,reportCount("good"));
        clock.now=CUTOFF.plusSeconds(5);
        assertTrue(RetentionPollFixture.pollFacility(job,"failing").failedPhases().contains("reports"));
        assertEquals(2,count("SELECT failures FROM rhv_study_retention_work WHERE facility_id='failing'"));
        assertFalse(job.inspect(CUTOFF).complete());
        jdbc.execute("DROP TRIGGER pause_or_fail_retention");
        clock.now=CUTOFF.plusSeconds(15);
        drain();
        report("healthy","restored","2026-08-01");
        assertEquals(1,job.inspect(CUTOFF).residualScopes());
        assertFalse(job.inspect(CUTOFF).complete());
        assertEquals(StudyRetentionJob.Outcome.IDLE,job.runOnce().outcome());
        clock.now=CUTOFF.plusSeconds(315);
        drain();
        assertEquals(0,reportCount("restored"));
    }

    @Test void auditFindsDueStandaloneReportsOutsideDirectoryUntilFacilityIsRestored() {
        drain();
        report("lost-expired", "old-1", "2026-08-01");
        report("lost-expired", "old-2", "2026-08-01");
        report("lost-detail", "with-detail", "2026-10-20");
        jdbc.update("INSERT INTO rhv_report_student_detail VALUES ('with-detail',1,'{}')");
        report("retained", "summary-only", "2026-10-20");
        report("retained", "recent", "2026-12-05");
        jdbc.update("INSERT INTO rhv_report_student_detail VALUES ('recent',1,'{}')");

        var audit = job.inspect(CUTOFF);
        assertEquals(2, audit.unregisteredResidualScopes());
        assertEquals(2, audit.residualScopes());
        assertFalse(audit.complete());
        assertEquals(StudyRetentionJob.Outcome.IDLE, job.runOnce().outcome());
        assertEquals(2, count("SELECT COUNT(*) FROM rhv_report_student_detail"));
        assertEquals(5, count("SELECT COUNT(*) FROM rhv_report_student"));

        facility("lost-expired");
        facility("lost-detail");
        drain();
        assertEquals(0, job.inspect(CUTOFF).unregisteredResidualScopes());
        assertEquals(0, reportCount("old-1") + reportCount("old-2"));
        assertEquals(3, reportCount("with-detail") + reportCount("summary-only") + reportCount("recent"));
        assertEquals("recent", jdbc.queryForObject("SELECT report_id FROM rhv_report_student_detail", String.class));
    }

    @Test void auditDetectsRestoredIntervalReceiptsWithoutDirectoryOrDayKey() {
        drain();
        jdbc.update("""
                INSERT INTO rhv_study_recent (snapshot_id,account_id,facility_id,student_id,device_id,
                        service_date,content_hash,received_at_ms)
                VALUES ('receipt','account','lost','student','device','2026-08-01',?,1)
                """, HASH);
        try {
            var audit = job.inspect(CUTOFF);
            assertEquals(1, audit.unregisteredResidualScopes());
            assertEquals(1, audit.residualScopes());
            assertFalse(audit.complete());
            assertEquals(StudyRetentionJob.Outcome.IDLE, job.runOnce().outcome());
            assertEquals(1, count("SELECT COUNT(*) FROM rhv_study_recent"));

            facility("lost");
            var retry = job.runOnce();
            assertEquals(StudyRetentionJob.Outcome.RETRY, retry.outcome());
            assertTrue(retry.failedPhases().contains("residual_work"));
            var registered = job.inspect(CUTOFF);
            assertEquals(0, registered.unregisteredResidualScopes());
            assertEquals(1, registered.residualScopes());
            assertFalse(registered.complete());
            assertEquals(1, count("SELECT COUNT(*) FROM rhv_study_recent"));

            // Another student's restored source on the same date still lacks its own day key.
            jdbc.update("""
                    INSERT INTO rhv_study_interval_root(interval_id,account_id,facility_id,student_id,device_id,
                        session_id,capture_stream_id,plan_id,service_date,window_start_ms,window_end_ms,identity_hash,latest_revision)
                    VALUES ('interval','account','lost','second','device','session','stream','plan','2026-08-01',1,2,?,0)
                    """, HASH);
            jdbc.update("""
                    INSERT INTO rhv_study_sync_control (facility_id,student_id,service_date)
                    VALUES ('lost','',''), ('lost','student','2026-08-01')
                    """);
            clock.now = CUTOFF.plusSeconds(5);
            assertEquals(StudyRetentionJob.Outcome.PROGRESSED, job.runOnce().outcome());
            assertEquals(0, count("SELECT COUNT(*) FROM rhv_study_recent"));
            assertEquals(1, count("SELECT COUNT(*) FROM rhv_study_interval_root WHERE facility_id='lost'"));
            assertEquals(StudyRetentionJob.Outcome.RETRY, job.runOnce().outcome());
            var intervalOnly = job.inspect(CUTOFF);
            assertEquals(1, intervalOnly.residualScopes());
            assertFalse(intervalOnly.complete());

            jdbc.update("""
                    INSERT INTO rhv_study_sync_control (facility_id,student_id,service_date)
                    VALUES ('lost','second','2026-08-01')
                    """);
            clock.now = CUTOFF.plusSeconds(10);
            drain();
            assertEquals(0, count("SELECT COUNT(*) FROM rhv_study_interval WHERE facility_id='lost'"));
        } finally {
            jdbc.update("DELETE FROM rhv_study_interval WHERE facility_id='lost'");
            jdbc.update("DELETE FROM rhv_study_sync_control WHERE facility_id='lost'");
            jdbc.update("DELETE FROM rhv_study_recent WHERE snapshot_id='receipt'");
        }
    }

    @Test void auditAndProcessOrphanMarkersEvenWhenNoFacilityExists() {
        long expired=CUTOFF.minusSeconds(100L*86400).toEpochMilli();
        jdbc.update("""
                INSERT INTO rhv_device_connection_version (connection_id,revision,device_id,auth_session_key,
                    auth_version,connected_at,expires_at,is_current,closed_at_ms,renewed_at_ms)
                VALUES ('gone',1,'removed',?,1,FROM_UNIXTIME(?/1000),FROM_UNIXTIME(?/1000),FALSE,?,?)
                """,HASH,expired-1000,expired+1000,expired,expired);
        assertEquals(1,job.inspect(CUTOFF).residualScopes());
        assertEquals(1,job.runOnce().updated().get("orphan_connection_renewals"));
        drain();
        assertTrue(job.inspect(CUTOFF).complete());
    }

    @Test void oneSchedulerWakeTriesMoreThanOneEmptyFacility() {
        facility("empty-one"); facility("empty-two"); facility("backlog");
        report("backlog","overdue","2026-08-01");
        // Do not depend on the CI runner completing real MySQL transactions within one wall-clock second.
        job.pollAvailable(() -> 0L);
        assertTrue(count("SELECT SUM(turns) FROM rhv_study_retention_work") > 1);
        assertEquals(0,reportCount("overdue"));
    }

    private void drain() {
        for (int poll=0; poll<20; poll++) {
            var result=job.runOnce();
            assertTrue(result.failedPhases().isEmpty(),result::toString);
            if (result.outcome()==StudyRetentionJob.Outcome.IDLE) {
                var inspection=job.inspect(CUTOFF);
                assertTrue(inspection.complete(),inspection::toString);
                return;
            }
        }
        fail("retention did not reach a verified fixed cutoff");
    }
    private static int waitForOwner() throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        do {
            var owner=jdbc.queryForObject("SELECT IS_USED_LOCK('retention-a-entered')",Integer.class);
            if (owner!=null) return owner;
            Thread.sleep(10);
        } while (System.nanoTime()<deadline);
        throw new AssertionError("worker never entered A's physical DELETE");
    }
    private static int scalar(Connection connection,String sql) throws SQLException {
        try (var st=connection.createStatement();var rs=st.executeQuery(sql)) {
            assertTrue(rs.next()); return rs.getInt(1);
        }
    }
    private static void facility(String id) {
        jdbc.update("INSERT INTO rhv_facility VALUES (?,?,'active')",id,id);
    }
    private static void report(String facility,String id,String date) {
        jdbc.update("""
                INSERT INTO rhv_report_student_data(report_id,revision,facility_id,service_date,student_id,record_json,
                    payload_schema,source_kind,payload_hash,summary_hash,detail_hash,semantic_hash,end_event_id,
                    end_input_hash,end_published_at_ms) VALUES (?,1,?,?,'s','{}','bounded-student-payload-v1',
                    'interval-v1',?,?,?,?,?,?,1)
                """,id,facility,date,HASH,HASH,HASH,HASH,"end-"+id,HASH);
    }
    private static int reportCount(String id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student WHERE report_id=?",Integer.class,id);
    }
    private static int count(String sql) {return jdbc.queryForObject(sql,Integer.class);}
}
