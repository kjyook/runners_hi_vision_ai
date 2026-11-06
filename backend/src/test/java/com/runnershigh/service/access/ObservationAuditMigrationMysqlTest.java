package com.runnershigh.service.access;

import com.runnershigh.service.study.MysqlStudyRepository;
import com.runnershigh.service.study.StudyTransition;
import com.runnershigh.service.study.StudyWire;
import com.runnershigh.service.observations.ObservationValues;
import com.runnershigh.service.observations.ObservationWire;
import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.observations.CaptureStreamRecords;
import com.runnershigh.service.shared.ServiceTime;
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

/** Prepared V9 -> V10 regression. Execution requires actual MySQL and is reported separately. */
@Testcontainers
class ObservationAuditMigrationMysqlTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("observation_audit_upgrade").withUsername("test").withPassword("test-only")
            .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");
    static final String NOW = "2026-11-03T03:00:00.000Z";

    @Test void upgradePreservesAllExistingRowsIncludingCommandOwnedSessionHistory() {
        var data = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(data).target("9").load().migrate();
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
        seedLegacyObservations(jdbc);
        seedExistingStreamAndEpoch(jdbc);
        seedExistingClock(jdbc);
        var tables = jdbc.queryForList("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME", String.class);
        var before = snapshot(jdbc, tables);
        var upgrade = Flyway.configure().dataSource(data).target("10").load();
        assertEquals(1, upgrade.migrate().migrationsExecuted);
        assertEquals(before, snapshot(jdbc, tables));
        assertEquals(2L, jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1", Long.class));
        assertEquals(2L, jdbc.queryForObject("SELECT legacy_max_revision FROM rhv_assessment_legacy_boundary WHERE singleton=1", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_assessment_legacy_boundary", Integer.class));
        for (String table : List.of("rhv_capture_assessment_audit", "rhv_observation_assessment_audit"))
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class), table);
        transactions.execute(status -> { repository.assertHistory(StudyWire.map("facilityId","facility","studentId","student")); return null; });
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_clock_receipt WHERE outcome='recorded' AND clock_sync_id='existing-sync'", Integer.class));
        assertEquals("existing-commit", jdbc.queryForObject("SELECT consumed_request_id FROM rhv_capture_clock_challenge WHERE challenge_id='existing-challenge'", String.class));
        assertLegacyAuditsAbsent(jdbc, transactions);
        assertEquals(0, upgrade.migrate().migrationsExecuted);
        assertEquals(before, snapshot(jdbc, tables));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_command", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_session_event_revision WHERE event_revision=1", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_session_event_revision WHERE event_revision<>1", Integer.class));
        transactions.execute(status -> {
            var result=new MysqlObservationRepository(jdbc).asOf("facility","student","legacy-capture",NOW,null);
            assertEquals(2,result.watermark());assertEquals(1,result.observations().size());
            assertEquals("unverified",ObservationValues.object(result.observations().getFirst().get("revision")).get("compatibility"));
            assertEquals("unresolved",result.capture().get("associationStatus"));return null;
        });
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE() AND TRIGGER_NAME IN ('rhv_archive_connection_update','rhv_archive_connection_delete')", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_stream_binding", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_connection_epoch", Integer.class));
        assertEquals(Instant.parse(NOW).toEpochMilli()+1000, jdbc.queryForObject("SELECT closed_at_ms FROM rhv_device_connection_epoch WHERE connection_id='connection' AND revision=5", Long.class));
    }


    private void seedExistingClock(JdbcTemplate jdbc) {
        String hash=jdbc.queryForObject("SELECT SHA2('00000000-0000-0000-0000-000000000002',256)",String.class);
        String sent=ServiceTime.format(Instant.parse(NOW).plusMillis(100)),clientReceived=ServiceTime.format(Instant.parse(NOW).plusMillis(200));
        String assessed=ServiceTime.format(Instant.parse(NOW).plusMillis(300)),expires=ServiceTime.format(Instant.parse(sent).plusSeconds(30));
        String end=ServiceTime.format(Instant.parse(NOW).plusSeconds(300)),nonce="A".repeat(43);
        var policy=new com.runnershigh.service.observations.ObservationClockCalibration.Policy("upgrade-clock-v1",5000,5000,2,300000,5000,1,100);
        var request=ObservationValues.map("schemaVersion",1L,"requestId","existing-probe","facilityId","facility","studentId","student","deviceId","device","captureStreamId","existing-stream","clientClockGeneration","generation","clientSentWallAt",NOW,"clientSentMonoMs",100L);
        var challenge=com.runnershigh.service.observations.CaptureClockRecords.challenge(ObservationValues.map("accountId","account","request",request,
                "challenge",ObservationValues.map("schemaVersion",1L,"requestId","existing-probe","challengeId","existing-challenge","captureStreamId","existing-stream","clientClockGeneration","generation","serverReceivedAt",sent,"serverSentAt",sent,"expiresAt",expires,"nonce",nonce),
                "authSessionKeyHash",hash,"bindingRevision","binding-upgrade-v1","policy",com.runnershigh.service.observations.CaptureClockRecords.policySnapshot(policy)));
        var commit=ObservationValues.map("schemaVersion",1L,"requestId","existing-commit","facilityId","facility","studentId","student","deviceId","device","captureStreamId","existing-stream","challengeId","existing-challenge","nonce",nonce,"clientClockGeneration","generation","clientReceivedWallAt",clientReceived,"clientReceivedMonoMs",300L);
        var calibrated=com.runnershigh.service.observations.ObservationClockCalibration.calibrate(policy,new com.runnershigh.service.observations.ObservationClockCalibration.Exchange(sent,sent,assessed,expires,end,NOW,clientReceived,100,300));
        var profile=ObservationValues.map("schemaVersion",1L,"clockSyncId","existing-sync","captureStreamId","existing-stream","clientClockGeneration","generation","clientReceivedMonoMs",calibrated.clientReceivedMonoMs(),"estimatedServerAtClientReceive",calibrated.estimatedServerAtClientReceive(),"uncertaintyMs",calibrated.uncertaintyMs(),"validFrom",calibrated.validFrom(),"validUntil",calibrated.validUntil(),"policyVersion",calibrated.policyVersion(),"maxDriftPpm",calibrated.maxDriftPpm());
        var receipt=com.runnershigh.service.observations.CaptureClockRecords.linkedReceipt(ObservationValues.map("accountId","account","request",commit,"outcome","recorded","measurement",profile,"serverAssessedAt",assessed,"authSessionKeyHash",hash,"bindingRevision","binding-upgrade-v1","policyVersion","upgrade-clock-v1","bindingEndAtAssessment",end),challenge);
        insert(jdbc,"rhv_capture_clock_challenge",ObservationValues.map("challenge_id","existing-challenge","account_id","account","request_id","existing-probe","capture_stream_id","existing-stream","facility_id","facility","student_id","student","device_id","device","client_clock_generation","generation","binding_revision","binding-upgrade-v1","policy_version","upgrade-clock-v1","auth_session_key",hash,"nonce_digest",com.runnershigh.service.observations.CaptureClockRecords.nonceDigest(nonce),"server_received_at_ms",Instant.parse(sent).toEpochMilli(),"server_sent_at_ms",Instant.parse(sent).toEpochMilli(),"expires_at_ms",Instant.parse(expires).toEpochMilli(),"consumed_request_id","existing-commit","consumed_at_ms",Instant.parse(assessed).toEpochMilli(),"record_json",ObservationValues.encode(challenge)));
        insert(jdbc,"rhv_capture_clock_receipt",ObservationValues.map("account_id","account","request_id","existing-commit","challenge_id","existing-challenge","capture_stream_id","existing-stream","facility_id","facility","student_id","student","device_id","device","binding_revision","binding-upgrade-v1","policy_version","upgrade-clock-v1","auth_session_key",hash,"outcome","recorded","assessed_at_ms",Instant.parse(assessed).toEpochMilli(),"binding_end_at_assessment_ms",Instant.parse(end).toEpochMilli(),"clock_sync_id","existing-sync","base_at_ms",Instant.parse(calibrated.estimatedServerAtClientReceive()).toEpochMilli(),"uncertainty_ms",calibrated.uncertaintyMs(),"valid_from_ms",Instant.parse(calibrated.validFrom()).toEpochMilli(),"valid_until_ms",Instant.parse(calibrated.validUntil()).toEpochMilli(),"received_mono_ms",calibrated.clientReceivedMonoMs(),"max_drift_ppm",calibrated.maxDriftPpm(),"record_json",ObservationValues.encode(receipt)));
    }
    private void insert(JdbcTemplate jdbc,String table,Map<String,Object> columns) {
        // All SQL identifiers come from the fixed test fixture above; values remain parameters.
        String names=String.join(",",columns.keySet()),parameters=String.join(",",Collections.nCopies(columns.size(),"?"));
        jdbc.update("INSERT INTO "+table+"("+names+") VALUES ("+parameters+")",columns.values().toArray());
    }
    private void assertLegacyAuditsAbsent(JdbcTemplate jdbc,TransactionTemplate transactions) {
        var streams=new com.runnershigh.service.observations.MysqlCaptureStreamRepository(jdbc);
        var clocks=new com.runnershigh.service.observations.MysqlCaptureClockRepository(jdbc,streams);
        var audits=new com.runnershigh.service.observations.MysqlObservationAuditRepository(jdbc,streams,clocks);
        transactions.execute(status->{
            jdbc.queryForObject("SELECT revision FROM rhv_directory_version WHERE singleton=1 FOR UPDATE",Long.class);
            // A private context fixture only: migration integrity does not claim real authentication.
            var context=contextFixture(jdbc);
            return audits.access(context,access->{assertNull(access.capture("legacy-capture"));assertNull(access.observation("legacy-observation"));assertNull(access.observation("pending-observation"));return Boolean.TRUE;});
        });
    }
    private SessionBoundTransactions.Context contextFixture(JdbcTemplate jdbc) {
        try {
            var at=Instant.parse(NOW).plusSeconds(10);
            var allowed=(AccessDecision.Allowed)AccessDecision.students("account","directory-v1","facility",List.of("student"));
            var authority=new SessionBoundTransactions(null,null,null,null,jdbc,java.time.Clock.fixed(at,java.time.ZoneOffset.UTC));
            Class<?> validation=Class.forName("com.runnershigh.service.access.SessionBoundTransactions$Validation");var vc=validation.getDeclaredConstructors()[0];vc.setAccessible(true);
            var checked=vc.newInstance(at.plusSeconds(1200),allowed);var cc=SessionBoundTransactions.Context.class.getDeclaredConstructors()[0];cc.setAccessible(true);
            return (SessionBoundTransactions.Context)cc.newInstance(authority,new DirectoryTransactions.Context(1,at,allowed),jdbc.queryForObject("SELECT SHA2('00000000-0000-0000-0000-000000000002',256)",String.class),"observation.write",checked);
        }catch(ReflectiveOperationException failure){throw new IllegalStateException(failure);}
    }

    private void seedExistingStreamAndEpoch(JdbcTemplate jdbc) {
        var request=ObservationValues.map("schemaVersion",1L,"requestId","existing-stream-request","facilityId","facility","studentId","student","deviceId","device","sessionId","session","sessionRevision",1L,"clientInstanceId","tab");
        String issued=ServiceTime.format(Instant.parse(NOW).plusMillis(100)),until=ServiceTime.format(Instant.parse(NOW).plusSeconds(300));
        String registrationEnd=ServiceTime.format(Instant.parse(NOW).plusSeconds(3600)),connectionEnd=ServiceTime.format(Instant.parse(NOW).plusSeconds(600));
        String hash=jdbc.queryForObject("SELECT SHA2('00000000-0000-0000-0000-000000000002',256)",String.class);
        var binding=ObservationValues.map("schemaVersion",1L,"captureStreamId","existing-stream","bindingRevision","binding-upgrade-v1","facilityId","facility","studentId","student","deviceId","device","sessionId","session","sessionRevision",1L,"clientInstanceId","tab","issuedAt",issued,"validUntil",until);
        var record=CaptureStreamRecords.stored(ObservationValues.map("binding",binding,"accountId","account","request",request,"directoryVersion","directory-v1",
                "membershipId","membership","membershipValidFrom",NOW,"membershipValidUntil",null,"registrationRevision",1L,"registrationRegisteredAt",NOW,"registrationExpiresAt",registrationEnd,
                "connectionId","connection","connectionRevision",5L,"connectionAuthVersion","1","connectionConnectedAt",NOW,"connectionExpiresAt",connectionEnd,"authSessionKeyHash",hash,
                "openingCommandId","command","openingEventId","event","openingEventRevision",1L,"openingSequence",1L,"policyVersion","stream-upgrade-v1"));
        jdbc.update("INSERT INTO rhv_capture_stream_binding(capture_stream_id,binding_revision,account_id,request_id,facility_id,student_id,device_id,session_id,session_revision,membership_id,connection_id,connection_revision,opening_command_id,opening_event_id,opening_event_revision,issued_at_ms,valid_until_ms,record_json) VALUES ('existing-stream','binding-upgrade-v1','account','existing-stream-request','facility','student','device','session',1,'membership','connection',5,'command','event',1,?,?,?)",
                Instant.parse(issued).toEpochMilli(),Instant.parse(until).toEpochMilli(),ObservationValues.encode(record));
        jdbc.update("UPDATE rhv_device_connection SET revision=6,connected_at=? WHERE connection_id='connection'",Timestamp.from(Instant.parse(NOW).plusSeconds(1)));
        assertEquals(record,CaptureStreamRecords.stored(ObservationValues.json(jdbc.queryForObject("SELECT record_json FROM rhv_capture_stream_binding WHERE capture_stream_id='existing-stream'",String.class))));
    }

    private void seedLegacyObservations(JdbcTemplate jdbc) {
        var capture=ObservationWire.storedCapture(ObservationValues.map("submission",ObservationValues.map(
                "schemaVersion",1L,"captureId","legacy-capture","deviceId","device","captureSequence",0L,
                "facilityId","facility","studentId","student","sessionId","session","capturedAt",NOW,
                "captureStreamId","legacy-stream","capturePurpose","study_analysis","samplingPolicyVersion","legacy-v1",
                "analysisScheduleVersion",null,"analysisSlotId",null,"analysisEligibility","unknown","clockSyncId",null,
                "clockUncertaintyMs",null,"targetScope","unresolved","imageRef",null),
                "receivedAt",NOW,"associationStatus","unresolved","assignmentRevision",null,"timeTrust","unverified"));
        long at=Instant.parse(NOW).toEpochMilli();
        jdbc.update("UPDATE rhv_intake_revision SET revision=2 WHERE singleton=1");
        jdbc.update("INSERT INTO rhv_capture(capture_id,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json) VALUES ('legacy-capture','account','facility','student','device',?,1,?)",at,ObservationValues.encode(capture));
        for(int n=0;n<2;n++) {
            String observation=n==0?"legacy-observation":"pending-observation",captureId=n==0?"legacy-capture":"pending-capture";
            var submission=ObservationValues.map("schemaVersion",1L,"observationId",observation,"captureId",captureId,
                    "analysisRevision",1L,"analyzedAt",NOW,"inferenceStatus","success","factors",ObservationValues.map(
                            "person_visible","unknown","phone_interaction","unknown","head_down","unknown","reading_or_writing","unknown","desk_resting","unknown"),
                    "failureReason",null,"model",ObservationValues.map("modelId","fixture-model","modelArtifactSha256","a".repeat(64),"preprocessVersion","fixture-v1","decisionPolicyHash","b".repeat(64)),"focus",null);
            var scoped=ObservationWire.scopedObservation(ObservationValues.map("scope",ObservationValues.map("facilityId","facility","studentId","student","deviceId","device"),
                    "revision",ObservationValues.map("submission",submission,"receivedAt",NOW,"compatibility","unverified"),
                    "captureLink",n==0?"linked":"pending_capture","captureReceivedAt",n==0?NOW:null));
            jdbc.update("INSERT INTO rhv_observation_key VALUES (?,?,'canonical')",observation,captureId);
            jdbc.update("INSERT INTO rhv_observation(observation_id,capture_id,analysis_revision,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json,latest_state_revision,latest_state_order,state_count) VALUES (?,?,1,'account','facility','student','device',?,1,?,1,?,1)",observation,captureId,at,ObservationValues.encode(scoped),n+1);
            jdbc.update("INSERT INTO rhv_observation_state VALUES (?,1,?,?,?,?)",observation,n+1,at,n==0?"linked":"pending_capture",n==0?at:null);
        }
        jdbc.update("INSERT INTO rhv_observation_key VALUES ('legacy-alias','legacy-capture','alias')");
        jdbc.update("INSERT INTO rhv_observation_alias VALUES ('legacy-alias','legacy-observation',2)");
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
