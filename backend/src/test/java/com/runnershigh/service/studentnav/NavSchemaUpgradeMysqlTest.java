package com.runnershigh.service.studentnav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers
class NavSchemaUpgradeMysqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("nav_schema_upgrade")
            .withUsername("test").withPassword("test-only");

    @Test
    void preservesV29DayPlansPreferencesGuidanceAndHours() {
        var data = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(data).target("29").load().migrate();
        var jdbc = new JdbcTemplate(data);
        jdbc.update("INSERT INTO rhv_facility VALUES ('f','Facility','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('s','f','Student','active')");
        jdbc.update("""
                INSERT INTO rhv_nav_daily_reflection VALUES
                    ('f','s','2026-10-01',4,'kept','2026-10-01 09:00:00.123'),
                    ('f','s','2026-10-02',NULL,NULL,'2026-10-02 09:00:00.123')
                """);
        jdbc.update("""
                INSERT INTO rhv_nav_routine VALUES
                    ('routine-1','f','s','2026-10-01','EDITED','v1','2026-10-01 09:05:00','2026-10-01 09:06:00'),
                    ('routine-3','f','s','2026-10-03','RULE','v1','2026-10-03 09:05:00','2026-10-03 09:06:00')
                """);
        jdbc.update("""
                INSERT INTO rhv_nav_routine_block VALUES
                    ('late','routine-1',NULL,NULL,'2026-10-01 11:00:00.123','2026-10-01 12:00:00','REVIEW','check','DONE'),
                    ('early','routine-1',NULL,NULL,'2026-10-01 10:00:00.123','2026-10-01 11:00:00','STUDY','read','PLANNED')
                """);
        jdbc.update("INSERT INTO rhv_nav_availability VALUES ('avail-1','f','s',4,'09:00:01','12:00:00')");
        jdbc.update("""
                INSERT INTO rhv_nav_subject_self_report VALUES
                    ('f','s','INFO','cat-1',5,NULL,NULL,TRUE,'2026-10-01 09:08:00.123')
                """);
        jdbc.update("""
                INSERT INTO rhv_nav_career_choice VALUES
                    ('f','s',2,'second','cat-1','2026-10-01 09:08:00.123'),
                    ('f','s',1,'first','cat-1','2026-10-01 09:08:00.123')
                """);
        jdbc.update("""
                INSERT INTO rhv_nav_assessment_result VALUES
                    ('same-id','f','s','v1',JSON_OBJECT('q','a'),JSON_ARRAY(),'2026-10-01 09:09:00.123')
                """);
        jdbc.update("""
                INSERT INTO rhv_nav_subject_recommendation VALUES
                    ('same-id','f','s','2026-10-01 09:10:00.123','v2','cat-1',JSON_OBJECT(),
                     JSON_OBJECT('grade',2),JSON_OBJECT('status','ok'))
                """);
        // Older caches could have hourly rows even when the daily row was absent.
        jdbc.update("""
                INSERT INTO rhv_nav_focus_hourly VALUES
                    ('f','s','2026-10-01',9,45,0,0,0,0,880,880,900,900,900,'2026-10-04 03:00:00.123')
                """);

        Flyway.configure().dataSource(data).target("33").load().migrate();
        var nav = new NavRepository(jdbc);
        var guidance = new GuidanceRepository(jdbc);
        var day = LocalDate.parse("2026-10-01");
        assertEquals("kept", nav.reflection("f", "s", day).orElseThrow()[1]);
        assertNull(nav.reflection("f", "s", day.plusDays(1)).orElseThrow()[1]);
        assertFalse(nav.reflection("f", "s", day.plusDays(2)).isPresent());
        var routine = nav.routine("f", "s", day).orElseThrow();
        assertEquals("routine-1", routine.id());
        assertEquals("EDITED", routine.generatedBy());
        assertEquals(List.of("early", "late"), routine.blocks().stream().map(NavRepository.RoutineBlock::id).toList());
        assertEquals(123L, routine.blocks().getFirst().startMs() % 1000);
        assertEquals("DONE", routine.blocks().getLast().status());
        assertEquals(List.of(), nav.routine("f", "s", day.plusDays(2)).orElseThrow().blocks());
        assertEquals(LocalTime.of(9, 0, 1), nav.availabilities("f", "s").getFirst()[1]);
        assertEquals("avail-1", jdbc.queryForObject("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(availability,'$[0].id'))
                FROM rhv_nav_preferences WHERE facility_id='f' AND student_id='s'
                """, String.class));
        assertEquals(List.of("first", "second"), guidance.careers("f", "s"));
        var selfReport = guidance.selfReports("f", "s").getFirst();
        assertEquals(new GuidanceRules.SelfReport("INFO", 5, null, null, true), selfReport);
        assertEquals("a", guidance.result("f", "s", "same-id").orElseThrow().answers().get("q"));
        assertEquals("ok", guidance.recommendation("f", "s", "same-id").orElseThrow().result().get("status"));
        assertFalse(nav.cachedDay("f", "s", day).orElseThrow().archived());
        assertEquals(45L, nav.legacyTotals("f", "s", day).counts().focused());
        assertEquals(123L, nav.cachedHours("f", "s", day).get(9)[10] % 1000);
        assertEquals(75, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_type='BASE TABLE'
                """, Integer.class));
    }
}
