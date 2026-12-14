package com.runnershigh.service.observations;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.observations.CaptureStreamMysqlTest.*;

/** Actual MySQL tests prepared offline, not an authentication or public API fixture.
 * Reuses the existing stream test's real SQL seed and private Context fixture explicitly. */
@Testcontainers
class CaptureClockMysqlTest {
    @Container static final MySQLContainer MYSQL=CaptureStreamMysqlTest.MYSQL;
    static final String ASSESSED="2026-11-04T03:00:00.200Z";
    static final ObservationClockCalibration.Policy POLICY=new ObservationClockCalibration.Policy("clock-v1",5000,5000,2,300000,5000,1,100);
    MysqlCaptureClockRepository clocks;
    @BeforeAll static void setup(){CaptureStreamMysqlTest.setup();}
    @AfterAll static void close(){CaptureStreamMysqlTest.close();}
    @BeforeEach void seed(){
        var fixture=new CaptureStreamMysqlTest();fixture.seed();fixture.issue("stream-request","stream");
        clocks=new MysqlCaptureClockRepository(jdbc,repository);
    }
    <T>T access(MysqlCaptureClockRepository selected,String now,Function<MysqlCaptureClockRepository.Access,T> action){return transaction.execute(status->{jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE",Long.class);return selected.access(context("observation.write",now),action);});}
    <T>T access(String now,Function<MysqlCaptureClockRepository.Access,T> action){return access(clocks,now,action);}
    static Map<String,Object> challenge(String id){
        byte[] bytes=new byte[32];Arrays.fill(bytes,(byte)id.hashCode());String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        var request=ObservationCaptureClockWire.probeRequest(map("schemaVersion",1L,"requestId","probe-"+id,"facilityId","facility","studentId","student","deviceId","device","captureStreamId","stream","clientClockGeneration","generation","clientSentWallAt",NOW,"clientSentMonoMs",100L));
        var challenge=ObservationCaptureClockWire.challenge(map("schemaVersion",1L,"requestId","probe-"+id,"challengeId",id,"captureStreamId","stream","clientClockGeneration","generation","serverReceivedAt",NOW,"serverSentAt",NOW,"expiresAt",plus(NOW,30),"nonce",nonce));
        return CaptureClockRecords.challenge(map("accountId","account","request",request,"challenge",challenge,"authSessionKeyHash",HASH,"bindingRevision","binding-v1:stream","policy",CaptureClockRecords.policySnapshot(POLICY)));
    }
    Map<String,Object> issue(String id){var stored=challenge(id);return access(NOW,a->{a.insertChallenge(stored,100);return stored;});}
    static Map<String,Object> receipt(Map<String,Object> stored,String requestId,String outcome,String assessed){
        var ch=object(stored.get("challenge"));var req=ObservationCaptureClockWire.commitRequest(map("schemaVersion",1L,"requestId",requestId,"facilityId","facility","studentId","student","deviceId","device","captureStreamId","stream","challengeId",ch.get("challengeId"),"nonce",ch.get("nonce"),"clientClockGeneration","generation","clientReceivedWallAt",ASSESSED,"clientReceivedMonoMs",300L));
        Object measurement=null;
        if(outcome.equals("recorded")){
            var value=ObservationClockCalibration.calibrate(POLICY,new ObservationClockCalibration.Exchange(NOW,NOW,assessed,plus(NOW,30),plus(NOW,300),NOW,ASSESSED,100,300));
            measurement=ObservationCaptureClockWire.measurement(map("schemaVersion",1L,"clockSyncId","sync-"+requestId,"captureStreamId","stream","clientClockGeneration","generation","clientReceivedMonoMs",value.clientReceivedMonoMs(),"estimatedServerAtClientReceive",value.estimatedServerAtClientReceive(),"uncertaintyMs",value.uncertaintyMs(),"validFrom",value.validFrom(),"validUntil",value.validUntil(),"policyVersion",value.policyVersion(),"maxDriftPpm",value.maxDriftPpm()));
        }
        return CaptureClockRecords.receipt(map("accountId","account","request",req,"outcome",outcome,"measurement",measurement,"serverAssessedAt",assessed,"authSessionKeyHash",HASH,"bindingRevision","binding-v1:stream","policyVersion","clock-v1","bindingEndAtAssessment",plus(NOW,300)));
    }
    Map<String,Object> commit(Map<String,Object> ch,String id,String outcome,String now){var stored=receipt(ch,id,outcome,now);return access(now,a->{var prior=a.receiptForChallenge(text(object(ch.get("challenge")),"challengeId"));if(prior!=null)return prior;a.insertReceipt(stored,100);return stored;});}
    static String text(Map<String,Object> value,String key){return (String)value.get(key);}
    long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}

    @Test void freshMigrationAndImmutableExactRetryPreserveOriginalPolicyAndS4(){
        var challenge=issue("challenge");var first=commit(challenge,"commit","recorded",ASSESSED);
        var rebuilt=new MysqlCaptureClockRepository(jdbc,new MysqlCaptureStreamRepository(jdbc));
        assertEquals(first,access(rebuilt,LATER,a->a.byCommitRequest("commit")));
        assertEquals(first,access(rebuilt,LATER,a->a.bySyncId("sync-commit")));
        assertEquals(challenge,access(LATER,a->a.byProbeRequest("probe-challenge")));
        assertThrows(UnsupportedOperationException.class,()->object(first.get("measurement")).put("policyVersion","new-policy"));
        assertEquals(1,count("rhv_capture_clock_exchange WHERE consumed_request_id IS NOT NULL"));
    }
    @Test void eachTerminalRejectionConsumesOnceAndPersistsWithoutProfile(){
        for(String outcome:List.of("invalid_measurement","stream_inactive")){
            var ch=issue(outcome);String now=outcome.equals("invalid_measurement")?plus(NOW,31):ASSESSED;
            var first=commit(ch,"commit-"+outcome,outcome,now);
            assertEquals(first,access(LATER,a->a.receiptForChallenge(outcome)));
            assertNull(first.get("measurement"));assertEquals(first,commit(ch,"different-"+outcome,outcome,now));
            assertThrows(IllegalStateException.class,()->access(now,a->{a.insertReceipt(receipt(ch,"forced-"+outcome,outcome,now),100);return null;}));
        }
        assertEquals(2,count("rhv_capture_clock_exchange WHERE consumed_request_id IS NOT NULL"));
    }
    @Test void competingNonceConsumptionSerializesToOneFirstReceipt() throws Exception {
        var ch=issue("challenge");var pool=Executors.newFixedThreadPool(4);
        try{var tasks=new ArrayList<Future<Map<String,Object>>>();for(int i=0;i<8;i++){final int index=i;tasks.add(pool.submit(()->commit(ch,"commit-"+index,"recorded",ASSESSED)));}
            Map<String,Object> first=null;for(var task:tasks){var value=task.get(15,TimeUnit.SECONDS);if(first==null)first=value;else assertEquals(first,value);}assertEquals(1,count("rhv_capture_clock_exchange WHERE consumed_request_id IS NOT NULL"));
        }finally{pool.shutdownNow();}
    }
    @Test void responseLossUsesOriginalReceiptAcrossRepositoryReconstruction(){
        var ch=issue("challenge");var first=commit(ch,"commit","recorded",ASSESSED);
        // Simulated lost application response after TX returns; storage has committed exactly once.
        clocks=new MysqlCaptureClockRepository(jdbc,new MysqlCaptureStreamRepository(jdbc));
        assertEquals(first,access(LATER,a->a.byCommitRequest("commit")));assertEquals(1,count("rhv_capture_clock_exchange WHERE consumed_request_id IS NOT NULL"));
    }
    @Test void failureBetweenReceiptAndAnchorOrAfterAnchorRollsBackBoth(){
        var ch=issue("challenge");
        for(String stage:List.of("receipt","consumption")){
            var failing=new MysqlCaptureClockRepository(jdbc,repository,point->{if(point.equals(stage))throw new IllegalStateException("injected_failure");});
            assertThrows(IllegalStateException.class,()->access(failing,ASSESSED,a->{a.insertReceipt(receipt(ch,"commit","recorded",ASSESSED),100);return null;}));
            assertEquals(0,count("rhv_capture_clock_exchange WHERE consumed_request_id IS NOT NULL"));assertNull(jdbc.queryForObject("SELECT consumed_request_id FROM rhv_capture_clock_exchange",String.class));assertEquals(ch,access(NOW,a->a.byChallenge("challenge")));
        }
        assertEquals("recorded",commit(ch,"commit","recorded",ASSESSED).get("outcome"));
    }
    @Test void deletedReceiptAndScalarOrJsonCorruptionAreNeverUnused(){
        var ch=issue("challenge");commit(ch,"commit","recorded",ASSESSED);
        for(String sql:List.of("UPDATE rhv_capture_clock_exchange SET receipt_record_json=NULL","UPDATE rhv_capture_clock_exchange SET consumed_request_id='other'","UPDATE rhv_capture_clock_exchange SET consumed_at_ms=consumed_at_ms+1","UPDATE rhv_capture_clock_exchange SET nonce_digest=REPEAT('0',64)","UPDATE rhv_capture_clock_exchange SET receipt_record_json=JSON_SET(receipt_record_json,'$.request.requestId','other')","UPDATE rhv_capture_clock_exchange SET receipt_record_json=JSON_SET(receipt_record_json,'$.measurement.policyVersion','changed')","UPDATE rhv_capture_clock_exchange SET base_at_ms=base_at_ms+1")){
            assertThrows(RuntimeException.class,()->transaction.execute(status->{jdbc.update(sql);return clocks.access(context("observation.write",LATER),a->a.receiptForChallenge("challenge"));}));
        }
        assertNotNull(access(LATER,a->a.byCommitRequest("commit")));
        assertThrows(org.springframework.dao.DataAccessException.class,()->transaction.execute(status->{jdbc.update("UPDATE rhv_capture_clock_exchange SET receipt_record_json=NULL");return clocks.access(context("observation.write",LATER),a->a.byCommitRequest("commit"));}));
    }
    @Test void streamRenewalShortensCurrentEndWithoutRewritingFirstProfile(){
        var ch=issue("challenge");var first=commit(ch,"commit","recorded",ASSESSED);
        replaceConnection(2,at(LATER),at(plus(NOW,900)),null,null);
        assertEquals(first,access(LATER,a->a.bySyncId("sync-commit")));
        assertEquals(plus(NOW,300),object(first.get("measurement")).get("validUntil"));
    }
    @Test void wrongNonceGenerationAndCapacityCannotConsumeChallenge(){
        var ch=issue("challenge");var first=receipt(ch,"commit","recorded",ASSESSED);
        for(String key:List.of("nonce","clientClockGeneration")){
            var request=new LinkedHashMap<>(object(first.get("request")));request.put(key,key.equals("nonce")?Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]):"other-generation");
            // Ensure the replacement nonce differs even when fixture bytes are zero.
            if(request.get(key).equals(object(first.get("request")).get(key)))request.put(key,"B".repeat(42)+"A");
            var changed=new LinkedHashMap<>(first);changed.put("request",request);
            assertThrows(IllegalStateException.class,()->access(ASSESSED,a->{a.insertReceipt(changed,100);return null;}));
        }
        assertThrows(IllegalStateException.class,()->access(ASSESSED,a->{a.insertReceipt(first,0);return null;}));
        assertEquals(0,count("rhv_capture_clock_exchange WHERE consumed_request_id IS NOT NULL"));assertNull(access(ASSESSED,a->a.receiptForChallenge("challenge")));
    }
}
