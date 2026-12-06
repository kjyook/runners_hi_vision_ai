package com.runnershigh.service.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers
class StudyDatabaseConsolidationMysqlTest {
    private static final String MYSQL_IMAGE =
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902";
    private static final String HASH = "f".repeat(64);
    private static final Set<String> TABLES = Set.of(
            "flyway_schema_history", "SPRING_SESSION", "SPRING_SESSION_ATTRIBUTES",
            "rhv_account", "rhv_facility", "rhv_student", "rhv_access_grant", "rhv_roster_snapshot",
            "rhv_device_enrollment", "rhv_device_registration", "rhv_device_receipt",
            "rhv_device_connection_version", "rhv_study_session", "rhv_study_event",
            "rhv_capture_stream_binding", "rhv_capture_clock_exchange", "rhv_capture_plan_policy_request",
            "rhv_capture_plan_event",
            "rhv_study_sync_control", "rhv_study_recent", "rhv_study_interval",
            "rhv_report_publication", "rhv_report_student_data", "rhv_report_confirmation", "rhv_report_roster_history",
            "rhv_supervision_classroom", "rhv_supervision_live_state", "rhv_supervision_status_sample",
            "rhv_supervision_alert",
            "rhv_nav_subject", "rhv_nav_study_plan", "rhv_nav_progress_event", "rhv_nav_day_plan",
            "rhv_nav_preferences", "rhv_nav_guidance_history", "rhv_nav_focus_day", "rhv_nav_break_suggestion");

    @Container static final MySQLContainer FRESH = mysql("study_fresh");
    @Container static final MySQLContainer UPGRADE = mysql("study_existing");

    private static MySQLContainer mysql(String name) {
        return new MySQLContainer(MYSQL_IMAGE).withCommand("--skip-log-bin")
                .withDatabaseName(name).withUsername("test").withPassword("fixture-only");
    }

    private static DriverManagerDataSource source(MySQLContainer mysql) {
        return new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
    }

    @Test
    void retainsThe37ConsolidatedTablesAndAddsOnlyTheFacilityRetentionQueue() {
        var data = source(FRESH);
        Flyway.configure().dataSource(data).target("49").load().migrate();
        var jdbc = new JdbcTemplate(data);
        assertEquals(37, TABLES.size());
        assertEquals(new TreeSet<>(TABLES), new TreeSet<>(baseTables(jdbc)));
        Flyway.configure().dataSource(data).load().migrate();
        assertTables(jdbc);
    }

