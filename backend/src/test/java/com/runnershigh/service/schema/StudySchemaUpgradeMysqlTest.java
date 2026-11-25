package com.runnershigh.service.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers
class StudySchemaUpgradeMysqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin")
            .withDatabaseName("study_schema_upgrade")
            .withUsername("test")
            .withPassword("test-only");

    @Test
    void upgradesExistingRowsAndRemovesExactlyTheThreeSourceTables() {
        var ds = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).target("26").load().migrate();
        seedVersion26(jdbc);
        assertEquals(84, tableCount(jdbc));
        var studentIdentity = jdbc.queryForList("SELECT * FROM rhv_student ORDER BY student_id");

        var flyway = Flyway.configure().dataSource(ds).target("29").load();
        assertEquals(3, flyway.migrate().migrationsExecuted);
        assertEquals(0, flyway.migrate().migrationsExecuted);
        assertEquals(81, tableCount(jdbc));
        assertEquals(studentIdentity, jdbc.queryForList("SELECT * FROM rhv_student ORDER BY student_id"));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.TABLES
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN
                ('rhv_nav_focus_archive', 'rhv_roster_snapshot_row', 'rhv_supervision_classroom_student')
                """, Integer.class));
        assertFocusMigrated(jdbc);
        assertRosterMigrated(jdbc);
        assertClassroomMigrated(jdbc);
    }

    private static int tableCount(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.TABLES
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'
                """, Integer.class);
    }

    private static void seedVersion26(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO rhv_facility VALUES ('academy','Academy','active'),('other','Other','active')");
        jdbc.update("INSERT INTO rhv_account VALUES ('admin','fixture-admin','fixture','active',1,NOW(3))");
        jdbc.update("""
                INSERT INTO rhv_student VALUES
                ('student','academy','Student','active'),
                ('unassigned','academy','Unassigned','active'),
                ('external','other','External','active')
                """);
        jdbc.update("""
                INSERT INTO rhv_nav_focus_day VALUES
                ('academy','student','2026-10-01',90,2,20000,'2026-10-02 05:00:00'),
                ('academy','student','2026-10-02',0,0,20000,'2026-10-03 05:00:00'),
                ('academy','student','2026-10-03',0,0,20000,'2026-10-04 05:00:00')
                """);
        jdbc.update("""
                INSERT INTO rhv_nav_focus_archive VALUES
                ('academy','student','2026-10-01',4,3,2,1,0,90,180,'2026-10-01 12:00:00'),
                ('academy','student','2026-10-02',0,0,0,0,0,0,0,NULL)
                """);
        jdbc.update("""
                INSERT INTO rhv_roster_snapshot VALUES
                ('regular','admin','academy','directory-v1','scope-key',NOW(3),NOW(3),NOW(3) + INTERVAL 1 HOUR,1,2),
                ('empty','admin','academy','directory-v1','scope-key',NOW(3),NOW(3),NOW(3) + INTERVAL 1 HOUR,1,0)
                """);
        jdbc.update("""
                INSERT INTO rhv_roster_snapshot_row VALUES
                ('regular',1,'unassigned',JSON_OBJECT('studentId','unassigned')),
                ('regular',0,'student',JSON_OBJECT('studentId','student'))
                """);
        jdbc.update("""
                INSERT INTO rhv_supervision_classroom VALUES
                ('room','academy','Room','active',NOW(3),NOW(3)),
                ('foreign-room','other','Foreign room','active',NOW(3),NOW(3))
                """);
        jdbc.update("""
                INSERT INTO rhv_supervision_classroom_student
                VALUES ('academy','student','room','2026-10-02 10:15:00.123')
                """);
    }

    private static void assertFocusMigrated(JdbcTemplate jdbc) {
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_nav_focus_day WHERE student_id='student' AND study_date='2026-10-01'
                AND archived=TRUE AND focused_frames=4 AND lying_frames=3 AND phone_frames=2 AND absence_frames=1
                AND undetermined_frames=0 AND focused_seconds=90 AND camera_net_seconds=180
                AND longest_streak_seconds=90 AND absence_count=2 AND source_as_of='2026-10-01 12:00:00'
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_nav_focus_day
                WHERE student_id='student' AND study_date='2026-10-02' AND archived=TRUE AND source_as_of IS NULL
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_nav_focus_day
                WHERE student_id='student' AND study_date='2026-10-03' AND archived=FALSE
                """, Integer.class));
    }

    private static void assertRosterMigrated(JdbcTemplate jdbc) {
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_roster_snapshot", Integer.class));
        assertEquals("student", jdbc.queryForObject("""
                SELECT snapshot_rows->>'$."0".studentId' FROM rhv_roster_snapshot WHERE snapshot_id='regular'
                """, String.class));
        assertEquals("unassigned", jdbc.queryForObject("""
                SELECT snapshot_rows->>'$."1".payload.studentId' FROM rhv_roster_snapshot WHERE snapshot_id='regular'
                """, String.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT JSON_LENGTH(snapshot_rows) FROM rhv_roster_snapshot WHERE snapshot_id='empty'
                """, Integer.class));
    }

    private static void assertClassroomMigrated(JdbcTemplate jdbc) {
        assertEquals("room", jdbc.queryForObject(
                "SELECT supervision_classroom_id FROM rhv_student WHERE student_id='student'", String.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_student WHERE student_id='student' AND supervision_assigned_at='2026-10-02 10:15:00.123'
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_student WHERE student_id='unassigned' AND supervision_classroom_id IS NULL AND supervision_assigned_at IS NULL
                """, Integer.class));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE rhv_student SET supervision_classroom_id='foreign-room' WHERE student_id='student'"));
        var incomplete = assertThrows(UncategorizedSQLException.class, () -> jdbc.update(
                "UPDATE rhv_student SET supervision_assigned_at=NULL WHERE student_id='student'"));
        assertEquals(3819, incomplete.getSQLException().getErrorCode());
        assertTrue(jdbc.queryForObject(
                "SELECT status='active' FROM rhv_student WHERE student_id='student'", Boolean.class));
        assertEquals(1, jdbc.update("INSERT INTO rhv_student VALUES ('new','academy','New','active')"));
    }
}
