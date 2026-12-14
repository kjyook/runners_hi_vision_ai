package com.runnershigh.service.access;

import java.time.Clock;
import java.time.Instant;
import java.util.function.Function;
import java.util.function.Supplier;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.auth.AuthAccountRepository;
import com.runnershigh.service.auth.AuthPolicy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Serializes identity mutations and authorizes after waiting, on the very same connection. */
@Service
public class DirectoryTransactions {
    public record Context(long revision, Instant now, AccessDecision.Allowed authorization) {
        public String directoryVersion() { return "directory-v" + revision; }
        public String nextDirectoryVersion() { return "directory-v" + Math.addExact(revision, 1); }
    }
    public static final class VersionConflict extends RuntimeException {
        public VersionConflict() { super("directory_version_conflict"); }
    }
    private final JdbcTemplate jdbc;
    private final AccessService access;
    private final AuthAccountRepository accounts;
    private final AuthPolicy policy;
    private final Clock clock;
    private final TransactionTemplate transaction;
    public DirectoryTransactions(JdbcTemplate jdbc, AccessService access, AuthAccountRepository accounts,
            AuthPolicy policy, Clock clock, PlatformTransactionManager manager) {
        this.jdbc = jdbc; this.access = access; this.accounts = accounts; this.policy = policy; this.clock = clock;
        this.transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    public <T> T read(AccountPrincipal principal, String action, String facilityId, String studentId,
            Function<Context, T> operation) {
        if (action == null) throw new AccessDeniedException("forbidden");
        return execute(principal, action, facilityId, studentId, null, false, operation);
    }
    /** Writable domain transactions may share the identity snapshot; identity mutations still take the exclusive lock. */
    public <T> T concurrentRead(AccountPrincipal principal, String action, String facilityId, String studentId,
            Function<Context, T> operation) {
        if (action == null) throw new AccessDeniedException("forbidden");
        return execute(principal, action, facilityId, studentId, null, false, true, operation);
    }

    /** Rechecks time-bound authority after a queued live observation has waited for its own locks. */
    public <T> T applyLiveObservation(AccountPrincipal principal, String facilityId, String studentId, Supplier<T> operation) {
        String action = "observation.write";
        return concurrentRead(principal, action, facilityId, studentId, context -> {
            T result = operation.get();
            Instant now = clock.instant();
            if (!accounts.isCurrent(principal) || !now.isBefore(principal.issuedAt().plus(policy.absoluteTimeout()))) {
                throw new BadCredentialsException("unauthenticated");
            }
            var decision = access.authorizeConcurrentLocked(principal.accountId(), action, facilityId, studentId, now);
            if (!(decision instanceof AccessDecision.Allowed allowed)
                    || !context.authorization().scope().equals(allowed.scope())) {
                throw new AccessDeniedException("forbidden");
            }
            return result;
        });
    }
    public <T> T write(AccountPrincipal principal, String action, String facilityId, String studentId,
            String expectedVersion, Function<Context, T> operation) {
        if (action == null) throw new AccessDeniedException("forbidden");
        if (expectedVersion == null) throw new VersionConflict();
        return execute(principal, action, facilityId, studentId, expectedVersion, true, operation);
    }
    /** Callback must change only the authenticated account and verify its current password. */
    public <T> T selfCredentialChange(AccountPrincipal principal, Function<Context, T> operation) {
        return execute(principal, null, null, null, null, true, operation);
    }
    private <T> T execute(AccountPrincipal principal, String action, String facilityId, String studentId,
            String expectedVersion, boolean mutation, Function<Context, T> operation) {
        return execute(principal, action, facilityId, studentId, expectedVersion, mutation, false, operation);
    }
    private <T> T execute(AccountPrincipal principal, String action, String facilityId, String studentId,
            String expectedVersion, boolean mutation, boolean sharedSnapshot, Function<Context, T> operation) {
        // Prevent an outer transaction from occupying another pool connection or providing a stale snapshot.
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Directory transaction must be the outermost boundary");
        return transaction.execute(status -> {
            // Report reads and confirmations need stable identity and a facility-local snapshot.
            // Other exclusive domain operations (e.g. enrolment) retain their existing directory lock.
            boolean report = !mutation && ("report.read".equals(action) || "review.write".equals(action));
            Long revision = jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 "
                    + (sharedSnapshot || report ? "FOR SHARE" : "FOR UPDATE"), Long.class);
            if (!mutation && AccessPolicy.validId(facilityId)
                    && (report || "study.write".equals(action) || "observation.write".equals(action)
                        || "evidence.read".equals(action))) {
                // Keep the directory → facility → session/domain lock order and check time after any wait.
                jdbc.queryForList("SELECT facility_id FROM rhv_facility WHERE facility_id=? "
                        + (report && !sharedSnapshot ? "FOR UPDATE" : "FOR SHARE"), String.class, facilityId);
            }
            Instant now = clock.instant();
            if (principal == null || !accounts.isCurrent(principal)
                    || !now.isBefore(principal.issuedAt().plus(policy.absoluteTimeout())))
                throw new BadCredentialsException("unauthenticated");
            if (revision == null || revision < 1) throw new IllegalStateException("Invalid directory revision");
            AccessDecision.Allowed allowed = null;
            if (action != null) {
                var decision = sharedSnapshot ? access.authorizeConcurrentLocked(principal.accountId(), action, facilityId, studentId, now)
                        : access.authorizeLocked(principal.accountId(), action, facilityId, studentId, now);
                if (!(decision instanceof AccessDecision.Allowed current)) throw new AccessDeniedException("forbidden");
                allowed = current;
            }
            var context = new Context(revision, now, allowed);
            if (expectedVersion != null && !expectedVersion.equals(context.directoryVersion())) throw new VersionConflict();
            var rosterHistory = mutation ? new com.runnershigh.service.roster.MysqlRosterHistoryRepository(jdbc) : null;
            Instant preparedAt = mutation ? clock.instant() : null;
            if (mutation) {
                if (preparedAt.isBefore(now)) throw new IllegalStateException("Invalid directory snapshot time");
                rosterHistory.beforeMutation(revision, preparedAt);
            }
            T result = operation.apply(context);
            if (mutation) {
                Math.addExact(revision, 1);
                if (jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0") != 1)
                    throw new IllegalStateException("Invalid directory revision");
                Instant appliedAt = clock.instant();
                if (appliedAt.isBefore(preparedAt)) throw new IllegalStateException("Invalid directory snapshot time");
                rosterHistory.afterMutation(revision + 1, appliedAt);
            }
            return result;
        });
    }
}
