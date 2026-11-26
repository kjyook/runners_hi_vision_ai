package com.runnershigh.service.access;

import com.runnershigh.service.auth.*;
import com.zaxxer.hikari.*;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.AuthenticationException;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;

/** Real MySQL/session/authority boundary, isolated from the later interval storage migration and HTTP login. */
@Testcontainers
class SessionBoundConcurrentTransactionsMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("interval_authority").withUsername("test").withPassword("fixture-only")
            .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static final Instant NOW=Instant.parse("2026-11-18T03:00:00Z");
    static HikariDataSource source;static JdbcTemplate jdbc;static DataSourceTransactionManager manager;
    static class MutableClock extends Clock {
        volatile Instant value=NOW;
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId ignored){return this;}
        public Instant instant(){return value;}
    }
    MutableClock clock;DirectoryTransactions directory;SessionBoundTransactions guard;
    final AccountPrincipal[] actors=new AccountPrincipal[2];final MockHttpSession[] sessions=new MockHttpSession[2];
    @BeforeAll static void setup(){
        var config=new HikariConfig();config.setJdbcUrl(MYSQL.getJdbcUrl());config.setUsername(MYSQL.getUsername());config.setPassword(MYSQL.getPassword());
        config.setMaximumPoolSize(3);config.setConnectionTimeout(5000);source=new HikariDataSource(config);
        // This test exercises the existing directory/session contract, independently of V18's storage implementation.
        Flyway.configure().dataSource(source).target("35").load().migrate();
        jdbc=new JdbcTemplate(source);manager=new DataSourceTransactionManager(source);
        jdbc.execute("CREATE TABLE rhv_concurrent_authority_probe (student_id VARCHAR(128) PRIMARY KEY,value_count INT NOT NULL) ENGINE=InnoDB");
    }
    @AfterAll static void close(){if(source!=null)source.close();}
    @BeforeEach void seed(){
        for(String table:List.of("rhv_concurrent_authority_probe","rhv_report_roster_history WHERE directory_revision>0","SPRING_SESSION_ATTRIBUTES","SPRING_SESSION","rhv_access_grant WHERE grant_kind='student_assignment'","rhv_access_grant WHERE grant_kind='membership'","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");
        for(int i=0;i<2;i++){
            String account="account-"+i,student="student-"+i,username="student."+i;
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",account,username,"fixture",Timestamp.from(NOW));
            jdbc.update("INSERT INTO rhv_student VALUES (?,'facility',?,'active')",student,"Fixture "+i);
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,'student',?,?,NULL)","membership-"+i,account,"facility",student,Timestamp.from(NOW.minusSeconds(60)));
            String primary=UUID.nameUUIDFromBytes(("primary-"+i).getBytes(StandardCharsets.UTF_8)).toString();
            String sid=UUID.nameUUIDFromBytes(("session-"+i).getBytes(StandardCharsets.UTF_8)).toString();
            jdbc.update("INSERT INTO SPRING_SESSION VALUES (?,?,?,?,?,?,?)",primary,sid,NOW.toEpochMilli(),NOW.toEpochMilli(),1800,NOW.plusSeconds(300).toEpochMilli(),account);
            actors[i]=new AccountPrincipal(account,username,1,NOW.minusSeconds(1));sessions[i]=new MockHttpSession(null,sid);
            jdbc.update("INSERT INTO rhv_concurrent_authority_probe VALUES (?,0)",student);
        }
        clock=new MutableClock();var accounts=new AuthAccountRepository(jdbc);var access=new AccessService(jdbc,manager);
        var policy=new AuthPolicy(Duration.ofHours(1),10,Duration.ofMinutes(1),100,3);
        directory=new DirectoryTransactions(jdbc,access,accounts,policy,clock,manager);guard=new SessionBoundTransactions(directory,access,accounts,policy,jdbc,clock);
    }
    <T>T call(int student,boolean concurrent,Function<SessionBoundTransactions.Context,T> work){
        return concurrent?guard.executeConcurrent(actors[student],sessions[student],"observation.write","facility","student-"+student,work)
                :guard.execute(actors[student],sessions[student],"observation.write","facility","student-"+student,work);
    }
    static void await(CountDownLatch latch){try{if(!latch.await(10,TimeUnit.SECONDS))throw new IllegalStateException("test_latch_timeout");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}
    void add(int student){jdbc.update("UPDATE rhv_concurrent_authority_probe SET value_count=value_count+1 WHERE student_id=?","student-"+student);}
    int value(int student){return jdbc.queryForObject("SELECT value_count FROM rhv_concurrent_authority_probe WHERE student_id=?",Integer.class,"student-"+student);}
    @Test void differentStudentsEnterWritableSharedSnapshotsTogether() throws Exception {
        var both=new CountDownLatch(2);var release=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)){
            var tasks=new ArrayList<Future<String>>();
            for(int i=0;i<2;i++){final int student=i;tasks.add(workers.submit(()->call(student,true,ctx->{ctx.requireJdbc(jdbc);add(student);both.countDown();await(release);return ctx.directoryVersion();})));}
            try{assertTrue(both.await(5,TimeUnit.SECONDS),"a global exclusive lock must not serialize distinct students");}finally{release.countDown();}
            for(var task:tasks)assertEquals("directory-v1",task.get(10,TimeUnit.SECONDS));
        }finally{release.countDown();}
        assertEquals(1,value(0));assertEquals(1,value(1));assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class));
    }
    @Test void identityMutationWaitsForSharedAuthorityToFinish() throws Exception {
        var held=new CountDownLatch(1);var release=new CountDownLatch(1);var attempted=new CountDownLatch(1);var readFinished=new AtomicBoolean();
        try(var workers=Executors.newFixedThreadPool(2)){
            var reader=workers.submit(()->call(0,true,ctx->{ctx.requireJdbc(jdbc);held.countDown();await(release);readFinished.set(true);return ctx.directoryVersion();}));
            try{
                await(held);var mutation=workers.submit(()->{attempted.countDown();return directory.selfCredentialChange(actors[1],ctx->{assertTrue(readFinished.get());jdbc.update("UPDATE rhv_account SET auth_version=2 WHERE account_id='account-1'");return ctx.nextDirectoryVersion();});});
                await(attempted);assertThrows(TimeoutException.class,()->mutation.get(150,TimeUnit.MILLISECONDS));release.countDown();
                assertEquals("directory-v1",reader.get(10,TimeUnit.SECONDS));assertEquals("directory-v2",mutation.get(10,TimeUnit.SECONDS));
            }finally{release.countDown();}
        }
        assertEquals(2L,jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class));
    }
    @Test void expiryDuringBeforeCommitStillRollsBackDomainWrites(){
        assertThrows(AuthenticationException.class,()->call(0,true,ctx->{add(0);ctx.beforeCommit(()->clock.value=NOW.plusSeconds(300));return "not_committed";}));
        assertEquals(0,value(0));assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class));
    }
    @Test void accountRevocationDuringCallbackStillRollsBackEverything(){
        assertThrows(AuthenticationException.class,()->call(0,true,ctx->{add(0);jdbc.update("UPDATE rhv_account SET auth_version=2 WHERE account_id='account-0'");return "not_committed";}));
        assertEquals(0,value(0));assertEquals(1L,jdbc.queryForObject("SELECT auth_version FROM rhv_account WHERE account_id='account-0'",Long.class));
    }
    @Test void sharedPathCannotExportItsGenuineCapabilityToAnotherThreadOrAfterReturn() throws Exception {
        var escaped=new AtomicReference<SessionBoundTransactions.Context>();var failure=new AtomicReference<Throwable>();
        call(0,true,ctx->{escaped.set(ctx);var thread=new Thread(()->{try{ctx.requireJdbc(jdbc);}catch(Throwable rejected){failure.set(rejected);}});thread.start();try{thread.join(2000);}catch(InterruptedException interrupted){throw new IllegalStateException(interrupted);}assertInstanceOf(IllegalStateException.class,failure.get());return null;});
        assertThrows(IllegalStateException.class,()->escaped.get().requireJdbc(jdbc));
    }
    @Test void originalExclusivePathKeepsItsExistingSerialization() throws Exception {
        var held=new CountDownLatch(1);var release=new CountDownLatch(1);var firstFinished=new AtomicBoolean();
        try(var workers=Executors.newFixedThreadPool(2)){
            var first=workers.submit(()->call(0,false,ctx->{held.countDown();await(release);firstFinished.set(true);return "first";}));
            try{await(held);var second=workers.submit(()->call(1,false,ctx->{assertTrue(firstFinished.get());return "second";}));assertThrows(TimeoutException.class,()->second.get(150,TimeUnit.MILLISECONDS));release.countDown();assertEquals("first",first.get(10,TimeUnit.SECONDS));assertEquals("second",second.get(10,TimeUnit.SECONDS));}finally{release.countDown();}
        }
    }
}
