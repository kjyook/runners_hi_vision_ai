package com.runnershigh.service.evidence;

import com.runnershigh.service.access.*;
import com.runnershigh.service.auth.*;
import com.zaxxer.hikari.*;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpSession;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real MySQL/authenticated transactions. Candidates here are repository fixtures, not intake/model evidence. */
@Testcontainers
class IntervalEvidenceMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("interval_evidence").withUsername("test").withPassword("fixture-only").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static HikariDataSource ds;static JdbcTemplate jdbc;static DataSourceTransactionManager manager;
    static final Instant NOW=Instant.parse("2026-11-18T01:00:00.000Z");
    static final byte[] IMAGE={(byte)255,(byte)216,(byte)255,(byte)255,(byte)217};
    @TempDir Path root;
    MutableClock clock;SessionBoundTransactions transactions;MysqlIntervalEvidenceRepository store;
    static class MutableClock extends Clock {
        volatile Instant value = NOW;
        boolean advanceOnRead;

        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() {
            var current = value;
            if (advanceOnRead) value = current.plusMillis(1);
            return current;
        }
    }
    @BeforeAll static void setup(){var config=new HikariConfig();config.setJdbcUrl(MYSQL.getJdbcUrl());config.setUsername(MYSQL.getUsername());config.setPassword(MYSQL.getPassword());config.setMaximumPoolSize(8);ds=new HikariDataSource(config);Flyway.configure().dataSource(ds).target("44").load().migrate();jdbc=new JdbcTemplate(ds);manager=new DataSourceTransactionManager(ds);}
    @AfterAll static void close(){if(ds!=null)ds.close();}
    @BeforeEach void seed(){
        for(String table:List.of("rhv_interval_evidence_selection","rhv_interval_evidence_day","rhv_evidence_request","rhv_evidence_asset","SPRING_SESSION_ATTRIBUTES","SPRING_SESSION","rhv_access_grant","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");jdbc.update("INSERT INTO rhv_facility VALUES('f','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES('s','f','Student','active')");
        for(int i=1;i<=4;i++){jdbc.update("INSERT INTO rhv_account VALUES(?,?,'fixture','active',1,?)","a"+i,"login"+i,Timestamp.from(NOW));if(i==1)jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,'f','student','s',?,NULL)","m"+i,"a"+i,Timestamp.from(NOW.minusSeconds(60)));jdbc.update("INSERT INTO SPRING_SESSION VALUES(?,?,?,?,691200,?,?)",uuid(i*2-1),uuid(i*2),NOW.toEpochMilli(),NOW.toEpochMilli(),NOW.plus(Duration.ofDays(8)).toEpochMilli(),"a1");}
        clock=new MutableClock();var access=new AccessService(jdbc,manager);var accounts=new AuthAccountRepository(jdbc);var policy=new AuthPolicy(Duration.ofDays(10),10,Duration.ofMinutes(1),100,2);
        transactions=new SessionBoundTransactions(new DirectoryTransactions(jdbc,access,accounts,policy,clock,manager),access,accounts,policy,jdbc,clock);store=new MysqlIntervalEvidenceRepository(jdbc);
    }
    static String uuid(int n){return "00000000-0000-0000-0000-"+String.format("%012d",n);}
    <T>T call(int account,Function<MysqlIntervalEvidenceRepository.Tx,T> operation){return transactions.executeConcurrent(new AccountPrincipal("a1","login1",1,NOW.minusSeconds(1)),new MockHttpSession(null,uuid(account*2)),"observation.write","f","s",ctx->store.access(ctx,"f","s",operation));}
    <T>T call(Function<MysqlIntervalEvidenceRepository.Tx,T> work){return call(1,work);}
    IntervalEvidenceAuthority.Candidate candidate(int n){return candidate(n,"phone_interaction_observed","episode-"+n);}
    IntervalEvidenceAuthority.Candidate candidate(int n,String reason,String episode){return new IntervalEvidenceAuthority.Candidate(map("facilityId","f","studentId","s","deviceId","d"+n,"captureId","c"+n,"evidenceId","e"+n,"contentHash",digest(IMAGE),"mimeType","image/jpeg","byteSize",IMAGE.length,"capturedAt",iso(NOW.minusSeconds(1).toEpochMilli()),"reason",reason,"episodeKey",episode),map("intervalId","i"+n,"revision",1,"batchId","b"+n,"contentHash","a".repeat(64)),"2026-11-18",n,"attention-fixture-v1");}
    Map<String,Object> reserve(int account,int n){return call(account,tx->tx.reserve(List.of(candidate(n)),"e"+n,"permit"+n));}
    static String digest(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception impossible){throw new IllegalStateException();}}
    @Test void concurrentDifferentDevicesAndSessionsShareOneStudentDayThreeSlots()throws Exception {
        var pool=Executors.newFixedThreadPool(8);var start=new CountDownLatch(1);var futures=new ArrayList<Future<Map<String,Object>>>();
        try{for(int n=0;n<8;n++){int item=n;futures.add(pool.submit(()->{start.await();return reserve(item%4+1,item);}));}start.countDown();int permitted=0;for(var f:futures){var r=f.get(30,TimeUnit.SECONDS);if(r.get("status").equals("permitted"))permitted++;else assertEquals("quota_full",r.get("reason"));}assertEquals(3,permitted);assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='reserved'",Integer.class));}
        finally{pool.shutdownNow();}
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_assessment_audit",Integer.class));
    }
    @Test void sameEpisodeIsExcludedAndUnusedReasonWinsBeforeTimeBucket(){
        var a=candidate(1);assertEquals("permitted",call(tx->tx.reserve(List.of(a),"e1","permit1")).get("status"));
        var duplicate=candidate(2,"phone_interaction_observed","episode-1");assertEquals("episode_selected",call(tx->tx.reserve(List.of(duplicate),"e2","permit2")).get("reason"));
        var phone=candidate(3);var rest=candidate(4,"desk_resting_observed","episode-4");
        assertEquals("other_candidate_preferred",call(tx->tx.reserve(List.of(phone,rest),"e3","permit3")).get("reason"));assertEquals("permitted",call(tx->tx.reserve(List.of(phone,rest),"e4","permit4")).get("status"));
    }
    @Test void reservationUsesOneClockInstantWhenTimeAdvancesDuringCreation() {
        clock.advanceOnRead = true;

        var result = reserve(1, 1);
        assertEquals("permitted", result.get("status"));
        var permit = object(result.get("permit"));
        assertEquals(IntervalEvidenceWire.RESERVATION_MS, ms(permit.get("expiresAt")) - ms(permit.get("requestedAt")));
        assertEquals(result, reserve(1, 1));
    }
    @Test void fixedExpiryFencesLateUploaderAndReleasesUnfinishedReservation(){
        var permit=object(reserve(1,1).get("permit"));var command=StudyIntervalEvidenceService.commandFor(permit);
        var old=call(tx->tx.begin(command));assertNotNull(old);clock.value=NOW.plusMillis(IntervalEvidenceWire.RESERVATION_MS);assertEquals("receipt_pending",call(tx->tx.release(command)).get("reason"));
        assertEquals(Boolean.TRUE,call(tx->tx.releaseExpiredUpload(old)));var retry=object(reserve(1,1).get("permit"));assertEquals(2,countValue(retry.get("fence")));assertEquals(120000,ms(retry.get("expiresAt"))-ms(retry.get("requestedAt")));
        assertNull(call(tx->tx.begin(command)));assertEquals("identity_conflict",call(tx->tx.receipt(command)).get("reason"));
    }
    @Test void responseLossAndFilePublicationCrashRecoverOriginalReceiptWithoutExtendingSevenDays()throws Exception{
        var blobs=new FileEvidenceBlobStore(root.toRealPath().resolve("photos"),clock,1024);
        var permit=object(reserve(1,1).get("permit"));var command=StudyIntervalEvidenceService.commandFor(permit);assertNotNull(call(tx->tx.begin(command)));
        var receipt=blobs.put(IntervalEvidenceWire.binding(permit),"image/jpeg",IMAGE,"server-fixture-v1",604800000);
        // Simulated process loss after durable file publication, before the metadata transaction.
        clock.value=NOW.plusSeconds(121);var restarted=new FileEvidenceBlobStore(root.toRealPath().resolve("photos"),clock,1024);var recovered=restarted.inspect(IntervalEvidenceWire.binding(permit));assertEquals(receipt,recovered);
        var ack=call(tx->tx.commit(command,recovered,"asset1",true));assertEquals("stored",ack.get("status"));assertEquals(ack,call(tx->tx.receipt(command)));assertEquals(ack,reserve(1,1));
        assertEquals(receipt,restarted.put(IntervalEvidenceWire.binding(permit),"image/jpeg",IMAGE,"server-fixture-v1",604800000));
        clock.value=NOW.plusMillis(604800000);assertTrue(restarted.deleteExpired(receipt));var tombstone=restarted.inspect(IntervalEvidenceWire.binding(permit));
        var retention=new MysqlEvidenceRetentionRepository(jdbc,manager);var due=new EvidenceRetentionService.Candidate("asset1",ms(receipt.serverExpiresAt()));assertNotNull(retention.closeDue("f",due,clock.instant(),false));assertTrue(retention.recordDeletion("f","asset1",tombstone));
        assertEquals(ack,call(tx->tx.receipt(command)));assertEquals("succeeded",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection WHERE permit_id='permit1'",String.class));
        assertEquals("permitted",reserve(1,2).get("status"));assertEquals("permitted",reserve(1,3).get("status"));assertEquals("quota_full",reserve(1,4).get("reason"));
    }
    @Test void foreignAccountWrongDeviceAndChangedHashCannotReusePermit(){
        var p=object(reserve(1,1).get("permit"));var cmd=StudyIntervalEvidenceService.commandFor(p);jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE membership_id='m1'",Timestamp.from(NOW.plusSeconds(1)));
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','replacement','a2','f','student','s',?,NULL)",Timestamp.from(NOW.plusSeconds(1)));jdbc.update("UPDATE SPRING_SESSION SET PRINCIPAL_NAME='a2' WHERE SESSION_ID=?",uuid(4));clock.value=NOW.plusSeconds(2);
        var foreign=transactions.executeConcurrent(new AccountPrincipal("a2","login2",1,NOW.minusSeconds(1)),new MockHttpSession(null,uuid(4)),"observation.write","f","s",ctx->store.access(ctx,"f","s",tx->tx.receipt(cmd)));assertEquals("identity_conflict",foreign.get("reason"));
        jdbc.update("DELETE FROM rhv_access_grant WHERE membership_id='replacement'");jdbc.update("UPDATE rhv_access_grant SET valid_until=NULL WHERE membership_id='m1'");
        var wrong=map("schemaVersion",1,"scope",map("facilityId","f","studentId","s","deviceId","other"),"permitId","permit1","fence",1);assertEquals("identity_conflict",call(tx->tx.release(wrong)).get("reason"));
        var changed=new LinkedHashMap<>(candidate(1).value());changed.put("contentHash","b".repeat(64));var c=new IntervalEvidenceAuthority.Candidate(changed,candidate(1).source(),"2026-11-18",1,"attention-fixture-v1");assertEquals("identity_conflict",call(tx->tx.reserve(List.of(c),"e1","other-permit")).get("reason"));
    }
    @Test void replacementReleasesExpiredUncommittedFenceButPreservesDurableReceiptAndFirstSevenDays()throws Exception {
        var blobs=new FileEvidenceBlobStore(root.toRealPath().resolve("photos"),clock,1024);
        var original=object(reserve(1,1).get("permit"));var command=StudyIntervalEvidenceService.commandFor(original);
        var snapshot=call(tx->tx.begin(command));assertNotNull(snapshot);
        var receipt=blobs.put(IntervalEvidenceWire.binding(original),"image/jpeg",IMAGE,"server-fixture-v1",604800000);
        clock.value=NOW.plusSeconds(60); // Competing reservations must still be live when the original fixed TTL ends.
        assertEquals("permitted",reserve(2,2).get("status"));assertEquals("permitted",reserve(3,3).get("status"));assertEquals("quota_full",reserve(4,4).get("reason"));
        clock.value=NOW.plusMillis(IntervalEvidenceWire.RESERVATION_MS-1);
        assertEquals(Boolean.FALSE,call(2,tx->tx.releaseExpiredUpload(snapshot)));
        clock.value=NOW.plusMillis(IntervalEvidenceWire.RESERVATION_MS);
        assertEquals(receipt,blobs.inspect(IntervalEvidenceWire.binding(original)));
        assertEquals(Boolean.TRUE,call(2,tx->tx.releaseExpiredUpload(snapshot)));
        assertEquals(Boolean.FALSE,call(3,tx->tx.releaseExpiredUpload(snapshot))); // another recovery cannot refund twice
        var replacement=object(reserve(4,4).get("permit"));assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state<>'released'",Integer.class));
        assertEquals("permit_expired",call(tx->tx.commit(command,receipt,"late-old-asset",false)).get("reason"));
        assertEquals("permit_expired",call(tx->tx.commit(command,receipt,"late-recovery-asset",true)).get("reason"));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_asset",Integer.class));
        assertEquals(receipt,blobs.inspect(IntervalEvidenceWire.binding(original)));
        assertEquals(receipt,blobs.put(IntervalEvidenceWire.binding(original),"image/jpeg",IMAGE,"server-fixture-v1",604800000));
        assertEquals("released",call(tx->tx.release(StudyIntervalEvidenceService.commandFor(replacement))).get("status"));
        var retried=object(reserve(1,1).get("permit"));assertEquals(2,countValue(retried.get("fence")));
        var retryCommand=StudyIntervalEvidenceService.commandFor(retried);assertNotNull(call(tx->tx.begin(retryCommand)));
        var ack=object(call(tx->tx.commit(retryCommand,receipt,"reselected-asset",false)).get("ack"));
        assertEquals(receipt.storedAt(),ack.get("storedAt"));assertEquals(receipt.serverExpiresAt(),ack.get("serverExpiresAt"));
        assertEquals(604800000,ms(ack.get("serverExpiresAt"))-ms(ack.get("storedAt")));
        assertEquals("identity_conflict",call(tx->tx.commit(command,receipt,"old-fence-asset",true)).get("reason"));
        clock.value=NOW.plusMillis(2*IntervalEvidenceWire.RESERVATION_MS);
        var success=call(tx->tx.get((String)original.get("permitId"),false));assertEquals("succeeded",success.state());
        assertEquals(Boolean.FALSE,call(2,tx->tx.releaseExpiredUpload(success)));
        assertEquals(Boolean.FALSE,call(2,tx->tx.releaseExpiredUpload(snapshot)));
    }
    @Test void staleRecoverySnapshotCannotRefundConcurrentSuccessAndCurrentStudentAuthorityIsRequired()throws Exception {
        var blobs=new FileEvidenceBlobStore(root.toRealPath().resolve("photos"),clock,1024);
        var p=object(reserve(1,1).get("permit"));var command=StudyIntervalEvidenceService.commandFor(p);
        var snapshot=call(tx->tx.begin(command));var receipt=blobs.put(IntervalEvidenceWire.binding(p),"image/jpeg",IMAGE,"server-fixture-v1",604800000);
        clock.value=NOW.plusMillis(IntervalEvidenceWire.RESERVATION_MS);
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE membership_id='m1'",Timestamp.from(clock.instant().minusMillis(1)));
        assertThrows(org.springframework.security.access.AccessDeniedException.class,()->call(2,tx->tx.releaseExpiredUpload(snapshot)));
        assertEquals("uploading",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection WHERE permit_id=?",String.class,p.get("permitId")));
        jdbc.update("UPDATE rhv_access_grant SET valid_until=NULL WHERE membership_id='m1'");
        var ack=call(tx->tx.commit(command,receipt,"recovered-first",true));assertEquals("stored",ack.get("status"));
        assertEquals(Boolean.FALSE,call(2,tx->tx.releaseExpiredUpload(snapshot)));
        assertEquals(ack,call(tx->tx.receipt(command)));assertEquals("succeeded",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection WHERE permit_id=?",String.class,p.get("permitId")));
    }

    @Test void releasedCandidatesAdvanceRoundsAcrossReopenWithoutLosingRetriesOrOriginalSuccess()throws Exception {
        var first=candidate(1);var second=candidate(2,"desk_resting_observed","episode-2");var choices=List.of(first,second);
        assertEquals("other_candidate_preferred",call(tx->tx.reserve(choices,"e2","ignored")).get("reason"));var a=object(call(tx->tx.reserve(choices,"e1","permit1")).get("permit"));assertEquals("released",call(tx->tx.release(StudyIntervalEvidenceService.commandFor(a))).get("status"));
        var selectedB=call(tx->tx.reserve(choices,"e2","permit2"));assertEquals("permitted",selectedB.get("status"),selectedB.toString());var b=object(selectedB.get("permit"));assertEquals("released",call(tx->tx.release(StudyIntervalEvidenceService.commandFor(b))).get("status"));
        // Both files were unavailable. Recreating the repository must not forget the fair retry round.
        store=new MysqlIntervalEvidenceRepository(jdbc);var retryA=object(call(tx->tx.reserve(choices,"e1","ignored-a")).get("permit"));assertEquals(2,countValue(retryA.get("fence")));assertEquals("released",call(tx->tx.release(StudyIntervalEvidenceService.commandFor(retryA))).get("status"));
        var retryBResult=call(tx->tx.reserve(choices,"e2","ignored-b"));assertEquals("permitted",retryBResult.get("status"),retryBResult.toString());var retryB=object(retryBResult.get("permit"));assertEquals(b.get("permitId"),retryB.get("permitId"));assertEquals(2,countValue(retryB.get("fence")));assertNull(call(tx->tx.begin(StudyIntervalEvidenceService.commandFor(b))));
        var blobs=new FileEvidenceBlobStore(root.toRealPath().resolve("fallback"),clock,1024);var commandB=StudyIntervalEvidenceService.commandFor(retryB);assertNotNull(call(tx->tx.begin(commandB)));var fileB=blobs.put(IntervalEvidenceWire.binding(retryB),"image/jpeg",IMAGE,"server-fixture-v1",604800000);var ackB=call(tx->tx.commit(commandB,fileB,"fallback-b",false));assertEquals("stored",ackB.get("status"));
        // A transiently unavailable first file is still eligible once alternatives made progress.
        var recoveredA=object(call(tx->tx.reserve(choices,"e1","ignored-a2")).get("permit"));assertEquals(a.get("permitId"),recoveredA.get("permitId"));assertEquals(3,countValue(recoveredA.get("fence")));assertEquals(canonical(recoveredA),canonical(call(tx->tx.reserve(choices,"e1","ignored-active")).get("permit")));assertEquals(120000,ms(recoveredA.get("expiresAt"))-ms(recoveredA.get("requestedAt")));
        var commandA=StudyIntervalEvidenceService.commandFor(recoveredA);assertNotNull(call(tx->tx.begin(commandA)));var fileA=blobs.put(IntervalEvidenceWire.binding(recoveredA),"image/jpeg",IMAGE,"server-fixture-v1",604800000);var ackA=call(tx->tx.commit(commandA,fileA,"fallback-a",false));assertEquals("stored",ackA.get("status"));assertEquals("identity_conflict",call(tx->tx.commit(StudyIntervalEvidenceService.commandFor(a),fileA,"old-fence",true)).get("reason"));
        var duplicate=candidate(3,"phone_interaction_observed","episode-1");assertEquals("episode_selected",call(tx->tx.reserve(List.of(duplicate),"e3","duplicate")).get("reason"));
        var sameTime=new IntervalEvidenceAuthority.Candidate(candidate(4).value(),candidate(4).source(),"2026-11-18",1,"attention-fixture-v1");var newTime=candidate(5);assertEquals("other_candidate_preferred",call(tx->tx.reserve(List.of(sameTime,newTime),"e4","same-time")).get("reason"));assertEquals("permitted",call(tx->tx.reserve(List.of(sameTime,newTime),"e5","new-time")).get("status"));assertEquals("quota_full",reserve(1,6).get("reason"));
        store=new MysqlIntervalEvidenceRepository(jdbc);assertEquals(ackB,call(tx->tx.reserve(choices,"e2","ignored-success")));assertEquals(ackB,call(tx->tx.release(commandB)));assertEquals(ackA,call(tx->tx.receipt(commandA)));assertEquals(604800000,ms(object(ackB.get("ack")).get("serverExpiresAt"))-ms(object(ackB.get("ack")).get("storedAt")));assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state<>'released'",Integer.class));
    }
    @Test void expiredReservedPreferredYieldsToAlternativeButKeepsItsFencedRetry(){
        var choices=List.of(candidate(1),candidate(2,"desk_resting_observed","episode-2"));var first=object(call(tx->tx.reserve(choices,"e1","permit1")).get("permit"));clock.value=NOW.plusMillis(IntervalEvidenceWire.RESERVATION_MS);
        var alternative=call(tx->tx.reserve(choices,"e2","permit2"));assertEquals("permitted",alternative.get("status"),alternative.toString());assertEquals("permit_expired",call(tx->tx.receipt(StudyIntervalEvidenceService.commandFor(first))).get("reason"));var retry=object(call(tx->tx.reserve(choices,"e1","ignored")).get("permit"));assertEquals(2,countValue(retry.get("fence")));assertEquals(120000,ms(retry.get("expiresAt"))-ms(retry.get("requestedAt")));assertNull(call(tx->tx.begin(StudyIntervalEvidenceService.commandFor(first))));assertEquals("identity_conflict",call(tx->tx.receipt(StudyIntervalEvidenceService.commandFor(first))).get("reason"));
    }
}
