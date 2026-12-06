package com.runnershigh.service.retention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.runnershigh.service.observations.StudentNavIntervalReader;
import com.runnershigh.service.studentnav.DayStatsService;
import com.runnershigh.service.studentnav.NavFrameSource;
import com.runnershigh.service.studentnav.NavRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.function.IntSupplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers
class StudyRetentionCleanupMysqlTest {
    private static final String OLD_DAY = "2026-10-01";
    private static final String NEXT_DAY = "2026-10-02";
    private static final String HASH = "0".repeat(64);
    private static final StudyRetentionPolicy POLICY = new StudyRetentionPolicy(true);
    private static final Instant DETAIL_EXPIRY = Instant.parse("2026-10-31T17:00:00Z");
    private static final Instant REPORT_EXPIRY = Instant.parse("2026-12-30T17:00:00Z");

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("retention_cleanup")
            .withUsername("test").withPassword("test-only");

    private static JdbcTemplate jdbc;
    private static StudyRetentionCleanup cleanup;
    private static TransactionTemplate tx;

    @BeforeAll
    static void createDatabase() {
        var data = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(data).target("44").load().migrate();
        jdbc = new JdbcTemplate(data);
        var studentDays = new DayStatsService(new NavRepository(jdbc), new NavFrameSource(new StudentNavIntervalReader(jdbc)), Clock.systemUTC());
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        cleanup = new StudyRetentionCleanup(jdbc, 1, studentDays);
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Fixture','active')");
        jdbc.update("INSERT INTO rhv_account VALUES ('account','account','unused','active',1,'2026-09-01 00:00:00.000')");
    }

    @Test
    void retainsReportIdentityAndConfirmationAfterDetailExpiresThenDrainsForeignKeys() {
        report("old", OLD_DAY);
        report("next", NEXT_DAY);

        assertEquals(0, phase(() -> cleanup.expireReportDetails("facility", POLICY.detailCutoff(DETAIL_EXPIRY.minusMillis(1)))));
        assertEquals(1, phase(() -> cleanup.expireReportDetails("facility", POLICY.detailCutoff(DETAIL_EXPIRY))));
        assertEquals(0, phase(() -> cleanup.expireReportDetails("facility", POLICY.detailCutoff(DETAIL_EXPIRY))));
        assertEquals(2, count("rhv_report_confirmation"));
        assertEquals(2, count("rhv_report_student"));
        assertEquals(1, count("rhv_report_student_detail"));

        assertEquals(0, phase(() -> cleanup.expireReports("facility", POLICY.reportCutoff(REPORT_EXPIRY.minusMillis(1)))));
        String cutoff = POLICY.reportCutoff(REPORT_EXPIRY);
        assertEquals(1, phase(() -> cleanup.expireReports("facility", cutoff)));
        assertEquals(1, count("rhv_report_confirmation"));
        assertEquals(2, count("rhv_report_student"));
        drain(() -> cleanup.expireReports("facility", cutoff), 1);
        for (var table : List.of("rhv_report_day", "rhv_report_bundle", "rhv_report_student",
                "rhv_report_slot", "rhv_report_publication_job", "rhv_report_publication_member",
                "rhv_report_evidence_selection", "rhv_report_evidence_intent", "rhv_report_confirmation",
                "rhv_report_student_detail")) {
            assertEquals(1, count(table), table);
        }
        assertEquals("next", jdbc.queryForObject("SELECT report_id FROM rhv_report_student", String.class));
        assertEquals("account", jdbc.queryForObject("SELECT confirmed_by_account_id FROM rhv_report_confirmation",
                String.class));
    }

