package com.runnershigh.service.observations;

import com.runnershigh.service.access.*;
import com.runnershigh.service.study.*;
import com.zaxxer.hikari.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Actual MySQL source prepared offline. Private authority Context is a fixture, not a login/device proof. */
@Testcontainers
class CaptureStreamMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("capture_stream_store").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static final String NOW="2026-11-04T03:00:00.000Z",LATER="2026-11-04T03:01:00.000Z",HASH="b".repeat(64);
    static HikariDataSource data;static JdbcTemplate jdbc;static TransactionTemplate transaction;static MysqlCaptureStreamRepository repository;
    static Timestamp at(String instant){return Timestamp.from(Instant.parse(instant));}
    static String plus(String instant,long seconds){return com.runnershigh.service.shared.ServiceTime.format(Instant.parse(instant).plusSeconds(seconds));}
    @BeforeAll static void setup(){setup(null);}
    static void setup(String target){var c=new HikariConfig();c.setJdbcUrl(MYSQL.getJdbcUrl());c.setUsername(MYSQL.getUsername());c.setPassword(MYSQL.getPassword());c.setMaximumPoolSize(2);c.setConnectionTimeout(5000);data=new HikariDataSource(c);jdbc=new JdbcTemplate(data);transaction=new TransactionTemplate(new DataSourceTransactionManager(data));repository=new MysqlCaptureStreamRepository(jdbc);var flyway=Flyway.configure().dataSource(data);if(target!=null)flyway.target(target);flyway.load().migrate();}
    @AfterAll static void close(){if(data!=null)data.close();}
    @BeforeEach void seed(){
        for(String table:List.of("rhv_capture_clock_exchange","rhv_capture_stream_binding","rhv_study_event","rhv_study_session","rhv_device_receipt","rhv_device_connection_version"))jdbc.update("DELETE FROM "+table);
        for(String table:List.of("rhv_device_registration","rhv_device_enrollment","rhv_access_grant WHERE grant_kind='membership'","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("INSERT INTO rhv_account VALUES ('account','student.login','fixture-only','active',1,?)",at(plus(NOW,-60)));
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student','active')");
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','membership','account','facility','student','student',?,NULL)",at(plus(NOW,-60)));
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES ('enrollment',?,?,?,NULL)","a".repeat(64),at(plus(NOW,-60)),at(plus(NOW,3600)));
        jdbc.update("INSERT INTO rhv_device_registration VALUES ('device','enrollment','account','facility','student','register',1,?,?,NULL)",at(plus(NOW,-60)),at(plus(NOW,3600)));
        jdbc.update("INSERT INTO rhv_device_connection_version (connection_id,device_id,auth_session_key,auth_version,revision,connected_at,expires_at,disconnected_at) VALUES ('connection','device',?,1,1,?,?,NULL)",HASH,at(plus(NOW,-30)),at(plus(NOW,600)));
        transaction.execute(status->{jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE",Long.class);
            var command=StudyWire.command(map("schemaVersion",1L,"commandId","start","kind","start","expectedRevision",0L,"sessionId",null,"facilityId","facility","studentId","student","deviceId","device","clientInstanceId","tab"));
            var outcome=StudyTransition.decide(StudyWire.initial(command),command,plus(NOW,-20),null,"account","session","event");
            new MysqlStudyRepository(jdbc).append(outcome.state(),outcome.event(),StudyWire.stored(map("accountId","account","command",command,"receipt",outcome.receipt())));return null;});
    }
    static SessionBoundTransactions.Context context(String action,String now){
        try {
            var allowed=(AccessDecision.Allowed)AccessDecision.students("account","directory-v1","facility",List.of("student"));
            var authority=new SessionBoundTransactions(null,null,null,null,jdbc,Clock.fixed(Instant.parse(now),ZoneOffset.UTC));
            Class<?> validation=Class.forName("com.runnershigh.service.access.SessionBoundTransactions$Validation");var vc=validation.getDeclaredConstructors()[0];vc.setAccessible(true);
            var checked=vc.newInstance(Instant.parse(now).plusSeconds(1200),allowed);var cc=SessionBoundTransactions.Context.class.getDeclaredConstructors()[0];cc.setAccessible(true);
            return (SessionBoundTransactions.Context)cc.newInstance(authority,new DirectoryTransactions.Context(1,Instant.parse(now),allowed),HASH,action,checked);
        }catch(ReflectiveOperationException failure){throw new IllegalStateException(failure);}
    }
    <T>T access(MysqlCaptureStreamRepository selected,String now,Function<MysqlCaptureStreamRepository.Access,T> action){return transaction.execute(status->{jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE",Long.class);return selected.access(context("observation.write",now),action);});}
    <T>T access(Function<MysqlCaptureStreamRepository.Access,T> action){return access(repository,NOW,action);}
    <T>T accessAt(String now,Function<MysqlCaptureStreamRepository.Access,T> action){return access(repository,now,action);}
    static Map<String,Object> request(String id){return ObservationCaptureStreamWire.request(map("schemaVersion",1L,"requestId",id,"facilityId","facility","studentId","student","deviceId","device","sessionId","session","sessionRevision",1L,"clientInstanceId","tab"));}
    static Map<String,Object> record(MysqlCaptureStreamRepository.Access a,String requestId,String streamId){
        var req=request(requestId);var facts=a.facts(req);var member=object(facts.get("membership"));var reg=object(facts.get("registration"));var conn=object(facts.get("connection"));var open=object(facts.get("opening"));
        var binding=ObservationCaptureStreamWire.binding(map("schemaVersion",1L,"captureStreamId",streamId,"bindingRevision","binding-v1:"+streamId,"facilityId","facility","studentId","student","deviceId","device","sessionId","session","sessionRevision",1L,"clientInstanceId","tab","issuedAt",a.now(),"validUntil",plus(a.now(),300)));
        return CaptureStreamRecords.stored(map("binding",binding,"accountId",a.accountId(),"request",req,"directoryVersion",a.directoryVersion(),"membershipId",member.get("membershipId"),"membershipValidFrom",member.get("validFrom"),"membershipValidUntil",member.get("validUntil"),
                "registrationRevision",reg.get("revision"),"registrationRegisteredAt",reg.get("registeredAt"),"registrationExpiresAt",reg.get("expiresAt"),"connectionId",conn.get("connectionId"),"connectionRevision",conn.get("revision"),"connectionAuthVersion",conn.get("authVersion"),"connectionConnectedAt",conn.get("connectedAt"),"connectionExpiresAt",conn.get("expiresAt"),"authSessionKeyHash",a.authSessionKeyHash(),"openingCommandId",open.get("commandId"),"openingEventId",open.get("eventId"),"openingEventRevision",1L,"openingSequence",open.get("sequence"),"policyVersion","fixture-v1"));
    }
    Map<String,Object> issue(String id,String stream){return access(a->{var prior=a.byRequest(id);if(prior!=null)return prior;var record=record(a,id,stream);a.insert(record,100);return record;});}
    long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    static void replaceConnection(long revision,Timestamp connected,Timestamp expires,Timestamp disconnected,Long authVersion) {
        Timestamp boundary=connected!=null?connected:disconnected;
        jdbc.update("""
                UPDATE rhv_device_connection_version SET is_current=FALSE,
                  closed_at_ms=CAST(UNIX_TIMESTAMP(LEAST(expires_at,COALESCE(?,expires_at)))*1000 AS SIGNED)
                WHERE connection_id='connection' AND is_current
                """,boundary);
        jdbc.update("""
                INSERT INTO rhv_device_connection_version
                (connection_id,revision,device_id,auth_session_key,auth_version,connected_at,expires_at,disconnected_at)
                SELECT connection_id,?,device_id,auth_session_key,COALESCE(?,auth_version),COALESCE(?,connected_at),
                       COALESCE(?,expires_at),?
                FROM rhv_device_connection_version WHERE connection_id='connection' AND revision=?
                """,revision,authVersion,connected,expires,disconnected,revision-1);
    }
    static void archiveCurrentConnection() {
        jdbc.update("""
                UPDATE rhv_device_connection_version SET is_current=FALSE,
                  closed_at_ms=CAST(UNIX_TIMESTAMP(LEAST(expires_at,COALESCE(disconnected_at,expires_at)))*1000 AS SIGNED)
                WHERE connection_id='connection' AND is_current
                """);
    }
    @Test void immutableReceiptPersistsAfterReconstructionAndCapacityIsAtomic(){
        var first=issue("request","stream");assertEquals(first,access(new MysqlCaptureStreamRepository(jdbc),NOW,a->a.byRequest("request")));
        assertThrows(UnsupportedOperationException.class,()->object(first.get("binding")).put("validUntil",LATER));
        assertThrows(IllegalStateException.class,()->access(a->{a.insert(record(a,"second","second"),1);return null;}));assertEquals(1,count("rhv_capture_stream_binding"));
    }
    @Test void renewedConnectionRetainsOldEpochAndDoesNotExtendOriginalReceipt(){
        var first=issue("request","stream");replaceConnection(2,at(LATER),at(plus(NOW,900)),null,null);
        assertEquals(1,count("rhv_device_connection_version WHERE NOT is_current"));assertEquals(first,accessAt(LATER,a->a.byId("stream")));assertEquals(LATER,accessAt(LATER,a->a.effectiveEnd(first)));
        assertEquals(plus(NOW,300),object(accessAt(LATER,a->a.byRequest("request")).get("binding")).get("validUntil"));
    }
    @Test void sameMillisecondRevisionIncreaseEndsOldEpochEvenWithoutChangedTimestamp(){
        replaceConnection(2,at(NOW),null,null,null);
        var first=issue("request","stream");replaceConnection(3,at(NOW),null,null,null);
        assertEquals(NOW,access(a->a.effectiveEnd(first)));assertEquals(2,count("rhv_device_connection_version WHERE NOT is_current"));
    }
    @Test void disconnectThenCleanupDeleteKeepsHistoricalBindingReadable(){
        var first=issue("request","stream");replaceConnection(2,null,null,at(LATER),null);archiveCurrentConnection();
        assertEquals(0,count("rhv_device_connection_version WHERE is_current"));assertEquals(2,count("rhv_device_connection_version WHERE NOT is_current"));assertEquals(first,accessAt(LATER,a->a.byRequest("request")));assertEquals(LATER,accessAt(LATER,a->a.effectiveEnd(first)));
        jdbc.update("DELETE FROM rhv_device_connection_version WHERE NOT is_current AND revision=1");assertThrows(IllegalStateException.class,()->accessAt(LATER,a->a.byRequest("request")));
    }
    @Test void bindingAndEpochMutationsRollbackTogetherAfterInjectedFailure(){
        var failing=new MysqlCaptureStreamRepository(jdbc,stage->{replaceConnection(2,at(LATER),null,null,null);throw new IllegalStateException("injected_failure");});
        assertThrows(IllegalStateException.class,()->access(failing,NOW,a->{a.insert(record(a,"request","stream"),100);return null;}));
        assertEquals(0,count("rhv_capture_stream_binding"));assertEquals(0,count("rhv_device_connection_version WHERE NOT is_current"));assertEquals(1,jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class));
    }
    @Test void relatedPayloadIndexesAndOpeningChainCorruptionAreNeverAbsence(){
        issue("request","stream");
        for(String sql:List.of("UPDATE rhv_capture_stream_binding SET capture_stream_id='moved'","UPDATE rhv_capture_stream_binding SET record_json=JSON_SET(record_json,'$.binding.studentId','other')","UPDATE rhv_study_event SET command_json=JSON_SET(command_json,'$.receipt.eventId','other')"))
            assertThrows(RuntimeException.class,()->transaction.execute(status->{jdbc.update(sql);return repository.access(context("observation.write",NOW),a->a.byRequest("request"));}));
        assertNotNull(access(a->a.byRequest("request")));
    }
    @Test void nextStudyCommandClosesStreamAndSignedLongAuthVersionRemainsExact(){
        jdbc.update("UPDATE rhv_account SET auth_version=?",Long.MAX_VALUE);replaceConnection(2,null,null,null,Long.MAX_VALUE);
        var first=issue("request","stream");assertEquals(Long.toString(Long.MAX_VALUE),first.get("connectionAuthVersion"));
        transaction.execute(status->{var repository=new MysqlStudyRepository(jdbc);var scope=map("facilityId","facility","studentId","student");var state=repository.readState(scope);
            var command=StudyWire.command(map("schemaVersion",1L,"commandId","pause","kind","pause","expectedRevision",1L,"sessionId","session","facilityId","facility","studentId","student","deviceId","device","clientInstanceId","tab"));
            var outcome=StudyTransition.decide(state,command,LATER,null,"account","unused","pause-event");repository.append(outcome.state(),outcome.event(),StudyWire.stored(map("accountId","account","command",command,"receipt",outcome.receipt())));return null;});
        assertEquals(LATER,accessAt(LATER,a->a.effectiveEnd(first)));
    }
    @Test void concurrentExactRequestRetriesHaveOneReceiptOnTwoConnectionPool() throws Exception {
        var pool=Executors.newFixedThreadPool(4);try{var tasks=new ArrayList<Future<Map<String,Object>>>();for(int i=0;i<8;i++){final int index=i;tasks.add(pool.submit(()->issue("same","stream-"+index)));}
            Map<String,Object> first=null;for(var task:tasks){var result=task.get(15,TimeUnit.SECONDS);if(first==null)first=result;else assertEquals(first,result);}assertEquals(1,count("rhv_capture_stream_binding"));
        }finally{pool.shutdownNow();}
    }
    @Test void wrongActionAndEscapedCallbackCannotReachStorage(){
        assertThrows(IllegalStateException.class,()->transaction.execute(status->repository.access(context("study.write",NOW),a->null)));
        var escaped=access(a->a);assertThrows(IllegalStateException.class,escaped::now);
    }
}
