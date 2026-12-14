package com.runnershigh.service.access;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.auth.AuthAccountRepository;
import com.runnershigh.service.auth.AuthPolicy;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Timestamp;
import java.time.*;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class DirectoryTransactionsMysqlTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
        "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
        .withDatabaseName("directory_test").withUsername("test").withPassword("test-only-directory-password");
    static final Instant NOW = Instant.parse("2026-11-03T12:00:00.000Z");
    static HikariDataSource pool;
    static JdbcTemplate jdbc;
    static DataSourceTransactionManager manager;
    static AccessService access;
    static DirectoryTransactions directory;
    static final AccountPrincipal ADMIN = new AccountPrincipal("admin", "admin", 1, NOW.minusSeconds(60));
    @BeforeAll static void connect() {
        var config = new HikariConfig();
        String url = MYSQL.getJdbcUrl();
        config.setJdbcUrl(url+(url.contains("?") ? "&" : "?")+"connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        config.setUsername(MYSQL.getUsername()); config.setPassword(MYSQL.getPassword());
        config.setMaximumPoolSize(2); config.setConnectionTimeout(3000);
        pool = new HikariDataSource(config);
        Flyway.configure().dataSource(pool).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(pool); manager = new DataSourceTransactionManager(pool);
        access = new AccessService(jdbc, manager);
        directory = new DirectoryTransactions(jdbc, access, new AuthAccountRepository(jdbc),
            new AuthPolicy(Duration.ofHours(1), 10, Duration.ofMinutes(1), 100, 2),
            Clock.fixed(NOW, ZoneOffset.UTC), manager);
    }
    @AfterAll static void close() { if (pool != null) pool.close(); }
    @BeforeEach void seed() {
        jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");
        jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment'"); jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='membership'");
        jdbc.update("DELETE FROM rhv_student"); jdbc.update("DELETE FROM rhv_facility"); jdbc.update("DELETE FROM rhv_account");
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");
        jdbc.update("INSERT INTO rhv_account VALUES ('admin','admin','fixture-not-used-for-login','active',1,?)", Timestamp.from(NOW.minusSeconds(3600)));
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility-a','Test A','active'),('facility-b','Test B','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility-a','Before','active')");
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','member-admin','admin','facility-a','facility_admin',NULL,?,NULL)", Timestamp.from(NOW.minusSeconds(3600)));
    }
    static long revision() { return jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0", Long.class); }
    @Test void successfulWriteChecksScopeAndVersionOnSameConnectionAndIncrementsOnce() {
        var result = directory.write(ADMIN, "roster.manage", "facility-a", null, "directory-v1", c -> {
            assertEquals(NOW, c.now()); assertEquals("directory-v1", c.directoryVersion());
            assertEquals("directory-v2", c.nextDirectoryVersion());
            assertEquals(new AccessDecision.FacilityScope("facility", "facility-a"), c.authorization().scope());
            jdbc.update("UPDATE rhv_student SET display_name='After' WHERE student_id='student-a'");
            return "saved";
        });
        assertEquals("saved", result); assertEquals(2, revision());
        assertEquals("After", jdbc.queryForObject("SELECT display_name FROM rhv_student", String.class));
    }
    @Test void callbackFailureRollsBackDataAndRevisionAndStaleVersionNeverCallsIt() {
        assertThrows(IllegalArgumentException.class, () -> directory.write(ADMIN,"roster.manage","facility-a",null,"directory-v1", c -> {
            jdbc.update("UPDATE rhv_student SET display_name='Rollback' WHERE student_id='student-a'"); throw new IllegalArgumentException("fixture");
        }));
        assertEquals("Before", jdbc.queryForObject("SELECT display_name FROM rhv_student", String.class)); assertEquals(1, revision());
        var called = new AtomicBoolean();
        assertThrows(DirectoryTransactions.VersionConflict.class, () -> directory.write(ADMIN,"roster.manage","facility-a",null,"directory-v0", c -> {called.set(true);return null;}));
        assertFalse(called.get()); assertEquals(1, revision());
    }
    @Test void readDoesNotIncrementAndWrongFacilityNeverInvokesCallback() {
        assertEquals("directory-v1", directory.read(ADMIN,"roster.read","facility-a",null,DirectoryTransactions.Context::directoryVersion));
        assertEquals(1, revision()); var called = new AtomicBoolean();
        assertThrows(AccessDeniedException.class, () -> directory.write(ADMIN,"roster.manage","facility-b",null,"directory-v1", c -> {called.set(true);return null;}));
        assertFalse(called.get()); assertEquals(1, revision());
    }
    @Test void nullActionCannotBypassPublicRosterAuthorization() {
        var called=new AtomicBoolean();
        assertThrows(AccessDeniedException.class, () -> directory.read(ADMIN,null,"facility-a",null,c -> {called.set(true);return null;}));
        assertThrows(AccessDeniedException.class, () -> directory.write(ADMIN,null,"facility-a",null,"directory-v1",c -> {called.set(true);return null;}));
        assertFalse(called.get()); assertEquals(1,revision());
    }
    @Test void expiredOrRevokedPrincipalDoesNotReachMutation() {
        var called = new AtomicBoolean();
        var expired = new AccountPrincipal("admin","admin",1,NOW.minusSeconds(3600));
        assertThrows(BadCredentialsException.class, () -> directory.selfCredentialChange(expired,c -> {called.set(true);return null;}));
        jdbc.update("UPDATE rhv_account SET auth_version=2 WHERE account_id='admin'");
        assertThrows(BadCredentialsException.class, () -> directory.selfCredentialChange(ADMIN,c -> {called.set(true);return null;}));
        assertFalse(called.get()); assertEquals(1, revision());
    }
    @Test void nestedDirectoryBoundaryFailsBeforeTakingAnotherPoolConnectionButFreshGuardStillWorks() {
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertThrows(IllegalStateException.class, () -> directory.read(ADMIN,"roster.read","facility-a",null,c -> null));
            assertTrue(access.authorize("admin","roster.manage","facility-a",null,NOW).allowed());
        });
        assertThrows(IllegalStateException.class, () -> access.authorizeLocked("admin","roster.read","facility-a",null,NOW));
    }
    @Test void fourConcurrentRequestsCompleteWithOnlyTwoConnections() throws Exception {
        try (var executor = Executors.newFixedThreadPool(4)) {
            var start = new CountDownLatch(1); var results = new ArrayList<Future<String>>();
            for(int i=0;i<4;i++) results.add(executor.submit(() -> { start.await(); return directory.read(ADMIN,"roster.read","facility-a",null,c -> c.directoryVersion()); }));
            start.countDown(); for(var result:results) assertEquals("directory-v1",result.get(10,TimeUnit.SECONDS));
        }
        assertEquals(1,revision());
    }
    @Test void waitingMutationRechecksRevocationAfterAcquiringLock() throws Exception {
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1); var called = new AtomicBoolean();
        try(var executor = Executors.newFixedThreadPool(2)) {
            var revocation = executor.submit(() -> new TransactionTemplate(manager).executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE",Long.class);
                locked.countDown();
                try { assertTrue(release.await(10,TimeUnit.SECONDS)); } catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                jdbc.update("UPDATE rhv_account SET auth_version=2 WHERE account_id='admin'");
                jdbc.update("UPDATE rhv_report_roster_history SET current_revision=2 WHERE directory_revision=0");
            }));
            assertTrue(locked.await(10,TimeUnit.SECONDS));
            var submitted = new CountDownLatch(1);
            var mutation = executor.submit(() -> { submitted.countDown(); return directory.write(ADMIN,"roster.manage","facility-a",null,"directory-v2", c -> {called.set(true);return null;}); });
            assertTrue(submitted.await(10,TimeUnit.SECONDS));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(pool.getHikariPoolMXBean().getActiveConnections()<2 && System.nanoTime()<deadline) Thread.sleep(10);
            assertEquals(2,pool.getHikariPoolMXBean().getActiveConnections()); assertFalse(mutation.isDone());
            release.countDown(); revocation.get(10,TimeUnit.SECONDS);
            var failure=assertThrows(ExecutionException.class,()->mutation.get(10,TimeUnit.SECONDS));
            assertInstanceOf(BadCredentialsException.class,failure.getCause()); assertFalse(called.get());
        } finally { release.countDown(); }
        assertEquals(2,revision());
    }
}
