package com.runnershigh.service.observations;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.observations.ObservationJdbcBoundaryTest.*;
import static com.runnershigh.service.observations.ObservationAuditRecordsTest.*;

/** Fake JDBC rows and holder attributes only; no physical connection or SQL execution. */
class ObservationAuditRepositoryBoundaryTest {
    @BeforeEach void before(){clean();}
    @AfterEach void after(){clean();}
    static final class Rows extends JdbcTemplate {
        long boundary=0,current=1;Map<String,Object> capture,observation,captureAudit,observationAudit;boolean markerMissing,alias;int queries,updates;
        Rows(Source source){super(source);}
        @Override public List<Map<String,Object>> queryForList(String sql,Object... args){
            queries++;
            if(sql.contains("FROM rhv_assessment_legacy_boundary"))return markerMissing?List.of():List.of(map("singleton",1L,"legacy_max_revision",boundary));
            if(sql.contains("FROM rhv_intake_revision"))return List.of(map("singleton",1L,"revision",current));
            if(sql.contains("FROM rhv_capture_assessment_audit"))return captureAudit==null?List.of():List.of(captureAudit);
            if(sql.contains("FROM rhv_observation_assessment_audit"))return observationAudit==null?List.of():List.of(observationAudit);
            if(sql.contains("FROM rhv_capture WHERE"))return capture==null?List.of():List.of(capture);
            if(sql.contains("FROM rhv_observation WHERE"))return observation==null?List.of():List.of(observation);
            if(sql.contains("FROM rhv_observation_key"))return List.of(map("observation_id","canonical","capture_id","capture","key_kind",alias?"alias":"canonical"));
            throw new AssertionError(sql);
        }
        @Override public int update(String sql,Object... args){updates++;throw new AssertionError("Unexpected write "+sql);}
    }
    static Map<String,Object> captureRow(){
        var record=object(captureFixture().get("capture"));return map("capture_id","capture","payload_capture_id","capture","account_id","account","facility_id","facility","student_id","student","device_id","device","received_at_ms",Instant.parse(NOW).toEpochMilli(),"commit_revision",1L,"record_json",encode(record));
    }
    static Map<String,Object> observationRow(){
        var audit=observationFixture();var revision=object(audit.get("revision"));var record=map("scope",audit.get("scope"),"revision",revision,"captureLink","pending_capture","captureReceivedAt",null);
        return map("observation_id","canonical","payload_observation_id","canonical","capture_id","capture","payload_capture_id","capture","account_id","account","facility_id","facility","student_id","student","device_id","device","received_at_ms",Instant.parse(NOW).toEpochMilli(),"commit_revision",1L,"analysis_revision",object(revision.get("submission")).get("analysisRevision"),"record_json",encode(record));
    }
    static Map<String,Object> auditRow(boolean capture){
        var audit=capture?captureFixture():observationFixture();var row=new LinkedHashMap<>(map(capture?"capture_id":"observation_id",capture?"capture":"canonical",capture?"payload_capture_id":"payload_observation_id",capture?"capture":"canonical","account_id","account","payload_account_id","account","facility_id","facility","student_id","student","device_id","device","assessed_at_ms",Instant.parse(NOW).toEpochMilli(),"assessment_policy_version","assessment-v1","record_json",encode(audit)));
        if(capture){row.put("known_capture_stream_id",null);row.put("known_clock_sync_id",null);}else row.put("model_registry_version","registry-v1");return row;
    }
    static MysqlObservationAuditRepository repo(JdbcTemplate jdbc){var streams=new MysqlCaptureStreamRepository(jdbc);return new MysqlObservationAuditRepository(jdbc,streams,new MysqlCaptureClockRepository(jdbc,streams));}
    @Test void noOwnTransactionAndWrongActionNeverOpenPhysicalConnection(){
        var source=new Source();var jdbc=new JdbcTemplate(source);var repository=repo(jdbc);
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->null));
        TransactionSynchronizationManager.setActualTransactionActive(true);bind(new Source(),true,true,false);
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->null));bind(source,true,true,false);
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"study.write"),a->null));assertEquals(0,source.attempts);
    }
    @Test void escapedAndCrossThreadCapabilitiesCannotQuery() throws Exception {
        var source=new Source();var jdbc=new Rows(source);TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,true,true,false);var repository=repo(jdbc);
        var escaped=repository.access(context(jdbc,"observation.write"),a->{var failure=new AtomicReference<Throwable>();var thread=new Thread(()->{try{a.capture("capture");}catch(Throwable bad){failure.set(bad);}});thread.start();try{thread.join(1000);}catch(InterruptedException bad){throw new AssertionError(bad);}assertFalse(thread.isAlive());assertInstanceOf(IllegalStateException.class,failure.get());return a;});
        assertThrows(IllegalStateException.class,()->escaped.capture("capture"));assertThrows(IllegalStateException.class,()->escaped.observation("canonical"));assertEquals(0,jdbc.queries);assertEquals(0,source.attempts);
    }
    @Test void missingNewAuditFailsWhileExplicitLegacyAbsenceRemainsNull(){
        var source=new Source();var jdbc=new Rows(source);jdbc.capture=captureRow();jdbc.observation=observationRow();TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,true,true,false);var repository=repo(jdbc);
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->a.capture("capture")));
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->a.observation("canonical")));
        jdbc.boundary=1;assertNull(repository.access(context(jdbc,"observation.write"),a->a.capture("capture")));assertNull(repository.access(context(jdbc,"observation.write"),a->a.observation("canonical")));
        jdbc.markerMissing=true;assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->a.capture("capture")));assertEquals(0,source.attempts);
    }
    @Test void missingSourceOrInvalidWatermarkAndAliasCannotBeLegacy(){
        var source=new Source();var jdbc=new Rows(source);TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,true,true,false);var repository=repo(jdbc);
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->a.capture("capture")));jdbc.captureAudit=auditRow(true);
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->a.capture("capture")));jdbc.capture=captureRow();jdbc.boundary=2;
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->a.capture("capture")));jdbc.boundary=0;jdbc.observation=observationRow();jdbc.alias=true;
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->a.observation("canonical")));assertEquals(0,source.attempts);
    }
    @Test void originalAuditSurvivesDynamicLinkStateButNotRevisionOrScalarDamage(){
        var source=new Source();var jdbc=new Rows(source);jdbc.capture=captureRow();jdbc.observation=observationRow();jdbc.captureAudit=auditRow(true);jdbc.observationAudit=auditRow(false);TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,true,true,false);var repository=repo(jdbc);
        assertEquals(captureFixture(),repository.access(context(jdbc,"observation.write"),a->a.capture("capture")));assertEquals(observationFixture(),repository.access(context(jdbc,"observation.write"),a->a.observation("canonical")));
        var row=new LinkedHashMap<>(jdbc.observation);var original=object(json((String)row.get("record_json")));row.put("record_json",encode(map("scope",original.get("scope"),"revision",original.get("revision"),"captureLink","linked","captureReceivedAt",NOW)));jdbc.observation=row;
        assertEquals(observationFixture(),repository.access(context(jdbc,"observation.write"),a->a.observation("canonical")));
        var damaged=new LinkedHashMap<>(jdbc.observationAudit);damaged.put("model_registry_version","new-registry");jdbc.observationAudit=damaged;
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->a.observation("canonical")));assertEquals(0,jdbc.updates);assertEquals(0,source.attempts);
    }
    @Test void existingExactAuditDoesNotChangeUnderRetryButChangedBodyFails(){
        var source=new Source();var jdbc=new Rows(source);jdbc.capture=captureRow();jdbc.captureAudit=auditRow(true);TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,true,true,false);var repository=repo(jdbc);
        repository.access(context(jdbc,"observation.write"),a->{a.insertCapture(captureFixture(),1);return null;});assertEquals(0,jdbc.updates);
        var changed=mutable(captureFixture());changed.put("assessmentPolicyVersion","v2");object(changed.get("policy")).put("version","v2");
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->{a.insertCapture(changed,1);return null;}));assertEquals(0,jdbc.updates);
    }
}
