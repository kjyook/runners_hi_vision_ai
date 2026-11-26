package com.runnershigh.service.devices;

import com.runnershigh.service.study.LegacyStudySchemaFixture;
import com.runnershigh.service.study.StudyTransition;
import com.runnershigh.service.study.StudyWire;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.study.StudyWire.map;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class DeviceSchemaUpgradeMysqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("device_schema_upgrade").withUsername("test").withPassword("test-only")
            .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");

    @Test
    void upgradesReferencedConnectionSessionPolicyAndClock() {
        var ds=new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());
        var jdbc=new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).target("29").load().migrate();
        seed(jdbc);
        var transition=Flyway.configure().dataSource(ds).target("39").load();
        assertEquals(10,transition.migrate().migrationsExecuted);
        assertEquals(0,transition.migrate().migrationsExecuted);
        assertEquals(List.of(1L,2L),jdbc.queryForList("""
                SELECT revision FROM rhv_device_connection_version WHERE connection_id='connection' ORDER BY revision
                """,Long.class));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_device_connection_version
                WHERE connection_id='connection' AND revision=1 AND NOT is_current AND renewed_at_ms=closed_at_ms
                """,Integer.class));
        assertEquals("CLASS",jdbc.queryForObject("""
                SELECT session_type FROM rhv_study_session WHERE session_id='session' AND is_current
                """,String.class));
        assertEquals("command",jdbc.queryForObject("""
                SELECT command_id FROM rhv_study_event WHERE event_id='event' AND applied_revision=1
                """,String.class));
        assertEquals("policy-receipt",jdbc.queryForObject("""
                SELECT policy_receipt_id FROM rhv_capture_stream_binding WHERE capture_stream_id='stream'
                """,String.class));
        assertEquals("sync",jdbc.queryForObject("""
                SELECT clock_sync_id FROM rhv_capture_clock_exchange WHERE challenge_id='challenge' AND consumed_request_id='commit'
                """,String.class));
        assertEquals(0,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.TABLES WHERE table_schema=DATABASE() AND TABLE_NAME IN
                ('rhv_device_connection','rhv_device_connection_epoch','rhv_device_connection_renewal','rhv_nav_session_link',
                 'rhv_study_state','rhv_study_command','rhv_session_event_identity','rhv_session_event_revision',
                 'rhv_capture_plan_policy','rhv_capture_plan_policy_mutex','rhv_capture_clock_challenge','rhv_capture_clock_receipt')
                """,Integer.class));
    }

    private static void seed(JdbcTemplate jdbc) {
        Instant now=Instant.parse("2026-11-26T01:02:03.123Z");
        long ms=now.toEpochMilli();
        var at=Timestamp.from(now);
        var renewed=Timestamp.from(now.plusSeconds(5));
        var until=Timestamp.from(now.plusSeconds(120));
        String auth="a".repeat(64);
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Facility','active')");
        jdbc.update("INSERT INTO rhv_account VALUES ('account','fixture','unused','active',1,?)",at);
        jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student','active')");
        jdbc.update("INSERT INTO rhv_membership VALUES ('membership','account','facility','student','student',?,NULL)",at);
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES ('enrollment',?,?,?,NULL)","b".repeat(64),at,until);
        jdbc.update("INSERT INTO rhv_device_registration VALUES ('device','enrollment','account','facility','student','register',1,?,?,NULL)",at,until);
        jdbc.update("INSERT INTO rhv_device_connection VALUES ('connection','device',?,1,1,?,?,NULL)",auth,at,until);
        jdbc.update("UPDATE rhv_device_connection SET revision=2,connected_at=? WHERE connection_id='connection'",renewed);
        jdbc.update("INSERT INTO rhv_device_connection_renewal VALUES ('connection',1,2,?)",renewed.getTime());

        var command=StudyWire.command(map("schemaVersion",1L,"facilityId","facility","studentId","student","deviceId","device",
                "clientInstanceId","tab","commandId","command","kind","start","expectedRevision",0L,"sessionId",null));
        var applied=StudyTransition.decide(StudyWire.initial(command),command,now.toString(),null,"account","session","event");
        assertTrue(applied.applied());
        LegacyStudySchemaFixture.append(jdbc,applied.state(),applied.event(),
                StudyWire.stored(map("accountId","account","command",command,"receipt",applied.receipt())));
        jdbc.update("INSERT INTO rhv_nav_session_link VALUES ('session','facility','student',NULL,NULL,'CLASS',?)",at);
        jdbc.update("""
                INSERT INTO rhv_capture_stream_binding (capture_stream_id,binding_revision,account_id,request_id,facility_id,student_id,device_id,
                    session_id,session_revision,membership_id,connection_id,connection_revision,opening_command_id,opening_event_id,opening_event_revision,
                    issued_at_ms,valid_until_ms,record_json)
                VALUES ('stream','binding','account','stream-request','facility','student','device','session',1,'membership','connection',2,
                    'command','event',1,?,?,JSON_OBJECT('binding',JSON_OBJECT('captureStreamId','stream')))
                """,ms+5_000,ms+100_000);
        jdbc.update("""
                INSERT INTO rhv_capture_plan_policy
                  (capture_stream_id,policy_receipt_id,account_id,facility_id,student_id,device_id,binding_revision,auth_session_key_hash,
                    stream_record_hash,settings_version,policy_hash,issued_at_ms,valid_until_ms,record_json)
                VALUES ('stream','policy-receipt','account','facility','student','device','binding',?,?,'settings',?,?,?,
                    JSON_OBJECT('policy',JSON_OBJECT('captureStreamId','stream','policyReceiptId','policy-receipt'),'accountId','account'))
                """,auth,"c".repeat(64),"d".repeat(64),ms+5_000,ms+100_000);
        jdbc.update("""
                INSERT INTO rhv_capture_plan_policy_request
                  (account_id,request_id,policy_receipt_id,facility_id,student_id,device_id,capture_stream_id,auth_session_key_hash,received_at_ms,record_json)
                VALUES ('account','policy-request','policy-receipt','facility','student','device','stream',?,?,JSON_OBJECT())
                """,auth,ms+5_000);
        jdbc.update("""
                INSERT INTO rhv_capture_clock_challenge
                  (challenge_id,account_id,request_id,capture_stream_id,facility_id,student_id,device_id,client_clock_generation,
                    binding_revision,policy_version,auth_session_key,nonce_digest,server_received_at_ms,server_sent_at_ms,
                    expires_at_ms,consumed_request_id,consumed_at_ms,record_json)
                VALUES ('challenge','account','probe','stream','facility','student','device','generation','binding','clock',?,?,
                    ?,?,?,'commit',?,JSON_OBJECT())
                """,auth,"e".repeat(64),ms+5_000,ms+5_000,ms+99_000,ms+6_000);
        jdbc.update("""
                INSERT INTO rhv_capture_clock_receipt
                  (account_id,request_id,challenge_id,capture_stream_id,facility_id,student_id,device_id,binding_revision,policy_version,
                    auth_session_key,outcome,assessed_at_ms,binding_end_at_assessment_ms,clock_sync_id,base_at_ms,uncertainty_ms,
                    valid_from_ms,valid_until_ms,received_mono_ms,max_drift_ppm,record_json)
                VALUES ('account','commit','challenge','stream','facility','student','device','binding','clock',?,'recorded',?,?,
                    'sync',?,1,?,?,100,5,JSON_OBJECT('request',JSON_OBJECT('requestId','commit','challengeId','challenge')))
                """,auth,ms+6_000,ms+99_000,ms+6_000,ms+6_000,ms+90_000);
    }
}
