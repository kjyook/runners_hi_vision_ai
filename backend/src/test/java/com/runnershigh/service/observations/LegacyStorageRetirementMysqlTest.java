package com.runnershigh.service.observations;

import static com.runnershigh.service.observations.ObservationValues.map;
import static com.runnershigh.service.observations.ObservationValues.encode;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers
class LegacyStorageRetirementMysqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("legacy_storage_retirement")
            .withUsername("test").withPassword("fixture-only");

    @Test
    void blocksActiveLegacyRecordsAndRetainsDrainedSessionHistory() {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(source).target("44").load().migrate();
        var jdbc = new JdbcTemplate(source);
        var upgrade = Flyway.configure().dataSource(source).target("45").load();
        int tableCount = countTables(jdbc);
        jdbc.update("INSERT INTO rhv_account VALUES ('a','login','fixture','active',1,CURRENT_TIMESTAMP(3))");
        jdbc.update("INSERT INTO rhv_facility VALUES ('f','Facility','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('s','f','Student','active')");
        jdbc.update("""
                INSERT INTO rhv_device_enrollment VALUES ('enroll',REPEAT('a',64),'2026-01-01','2027-01-01',NULL)
                """);
        jdbc.update("""
                INSERT INTO rhv_device_registration VALUES ('d','enroll','a','f','s','register',1,'2026-01-01','2027-01-01',NULL)
                """);
        jdbc.update("""
                INSERT INTO rhv_capture
                    (capture_id,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json)
                VALUES ('capture','a','f','s','d',10,1,JSON_OBJECT())
                """);
        assertBlocked(upgrade,jdbc,tableCount,"v45_legacy_observation_records_must_be_drained");
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture",Integer.class));
        // Dispose only the isolated raw fixture and verify the independent photo preflight.
        jdbc.update("DELETE FROM rhv_capture");
        upgrade.repair();
        jdbc.update("""
                INSERT INTO rhv_evidence_asset VALUES
                    (REPEAT('1',64),'f','s','d','capture','photo',REPEAT('2',64),'asset',REPEAT('3',64),
                     'available',100,'{}','{}')
                """);
        assertBlocked(upgrade,jdbc,tableCount,"v45_legacy_photo_records_must_be_drained");
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_asset",Integer.class));

        jdbc.update("DELETE FROM rhv_evidence_asset");
        upgrade.repair();
        String at="2026-10-01T03:00:00.000Z";
        long atMs=java.time.Instant.parse(at).toEpochMilli();
        var legacy=ObservationWire.event(map("schemaVersion",1,"eventId","old-event","eventRevision",1,
                "sessionId","old-session","sequence",1,"facilityId","f","studentId","s","deviceId","d","kind","start",
                "occurredAt",at,"receivedAt",at,"timeTrust","unverified","clockSyncId",null,"clockUncertaintyMs",null,
                "reason",map("origin","unknown","code",null)));
        jdbc.update("INSERT INTO rhv_study_session (session_id,facility_id,student_id) VALUES ('old-session','f','s')");
        jdbc.update("""
                INSERT INTO rhv_study_event (event_id,event_revision,session_id,sequence,facility_id,student_id,device_id,
                    provenance,occurred_at_ms,received_at_ms,record_json)
                VALUES ('old-event',1,'old-session',1,'f','s','d','observation_intake',?,?,?)
                """,atMs,atMs,encode(legacy));
        jdbc.update("UPDATE rhv_intake_revision SET revision=1 WHERE singleton=1");
        jdbc.update("INSERT INTO rhv_intake_event_commit VALUES ('old-event',1,'old-session',1,'a')");
        assertEquals(1,upgrade.migrate().migrationsExecuted);
        assertEquals(tableCount-19,countTables(jdbc));
        assertEquals("a",jdbc.queryForObject("SELECT legacy_intake_account_id FROM rhv_study_event",String.class));
        assertEquals(1L,jdbc.queryForObject("SELECT legacy_intake_commit_revision FROM rhv_study_event",Long.class));
        var event=jdbc.queryForObject("SELECT record_json FROM rhv_study_event",String.class);
        assertEquals(legacy,ObservationWire.event(ObservationValues.json(event)));
    }

    private static void assertBlocked(Flyway upgrade,JdbcTemplate jdbc,int tableCount,String reason) {
        var failure = assertThrows(FlywayException.class,upgrade::migrate);
        assertTrue(failure.getMessage().contains(reason),failure.getMessage());
        assertEquals(tableCount,countTables(jdbc));
        assertEquals(0,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='rhv_study_event' AND column_name='legacy_intake_commit_revision'
                """,Integer.class));
    }

    private static int countTables(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_type='BASE TABLE'
                """,Integer.class);
    }
}
