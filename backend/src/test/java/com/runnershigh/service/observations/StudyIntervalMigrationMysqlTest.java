package com.runnershigh.service.observations;

import com.runnershigh.service.study.*;
import java.sql.Timestamp;
import java.time.*;
import com.runnershigh.service.reports.*;
import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.aggregation.AggregationSupport.iso;
import static com.runnershigh.service.aggregation.AggregationSupport.ms;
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

/** Pin each historical upgrade; also verify V19 preserves original report rows, confirmation FKs and raw history. */
@Testcontainers
class StudyIntervalMigrationMysqlTest {
 @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("compact_upgrade").withUsername("test").withPassword("fixture-only").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
 static final String AT="2026-11-18T01:00:00.000Z";
 @Test void migrationBackfillsRawModeAndPreservesEveryPriorTableAndPayload()throws Exception{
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
  var tables=jdbc.queryForList("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME",String.class);var before=snapshot(jdbc,tables);var migration=Flyway.configure().dataSource(data).target("18").load();assertEquals(1,migration.migrate().migrationsExecuted);assertEquals(before,snapshot(jdbc,tables));assertEquals("raw-observations-v1",jdbc.queryForObject("SELECT input_mode FROM rhv_study_input_mode WHERE capture_stream_id='stream'",String.class));assertEquals(now,jdbc.queryForObject("SELECT claimed_at_ms FROM rhv_study_input_mode",Long.class));assertEquals(List.of("facility"),jdbc.queryForList("SELECT facility_id FROM rhv_study_interval_facility_gate",String.class));assertEquals(0,migration.migrate().migrationsExecuted);assertEquals(before,snapshot(jdbc,tables));assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_interval_revision",Long.class));
  // A validated historical golden is storage-upgrade input, not a new model or policy adoption.
  var legacy=seedLegacyReports(jdbc,now);var allTables=jdbc.queryForList("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME",String.class);
  var columns=new LinkedHashMap<String,List<String>>();for(String table:allTables)columns.put(table,jdbc.queryForList("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION",String.class,table));
  var original=projectedSnapshot(jdbc,columns);var reportUpgrade=Flyway.configure().dataSource(data).target("19").load();assertEquals(1,reportUpgrade.migrate().migrationsExecuted);
  assertEquals(original,projectedSnapshot(jdbc,columns));assertEquals(0,reportUpgrade.migrate().migrationsExecuted);assertEquals(original,projectedSnapshot(jdbc,columns));
  assertEquals("raw-full-v1",jdbc.queryForObject("SELECT writer_kind FROM rhv_report_day",String.class));assertEquals("raw-full-v1",jdbc.queryForObject("SELECT storage_kind FROM rhv_report_bundle",String.class));assertEquals("committed",jdbc.queryForObject("SELECT publication_state FROM rhv_report_bundle",String.class));
  assertEquals(List.of("legacy-report-v1","legacy-report-v1"),jdbc.queryForList("SELECT payload_schema FROM rhv_report_student ORDER BY report_id",String.class));assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_session_event_revision WHERE report_source_seq>0",Long.class));
  var f=object(legacy.get("facility"));var period=object(object(f.get("roster")).get("period"));String facility=(String)period.get("facilityId"),date=(String)period.get("serviceDate");
  var registry=new ReportJobRegistry("migration-jobs-v1",List.of(map("jobId","migration-report-job","facilityId",facility,"serviceDate",date,"policyHash",object(legacy.get("metadata")).get("policyHash"),"validFrom",iso(now-1000),"validUntil",iso(now+3600000))));
  var jobs=new ReportJobTransactions(jdbc,new DataSourceTransactionManager(data),Clock.fixed(Instant.parse(AT),ZoneOffset.UTC),()->registry);
  assertEquals(legacy,new MysqlReportPublicationRepository(jdbc,jobs).getLatest(facility,date));assertEquals(original,projectedSnapshot(jdbc,columns));
 }
 static Map<String,Object> seedLegacyReports(JdbcTemplate jdbc,long now)throws Exception{
  final Map<String,Object> bundle;try(var input=Objects.requireNonNull(StudyIntervalMigrationMysqlTest.class.getResourceAsStream("/report-publication-golden.json"))){bundle=ReportRecords.bundle(object(records(object(json(input.readAllBytes())).get("cases")).getFirst().get("expected")).get("bundle"));}
  var f=object(bundle.get("facility"));var m=object(bundle.get("metadata"));var period=object(object(f.get("roster")).get("period"));String facility=(String)period.get("facilityId"),date=(String)period.get("serviceDate");
  jdbc.update("INSERT INTO rhv_facility VALUES(?,?,'active')",facility,"Historical report fixture");jdbc.update("INSERT INTO rhv_report_day(facility_id,service_date,latest_revision) VALUES(?,?,?)",facility,date,f.get("revision"));
  jdbc.update("INSERT INTO rhv_report_bundle(facility_id,service_date,revision,facility_report_id,policy_hash,semantic_hash,data_cutoff_ms,published_at_ms,record_json) VALUES(?,?,?,?,?,?,?,?,?)",facility,date,f.get("revision"),f.get("facilityReportId"),m.get("policyHash"),m.get("inputSemanticHash"),ms(f.get("dataCutoff")),ms(f.get("publishedAt")),encode(bundle));
  var documents=records(bundle.get("reports"));for(var document:documents)jdbc.update("INSERT INTO rhv_report_student(report_id,revision,facility_id,service_date,facility_revision,student_id,record_json) VALUES(?,?,?,?,?,?,?)",document.get("reportId"),document.get("revision"),facility,date,f.get("revision"),object(document.get("facts")).get("studentId"),encode(document));
  var first=documents.getFirst();jdbc.update("INSERT INTO rhv_report_confirmation VALUES(?,?,?,'00000000-0000-4000-8000-000000000019',?)",first.get("reportId"),first.get("revision"),"account",now);return bundle;
 }
 static Map<String,List<Map<String,Object>>> projectedSnapshot(JdbcTemplate jdbc,Map<String,List<String>> columns){var result=new LinkedHashMap<String,List<Map<String,Object>>>();for(var table:columns.entrySet()){if(!table.getKey().matches("[a-zA-Z0-9_]+")||table.getValue().stream().anyMatch(c->!c.matches("[a-zA-Z0-9_]+")))throw new IllegalStateException();String names=String.join(",",table.getValue().stream().map(c->"`"+c+"`").toList());var rows=jdbc.queryForList("SELECT "+names+" FROM `"+table.getKey()+"` ORDER BY 1");rows.forEach(row->row.replaceAll((key,value)->value instanceof byte[] bytes?HexFormat.of().formatHex(bytes):value));result.put(table.getKey(),rows);}return result;}

 static Map<String,List<Map<String,Object>>> snapshot(JdbcTemplate jdbc,List<String> tables){var result=new LinkedHashMap<String,List<Map<String,Object>>>();for(String table:tables){if(!table.matches("[a-zA-Z0-9_]+"))throw new IllegalStateException();var rows=jdbc.queryForList("SELECT * FROM `"+table+"` ORDER BY 1");rows.forEach(row->row.replaceAll((key,value)->value instanceof byte[] bytes?HexFormat.of().formatHex(bytes):value));result.put(table,rows);}return result;}
}