    @Test
    void expiresOnlyTheEligibleCompactDayAndAllItsChildTables() {
        interval("old", OLD_DAY);
        interval("next", NEXT_DAY);
        jdbc.update("""
                INSERT INTO rhv_nav_focus_day
                    (facility_id, student_id, study_date, longest_streak_seconds, absence_count, cadence_ms, computed_at)
                VALUES ('facility','student',?,120,1,20000,'2026-10-04 03:00:00')
                """, java.sql.Date.valueOf(OLD_DAY));
        legacyFocusHour("facility", "student", OLD_DAY);
        jdbc.update("DELETE FROM rhv_study_interval_revision WHERE service_date=?", OLD_DAY);
        assertEquals(0, phase(() -> cleanup.expireIntervalStats("facility", DETAIL_EXPIRY.minusMillis(1), POLICY)));
        assertTrue(cleanup.hasRemaining("facility", DETAIL_EXPIRY, POLICY));
        assertEquals(0, phase(() -> cleanup.expireIntervalStats("other", DETAIL_EXPIRY, POLICY)));
        drain(() -> cleanup.expireIntervalStats("facility", DETAIL_EXPIRY, POLICY), 1);
        assertEquals(NEXT_DAY, jdbc.queryForObject(
                "SELECT service_date FROM rhv_study_sync_control WHERE student_id<>''", String.class));
        for (var table : List.of("rhv_study_interval_root", "rhv_study_interval_revision", "rhv_study_recent")) {
            assertEquals(NEXT_DAY, jdbc.queryForObject("SELECT service_date FROM " + table, String.class), table);
        }
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_study_sync_control WHERE facility_id='facility' AND student_id=''
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_nav_focus_day WHERE facility_id='facility' AND archived=TRUE", Integer.class),
                "the partially purged legacy source was closed");
        assertEquals(120, jdbc.queryForObject(
                "SELECT longest_streak_seconds FROM rhv_nav_focus_day WHERE facility_id='facility'", Integer.class));
        assertEquals(45, jdbc.queryForObject(
                "SELECT focused_frames FROM rhv_nav_focus_day WHERE facility_id='facility' AND archived=TRUE", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM rhv_nav_focus_day WHERE facility_id='facility' AND hourly_stats IS NOT NULL", Integer.class));
    }

    @Test
    void collapsesLegacyHourlyCacheWithNoRemainingSourceAtItsThirtyDayCutoff() {
        jdbc.update("INSERT INTO rhv_facility VALUES ('legacy-facility','Legacy fixture','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('legacy-student','legacy-facility','Legacy student','active')");
        jdbc.update("""
                INSERT INTO rhv_nav_focus_day
                    (facility_id, student_id, study_date, longest_streak_seconds, absence_count, cadence_ms, computed_at)
                VALUES ('legacy-facility','legacy-student',?,120,1,20000,'2026-10-04 03:00:00')
                """, java.sql.Date.valueOf(OLD_DAY));
        legacyFocusHour("legacy-facility", "legacy-student", OLD_DAY);
        legacyFocusHour("legacy-facility", "legacy-student", NEXT_DAY);
        assertEquals(0, phase(() -> cleanup.expireStudentFocusHours("legacy-facility", DETAIL_EXPIRY.minusMillis(1), POLICY)));
        assertEquals(1, phase(() -> cleanup.expireStudentFocusHours("legacy-facility", DETAIL_EXPIRY, POLICY)));
        assertEquals(0, phase(() -> cleanup.expireStudentFocusHours("legacy-facility", DETAIL_EXPIRY, POLICY)));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM rhv_nav_focus_day WHERE facility_id='legacy-facility' AND hourly_stats IS NOT NULL", Integer.class));
        assertEquals(45, jdbc.queryForObject(
                "SELECT focused_frames FROM rhv_nav_focus_day WHERE facility_id='legacy-facility' AND archived=TRUE", Integer.class));
        assertEquals(900, jdbc.queryForObject(
                "SELECT camera_net_seconds FROM rhv_nav_focus_day WHERE facility_id='legacy-facility' AND archived=TRUE", Integer.class));
    }

    private static void legacyFocusHour(String facility, String student, String date) {
        jdbc.update("""
                INSERT INTO rhv_nav_focus_day (facility_id, student_id, study_date, longest_streak_seconds,
                    absence_count, cadence_ms, computed_at, hourly_stats)
                VALUES (?,?,?,0,0,20000,'2026-10-04 03:00:00',
                    JSON_OBJECT('9', JSON_ARRAY(45,0,0,0,0,880,880,900,900,900,1791082800000)))
                ON DUPLICATE KEY UPDATE hourly_stats=VALUES(hourly_stats)
                """, facility, student, java.sql.Date.valueOf(date));
    }

    @Test
    void expiresOnlyAgedRenewalMarkersInBoundedBatches() {
        var limit = POLICY.detailEventLimit(DETAIL_EXPIRY);
        renewal("older-renewal", limit.minusMillis(2));
        renewal("old-renewal", limit.minusMillis(1));
        renewal("kept-renewal", limit);

        assertTrue(cleanup.hasOrphanConnectionRenewals(limit));
        assertEquals(0, phase(() -> cleanup.expireConnectionRenewals("facility", limit)));
        assertEquals(0, phase(() -> cleanup.expireOrphanConnectionRenewals(POLICY.detailEventLimit(DETAIL_EXPIRY.minusMillis(1)))));
        assertEquals(1, phase(() -> cleanup.expireOrphanConnectionRenewals(limit)));
        assertEquals(List.of("kept-renewal", "old-renewal"),
                jdbc.queryForList("SELECT connection_id FROM rhv_device_connection_version WHERE renewed_at_ms IS NOT NULL ORDER BY connection_id", String.class));
        assertEquals(1, phase(() -> cleanup.expireOrphanConnectionRenewals(limit)));
        assertEquals(0, phase(() -> cleanup.expireOrphanConnectionRenewals(limit)));
        assertEquals(List.of("kept-renewal"),
                jdbc.queryForList("SELECT connection_id FROM rhv_device_connection_version WHERE renewed_at_ms IS NOT NULL", String.class));
        assertFalse(cleanup.hasOrphanConnectionRenewals(limit));
        assertEquals(3, count("rhv_device_connection_version"));
    }

    @Test
    void scopesArchivedConnectionMarkersToTheirRegistrationAndLeavesOtherFacilitiesPending() {
        tx.executeWithoutResult(status -> {
            var limit = POLICY.detailEventLimit(DETAIL_EXPIRY);
            for (var facility : List.of("renewal-a", "renewal-b")) {
                jdbc.update("INSERT INTO rhv_facility VALUES (?, 'Fixture', 'active')", facility);
                jdbc.update("INSERT INTO rhv_student VALUES (?, ?, 'Fixture', 'active')", facility, facility);
                jdbc.update("""
                        INSERT INTO rhv_device_enrollment VALUES (?, SHA2(?,256),
                            '2026-09-01 00:00:00.000','2026-12-01 00:00:00.000',NULL)
                        """, facility, facility);
                jdbc.update("""
                        INSERT INTO rhv_device_registration VALUES (?,?, 'account', ?, ?, ?, 1,
                            '2026-09-01 00:00:00.000','2026-12-01 00:00:00.000',NULL)
                        """, facility, facility, facility, facility, facility);
                renewal(facility, facility, limit.minusMillis(1));
                renewal(facility + "-new", facility, limit);
            }
            assertTrue(cleanup.hasRemaining("renewal-a", DETAIL_EXPIRY, POLICY));
            assertEquals(1, cleanup.expireConnectionRenewals("renewal-a", limit));
            assertFalse(cleanup.hasRemaining("renewal-a", DETAIL_EXPIRY, POLICY));
            assertTrue(cleanup.hasRemaining("renewal-b", DETAIL_EXPIRY, POLICY));
            assertEquals(List.of("renewal-a-new", "renewal-b", "renewal-b-new"), jdbc.queryForList("""
                    SELECT connection_id FROM rhv_device_connection_version
                    WHERE device_id IN ('renewal-a','renewal-b') AND renewed_at_ms IS NOT NULL ORDER BY connection_id
                    """, String.class));
            status.setRollbackOnly();
        });
    }

    @Test
    void removesAgedRawCaptureAndLinkedAuditStateAndAliasesAndAgedAnalysisWithoutCapture() {
        jdbc.update("""
                INSERT INTO rhv_device_enrollment VALUES
                    ('enrollment',?,'2026-09-01 00:00:00.000','2026-12-01 00:00:00.000',NULL)
                """, HASH);
        jdbc.update("""
                INSERT INTO rhv_device_registration VALUES
                    ('device','enrollment','account','facility','student','registration',1,
                    '2026-09-01 00:00:00.000','2026-12-01 00:00:00.000',NULL)
                """);
        var limit = POLICY.detailEventLimit(DETAIL_EXPIRY);
        long received = limit.plusSeconds(3_600).toEpochMilli();
        capture("old-capture", "2026-10-01T14:59:59.999Z", received);
        capture("new-capture", "2026-10-01T15:00:00.000Z", received);
        capture("early-receipt", "2026-10-01T15:00:00.000Z", limit.minusMillis(1).toEpochMilli());
        observation("linked", "old-capture", "2026-10-02T10:00:00.000Z", received);
        observation("orphan", "missing", "2026-10-01T14:59:59.999Z", received);
        observation("receipt-only", "receipt-only", null, limit.minusMillis(1).toEpochMilli());
        observation("current", "new-capture", "2026-10-02T10:00:00.000Z", received);
        observation("current-orphan", "missing-current", "2026-10-01T15:00:00.000Z", limit.minusMillis(1).toEpochMilli());
        jdbc.update("INSERT INTO rhv_observation_key VALUES ('alias','old-capture','alias')");
        jdbc.update("INSERT INTO rhv_observation_alias VALUES ('alias','linked',1)");

        var previousLimit = POLICY.detailEventLimit(DETAIL_EXPIRY.minusMillis(1));
        assertEquals(0, phase(() -> cleanup.expireRawCaptures("facility", previousLimit)));
        assertEquals(0, phase(() -> cleanup.expireOrphanObservations("facility", previousLimit)));
        drain(() -> cleanup.expireRawCaptures("facility", limit), 5);
        drain(() -> cleanup.expireOrphanObservations("facility", limit), 5);
        for (var table : List.of("rhv_capture", "rhv_capture_assessment_audit")) {
            assertEquals(List.of("early-receipt", "new-capture"),
                    jdbc.queryForList("SELECT capture_id FROM " + table + " ORDER BY capture_id", String.class), table);
        }
        for (var table : List.of("rhv_observation", "rhv_observation_state", "rhv_observation_key",
                "rhv_observation_assessment_audit")) {
            assertEquals(List.of("current", "current-orphan"),
                    jdbc.queryForList("SELECT observation_id FROM " + table + " ORDER BY observation_id", String.class), table);
        }
        assertEquals(0, count("rhv_observation_alias"));
        assertEquals(1, count("rhv_device_registration"));
    }

    private static void renewal(String connection, Instant renewedAt) {
        renewal(connection, "removed-device", renewedAt);
    }

    private static void renewal(String connection, String device, Instant renewedAt) {
        long renewedAtMs = renewedAt.toEpochMilli();
        jdbc.update("""
                INSERT INTO rhv_device_connection_version
                    (connection_id,revision,device_id,auth_session_key,auth_version,connected_at,expires_at,
                     is_current,closed_at_ms,renewed_at_ms)
                VALUES (?,1,?,?,1,FROM_UNIXTIME(? / 1000),FROM_UNIXTIME(? / 1000),FALSE,?,?)
                """, connection, device, HASH, renewedAtMs - 1_000, renewedAtMs + 1_000, renewedAtMs, renewedAtMs);
    }

    private static void report(String id, String date) {
        jdbc.update("INSERT INTO rhv_report_day(facility_id,service_date,latest_revision) VALUES ('facility',?,1)", date);
        jdbc.update("""
                INSERT INTO rhv_report_bundle(facility_id,service_date,revision,facility_report_id,policy_hash,
                    semantic_hash,data_cutoff_ms,published_at_ms,record_json) VALUES ('facility',?,1,?,?,?,1,1,'{}')
                """, date, id, HASH, HASH);
        jdbc.update("""
                INSERT INTO rhv_report_student(report_id,revision,facility_id,service_date,facility_revision,student_id,
                    record_json,summary_hash) VALUES (?,1,'facility',?,1,'student','{}',?)
                """, id, date, HASH);
        jdbc.update("INSERT INTO rhv_report_student_detail VALUES (?,1,'{}')", id);
        jdbc.update("INSERT INTO rhv_report_confirmation VALUES (?,1,'account',?,1)", id, id + "-confirmation");
        jdbc.update("INSERT INTO rhv_report_slot VALUES ('facility',?,'first_22',1,'{}')", date);
        jdbc.update("INSERT INTO rhv_report_evidence_selection VALUES (?,'facility',?,1,'{}')", id, date);
        jdbc.update("""
                INSERT INTO rhv_report_evidence_intent(intent_id,facility_id,service_date,facility_revision,report_id,
                    report_revision,student_id,device_id,capture_id,evidence_id,content_hash,record_json)
                VALUES (?,'facility',?,1,?,1,'student','device','capture','evidence',?,'{}')
                """, id, date, id, HASH);
        jdbc.update("""
                INSERT INTO rhv_report_publication_job(job_id,facility_id,service_date,slot,candidate_revision,
                    snapshot_json,status) VALUES (?,'facility',?,'first_22',1,'{}','completed')
                """, id, date);
        jdbc.update("""
                INSERT INTO rhv_report_publication_member(job_id,student_id,roster_json,report_id,report_revision,
                    member_state,stored_report_id,stored_revision,payload_hash,semantic_hash,index_hash)
                VALUES (?,'student','{}',?,1,'staged',?,1,?,?,?)
                """, id, id, id, HASH, HASH, HASH);
    }

    private static void interval(String id, String date) {
        jdbc.update("INSERT IGNORE INTO rhv_study_sync_control(facility_id,student_id,service_date) VALUES ('facility','','')");
        jdbc.update("""
                INSERT INTO rhv_study_sync_control VALUES ('facility','student',?,1,1,1,1)
                """, date);
        jdbc.update("""
                INSERT INTO rhv_study_interval_root(interval_id,account_id,facility_id,student_id,device_id,session_id,
                    capture_stream_id,plan_id,service_date,window_start_ms,window_end_ms,identity_hash,latest_revision)
                VALUES (?,'account','facility','student','device','session','stream','plan',?,1,2,?,1)
                """, id, date, HASH);
        jdbc.update("""
                INSERT INTO rhv_study_interval_revision(interval_id,interval_revision,batch_id,account_id,facility_id,
                    student_id,device_id,capture_stream_id,service_date,window_start_ms,window_end_ms,received_at_ms,
                    content_hash,server_policy_hash,model_registry_version,canonical_bytes,packed_payload)
                VALUES (?,1,?,'account','facility','student','device','stream',?,1,2,3,?,?,'fixture',1,X'00')
                """, id, id, date, HASH, HASH);
        jdbc.update("""
                INSERT INTO rhv_study_recent
                    (snapshot_id,account_id,facility_id,student_id,device_id,service_date,content_hash,received_at_ms,
                     as_of_ms,window_start_ms,window_end_ms,canonical_bytes,packed_payload)
                VALUES (?,'account','facility','student','device',?,?,3,2,1,2,1,X'00')
                """, id, date, HASH);
    }

    private static void capture(String id, String at, long received) {
        jdbc.update("""
                INSERT INTO rhv_capture(capture_id,account_id,facility_id,student_id,device_id,received_at_ms,
                    commit_revision,record_json)
                VALUES (?,'account','facility','student','device',?,1,JSON_OBJECT('submission',JSON_OBJECT('capturedAt',?)))
                """, id, received, at);
        jdbc.update("""
                INSERT INTO rhv_capture_assessment_audit(capture_id,account_id,facility_id,student_id,device_id,
                    assessed_at_ms,assessment_policy_version,record_json)
                VALUES (?,'account','facility','student','device',1,'fixture','{}')
                """, id);
    }

    private static void observation(String id, String capture, String at, long received) {
        jdbc.update("INSERT INTO rhv_observation_key VALUES (?,?,'canonical')", id, capture);
        jdbc.update("""
                INSERT INTO rhv_observation(observation_id,capture_id,analysis_revision,account_id,facility_id,student_id,
                    device_id,received_at_ms,commit_revision,record_json,latest_state_revision,latest_state_order,state_count)
                VALUES (?, ?, 1, 'account','facility','student','device',?,1,
                    JSON_OBJECT('revision',JSON_OBJECT('submission',JSON_OBJECT('analyzedAt',?))),1,1,1)
                """, id, capture, received, at);
        jdbc.update("INSERT INTO rhv_observation_state VALUES (?,1,1,1,'pending_capture',NULL)", id);
        jdbc.update("""
                INSERT INTO rhv_observation_assessment_audit(observation_id,account_id,facility_id,student_id,device_id,
                    assessed_at_ms,assessment_policy_version,model_registry_version,record_json)
                VALUES (?,'account','facility','student','device',1,'fixture','fixture','{}')
                """, id);
    }

    private static long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private static int phase(IntSupplier operation) {
        return tx.execute(status -> operation.getAsInt());
    }

    private static void drain(IntSupplier batch, int rowLimit) {
        for (int poll = 0; poll < 20; poll++) {
            int deleted = phase(batch);
            if (deleted == 0) return;
            assertTrue(deleted > 0 && deleted <= rowLimit);
        }
        throw new AssertionError("retention did not finish within the expected number of batches");
    }
}
