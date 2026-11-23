package com.runnershigh.service.study;

import com.zaxxer.hikari.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.study.StudyWire.*;

/** Actual MySQL persistence tests. Source prepared offline; execution is separately reported. */
@Testcontainers
class StudyMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("study_store").withUsername("test").withPassword("test").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static HikariDataSource data;static JdbcTemplate jdbc;static TransactionTemplate transaction;static MysqlStudyRepository repository;
    static final String NOW="2026-11-03T03:00:00.000Z";
    @BeforeAll static void setup() {
        var config=new HikariConfig();config.setJdbcUrl(MYSQL.getJdbcUrl());config.setUsername(MYSQL.getUsername());config.setPassword(MYSQL.getPassword());config.setMaximumPoolSize(2);config.setConnectionTimeout(5000);
        data=new HikariDataSource(config);jdbc=new JdbcTemplate(data);transaction=new TransactionTemplate(new DataSourceTransactionManager(data));repository=new MysqlStudyRepository(jdbc);Flyway.configure().dataSource(data).load().migrate();
    }
    @AfterAll static void close() { if(data!=null)data.close(); }
    @BeforeEach void seed() {
        for(String table:List.of("rhv_study_command","rhv_session_event_revision","rhv_session_event_identity","rhv_study_state","rhv_device_receipt","rhv_device_connection","rhv_device_registration","rhv_device_enrollment","rhv_membership","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("INSERT INTO rhv_account VALUES ('account','student.login','fixture','active',1,?)",Timestamp.from(Instant.parse(NOW)));
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student','active'),('other','facility','Other','active')");
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES ('enrollment',?, ?,?,NULL)","a".repeat(64),Timestamp.from(Instant.parse(NOW)),Timestamp.from(Instant.parse(NOW).plusSeconds(3600)));
        for(String student:List.of("student","other"))jdbc.update("INSERT INTO rhv_device_registration VALUES (?, 'enrollment','account','facility',?, ?,1,?,?,NULL)","device-"+student,student,"registration-"+student,Timestamp.from(Instant.parse(NOW)),Timestamp.from(Instant.parse(NOW).plusSeconds(3600)));
    }
    Map<String,Object> command(String id,String kind,long expected,String session) { return StudyWire.command(map("schemaVersion",1L,"facilityId","facility","studentId","student","deviceId","device-student","clientInstanceId","tab","commandId",id,"kind",kind,"expectedRevision",expected,"sessionId",session)); }
    <T>T locked(Supplier<T> op) { return transaction.execute(status->{jdbc.queryForObject("SELECT revision FROM rhv_directory_version WHERE singleton=1 FOR UPDATE",Long.class);return op.get();}); }
    StudyTransition.Outcome write(MysqlStudyRepository selected,Map<String,Object> command,String now) {
        return locked(()->{
            var state=selected.readState(scope(command));if(state==null)state=initial(command);
            var result=StudyTransition.decide(state,command,now,selected.readCommand(text(command,"commandId")),"account",UUID.randomUUID().toString(),UUID.randomUUID().toString());
            if(result.applied())selected.append(result.state(),result.event(),stored(map("accountId","account","command",command,"receipt",result.receipt())));return result;
        });
    }
    long countRows(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class); }
    @Test void stateEventReceiptPersistAcrossRepositoryReconstruction() {
        var first=write(repository,command("start","start",0,null),NOW);String session=text(first.receipt(),"sessionId");
        var second=write(new MysqlStudyRepository(jdbc),command("end","end",1,session),NOW);
        var duplicate=write(new MysqlStudyRepository(jdbc),command("start","start",0,null),NOW);
        assertEquals("duplicate",duplicate.result().get("status"));assertEquals(first.receipt().get("eventId"),duplicate.receipt().get("eventId"));
        var current=new LinkedHashMap<>(object(duplicate.result().get("snapshot")));current.remove("observedAt");StudyGoldenTest.same(second.state(),current);
        assertEquals(2,countRows("rhv_study_command"));assertEquals(2,countRows("rhv_session_event_identity"));assertEquals(2,countRows("rhv_session_event_revision"));assertEquals(1,countRows("rhv_study_state"));
    }
    @Test void everyWriteCheckpointFailureRollsBackAllFourTables() {
        for(String stage:List.of("state","event_identity","event_revision","command")) {
            var failing=new MysqlStudyRepository(jdbc,at->{if(at.equals(stage))throw new IllegalStateException("injected_failure");});
            assertThrows(IllegalStateException.class,()->write(failing,command("rollback-"+stage,"start",0,null),NOW));
            for(String table:List.of("rhv_study_state","rhv_study_command","rhv_session_event_identity","rhv_session_event_revision"))assertEquals(0,countRows(table),stage+" "+table);
        }
    }
    @Test void endedSessionHistoryCannotDisappearBehindLatestSession() {
        var first=write(repository,command("start","start",0,null),NOW);write(repository,command("end","end",1,text(first.receipt(),"sessionId")),NOW);write(repository,command("restart","start",2,null),NOW);
        jdbc.update("UPDATE rhv_session_event_revision SET record_json=JSON_SET(record_json,'$.reason.code','tampered') WHERE event_id=?",first.event().get("eventId"));
        assertThrows(StudyFailure.class,()->locked(()->repository.readState(map("facilityId","facility","studentId","student"))));assertEquals(3,countRows("rhv_study_command"));
    }
    @Test void stateIndexesAndReceiptJsonAreValidatedBidirectionally() {
        write(repository,command("start","start",0,null),NOW);
        for(String sql:List.of("UPDATE rhv_study_state SET revision=2","UPDATE rhv_study_command SET record_json=JSON_SET(record_json,'$.receipt.appliedRevision',2)","UPDATE rhv_session_event_revision SET occurred_at_ms=occurred_at_ms+1","UPDATE rhv_session_event_identity SET sequence=2")) {
            assertThrows(StudyFailure.class,()->transaction.execute(s->{jdbc.update(sql);repository.readState(map("facilityId","facility","studentId","student"));return null;}));
            assertNotNull(locked(()->repository.readState(map("facilityId","facility","studentId","student"))));
        }
    }
    @Test void missingCommandAndNewRevisionOfOwnedEventAreCorruption() {
        var first=write(repository,command("start","start",0,null),NOW);
        assertThrows(StudyFailure.class,()->transaction.execute(s->{jdbc.update("DELETE FROM rhv_study_command");repository.readState(map("facilityId","facility","studentId","student"));return null;}));
        assertThrows(StudyFailure.class,()->transaction.execute(s->{jdbc.update("INSERT INTO rhv_session_event_revision (event_id,event_revision,occurred_at_ms,received_at_ms,record_json) SELECT event_id,2,occurred_at_ms,received_at_ms,record_json FROM rhv_session_event_revision");repository.readState(map("facilityId","facility","studentId","student"));return null;}));
        assertEquals(1,countRows("rhv_study_command"));assertEquals(first.event().get("eventId"),jdbc.queryForObject("SELECT event_id FROM rhv_session_event_revision",String.class));
    }
    @Test void sameCommandEightTimesHasOneAtomicEventAndSevenDuplicates() throws Exception {
        var pool=Executors.newFixedThreadPool(4);try {
            var tasks=new ArrayList<Future<StudyTransition.Outcome>>();for(int i=0;i<8;i++)tasks.add(pool.submit(()->write(repository,command("same","start",0,null),NOW)));
            var statuses=new ArrayList<String>();for(var task:tasks)statuses.add(text(task.get(15,TimeUnit.SECONDS).result(),"status"));
            assertEquals(1,Collections.frequency(statuses,"applied"));assertEquals(7,Collections.frequency(statuses,"duplicate"));assertEquals(1,countRows("rhv_session_event_revision"));
        }finally{pool.shutdownNow();}
    }
    @Test void competingFirstStartsSerializeOnSameSmallPool() throws Exception {
        var pool=Executors.newFixedThreadPool(4);try {
            var tasks=new ArrayList<Future<StudyTransition.Outcome>>();for(int i=0;i<12;i++){int n=i;tasks.add(pool.submit(()->write(repository,command("different-"+n,"start",0,null),NOW)));}
            var statuses=new ArrayList<String>();for(var task:tasks)statuses.add(text(task.get(15,TimeUnit.SECONDS).result(),"status"));assertEquals(1,Collections.frequency(statuses,"applied"));assertEquals(11,Collections.frequency(statuses,"conflict"));assertEquals(1,countRows("rhv_study_command"));
        }finally{pool.shutdownNow();}
    }
    @Test void globalCommandCollisionReturnsOnlyCurrentStudentSnapshot() {
        write(repository,command("global","start",0,null),NOW);var other=new LinkedHashMap<>(command("global","start",0,null));other.put("studentId","other");other.put("deviceId","device-other");var result=write(repository,StudyWire.command(other),NOW);
        assertEquals("idempotency_conflict",result.result().get("reason"));assertEquals("other",object(result.result().get("snapshot")).get("studentId"));assertNull(object(result.result().get("snapshot")).get("session"));assertEquals(1,countRows("rhv_study_state"));
    }
    @Test void repositoryRefusesUseOutsideAuthorityTransaction() { assertThrows(StudyFailure.class,()->repository.readState(map("facilityId","facility","studentId","student"))); }
}
