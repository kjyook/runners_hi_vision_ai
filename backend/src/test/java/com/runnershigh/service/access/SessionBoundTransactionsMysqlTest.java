package com.runnershigh.service.access;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import com.runnershigh.service.auth.*;
import com.zaxxer.hikari.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class SessionBoundTransactionsMysqlTest {
 @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("session_guard").withUsername("test").withPassword("fixture-only").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
 static HikariDataSource ds; static JdbcTemplate jdbc; static DataSourceTransactionManager manager;
 static final Instant NOW=Instant.parse("2026-11-03T12:00:00.000Z");
 static final String SID="00000000-0000-0000-0000-000000000002";
 MutableClock clock; SessionBoundTransactions guard; MockHttpSession session; AccountPrincipal principal;
 static class MutableClock extends Clock { volatile Instant value=NOW; public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return value;} }
 @BeforeAll static void setup(){var c=new HikariConfig();c.setJdbcUrl(MYSQL.getJdbcUrl());c.setUsername(MYSQL.getUsername());c.setPassword(MYSQL.getPassword());c.setMaximumPoolSize(2);c.setConnectionTimeout(5000);ds=new HikariDataSource(c);Flyway.configure().dataSource(ds).load().migrate();jdbc=new JdbcTemplate(ds);manager=new DataSourceTransactionManager(ds);}
 @AfterAll static void close(){if(ds!=null)ds.close();}
 @BeforeEach void seed(){
  jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");
  jdbc.update("DELETE FROM SPRING_SESSION_ATTRIBUTES");jdbc.update("DELETE FROM SPRING_SESSION");jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment'");jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='membership'");jdbc.update("DELETE FROM rhv_student");jdbc.update("DELETE FROM rhv_facility");jdbc.update("DELETE FROM rhv_account");jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");
  jdbc.update("INSERT INTO rhv_account VALUES ('a','student.a','fixture','active',1,?)",Timestamp.from(NOW));
  jdbc.update("INSERT INTO rhv_facility VALUES ('f','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES ('s','f','Original','active')");jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m','a','f','student','s',?,NULL)",Timestamp.from(NOW.minusSeconds(60)));
  jdbc.update("INSERT INTO SPRING_SESSION VALUES ('00000000-0000-0000-0000-000000000001',?,?,?,?,?,?)",SID,NOW.toEpochMilli(),NOW.toEpochMilli(),1800,NOW.plusSeconds(300).toEpochMilli(),"a");
  clock=new MutableClock();var access=new AccessService(jdbc,manager);var accounts=new AuthAccountRepository(jdbc);var policy=new AuthPolicy(Duration.ofHours(1),10,Duration.ofMinutes(1),100,2);var directory=new DirectoryTransactions(jdbc,access,accounts,policy,clock,manager);guard=new SessionBoundTransactions(directory,access,accounts,policy,jdbc,clock);session=new MockHttpSession(null,SID);principal=new AccountPrincipal("a","student.a",1,NOW.minusSeconds(1));
 }
 <T>T call(java.util.function.Function<SessionBoundTransactions.Context,T> op){return guard.execute(principal,session,"study.write","f","s",op);}
 void change(){jdbc.update("UPDATE rhv_student SET display_name='Changed' WHERE student_id='s'");}
 void unchanged(){assertEquals("Original",jdbc.queryForObject("SELECT display_name FROM rhv_student WHERE student_id='s'",String.class));assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class));}
 @Test void validContextIsTransactionBoundAndDoesNotIncrementDirectory(){var escaped=new SessionBoundTransactions.Context[1];assertEquals("ok",call(c->{escaped[0]=c;assertEquals("study.write",c.action());assertEquals(NOW,c.startedAt());assertEquals(NOW,c.now());assertEquals(NOW.plusSeconds(300),c.sessionExpiresAt());assertEquals("directory-v1",c.directoryVersion());assertEquals(64,c.sessionKeyHash().length());assertNotEquals(SID,c.sessionKeyHash());assertTrue(c.authorization().allowed());change();return "ok";}));assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class));assertThrows(IllegalStateException.class,()->escaped[0].sessionKeyHash());assertThrows(IllegalStateException.class,()->escaped[0].action());}
 @Test void missingForeignExpiredAndInvalidatedSessionNeverCallOperation(){var called=new AtomicBoolean();jdbc.update("UPDATE SPRING_SESSION SET PRINCIPAL_NAME='other'");assertThrows(AuthenticationException.class,()->call(c->{called.set(true);return null;}));jdbc.update("UPDATE SPRING_SESSION SET PRINCIPAL_NAME='a',EXPIRY_TIME=?",NOW.toEpochMilli());assertThrows(AuthenticationException.class,()->call(c->{called.set(true);return null;}));jdbc.update("DELETE FROM SPRING_SESSION");assertThrows(AuthenticationException.class,()->call(c->{called.set(true);return null;}));session.invalidate();assertThrows(AuthenticationException.class,()->call(c->{called.set(true);return null;}));assertFalse(called.get());unchanged();}
 @Test void idleAndAbsoluteExpiryDuringCallbackRollback(){assertThrows(AuthenticationException.class,()->call(c->{change();clock.value=NOW.plusSeconds(300);return null;}));unchanged();clock.value=NOW;jdbc.update("UPDATE SPRING_SESSION SET EXPIRY_TIME=?",NOW.plusSeconds(7200).toEpochMilli());assertThrows(AuthenticationException.class,()->call(c->{change();clock.value=NOW.plusSeconds(3599);return null;}));unchanged();}
 @Test void accountVersionAndScopeRevocationDuringCallbackRollback(){assertThrows(AuthenticationException.class,()->call(c->{change();jdbc.update("UPDATE rhv_account SET auth_version=2");return null;}));unchanged();assertEquals(1L,jdbc.queryForObject("SELECT auth_version FROM rhv_account",Long.class));assertThrows(AccessDeniedException.class,()->call(c->{change();jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership'",Timestamp.from(NOW));return null;}));unchanged();assertNull(jdbc.queryForObject("SELECT valid_until FROM rhv_access_grant WHERE grant_kind='membership'",Timestamp.class));}
 @Test void sessionDeleteRotationAndOwnershipChangeDuringCallbackRollback(){for(String sql:List.of("DELETE FROM SPRING_SESSION","UPDATE SPRING_SESSION SET SESSION_ID='rotated'","UPDATE SPRING_SESSION SET PRINCIPAL_NAME='other'")){assertThrows(AuthenticationException.class,()->call(c->{change();jdbc.update(sql);return null;}));unchanged();assertEquals(SID,jdbc.queryForObject("SELECT SESSION_ID FROM SPRING_SESSION",String.class));}}
 @Test void validatorsRunBeforeFinalTimeCheckAndTheirFailureRollsBack(){assertThrows(IllegalStateException.class,()->call(c->{change();c.beforeCommit(()->{throw new IllegalStateException("device_revoked");});return null;}));unchanged();assertThrows(AuthenticationException.class,()->call(c->{change();c.beforeCommit(()->clock.value=NOW.plusSeconds(300));return null;}));unchanged();}
 @Test void logoutOrExpiryWhileWaitingForSessionLockRejectsAfterWait()throws Exception{
  var held=new CountDownLatch(1);var release=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
  try {var logout=pool.submit(()->new TransactionTemplate(manager).executeWithoutResult(s->{jdbc.queryForObject("SELECT EXPIRY_TIME FROM SPRING_SESSION WHERE SESSION_ID=? FOR UPDATE",Long.class,SID);held.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("timeout");}catch(InterruptedException e){throw new RuntimeException(e);}jdbc.update("DELETE FROM SPRING_SESSION");}));assertTrue(held.await(5,TimeUnit.SECONDS));var called=new AtomicBoolean();var pending=pool.submit(()->call(c->{called.set(true);change();return null;}));clock.value=NOW.plusSeconds(300);release.countDown();logout.get(10,TimeUnit.SECONDS);var error=assertThrows(ExecutionException.class,()->pending.get(10,TimeUnit.SECONDS));assertInstanceOf(AuthenticationException.class,error.getCause());assertFalse(called.get());unchanged();}finally{release.countDown();pool.shutdownNow();}
 }
 @Test void expiryReachedWhileActualSessionRowLockWaitsIsCheckedAfterAcquisition()throws Exception{
  var held=new CountDownLatch(1);var release=new CountDownLatch(1);var attempted=new CountDownLatch(1);
  var probe=new JdbcTemplate(ds){@Override public <T> List<T> query(String sql,org.springframework.jdbc.core.RowMapper<T> mapper,Object... args){if(sql.contains("FROM SPRING_SESSION")&&sql.contains("FOR UPDATE"))attempted.countDown();return super.query(sql,mapper,args);}};
  var access=new AccessService(jdbc,manager);var accounts=new AuthAccountRepository(jdbc);var policy=new AuthPolicy(Duration.ofHours(1),10,Duration.ofMinutes(1),100,2);var directory=new DirectoryTransactions(jdbc,access,accounts,policy,clock,manager);var waitingGuard=new SessionBoundTransactions(directory,access,accounts,policy,probe,clock);
  var pool=Executors.newFixedThreadPool(2);
  try {var holder=pool.submit(()->new TransactionTemplate(manager).executeWithoutResult(t->{jdbc.queryForObject("SELECT EXPIRY_TIME FROM SPRING_SESSION WHERE SESSION_ID=? FOR UPDATE",Long.class,SID);held.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("timeout");}catch(InterruptedException e){throw new RuntimeException(e);}}));assertTrue(held.await(5,TimeUnit.SECONDS));var called=new AtomicBoolean();var pending=pool.submit(()->waitingGuard.execute(principal,session,"study.write","f","s",c->{called.set(true);change();return null;}));assertTrue(attempted.await(5,TimeUnit.SECONDS));clock.value=NOW.plusSeconds(300);release.countDown();holder.get(10,TimeUnit.SECONDS);var failure=assertThrows(ExecutionException.class,()->pending.get(10,TimeUnit.SECONDS));assertInstanceOf(AuthenticationException.class,failure.getCause());assertFalse(called.get());unchanged();}finally{release.countDown();pool.shutdownNow();}
 }
 @Test void currentSessionCheckRejectsDatabaseFailureInsteadOfEmptyAuthority(){jdbc.execute("RENAME TABLE SPRING_SESSION TO guard_session_hidden");try{assertThrows(org.springframework.dao.DataAccessException.class,()->call(c->{change();return null;}));unchanged();}finally{jdbc.execute("RENAME TABLE guard_session_hidden TO SPRING_SESSION");}}
 @Test void smallPoolParallelOperationsFinishWithoutNestedConnectionAcquisition()throws Exception{try(var executor=Executors.newFixedThreadPool(4)){var futures=new ArrayList<Future<String>>();for(int i=0;i<4;i++)futures.add(executor.submit(()->call(c->c.directoryVersion())));for(var f:futures)assertEquals("directory-v1",f.get(10,TimeUnit.SECONDS));}unchanged();}
 @Test void aStillAllowedButNarrowedListScopeRollsBackInsteadOfReturningOldScope(){
  jdbc.update("INSERT INTO rhv_student VALUES ('s2','f','Second','active')");jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','teacher-m','a','f','teacher',NULL,?,NULL)",Timestamp.from(NOW.minusSeconds(60)));jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assignment','a','f','s2',?,NULL)",Timestamp.from(NOW.minusSeconds(60)));
  assertThrows(AccessDeniedException.class,()->guard.execute(principal,session,"roster.read","f",null,c->{change();jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id='assignment'");return c.authorization();}));unchanged();assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_access_grant WHERE grant_kind='student_assignment'",Integer.class));
 }
 @Test void disabledAccountOrWrongFacilityIsRejectedBeforeCallback(){jdbc.update("UPDATE rhv_account SET status='disabled'");assertThrows(AuthenticationException.class,()->call(c->{change();return null;}));jdbc.update("UPDATE rhv_account SET status='active'");assertThrows(AccessDeniedException.class,()->guard.execute(principal,session,"study.write","other","s",c->{change();return null;}));unchanged();}
}
