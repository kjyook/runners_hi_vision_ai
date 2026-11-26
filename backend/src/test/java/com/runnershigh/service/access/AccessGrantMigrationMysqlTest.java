package com.runnershigh.service.access;

import java.sql.Timestamp;
import java.time.Instant;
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
class AccessGrantMigrationMysqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("access_grant_upgrade")
            .withUsername("test").withPassword("test-only");

    @Test
    void consolidatesScopesAndKeepsHistorySeparateFromTheLiveRevision() {
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).target("33").load().migrate();
        var assignedAt = Timestamp.from(Instant.parse("2026-11-01T10:00:00.123Z"));
        var validUntil = Timestamp.from(Instant.parse("2026-11-03T10:00:00.123Z"));
        jdbc.update("INSERT INTO rhv_account VALUES ('teacher','fixture.teacher','fixture','active',1,?)", assignedAt);
        jdbc.update("INSERT INTO rhv_facility VALUES ('academy','Academy','active'),('outside','Outside','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student','academy','Student','active')");
        jdbc.update("INSERT INTO rhv_supervision_classroom VALUES ('room','academy','Room','active',?,?)", assignedAt, assignedAt);
        jdbc.update("INSERT INTO rhv_membership VALUES ('same-id','teacher','academy','teacher',NULL,?,?)", assignedAt, validUntil);
        jdbc.update("INSERT INTO rhv_teacher_assignment VALUES ('same-id','teacher','academy','student',?,?)", assignedAt, validUntil);
        jdbc.update("INSERT INTO rhv_supervision_classroom_teacher VALUES ('room','academy','teacher',?)", assignedAt);
        jdbc.update("UPDATE rhv_directory_version SET revision=7 WHERE singleton=1");
        jdbc.update("""
                INSERT INTO rhv_report_roster_history VALUES
                (7,100,NULL,NULL,REPEAT('a',64),REPEAT('b',64),JSON_OBJECT('fixture',TRUE))
                """);

        var migration = Flyway.configure().dataSource(dataSource).target("35").load();
        assertEquals(2, migration.migrate().migrationsExecuted);
        assertEquals(0, migration.migrate().migrationsExecuted);
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_access_grant", Integer.class));
        assertEquals("teacher", jdbc.queryForObject(
                "SELECT role FROM rhv_access_grant WHERE grant_kind='membership' AND membership_id='same-id'", String.class));
        assertEquals("student", jdbc.queryForObject(
                "SELECT student_id FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id='same-id'", String.class));
        assertEquals(validUntil, jdbc.queryForObject(
                "SELECT valid_until FROM rhv_access_grant WHERE grant_kind='student_assignment'", Timestamp.class));
        assertEquals(assignedAt, jdbc.queryForObject(
                "SELECT valid_from FROM rhv_access_grant WHERE grant_kind='classroom_assignment' AND classroom_id='room'", Timestamp.class));
        assertEquals(7L, jdbc.queryForObject(
                "SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0", Long.class));
        assertEquals("b".repeat(64), jdbc.queryForObject(
                "SELECT chain_hash FROM rhv_report_roster_history WHERE directory_revision=7", String.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN
                ('rhv_membership','rhv_teacher_assignment','rhv_supervision_classroom_teacher','rhv_directory_version')
                """, Integer.class));
        assertEquals("rhv_access_grant", jdbc.queryForObject("""
                SELECT referenced_table_name FROM information_schema.key_column_usage
                WHERE table_schema=DATABASE() AND table_name='rhv_capture_stream_binding'
                  AND column_name='membership_id' AND referenced_column_name='membership_id'
                """, String.class));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO rhv_access_grant (grant_kind,classroom_id,facility_id,account_id,valid_from)
                VALUES ('classroom_assignment','room','outside','teacher',?)
                """, assignedAt));
    }
}
