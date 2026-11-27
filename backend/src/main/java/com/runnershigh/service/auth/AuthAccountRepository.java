package com.runnershigh.service.auth;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.Clock;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AuthAccountRepository {
    private final JdbcTemplate jdbc;
    public AuthAccountRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public record Account(String accountId, String loginId, String passwordHash, String status, long authVersion) {}
    public Optional<Account> byLoginId(String loginId) {
        return jdbc.query("SELECT account_id,login_id,password_hash,status,auth_version FROM rhv_account WHERE login_id=?",
                (r, n) -> new Account(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5)), loginId)
                .stream().findFirst();
    }
    public boolean isCurrent(AccountPrincipal principal) {
        return Boolean.TRUE.equals(jdbc.query("SELECT status,auth_version,login_id FROM rhv_account WHERE account_id=?",
                r -> r.next() && "active".equals(r.getString(1)) && r.getLong(2) == principal.authVersion()
                        && principal.loginId().equals(r.getString(3)), principal.accountId()));
    }

    /** Resolves the principal of a persisted live observation without loading a password or session. */
    public Optional<AccountPrincipal> liveObservationPrincipal(String accountId, long version, Instant issuedAt) {
        return jdbc.query("SELECT login_id FROM rhv_account WHERE account_id=? AND status='active' AND auth_version=?",
                (r, n) -> new AccountPrincipal(accountId, r.getString(1), version, issuedAt), accountId, version)
                .stream().findFirst();
    }
    void insertInitial(String accountId, String loginId, String hash, String facilityId,
                       String facilityName, String membershipId, Instant now, Clock clock) {
        Long revision = jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE", Long.class);
        Long accounts = jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account", Long.class);
        Long facilities = jdbc.queryForObject("SELECT COUNT(*) FROM rhv_facility", Long.class);
        if (accounts == null || facilities == null || accounts != 0 || facilities != 0)
            throw new IllegalStateException("bootstrap_requires_empty_installation");
        if (revision == null || revision < 1) throw new IllegalStateException("Invalid directory revision");
        long nextRevision = Math.addExact(revision, 1);
        var rosterHistory = new com.runnershigh.service.roster.MysqlRosterHistoryRepository(jdbc);
        Instant preparedAt = java.util.Objects.requireNonNull(clock).instant();
        if (preparedAt.isBefore(now)) throw new IllegalStateException("Invalid directory snapshot time");
        rosterHistory.beforeMutation(revision, preparedAt);
        jdbc.update("INSERT INTO rhv_account(account_id,login_id,password_hash,status,auth_version,created_at) VALUES (?,?,?,'active',1,?)",
                accountId, loginId, hash, Timestamp.from(now));
        jdbc.update("INSERT INTO rhv_facility(facility_id,display_name,status) VALUES (?,?,'active')", facilityId, facilityName);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,'facility_admin',NULL,?,NULL)",
                membershipId, accountId, facilityId, Timestamp.from(now));
        if (jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0") != 1)
            throw new IllegalStateException("Invalid directory revision");
        Instant appliedAt = clock.instant();
        if (appliedAt.isBefore(preparedAt)) throw new IllegalStateException("Invalid directory snapshot time");
        rosterHistory.afterMutation(nextRevision, appliedAt);
    }
}
