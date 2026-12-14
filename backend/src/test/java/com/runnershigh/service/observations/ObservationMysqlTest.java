package com.runnershigh.service.observations;

import com.runnershigh.service.access.*;
import com.zaxxer.hikari.*;
import java.lang.reflect.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Real storage tests, prepared offline. Authority Context is a test fixture, not a login/device test. */
@Testcontainers
class ObservationMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("observation_store").withUsername("test").withPassword("test").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static HikariDataSource data;static JdbcTemplate jdbc;static TransactionTemplate transaction;static MysqlObservationRepository repository;
    static final String NOW="2026-11-03T03:00:00.000Z", LATER="2026-11-03T03:01:00.000Z";
    @BeforeAll static void setup() {
        var config=new HikariConfig();config.setJdbcUrl(MYSQL.getJdbcUrl());config.setUsername(MYSQL.getUsername());config.setPassword(MYSQL.getPassword());config.setMaximumPoolSize(2);config.setConnectionTimeout(5000);
        data=new HikariDataSource(config);jdbc=new JdbcTemplate(data);transaction=new TransactionTemplate(new DataSourceTransactionManager(data));repository=new MysqlObservationRepository(jdbc);Flyway.configure().dataSource(data).target("44").load().migrate();
    }
    @AfterAll static void close(){if(data!=null)data.close();}
    @BeforeEach void seed() {
        for(String table:List.of("rhv_intake_event_commit","rhv_observation_state","rhv_observation_alias","rhv_observation","rhv_observation_key","rhv_capture","rhv_study_event","rhv_study_session","rhv_device_receipt","rhv_device_connection_version","rhv_device_registration","rhv_device_enrollment","rhv_access_grant","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_intake_revision SET revision=0 WHERE singleton=1");
        jdbc.update("INSERT INTO rhv_account VALUES ('account-a','student.a','fixture','active',1,?)",Timestamp.from(Instant.parse(NOW)));
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility-a','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility-a','Student','active'),('student-b','facility-a','Other','active')");
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES ('enrollment',?,?,?,NULL)","a".repeat(64),Timestamp.from(Instant.parse(NOW)),Timestamp.from(Instant.parse(NOW).plusSeconds(3600)));
        for(String suffix:List.of("a","b"))jdbc.update("INSERT INTO rhv_device_registration VALUES (?, 'enrollment','account-a','facility-a',?,?,1,?,?,NULL)","fixture-device-"+suffix,"student-"+suffix,"registration-"+suffix,Timestamp.from(Instant.parse(NOW)),Timestamp.from(Instant.parse(NOW).plusSeconds(3600)));
    }
    // Private constructor use is confined to test source; it deliberately does not claim authentication.
    static SessionBoundTransactions.Context context(String action,String student,String now) {
        try {
            var allowed=(AccessDecision.Allowed)AccessDecision.students("account-a","directory-v1","facility-a",List.of(student));
            var authority=new SessionBoundTransactions(null,null,null,null,jdbc,Clock.fixed(Instant.parse(now),ZoneOffset.UTC));
            Class<?> validation=Class.forName("com.runnershigh.service.access.SessionBoundTransactions$Validation");var v=validation.getDeclaredConstructors()[0];v.setAccessible(true);
            Object checked=v.newInstance(Instant.parse(now).plusSeconds(600),allowed);
            var constructor=SessionBoundTransactions.Context.class.getDeclaredConstructors()[0];constructor.setAccessible(true);
            return (SessionBoundTransactions.Context)constructor.newInstance(authority,new DirectoryTransactions.Context(1,Instant.parse(now),allowed),"fixture-session",action,checked);
        }catch(ReflectiveOperationException failure){throw new IllegalStateException(failure);}
    }
    <T>T obs(MysqlObservationRepository selected,String student,String now,Function<ObservationTransaction,T> operation) {return transaction.execute(status->selected.observations(context("observation.write",student,now),operation));}
    <T>T obs(String now,Function<ObservationTransaction,T> operation){return obs(repository,"student-a",now,operation);}
    MysqlObservationRepository.Snapshot snapshot(String cutoff,Long watermark){return transaction.execute(status->repository.asOf("facility-a","student-a","capture",cutoff,watermark));}
    static Map<String,Object> fixture(String name) {
        try(var input=ObservationMysqlTest.class.getResourceAsStream("/observation-golden.json")) {
            var root=object(json(Objects.requireNonNull(input).readAllBytes()));
            for(Object item:(List<?>)root.get("wireCases")) {var c=object(item);if(Objects.equals(name,c.get("name")))return object(json(text(c,"rawJson")));}
            throw new IllegalStateException("fixture_missing");
        }catch(java.io.IOException failure){throw new IllegalStateException(failure);}
    }
    static String text(Map<String,Object> value,String field){return (String)value.get(field);}
    static Map<String,Object> capture(String received) {
        var c=new LinkedHashMap<>(fixture("capture-valid"));c.put("captureId","capture");c.put("sessionId",null);c.put("clockSyncId",null);c.put("clockUncertaintyMs",null);
        return ObservationWire.storedCapture(map("submission",c,"receivedAt",received,"associationStatus","outside_session","assignmentRevision",null,"timeTrust","unverified"));
    }
    static Map<String,Object> observation(String id,String received,String state,String captureReceived) {
        var s=new LinkedHashMap<>(fixture("observation-valid"));s.put("observationId",id);s.put("captureId","capture");s.put("focus",null);
        return ObservationWire.scopedObservation(map("scope",map("facilityId","facility-a","studentId","student-a","deviceId","fixture-device-a"),"revision",map("submission",s,"receivedAt",received,"compatibility","unverified"),"captureLink",state,"captureReceivedAt",captureReceived));
    }
    static Map<String,Object> state(Map<String,Object> original,String state,String receipt) {return map("scope",original.get("scope"),"revision",original.get("revision"),"captureLink",state,"captureReceivedAt",receipt);}
    long rows(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    @Test void payloadAliasAndFirstReceiptPersistAcrossRepositoryReconstruction() {
        var first=observation("canonical",NOW,"pending_capture",null);obs(NOW,tx->{tx.putObservation(first);tx.putObservationAlias("alias","canonical");return null;});
        var second=new MysqlObservationRepository(jdbc);obs(second,"student-a",LATER,tx->{assertEquals(first,tx.getObservation("alias"));assertEquals(first,tx.getObservationRevision("capture",1));assertThrows(UnsupportedOperationException.class,()->tx.getObservation("alias").put("scope",null));return null;});
        assertEquals(1,rows("rhv_observation"));assertEquals(1,rows("rhv_observation_alias"));assertEquals(NOW,object(snapshot(LATER,null).observations().getFirst().get("revision")).get("receivedAt"));
    }
    @Test void laterLinkAndQuarantineDoNotRewritePastCutoffOrWatermark() {
        var pending=observation("canonical",NOW,"pending_capture",null);var nextSubmission=new LinkedHashMap<>(object(object(pending.get("revision")).get("submission")));nextSubmission.put("observationId","second");nextSubmission.put("analysisRevision",2L);
        var second=map("scope",pending.get("scope"),"revision",map("submission",nextSubmission,"receivedAt",NOW,"compatibility","unverified"),"captureLink","pending_capture","captureReceivedAt",null);
        obs(NOW,tx->{tx.putObservation(pending);tx.putObservation(second);return null;});long first=snapshot(NOW,null).watermark();
        assertThrows(IllegalStateException.class,()->obs(LATER,tx->{tx.putCapture(capture(LATER));tx.putObservation(state(pending,"linked",LATER));return null;}));
        assertNull(snapshot(LATER,null).capture());
        obs(LATER,tx->{tx.putCapture(capture(LATER));tx.putObservation(state(pending,"linked",LATER));tx.putObservation(state(second,"linked",LATER));return null;});
        assertEquals("pending_capture",snapshot(NOW,null).observations().getFirst().get("captureLink"));assertNull(snapshot(NOW,null).capture());
        assertEquals("pending_capture",snapshot(LATER,first).observations().getFirst().get("captureLink"));assertNull(snapshot(LATER,first).capture());
        assertEquals("linked",snapshot(LATER,null).observations().getFirst().get("captureLink"));assertEquals(NOW,object(snapshot(LATER,null).observations().getFirst().get("revision")).get("receivedAt"));
        String last="2026-11-03T03:02:00.000Z";obs(last,tx->{tx.putObservation(state(pending,"scope_conflict",null));return null;});
        assertEquals("linked",snapshot(LATER,null).observations().getFirst().get("captureLink"));assertEquals("scope_conflict",snapshot(last,null).observations().getFirst().get("captureLink"));
    }
    @Test void sameMillisecondCommitsRemainDistinctAndQuarantineConflictCanCommit() {
        var pending=observation("canonical",NOW,"pending_capture",null);obs(NOW,tx->{tx.putObservation(pending);return null;});long first=snapshot(NOW,null).watermark();
        var result=obs(repository,"student-b",NOW,tx->{tx.putObservation(state(pending,"scope_conflict",null));return map("status","conflict","reason","identity_conflict");});
        assertEquals("conflict",result.get("status"));assertEquals("pending_capture",snapshot(NOW,first).observations().getFirst().get("captureLink"));assertEquals("scope_conflict",snapshot(NOW,null).observations().getFirst().get("captureLink"));
        assertThrows(IllegalStateException.class,()->obs(NOW,tx->{tx.putCapture(capture(NOW));tx.putObservation(state(pending,"linked",NOW));return null;}));assertNull(snapshot(NOW,null).capture());
    }
    @Test void eachWriteFailureRollsBackRevisionAndEveryPayloadEdge() {
        for(String stage:List.of("revision","observation_key","observation","observation_state","observation_anchor","alias_key","alias")) {
            var fail=new MysqlObservationRepository(jdbc,at->{if(stage.equals(at))throw new IllegalStateException("injected");});
            assertThrows(IllegalStateException.class,()->obs(fail,"student-a",NOW,tx->{tx.putObservation(observation("canonical",NOW,"pending_capture",null));tx.putObservationAlias("alias","canonical");return null;}));
            for(String table:List.of("rhv_observation_key","rhv_observation","rhv_observation_state","rhv_observation_alias"))assertEquals(0,rows(table),stage+" "+table);
            assertEquals(0,jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class));
        }
        assertThrows(IllegalStateException.class,()->transaction.execute(s->{repository.observations(context("observation.write","student-a",NOW),tx->{tx.putCapture(capture(NOW));return null;});throw new IllegalStateException("before_commit");}));assertEquals(0,rows("rhv_capture"));
    }
    @Test void parallelDuplicateAliasRetriesSerializeWithSmallConnectionPool() throws Exception {
        obs(NOW,tx->{tx.putObservation(observation("canonical",NOW,"pending_capture",null));return null;});var pool=Executors.newFixedThreadPool(4);
        try {
            var futures=new ArrayList<Future<?>>();for(int i=0;i<8;i++)futures.add(pool.submit(()->obs(NOW,tx->{tx.putObservationAlias("alias","canonical");return null;})));
            for(var future:futures)future.get(15,TimeUnit.SECONDS);assertEquals(1,rows("rhv_observation_alias"));assertEquals(2,rows("rhv_observation_key"));
        }finally{pool.shutdownNow();}
    }
    @Test void relevantJsonKeysOrHistoryCorruptionIsNeverEmptySuccess() {
        obs(NOW,tx->{tx.putObservation(observation("canonical",NOW,"pending_capture",null));tx.putObservationAlias("alias","canonical");return null;});
        for(String sql:List.of("UPDATE rhv_observation SET analysis_revision=2","UPDATE rhv_observation SET record_json=JSON_SET(record_json,'$.revision.submission.captureId','elsewhere')","UPDATE rhv_observation_key SET capture_id='elsewhere' WHERE observation_id='canonical'","DELETE FROM rhv_observation_state","UPDATE rhv_observation_state SET effective_at_ms=effective_at_ms+1","DELETE FROM rhv_observation_alias")) {
            assertThrows(IllegalStateException.class,()->transaction.execute(s->{jdbc.update(sql);repository.asOf("facility-a","student-a","capture",LATER,null);return null;}),sql);
            assertEquals(1,snapshot(LATER,null).observations().size());
        }
        obs(LATER,tx->{tx.putObservation(state(tx.getObservation("canonical"),"scope_conflict",null));return null;});
        assertThrows(IllegalStateException.class,()->transaction.execute(s->{jdbc.update("DELETE FROM rhv_observation_state WHERE capture_link='scope_conflict'");return repository.asOf("facility-a","student-a","capture",LATER,null);}));
        assertEquals("scope_conflict",snapshot(LATER,null).observations().getFirst().get("captureLink"));
    }
    @Test void modeScopeLifetimeAndFirstReceiptGuardsRunBeforeMutation() {
        assertThrows(IllegalStateException.class,()->repository.asOf("facility-a","student-a","capture",NOW,null));
        assertThrows(IllegalStateException.class,()->transaction.execute(s->repository.observations(context("study.write","student-a",NOW),tx->null)));
        ObservationTransaction[] escaped=new ObservationTransaction[1];obs(NOW,tx->{escaped[0]=tx;assertThrows(IllegalStateException.class,()->tx.putCapture(capture(LATER)));return null;});
        assertThrows(IllegalStateException.class,escaped[0]::receivedAt);
        assertThrows(IllegalStateException.class,()->obs(repository,"student-b",NOW,tx->{tx.putCapture(capture(NOW));return null;}));
        assertThrows(IllegalStateException.class,()->transaction.execute(s->repository.sessionEvents(context("study.write","student-a",NOW),tx->{tx.putCapture(capture(NOW));return null;})));
        assertEquals(0,rows("rhv_capture"));
    }
    @Test void anotherDatasourceTransactionCannotMakeThisRepositoryRunAutocommitSql() {
        var other=new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());
        var anotherTransaction=new TransactionTemplate(new DataSourceTransactionManager(other));
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var counting=new JdbcTemplate(data) {
            @Override public List<Map<String,Object>> queryForList(String sql) {calls.incrementAndGet();return super.queryForList(sql);}
            @Override public List<Map<String,Object>> queryForList(String sql,Object... arguments) {calls.incrementAndGet();return super.queryForList(sql,arguments);}
            @Override public int update(String sql,Object... arguments) {calls.incrementAndGet();return super.update(sql,arguments);}
        };
        var selected=new MysqlObservationRepository(counting);
        anotherTransaction.execute(s->{
            assertThrows(IllegalStateException.class,()->selected.asOf("facility-a","student-a","capture",NOW,null));
            assertThrows(IllegalStateException.class,()->selected.observations(context("observation.write","student-a",NOW),tx->{tx.putCapture(capture(NOW));return null;}));
            assertThrows(IllegalStateException.class,()->selected.sessionEvents(context("study.write","student-a",NOW),tx->null));
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(data));
            assertEquals(0,calls.get());return null;
        });
        assertEquals(0,rows("rhv_capture"));assertEquals(0,jdbc.queryForObject("SELECT revision FROM rhv_intake_revision WHERE singleton=1",Long.class));
    }
    @Test void genericEventsReuseV6LedgerAndCommandOwnedSessionsStayImmutable() {
        var base=new LinkedHashMap<>(fixture("event-valid"));base.put("eventId","event");base.put("sessionId","session");base.put("deviceId","fixture-device-a");base.put("receivedAt",NOW);base.put("timeTrust","unverified");
        var first=ObservationWire.event(base);
        transaction.execute(s->repository.sessionEvents(context("study.write","student-a",NOW),tx->{tx.putSessionEvent(first);assertEquals(first,tx.getSessionEvent("event",1));return null;}));
        assertEquals(1,rows("rhv_study_event"));assertEquals(1,rows("rhv_intake_event_commit"));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_session WHERE is_current",Long.class));
        var command=com.runnershigh.service.study.StudyWire.command(map("schemaVersion",1L,"facilityId","facility-a","studentId","student-a","deviceId","fixture-device-a","clientInstanceId","tab","commandId","command","kind","start","expectedRevision",0L,"sessionId",null));
        transaction.execute(s->{
            var initial=com.runnershigh.service.study.StudyWire.initial(command);
            var outcome=com.runnershigh.service.study.StudyTransition.decide(initial,command,NOW,null,"account-a","command-session","command-event");
            new com.runnershigh.service.study.MysqlStudyRepository(jdbc).append(outcome.state(),outcome.event(),com.runnershigh.service.study.StudyWire.stored(map("accountId","account-a","command",command,"receipt",outcome.receipt())));return null;
        });
        var second=new LinkedHashMap<>(first);second.put("eventId","other-event");second.put("sessionId","command-session");second.put("sequence",2L);
        assertThrows(IllegalStateException.class,()->transaction.execute(s->repository.sessionEvents(context("study.write","student-a",NOW),tx->{assertTrue(tx.isCommandOwnedEvent("command-event"));assertTrue(tx.isCommandOwnedSession("command-session"));tx.putSessionEvent(ObservationWire.event(second));return null;})));
        assertEquals(2,rows("rhv_study_event"));
        assertThrows(IllegalStateException.class,()->transaction.execute(s->{jdbc.update("UPDATE rhv_study_event SET command_json=JSON_OBJECT() WHERE command_id IS NOT NULL");return repository.sessionEvents(context("study.write","student-a",NOW),tx->tx.getSessionEvent("command-event",1));}));
    }
}
