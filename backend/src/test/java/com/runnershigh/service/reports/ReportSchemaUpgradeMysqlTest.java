package com.runnershigh.service.reports;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class ReportSchemaUpgradeMysqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("report_schema_upgrade")
            .withUsername("test").withPassword("test-only");

    @Test
    void preservesBothPublicationsAndTeacherConfirmationAcrossConsolidation() {
        var ds = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).target("42").load().migrate();
        seedReports(jdbc);
        var old = reports(jdbc);

        var upgrade = Flyway.configure().dataSource(ds).target("44").load();
        assertEquals(2, upgrade.migrate().migrationsExecuted);
        assertEquals(0, upgrade.migrate().migrationsExecuted);
        assertEquals(old, reports(jdbc));
        assertEquals(56, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_type='BASE TABLE'
                """, Integer.class));
        assertEquals(7, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_publication", Integer.class));
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student_data", Integer.class));

        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                UPDATE rhv_report_slot SET facility_revision=3 WHERE slot='supplement_02'
                """));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                DELETE FROM rhv_report_student WHERE report_id='student-report' AND revision=1
                """));
        assertEquals(1, jdbc.update("""
                DELETE FROM rhv_report_student_detail WHERE report_id='student-report' AND revision=1
                """));
        assertEquals(old.get("rhv_report_confirmation"), reports(jdbc).get("rhv_report_confirmation"));
        assertEquals(old.get("rhv_report_student"), reports(jdbc).get("rhv_report_student"));
    }

    private static Map<String, List<Map<String, Object>>> reports(JdbcTemplate jdbc) {
        var result = new LinkedHashMap<String, List<Map<String, Object>>>();
        result.put("rhv_report_day", jdbc.queryForList("SELECT * FROM rhv_report_day ORDER BY facility_id,service_date"));
        result.put("rhv_report_bundle", jdbc.queryForList("SELECT * FROM rhv_report_bundle ORDER BY facility_id,service_date,revision"));
        result.put("rhv_report_slot", jdbc.queryForList("SELECT * FROM rhv_report_slot ORDER BY facility_id,service_date,slot"));
        result.put("rhv_report_publication_job", jdbc.queryForList("SELECT * FROM rhv_report_publication_job ORDER BY job_id"));
        result.put("rhv_report_student", jdbc.queryForList("SELECT * FROM rhv_report_student ORDER BY report_id,revision"));
        result.put("rhv_report_student_detail", jdbc.queryForList("SELECT * FROM rhv_report_student_detail ORDER BY report_id,revision"));
        result.put("rhv_report_publication_member", jdbc.queryForList("SELECT * FROM rhv_report_publication_member ORDER BY job_id,student_id"));
        result.put("rhv_report_confirmation", jdbc.queryForList("SELECT * FROM rhv_report_confirmation ORDER BY report_id,report_revision"));
        return result;
    }

    private static void seedReports(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO rhv_facility VALUES ('academy','Fixture','active')");
        jdbc.update("INSERT INTO rhv_account VALUES ('teacher','fixture.teacher','fixture','active',1,NOW(3))");
        jdbc.update("INSERT INTO rhv_student VALUES ('student','academy','Student','active')");
        jdbc.update("""
                INSERT INTO rhv_report_day (facility_id,service_date,latest_revision,writer_kind)
                VALUES ('academy','2026-11-25',2,'bounded-v1')
                """);
        List<String> slots = List.of("first_22", "supplement_02");
        for (int revision = 1; revision <= slots.size(); revision++) {
            String slot = slots.get(revision - 1);
            jdbc.update("""
                    INSERT INTO rhv_report_bundle
                        (facility_id,service_date,revision,facility_report_id,policy_hash,semantic_hash,
                         data_cutoff_ms,published_at_ms,record_json,storage_kind,publication_state,semantic_version,summary_hash)
                    VALUES ('academy','2026-11-25',?,'facility-report',REPEAT('a',64),REPEAT('b',64),
                            ?,?,JSON_OBJECT('slot',?),'bounded-manifest-v1','committed','fixture-v1',REPEAT('c',64))
                    """, revision, revision * 1000, revision * 1000 + 10, slot);
            jdbc.update("""
                    INSERT INTO rhv_report_slot (facility_id,service_date,slot,facility_revision,record_json)
                    VALUES ('academy','2026-11-25',?,?,JSON_OBJECT('slot',?))
                    """, slot, revision, slot);
            jdbc.update("""
                    INSERT INTO rhv_report_publication_job
                        (job_id,facility_id,service_date,slot,candidate_revision,snapshot_json,status,
                         roster_sealed,member_count,staged_count,semantic_hash,outcome,result_revision)
                    VALUES (?,'academy','2026-11-25',?,?,JSON_OBJECT('slot',?),'completed',
                            TRUE,1,1,REPEAT('b',64),'published',?)
                    """, "job-" + slot, slot, revision, slot, revision);
            jdbc.update("""
                    INSERT INTO rhv_report_student
                        (report_id,revision,facility_id,service_date,facility_revision,student_id,record_json,
                         payload_schema,source_kind,payload_hash,summary_hash,detail_hash)
                    VALUES ('student-report',?,'academy','2026-11-25',?,'student',JSON_OBJECT('slot',?),
                            'bounded-student-payload-v1','interval-v1',REPEAT('d',64),REPEAT('e',64),REPEAT('f',64))
                    """, revision, revision, slot);
            jdbc.update("""
                    INSERT INTO rhv_report_student_detail (report_id,revision,detail_json)
                    VALUES ('student-report',?,JSON_OBJECT('timeline',?))
                    """, revision, slot);
            jdbc.update("""
                    INSERT INTO rhv_report_publication_member
                        (job_id,student_id,roster_json,report_id,report_revision,member_state,stored_report_id,stored_revision,
                         source_kind,payload_hash,semantic_hash,index_hash)
                    VALUES (?,'student',JSON_OBJECT('name','Student'),'student-report',?,'staged','student-report',?,
                            'interval-v1',REPEAT('d',64),REPEAT('b',64),REPEAT('a',64))
                    """, "job-" + slot, revision, revision);
        }
        jdbc.update("""
                INSERT INTO rhv_report_confirmation
                    (report_id,report_revision,confirmed_by_account_id,confirmation_id,confirmed_at_ms)
                VALUES ('student-report',1,'teacher','00000000-0000-0000-0000-000000000001',2000)
                """);
    }
}