    @Test
    void upgradesVersion29AndKeepsExistingReportConfirmationAndIntervalReceipt() {
        var data = source(UPGRADE);
        var jdbc = new JdbcTemplate(data);
        Flyway.configure().dataSource(data).target("29").load().migrate();
        assertEquals(81, baseTables(jdbc).size());
        seedVersion29(jdbc);

        Flyway latest = Flyway.configure().dataSource(data).load();
        jdbc.update("""
                INSERT INTO rhv_evidence_asset VALUES
                    (REPEAT('1',64),'facility','student','device','capture','photo',REPEAT('2',64),'asset',REPEAT('3',64),
                     'available',100,'{}','{}')
                """);
        List<String> beforeCutover = baseTables(jdbc);
        var blocked = assertThrows(FlywayException.class, latest::migrate);
        assertTrue(blocked.getMessage().contains("v30_legacy_photo_records_must_be_drained"), blocked.getMessage());
        assertEquals(beforeCutover, baseTables(jdbc));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_asset",Long.class));

        jdbc.update("DELETE FROM rhv_evidence_asset WHERE asset_id='asset'");
        // Isolated fixture: only V30's guard ran; there is no persistent DDL to unwind.
        latest.repair();
        latest.migrate();
        assertTables(jdbc);
        assertEquals(0, latest.migrate().migrationsExecuted);

        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_report_student s
                JOIN rhv_report_student_detail d ON d.report_id=s.report_id AND d.revision=s.revision
                JOIN rhv_report_confirmation c ON c.report_id=s.report_id AND c.report_revision=s.revision
                WHERE s.report_id='report' AND s.revision=1 AND c.confirmed_by_account_id='teacher'
                    AND JSON_EXTRACT(s.record_json,'$.fixture')=1 AND JSON_EXTRACT(d.detail_json,'$.fixture')=2
                """, Long.class));
        assertEquals(75L, jdbc.queryForObject("""
                SELECT row_id FROM rhv_study_interval_revision WHERE interval_id='interval' AND interval_revision=1
                """, Long.class));
        assertEquals(1L, jdbc.queryForObject("""
                SELECT interval_count FROM rhv_study_sync_control
                WHERE facility_id='facility' AND student_id='student' AND service_date='2026-11-25'
                """, Long.class));
        assertEquals(20L, jdbc.queryForObject("""
                SELECT as_of_ms FROM rhv_study_recent WHERE snapshot_id='recent' AND current_payload=1
                """, Long.class));
    }

    private static void assertTables(JdbcTemplate jdbc) {
        var expected = new TreeSet<>(TABLES);
        expected.add("rhv_study_retention_work");
        assertEquals(expected, new TreeSet<>(baseTables(jdbc)));
    }

    private static List<String> baseTables(JdbcTemplate jdbc) {
        return jdbc.queryForList("""
                SELECT TABLE_NAME FROM information_schema.TABLES
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME
                """, String.class);
    }

    private static void seedVersion29(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Facility','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student','active')");
        jdbc.update("INSERT INTO rhv_account VALUES ('teacher','teacher-login','fixture','active',1,NOW(3))");
        jdbc.update("INSERT INTO rhv_report_day(facility_id,service_date,latest_revision) VALUES ('facility','2026-11-25',1)");
        jdbc.update("""
                INSERT INTO rhv_report_bundle
                    (facility_id,service_date,revision,facility_report_id,policy_hash,semantic_hash,
                     data_cutoff_ms,published_at_ms,record_json)
                VALUES ('facility','2026-11-25',1,'facility-report',?,?,1,2,'{}')
                """, HASH, HASH);
        jdbc.update("""
                INSERT INTO rhv_report_student (report_id,revision,facility_id,service_date,facility_revision,student_id,record_json)
                VALUES ('report',1,'facility','2026-11-25',1,'student','{"fixture":1}')
                """);
        jdbc.update("INSERT INTO rhv_report_student_detail VALUES ('report',1,'{\"fixture\":2}')");
        jdbc.update("""
                INSERT INTO rhv_report_confirmation VALUES
                    ('report',1,'teacher','00000000-0000-0000-0000-000000000001',2)
                """);
        jdbc.update("INSERT INTO rhv_study_interval_facility_gate VALUES ('facility')");
        jdbc.update("INSERT INTO rhv_study_interval_student_day VALUES ('facility','student','2026-11-25',1,1,1,1)");
        jdbc.update("""
                INSERT INTO rhv_study_interval_root
                    (interval_id,account_id,facility_id,student_id,device_id,session_id,capture_stream_id,plan_id,
                     service_date,window_start_ms,window_end_ms,identity_hash,latest_revision)
                VALUES ('interval','account','facility','student','device','session','stream','plan','2026-11-25',10,20,?,1)
                """, HASH);
        jdbc.update("""
                INSERT INTO rhv_study_interval_revision
                    (row_id,interval_id,interval_revision,batch_id,account_id,facility_id,student_id,device_id,capture_stream_id,
                     service_date,window_start_ms,window_end_ms,received_at_ms,content_hash,server_policy_hash,
                     model_registry_version,canonical_bytes,packed_payload)
                VALUES (75,'interval',1,'batch','account','facility','student','device','stream','2026-11-25',10,20,100,?,?,'fixture',1,X'00')
                """, HASH, HASH);
        jdbc.update("""
                INSERT INTO rhv_study_recent_receipt VALUES
                    ('recent','account','facility','student','device','2026-11-25',?,100)
                """, HASH);
        jdbc.update("""
                INSERT INTO rhv_study_recent_projection VALUES
                    ('facility','student','2026-11-25','recent',20,10,20,1,X'00',FALSE)
                """);
    }
}
