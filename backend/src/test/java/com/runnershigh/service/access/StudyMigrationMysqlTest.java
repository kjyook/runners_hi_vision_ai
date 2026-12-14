package com.runnershigh.service.access;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class StudyMigrationMysqlTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("study_upgrade").withUsername("test").withPassword("test-only");
    @Test void upgradePreservesExistingIdentityAndSessionAndCanRunAgain() {
        var ds = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(ds).target("5").load().migrate();
        var jdbc = new JdbcTemplate(ds);
        jdbc.update("INSERT INTO rhv_account VALUES ('account-a','student.a','fixture-only','active',1,CURRENT_TIMESTAMP(3))");
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility-a','Study fixture','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility-a','Student fixture','active')");
        jdbc.update("INSERT INTO rhv_membership VALUES ('membership-a','account-a','facility-a','student','student-a',CURRENT_TIMESTAMP(3),NULL)");
        jdbc.update("INSERT INTO rhv_membership VALUES ('membership-teacher','account-a','facility-a','teacher',NULL,CURRENT_TIMESTAMP(3),NULL)");
        jdbc.update("INSERT INTO rhv_teacher_assignment VALUES ('assignment-a','account-a','facility-a','student-a',CURRENT_TIMESTAMP(3),NULL)");
        jdbc.update("INSERT INTO SPRING_SESSION VALUES ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000002',1,2,1800,9999999999999,'account-a')");
        jdbc.update("INSERT INTO SPRING_SESSION_ATTRIBUTES VALUES ('00000000-0000-0000-0000-000000000001','fixture',?)", new byte[]{0,1,127,-128,-1});
        jdbc.update("INSERT INTO rhv_roster_snapshot VALUES ('snapshot-a','account-a','facility-a','directory-v1','scope-a',CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3),TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP(3)),1,1)");
        jdbc.update("INSERT INTO rhv_roster_snapshot_row VALUES ('snapshot-a',0,'student-a',JSON_OBJECT('studentId','student-a','facilityId','facility-a','displayName','Student fixture','status','active','teacherAccountIds',JSON_ARRAY('account-a')))");
        // Fictional registration history: no real enrollment credential is used.
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES ('enrollment-a',?,'2026-11-03 03:00:00.000','2026-11-10 03:00:00.000',NULL)", "a".repeat(64));
        jdbc.update("INSERT INTO rhv_device_registration VALUES ('device-a','enrollment-a','account-a','facility-a','student-a','register-a',3,'2026-11-03 03:00:00.000','2026-11-10 03:00:00.000',NULL)");
        jdbc.update("INSERT INTO rhv_device_connection VALUES ('connection-a','device-a',SHA2('00000000-0000-0000-0000-000000000002',256),1,5,'2026-11-03 03:00:00.000','2026-11-03 03:10:00.000',NULL)");
        jdbc.update("INSERT INTO rhv_device_receipt VALUES ('account-a','request-a','connect','device-a',SHA2('00000000-0000-0000-0000-000000000002',256),?,'2026-11-03 03:00:00.000','2026-11-04 03:00:00.000')", "b".repeat(64));
        var before = snapshot(jdbc);
        var flyway = Flyway.configure().dataSource(ds).target("6").load();
        assertEquals(1, flyway.migrate().migrationsExecuted);
        assertEquals(before, snapshot(jdbc));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_roster_snapshot", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_roster_snapshot_row", Integer.class));
        for (String table : List.of("rhv_study_state", "rhv_session_event_identity", "rhv_session_event_revision", "rhv_study_command"))
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        assertEquals(0, flyway.migrate().migrationsExecuted);
        assertEquals(before, snapshot(jdbc));
        assertEquals(128, jdbc.queryForObject("SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='SPRING_SESSION' AND COLUMN_NAME='PRINCIPAL_NAME'", Integer.class));
    }
    private Map<String, List<Map<String, Object>>> snapshot(JdbcTemplate jdbc) {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        for (String table : List.of("rhv_directory_version", "rhv_account", "rhv_facility", "rhv_student", "rhv_membership", "rhv_teacher_assignment", "SPRING_SESSION", "SPRING_SESSION_ATTRIBUTES", "rhv_roster_snapshot", "rhv_roster_snapshot_row", "rhv_device_enrollment", "rhv_device_registration", "rhv_device_connection", "rhv_device_receipt")) {
            var rows = jdbc.queryForList("SELECT * FROM " + table + " ORDER BY 1");
            rows.forEach(row -> row.replaceAll((key, value) -> value instanceof byte[] bytes ? HexFormat.of().formatHex(bytes) : value));
            result.put(table, rows);
        }
        return result;
    }
}
