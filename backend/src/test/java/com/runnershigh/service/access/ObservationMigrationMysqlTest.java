package com.runnershigh.service.access;

import com.runnershigh.service.study.MysqlStudyRepository;
import com.runnershigh.service.study.StudyTransition;
import com.runnershigh.service.study.StudyWire;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;

/** Prepared V6 -> V7 regression. Execution requires actual MySQL and is reported separately. */
@Testcontainers
class ObservationMigrationMysqlTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("observation_upgrade").withUsername("test").withPassword("test-only")
            .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");
    static final String NOW = "2026-11-03T03:00:00.000Z";

    @Test void upgradePreservesAllExistingRowsIncludingCommandOwnedSessionHistory() {
        var data = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(data).target("6").load().migrate();
        var jdbc = new JdbcTemplate(data);
        jdbc.update("INSERT INTO rhv_account VALUES ('account','student.login','fixture-only','active',1,?)", Timestamp.from(Instant.parse(NOW)));
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Upgrade fixture','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student fixture','active')");
        jdbc.update("INSERT INTO rhv_membership VALUES ('membership','account','facility','student','student',?,NULL)", Timestamp.from(Instant.parse(NOW)));
        jdbc.update("INSERT INTO SPRING_SESSION VALUES ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000002',1,2,1800,9999999999999,'account')");
        jdbc.update("INSERT INTO SPRING_SESSION_ATTRIBUTES VALUES ('00000000-0000-0000-0000-000000000001','fixture',?)", new byte[]{0,1,127,-128,-1});
        jdbc.update("INSERT INTO rhv_roster_snapshot VALUES ('snapshot','account','facility','directory-v1','scope',CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3),TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP(3)),1,1)");
        jdbc.update("INSERT INTO rhv_roster_snapshot_row VALUES ('snapshot',0,'student',JSON_OBJECT('studentId','student','facilityId','facility','displayName','Student fixture','status','active','teacherAccountIds',JSON_ARRAY()))");
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES ('enrollment',?, ?,?,NULL)", "a".repeat(64), Timestamp.from(Instant.parse(NOW)), Timestamp.from(Instant.parse(NOW).plusSeconds(3600)));
        jdbc.update("INSERT INTO rhv_device_registration VALUES ('device','enrollment','account','facility','student','register',1,?,?,NULL)", Timestamp.from(Instant.parse(NOW)), Timestamp.from(Instant.parse(NOW).plusSeconds(3600)));
        jdbc.update("INSERT INTO rhv_device_connection VALUES ('connection','device',SHA2('00000000-0000-0000-0000-000000000002',256),1,5,?,?,NULL)", Timestamp.from(Instant.parse(NOW)), Timestamp.from(Instant.parse(NOW).plusSeconds(600)));
        jdbc.update("INSERT INTO rhv_device_receipt VALUES ('account','request','connect','device',SHA2('00000000-0000-0000-0000-000000000002',256),?,?,?)", "b".repeat(64), Timestamp.from(Instant.parse(NOW)), Timestamp.from(Instant.parse(NOW).plusSeconds(3600)));
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(data));
        var repository = new MysqlStudyRepository(jdbc);
        transactions.execute(status -> {
            jdbc.queryForObject("SELECT revision FROM rhv_directory_version WHERE singleton=1 FOR UPDATE", Long.class);
            var command = StudyWire.command(StudyWire.map("schemaVersion",1L,"facilityId","facility","studentId","student","deviceId","device","clientInstanceId","tab","commandId","command","kind","start","expectedRevision",0L,"sessionId",null));
            var result = StudyTransition.decide(StudyWire.initial(command),command,NOW,null,"account","session","event");
            assertTrue(result.applied());
            repository.append(result.state(),result.event(),StudyWire.stored(StudyWire.map("accountId","account","command",command,"receipt",result.receipt())));
            return null;
        });
        var tables = jdbc.queryForList("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME", String.class);
        var before = snapshot(jdbc, tables);
        var upgrade = Flyway.configure().dataSource(data).target("7").load();
        assertEquals(1, upgrade.migrate().migrationsExecuted);
        assertEquals(before, snapshot(jdbc, tables));
        assertEquals(0L, jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1", Long.class));
        for (String table : List.of("rhv_capture", "rhv_observation_key", "rhv_observation", "rhv_observation_alias", "rhv_observation_state", "rhv_intake_event_commit"))
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class), table);
        transactions.execute(status -> { repository.assertHistory(StudyWire.map("facilityId","facility","studentId","student")); return null; });
        assertEquals(0, upgrade.migrate().migrationsExecuted);
        assertEquals(before, snapshot(jdbc, tables));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_command", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_session_event_revision WHERE event_revision=1", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_session_event_revision WHERE event_revision<>1", Integer.class));
    }

    private Map<String,List<Map<String,Object>>> snapshot(JdbcTemplate jdbc, List<String> tables) {
        var result = new LinkedHashMap<String,List<Map<String,Object>>>();
        for (String table : tables) {
            if (!table.matches("[a-zA-Z0-9_]+")) throw new IllegalStateException("Unexpected table name");
            var rows = jdbc.queryForList("SELECT * FROM `" + table + "` ORDER BY 1");
            rows.forEach(row -> row.replaceAll((key,value) -> value instanceof byte[] bytes ? HexFormat.of().formatHex(bytes) : value));
            result.put(table,rows);
        }
        return result;
    }
}
