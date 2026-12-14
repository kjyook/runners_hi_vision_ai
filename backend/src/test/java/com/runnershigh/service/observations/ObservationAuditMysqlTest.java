package com.runnershigh.service.observations;

import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.observations.CaptureStreamMysqlTest.*;

/** Actual SQL/transaction tests prepared offline; private Context fixture does not prove authentication. */
@Testcontainers
class ObservationAuditMysqlTest {
    @Container static final MySQLContainer MYSQL=CaptureStreamMysqlTest.MYSQL;
    MysqlObservationRepository intake;MysqlCaptureClockRepository clocks;MysqlObservationAuditRepository audits;CaptureClockMysqlTest clockFixture;
    @BeforeAll static void setup(){CaptureStreamMysqlTest.setup("44");}
    @AfterAll static void close(){CaptureStreamMysqlTest.close();}
    @BeforeEach void seed(){
        for(String table:List.of("rhv_capture_assessment_audit","rhv_observation_assessment_audit","rhv_intake_event_commit","rhv_observation_state","rhv_observation_alias","rhv_observation","rhv_observation_key","rhv_capture"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_intake_revision SET revision=0 WHERE singleton=1");jdbc.update("UPDATE rhv_assessment_legacy_boundary SET legacy_max_revision=0 WHERE singleton=1");
        clockFixture=new CaptureClockMysqlTest();clockFixture.seed();clocks=clockFixture.clocks;intake=new MysqlObservationRepository(jdbc);audits=new MysqlObservationAuditRepository(jdbc,repository,clocks);
    }
    <T>T tx(String now,Function<com.runnershigh.service.access.SessionBoundTransactions.Context,T> operation){return transaction.execute(status->{jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE",Long.class);return operation.apply(context("observation.write",now));});}
    Map<String,Object> general(String received){var audit=new LinkedHashMap<>(ObservationAuditRecordsTest.captureFixture());audit.put("assessedAt",received);var stored=new LinkedHashMap<>(object(audit.get("capture")));stored.put("receivedAt",received);audit.put("capture",stored);return ObservationAuditRecords.capture(audit);}
    Map<String,Object> observation(String received){var audit=new LinkedHashMap<>(ObservationAuditRecordsTest.observationFixture());audit.put("assessedAt",received);var revision=new LinkedHashMap<>(object(audit.get("revision")));revision.put("receivedAt",received);audit.put("revision",revision);return ObservationAuditRecords.observation(audit);}
    Map<String,Object> pending(Map<String,Object> audit){return ObservationWire.scopedObservation(map("scope",audit.get("scope"),"revision",audit.get("revision"),"captureLink","pending_capture","captureReceivedAt",null));}
    void acceptCapture(Map<String,Object> audit,String now,MysqlObservationAuditRepository selected){tx(now,ctx->intake.observations(ctx,a->{a.putCapture(object(audit.get("capture")));selected.access(ctx,b->{b.insertCapture(audit,100);return null;});return null;}));}
    long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    @Test void freshSchemaWritesImmutableFirstCaptureAndObservationAudits(){
        var capture=general(NOW);acceptCapture(capture,NOW,audits);var observation=observation(NOW);
        tx(NOW,ctx->intake.observations(ctx,a->{var record=map("scope",observation.get("scope"),"revision",observation.get("revision"),"captureLink","linked","captureReceivedAt",NOW);a.putObservation(record);audits.access(ctx,b->{b.insertObservation(observation,100);return null;});return null;}));
        var rebuilt=new MysqlObservationAuditRepository(jdbc,new MysqlCaptureStreamRepository(jdbc),new MysqlCaptureClockRepository(jdbc,new MysqlCaptureStreamRepository(jdbc)));
        assertEquals(capture,tx(LATER,ctx->rebuilt.access(ctx,a->a.capture("capture"))));assertEquals(observation,tx(LATER,ctx->rebuilt.access(ctx,a->a.observation("canonical"))));
    }
    @Test void deletedRequiredAuditAndMissingBoundaryFailClosed(){
        acceptCapture(general(NOW),NOW,audits);
        assertThrows(IllegalStateException.class,()->tx(LATER,ctx->{jdbc.update("DELETE FROM rhv_capture_assessment_audit");return audits.access(ctx,a->a.capture("capture"));}));
        assertThrows(IllegalStateException.class,()->tx(LATER,ctx->{jdbc.update("DELETE FROM rhv_assessment_legacy_boundary");return audits.access(ctx,a->a.capture("capture"));}));assertEquals(1,count("rhv_capture_assessment_audit"));
    }
    @Test void explicitLegacyWatermarkAllowsAbsenceAndNeverBackfills(){
        var capture=general(NOW);tx(NOW,ctx->intake.observations(ctx,a->{a.putCapture(object(capture.get("capture")));return null;}));
        // Test-only fixture of the marker a V9->V10 migration would have captured; not an upgrade test.
        jdbc.update("UPDATE rhv_assessment_legacy_boundary SET legacy_max_revision=(SELECT revision FROM rhv_intake_revision WHERE singleton=1) WHERE singleton=1");
        assertNull(tx(LATER,ctx->audits.access(ctx,a->a.capture("capture"))));
        assertThrows(IllegalStateException.class,()->tx(NOW,ctx->audits.access(ctx,a->{a.insertCapture(capture,100);return null;})));assertEquals(0,count("rhv_capture_assessment_audit"));
    }
    @Test void failureAfterAuditInsertRollsBackSourceAuditAndWatermark(){
        var failing=new MysqlObservationAuditRepository(jdbc,repository,clocks,at->{throw new IllegalStateException("injected_failure");});
        assertThrows(IllegalStateException.class,()->acceptCapture(general(NOW),NOW,failing));assertEquals(0,count("rhv_capture"));assertEquals(0,count("rhv_capture_assessment_audit"));assertEquals(0,jdbc.queryForObject("SELECT revision FROM rhv_intake_revision",Long.class));
        acceptCapture(general(NOW),NOW,audits);
    }
    @Test void aliasDuplicateAndLaterCaptureLinkKeepOriginalRegistryAndRevision(){
        var observation=observation(NOW);tx(NOW,ctx->intake.observations(ctx,a->{a.putObservation(pending(observation));a.putObservationAlias("alias","canonical");audits.access(ctx,b->{b.insertObservation(observation,100);return null;});return null;}));
        var capture=general(LATER);tx(LATER,ctx->intake.observations(ctx,a->{a.putCapture(object(capture.get("capture")));a.putObservation(map("scope",observation.get("scope"),"revision",observation.get("revision"),"captureLink","linked","captureReceivedAt",LATER));audits.access(ctx,b->{b.insertCapture(capture,100);return null;});return null;}));
        assertEquals(observation,tx(LATER,ctx->audits.access(ctx,a->a.observation("canonical"))));assertThrows(IllegalStateException.class,()->tx(LATER,ctx->audits.access(ctx,a->a.observation("alias"))));assertEquals(1,count("rhv_observation_assessment_audit"));
    }
    @Test void originalPolicyCannotBeReplacedAndScalarDamageIsNotLegacy(){
        var capture=general(NOW);acceptCapture(capture,NOW,audits);var changed=ObservationAuditRecordsTest.mutable(capture);changed.put("assessmentPolicyVersion","v2");object(changed.get("policy")).put("version","v2");
        assertThrows(IllegalStateException.class,()->tx(LATER,ctx->audits.access(ctx,a->{a.insertCapture(changed,100);return null;})));
        for(String sql:List.of("UPDATE rhv_capture_assessment_audit SET assessment_policy_version='damaged'","UPDATE rhv_capture_assessment_audit SET record_json=JSON_SET(record_json,'$.capture.submission.captureId','other')","UPDATE rhv_capture_assessment_audit SET assessed_at_ms=assessed_at_ms+1"))
            assertThrows(RuntimeException.class,()->tx(LATER,ctx->{jdbc.update(sql);return audits.access(ctx,a->a.capture("capture"));}));
        assertEquals(capture,tx(LATER,ctx->audits.access(ctx,a->a.capture("capture"))));
    }
    @Test void knownClockAndStreamReferencesRemainHistoricalAfterReconnect(){
        var challenge=clockFixture.issue("challenge");var receipt=clockFixture.commit(challenge,"commit","recorded",CaptureClockMysqlTest.ASSESSED);
        var stream=tx(LATER,ctx->repository.access(ctx,a->a.byId("stream")));var raw=new LinkedHashMap<>(object(general(LATER).get("capture")));var sub=new LinkedHashMap<>(object(raw.get("submission")));sub.put("sessionId","session");sub.put("captureStreamId","stream");sub.put("capturedAt",plus(NOW,10));sub.put("clockSyncId","sync-commit");sub.put("clockUncertaintyMs",500L);
        var policy=new ObservationCaptureAssessment.Policy("assessment-v1",3000,1);var decision=ObservationCaptureAssessment.assess(sub,"account",LATER,stream,plus(NOW,300),receipt,policy);
        var result=decision.assessment();var stored=ObservationWire.storedCapture(map("submission",sub,"receivedAt",LATER,"associationStatus",result.get("associationStatus"),"assignmentRevision",result.get("assignmentRevision"),"timeTrust",result.get("timeTrust")));
        var audit=ObservationAuditRecords.capture(map("schemaVersion",1L,"accountId","account","assessmentPolicyVersion","assessment-v1","assessedAt",LATER,"capture",stored,"knownCaptureStreamId",decision.captureStreamId(),"knownClockSyncId",decision.clockSyncId(),"evidence",decision.evidence(),"policy",map("version","assessment-v1","maxUncertaintyMs",3000,"frameTimingBudgetMs",1)));
        acceptCapture(audit,LATER,audits);
        jdbc.update("UPDATE rhv_device_connection_version SET is_current=FALSE,closed_at_ms=? WHERE is_current=TRUE AND connection_id='connection'",
                java.time.Instant.parse(LATER).toEpochMilli());
        jdbc.update("""
                INSERT INTO rhv_device_connection_version
                    (connection_id,revision,device_id,auth_session_key,auth_version,connected_at,expires_at)
                SELECT connection_id,2,device_id,auth_session_key,auth_version,?,?
                FROM rhv_device_connection_version WHERE connection_id='connection' AND revision=1
                """,at(LATER),at(plus(NOW,900)));
        assertEquals(audit,tx(LATER,ctx->audits.access(ctx,a->a.capture("capture"))));
    }
    @Test void auditCapacityFailureRollsBackSecondCaptureWithoutDiscardingFirst(){
        acceptCapture(general(NOW),NOW,audits);var second=ObservationAuditRecordsTest.mutable(general(NOW));object(object(second.get("capture")).get("submission")).put("captureId","second");
        assertThrows(IllegalStateException.class,()->tx(NOW,ctx->intake.observations(ctx,a->{a.putCapture(object(second.get("capture")));audits.access(ctx,b->{b.insertCapture(second,1);return null;});return null;})));
        assertEquals(1,count("rhv_capture"));assertEquals(1,count("rhv_capture_assessment_audit"));assertEquals(general(NOW),tx(LATER,ctx->audits.access(ctx,a->a.capture("capture"))));
    }
    @Test void concurrentExactInsertionReturnsOneAuditWithoutReplacingIt() throws Exception {
        var first=general(NOW);acceptCapture(first,NOW,audits);var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try{var one=pool.submit(()->tx(LATER,ctx->audits.access(ctx,a->{a.insertCapture(first,100);return a.capture("capture");})));var two=pool.submit(()->tx(LATER,ctx->audits.access(ctx,a->{a.insertCapture(first,100);return a.capture("capture");})));assertEquals(first,one.get(15,java.util.concurrent.TimeUnit.SECONDS));assertEquals(first,two.get(15,java.util.concurrent.TimeUnit.SECONDS));assertEquals(1,count("rhv_capture_assessment_audit"));}
        finally{pool.shutdownNow();}
    }
}
