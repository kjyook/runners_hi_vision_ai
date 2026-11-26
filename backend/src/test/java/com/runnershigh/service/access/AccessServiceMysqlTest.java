package com.runnershigh.service.access;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.DisabledException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class AccessServiceMysqlTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("access_test").withUsername("access_test").withPassword(UUID.randomUUID().toString());
    static HikariDataSource dataSource;
    static JdbcTemplate jdbc;
    static DataSourceTransactionManager transactions;
    static AccessService service;
    static final Instant NOW = Instant.parse("2026-11-03T12:00:00.000Z");

    @BeforeAll static void connectAndMigrate() {
        var config = new HikariConfig();
        String url = MYSQL.getJdbcUrl();
        config.setJdbcUrl(url + (url.contains("?") ? "&" : "?") + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        config.setUsername(MYSQL.getUsername()); config.setPassword(MYSQL.getPassword());
        config.setMaximumPoolSize(4); config.setPoolName("access-test");
        dataSource = new HikariDataSource(config);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource); transactions = new DataSourceTransactionManager(dataSource);
        service = new AccessService(jdbc, transactions);
    }
    @AfterAll static void closePool() { if (dataSource != null) dataSource.close(); }
    @BeforeEach void seed() { seed(GoldenFixture.CASES.getFirst().directory()); }
    private static void seed(GoldenFixture.Directory directory) {
        new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
            jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");
            jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment'"); jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='membership'");
            jdbc.update("DELETE FROM rhv_student"); jdbc.update("DELETE FROM rhv_facility"); jdbc.update("DELETE FROM rhv_account");
            jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");
            for (var a : directory.accounts()) jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,?,?,?)", a.accountId(), a.accountId(),
                    "not-an-authentication-credential", a.status(), 1, Timestamp.from(NOW.minusSeconds(86_400)));
            for (var f : directory.facilities()) jdbc.update("INSERT INTO rhv_facility VALUES (?,?,?)", f.facilityId(), "가상 학습관", f.status());
            for (var s : directory.students()) jdbc.update("INSERT INTO rhv_student VALUES (?,?,?,?)", s.studentId(), s.facilityId(), s.displayName(), s.status());
            for (var m : directory.memberships()) jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,?,?,?,?)", m.membershipId(), m.accountId(),
                    m.facilityId(), m.role(), m.studentId(), timestamp(m.validFrom()), timestamp(m.validUntil()));
            for (var a : directory.teacherAssignments()) jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment',?,?,?,?,?,?)", a.assignmentId(),
                    a.teacherAccountId(), a.facilityId(), a.studentId(), timestamp(a.validFrom()), timestamp(a.validUntil()));
        });
    }
    private static Timestamp timestamp(String text) { return text == null ? null : Timestamp.from(Instant.parse(text)); }

    @Test void realMysqlDecisionsMatchAll708TypeScriptGoldens() {
        GoldenFixture.Directory previous = null;
        for (var c : GoldenFixture.CASES) {
            if (!c.directory().equals(previous)) { seed(c.directory()); previous = c.directory(); }
            var q = c.request();
            var result = service.authorize(c.accountId(), q.action(), q.facilityId(), q.studentId(), Instant.parse(c.now()));
            assertEquals(c.expected(), GoldenFixture.JSON.convertValue(result, Map.class), c.name());
        }
    }
    @Test void currentMembershipsReflectRoleExpiryDisabledFacilityAndInactiveStudent() {
        assertEquals(1, service.currentMemberships("student-account-a", NOW).size());
        jdbc.update("UPDATE rhv_access_grant SET valid_until = ? WHERE grant_kind='membership' AND membership_id = 'member-student-a'", Timestamp.from(NOW));
        assertTrue(service.currentMemberships("student-account-a", NOW).isEmpty());
        assertEquals(1, service.currentMemberships("student-account-a", NOW.minusMillis(1)).size());
        jdbc.update("UPDATE rhv_access_grant SET valid_until = NULL WHERE grant_kind='membership' AND membership_id = 'member-student-a'");
        jdbc.update("UPDATE rhv_student SET status = 'inactive' WHERE student_id = 'student-a'");
        assertTrue(service.currentMemberships("student-account-a", NOW).isEmpty());
        // The teacher role stays usable for historical assigned-student reports.
        assertEquals(1, service.currentMemberships("teacher-account-a", NOW).size());
        assertTrue(service.authorize("teacher-account-a", "report.read", "facility-a", "student-a", NOW).allowed());
        jdbc.update("UPDATE rhv_facility SET status = 'disabled' WHERE facility_id = 'facility-a'");
        assertTrue(service.currentMemberships("teacher-account-a", NOW).isEmpty());
    }
    @Test void currentMembershipsRejectsDisabledOrMissingAccountInsteadOfReturningEmptyRoster() {
        jdbc.update("UPDATE rhv_account SET status = 'disabled' WHERE account_id = 'teacher-account-a'");
        assertThrows(DisabledException.class, () -> service.currentMemberships("teacher-account-a", NOW));
        assertThrows(DisabledException.class, () -> service.currentMemberships("unknown-account", NOW));
    }
    @Test void freshGuardDoesNotReuseAnOuterTransactionsOlderIdentitySnapshot() {
        new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
            assertEquals("active", jdbc.queryForObject("SELECT status FROM rhv_account WHERE account_id = 'student-account-a'", String.class));
            try {
                CompletableFuture.runAsync(() -> jdbc.update("UPDATE rhv_account SET status = 'disabled' WHERE account_id = 'student-account-a'"))
                        .get(10, TimeUnit.SECONDS);
            } catch (Exception error) { throw new RuntimeException(error); }
            var decision = service.authorize("student-account-a", "study.write", "facility-a", "student-a", NOW);
            assertEquals(new AccessDecision.Denied(false, "account_disabled"), decision);
            assertEquals("active", jdbc.queryForObject("SELECT status FROM rhv_account WHERE account_id = 'student-account-a'", String.class));
        });
    }
    @Test void assignmentAndDirectoryVersionChangesAreVisibleOnNextRequest() {
        assertTrue(service.authorize("teacher-account-a", "report.read", "facility-a", "student-a", NOW).allowed());
        new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
            jdbc.update("UPDATE rhv_access_grant SET valid_until = ? WHERE grant_kind='student_assignment' AND assignment_id = 'assignment-a'", Timestamp.from(NOW));
            jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision + 1 WHERE directory_revision=0");
        });
        assertEquals(new AccessDecision.Denied(false, "forbidden"), service.authorize("teacher-account-a", "report.read", "facility-a", "student-a", NOW));
        var list = (AccessDecision.Allowed) service.authorize("teacher-account-a", "report.read", "facility-a", null, NOW);
        assertEquals("directory-v2", list.directoryVersion());
        assertTrue(((AccessDecision.StudentsScope) list.scope()).studentIds().isEmpty());
    }
    @Test void overlappingDatabaseBindingsFailClosed() {
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','ambiguous-binding','student-account-b','facility-a','student','student-a',?,NULL)", Timestamp.from(NOW));
        assertThrows(DataIntegrityViolationException.class, () -> service.authorize("student-account-a", "study.write", "facility-a", "student-a", NOW));
        assertThrows(DataIntegrityViolationException.class, () -> service.currentMemberships("student-account-a", NOW));
    }
    @Test void databaseFailureIsNotMisrepresentedAsAnEmptyMembershipListOrDeniedScope() {
        jdbc.execute("RENAME TABLE rhv_access_grant TO rhv_assignment_test_unavailable");
        try {
            assertThrows(DataAccessException.class, () -> service.currentMemberships("teacher-account-a", NOW));
            assertThrows(DataAccessException.class, () -> service.authorize("teacher-account-a", "report.read", "facility-a", "student-a", NOW));
        } finally { jdbc.execute("RENAME TABLE rhv_assignment_test_unavailable TO rhv_access_grant"); }
    }
}
