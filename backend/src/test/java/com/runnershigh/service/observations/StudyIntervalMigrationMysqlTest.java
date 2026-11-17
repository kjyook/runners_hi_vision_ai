package com.runnershigh.service.observations;

import com.runnershigh.service.study.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real V17 -> V18 migration; existing raw JSON, revisions, session history and credentials are untouched. */
@Testcontainers
class StudyIntervalMigrationMysqlTest {
 @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("compact_upgrade").withUsername("test").withPassword("fixture-only").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
 static final String AT="2026-11-18T01:00:00.000Z";
 @Test void migrationBackfillsRawModeAndPreservesEveryPriorTableAndPayload(){
  var data=new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());Flyway.configure().dataSource(data).target("17").load().migrate();var jdbc=new JdbcTemplate(data);long now=Instant.parse(AT).toEpochMilli();
  jdbc.update("INSERT INTO rhv_account VALUES('account','fixture.login','fixture','active',1,?)",Timestamp.from(Instant.parse(AT)));jdbc.update("INSERT INTO rhv_facility VALUES('facility','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES('student','facility','Fixture','active')");jdbc.update("INSERT INTO rhv_membership VALUES('membership','account','facility','student','student',?,NULL)",Timestamp.from(Instant.parse(AT)));
  jdbc.update("INSERT INTO rhv_device_enrollment VALUES('enrollment',?,?,?,NULL)","a".repeat(64),Timestamp.from(Instant.parse(AT)),Timestamp.from(Instant.parse(AT).plusSeconds(3600)));jdbc.update("INSERT INTO rhv_device_registration VALUES('device','enrollment','account','facility','student','register',1,?,?,NULL)",Timestamp.from(Instant.parse(AT)),Timestamp.from(Instant.parse(AT).plusSeconds(3600)));
  var tx=new TransactionTemplate(new DataSourceTransactionManager(data));tx.executeWithoutResult(status->{jdbc.queryForObject("SELECT revision FROM rhv_directory_version WHERE singleton=1 FOR UPDATE",Long.class);var command=StudyWire.command(StudyWire.map("schemaVersion",1,"facilityId","facility","studentId","student","deviceId","device","clientInstanceId","tab","commandId","command","kind","start","expectedRevision",0,"sessionId",null));var decided=StudyTransition.decide(StudyWire.initial(command),command,AT,null,"account","session","event");assertTrue(decided.applied());new MysqlStudyRepository(jdbc).append(decided.state(),decided.event(),StudyWire.stored(StudyWire.map("accountId","account","command",command,"receipt",decided.receipt())));});
  // Immutable stream columns and payload are realistic historical records. Device liveness is not a migration concern.
  var request=map("schemaVersion",1,"requestId","request","facilityId","facility","studentId","student","deviceId","device","sessionId","session","sessionRevision",1,"clientInstanceId","tab");
  var binding=map("schemaVersion",1,"captureStreamId","stream","bindingRevision","binding-v1","facilityId","facility","studentId","student","deviceId","device","sessionId","session","sessionRevision",1,"clientInstanceId","tab","issuedAt",AT,"validUntil","2026-11-18T01:05:00.000Z");
  var record=CaptureStreamRecords.stored(map("binding",binding,"accountId","account","request",request,"directoryVersion","directory-v1","membershipId","membership","membershipValidFrom",AT,"membershipValidUntil",null,"registrationRevision",1,"registrationRegisteredAt",AT,"registrationExpiresAt","2026-11-18T02:00:00.000Z","connectionId","connection","connectionRevision",1,"connectionAuthVersion","1","connectionConnectedAt",AT,"connectionExpiresAt","2026-11-18T01:10:00.000Z","authSessionKeyHash","a".repeat(64),"openingCommandId","command","openingEventId","event","openingEventRevision",1,"openingSequence",1,"policyVersion","fixture-v1"));
  jdbc.update("INSERT INTO rhv_capture_stream_binding(capture_stream_id,binding_revision,account_id,request_id,facility_id,student_id,device_id,session_id,session_revision,membership_id,connection_id,connection_revision,opening_command_id,opening_event_id,opening_event_revision,issued_at_ms,valid_until_ms,record_json) VALUES('stream','binding-v1','account','request','facility','student','device','session',1,'membership','connection',1,'command','event',1,?,?,?)",now,now+300_000,encode(record));
  var capture=ObservationWire.storedCapture(map("submission",map("schemaVersion",1,"captureId","capture","deviceId","device","captureSequence",0,"facilityId","facility","studentId","student","sessionId","session","capturedAt",AT,"captureStreamId","stream","capturePurpose","study_analysis","samplingPolicyVersion","fixture-v1","analysisScheduleVersion",null,"analysisSlotId",null,"analysisEligibility","unknown","clockSyncId",null,"clockUncertaintyMs",null,"targetScope","unresolved","imageRef",null),"receivedAt",AT,"associationStatus","unresolved","assignmentRevision",null,"timeTrust","unverified"));
  jdbc.update("UPDATE rhv_intake_revision SET revision=1 WHERE singleton=1");jdbc.update("INSERT INTO rhv_capture(capture_id,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json) VALUES('capture','account','facility','student','device',?,1,?)",now,encode(capture));
  var tables=jdbc.queryForList("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME",String.class);var before=snapshot(jdbc,tables);var migration=Flyway.configure().dataSource(data).load();assertEquals(1,migration.migrate().migrationsExecuted);assertEquals(before,snapshot(jdbc,tables));assertEquals("raw-observations-v1",jdbc.queryForObject("SELECT input_mode FROM rhv_study_input_mode WHERE capture_stream_id='stream'",String.class));assertEquals(now,jdbc.queryForObject("SELECT claimed_at_ms FROM rhv_study_input_mode",Long.class));assertEquals(List.of("facility"),jdbc.queryForList("SELECT facility_id FROM rhv_study_interval_facility_gate",String.class));assertEquals(0,migration.migrate().migrationsExecuted);assertEquals(before,snapshot(jdbc,tables));assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_interval_revision",Long.class));
 }
 static Map<String,List<Map<String,Object>>> snapshot(JdbcTemplate jdbc,List<String> tables){var result=new LinkedHashMap<String,List<Map<String,Object>>>();for(String table:tables){if(!table.matches("[a-zA-Z0-9_]+"))throw new IllegalStateException();var rows=jdbc.queryForList("SELECT * FROM `"+table+"` ORDER BY 1");rows.forEach(row->row.replaceAll((key,value)->value instanceof byte[] bytes?HexFormat.of().formatHex(bytes):value));result.put(table,rows);}return result;}
}
