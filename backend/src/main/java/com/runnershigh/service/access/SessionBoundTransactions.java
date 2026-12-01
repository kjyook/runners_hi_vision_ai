package com.runnershigh.service.access;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import jakarta.servlet.http.HttpSession;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.auth.AuthAccountRepository;
import com.runnershigh.service.auth.AuthPolicy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Internal server boundary for authenticated HTTP requests and admitted commands. */
@Service
public final class SessionBoundTransactions {
    private static final class Presence extends DataSourceTransactionManager {
        Presence(DataSource source){super(source);}
        boolean active(){return isExistingTransaction(doGetTransaction());}
    }
    private final DirectoryTransactions directory;
    private final AccessService access;
    private final AuthAccountRepository accounts;
    private final AuthPolicy policy;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    public SessionBoundTransactions(DirectoryTransactions directory, AccessService access,
            AuthAccountRepository accounts, AuthPolicy policy, JdbcTemplate jdbc, Clock clock) {
        this.directory = directory; this.access = access; this.accounts = accounts;
        this.policy = policy; this.jdbc = jdbc; this.clock = clock;
    }

    /** No directory revision increment. All callback writes and validators share the same transaction. */
    public <T> T execute(AccountPrincipal principal, HttpSession session, String action,
            String facilityId, String studentId, Function<Context, T> callback) {
        return execute(principal, session, action, facilityId, studentId, false, callback);
    }

    /** Shares only the directory snapshot; session/domain locks and final validators remain unchanged. */
    public <T> T executeConcurrent(AccountPrincipal principal, HttpSession session, String action,
            String facilityId, String studentId, Function<Context, T> callback) {
        return execute(principal, session, action, facilityId, studentId, false, true, callback);
    }

    /** Returns the non-bearer lookup key only within the authorized END admission transaction. */
    public <T> T executeStudyEndAdmission(AccountPrincipal principal, HttpSession session, String facilityId,
            String studentId, BiFunction<Context, String, T> callback) {
        String sessionId = sessionId(session);
        return executeConcurrent(principal, session, "study.write", facilityId, studentId, context -> {
            String primaryId = jdbc.queryForObject("SELECT PRIMARY_ID FROM SPRING_SESSION WHERE SESSION_ID=?",
                    String.class, sessionId);
            if (primaryId == null) throw unauthenticated();
            return callback.apply(context, primaryId);
        });
    }

    /** Authorizes an exact student through the caller's current teacher membership and assignment. */
    public <T> T executeForAssignedTeacher(AccountPrincipal principal, HttpSession session, String action,
            String facilityId, String studentId, Function<Context, T> callback) {
        return execute(principal, session, action, facilityId, studentId, true, callback);
    }

    private <T> T execute(AccountPrincipal principal, HttpSession session, String action,
            String facilityId, String studentId, boolean requireAssignedTeacher, Function<Context, T> callback) {
        return execute(principal, session, action, facilityId, studentId, requireAssignedTeacher, false, callback);
    }

    private <T> T execute(AccountPrincipal principal, HttpSession session, String action,
            String facilityId, String studentId, boolean requireAssignedTeacher, boolean concurrent,
            Function<Context, T> callback) {
        String sessionId = sessionId(session);
        Supplier<Validation> verify = () -> validate(principal, session, sessionId, action, facilityId, studentId,
                requireAssignedTeacher, concurrent);
        Function<DirectoryTransactions.Context, T> operation = bound ->
                withSession(bound, hash(sessionId), action, verify, verify, callback);
        return concurrent ? directory.concurrentRead(principal, action, facilityId, studentId, operation)
                : directory.read(principal, action, facilityId, studentId, operation);
    }

    /** The server verified the device proof at admission. Re-enter only the command's original live session. */
    public <T> T executeQueuedStudyEnd(String accountId, long authVersion, Instant issuedAt,
            String sessionPrimaryId, String sessionKeyHash, String facilityId, String studentId,
            Function<Context, T> callback) {
        if (sessionPrimaryId == null || !sessionPrimaryId.matches("[0-9a-f-]{36}")
                || sessionKeyHash == null || !sessionKeyHash.matches("[0-9a-f]{64}")) {
            throw unauthenticated();
        }
        var principal = jdbc.query("SELECT login_id FROM rhv_account WHERE account_id=? AND status='active' AND auth_version=?",
                (row, index) -> new AccountPrincipal(accountId, row.getString(1), authVersion, issuedAt), accountId, authVersion)
                .stream().findFirst().orElseThrow(SessionBoundTransactions::unauthenticated);
        String action = "study.write";
        return directory.concurrentRead(principal, action, facilityId, studentId, bound ->
                withSession(bound, sessionKeyHash, action,
                        () -> validateQueuedStudyEnd(principal, sessionPrimaryId, sessionKeyHash, facilityId, studentId, false),
                        () -> validateQueuedStudyEnd(principal, sessionPrimaryId, sessionKeyHash, facilityId, studentId, true),
                        callback));
    }

    private <T> T withSession(DirectoryTransactions.Context bound, String sessionKeyHash, String action,
            Supplier<Validation> validate, Supplier<Validation> revalidate, Function<Context, T> callback) {
        Validation initial = validate.get();
        var context = new Context(bound, sessionKeyHash, action, initial);
        try {
            T result = Objects.requireNonNull(callback).apply(context);
            context.acceptingValidators = false;
            for (Runnable validator : List.copyOf(context.validators)) validator.run();
            Validation last = revalidate.get();
            if (!initial.authorization().scope().equals(last.authorization().scope())) {
                throw new AccessDeniedException("forbidden");
            }
            context.expiresAt = last.expiresAt();
            return result;
        } finally {
            context.active = false;
        }
    }

    /** Re-enters only observation ingestion with the server-persisted authority of an admitted packet. */
    public <T> T executeAcceptedObservation(AccountPrincipal principal, String authorityHash,
            String facilityId, String studentId, Function<Context, T> callback) {
        if (authorityHash == null || !authorityHash.matches("[0-9a-f]{64}")) throw unauthenticated();
        String action = "observation.write";
        return directory.concurrentRead(principal, action, facilityId, studentId, bound -> {
            var context = new Context(bound, authorityHash, action,
                    new Validation(principal.issuedAt().plus(policy.absoluteTimeout()), bound.authorization()));
            try {
                T result = callback.apply(context);
                context.acceptingValidators = false;
                for (var validator : List.copyOf(context.validators)) validator.run();
                Instant now = clock.instant();
                if (!accounts.isCurrent(principal) || now.isBefore(principal.issuedAt()) || !now.isBefore(context.expiresAt)) {
                    throw unauthenticated();
                }
                var decision = access.authorizeConcurrentLocked(principal.accountId(), action, facilityId, studentId, now);
                if (!(decision instanceof AccessDecision.Allowed current)
                        || !context.authorization.scope().equals(current.scope())) {
                    throw new AccessDeniedException("forbidden");
                }
                return result;
            } finally {
                context.active = false;
            }
        });
    }

    /** This object is an internal capability, not a DTO or a value accepted from client JSON. */
    public final class Context {
        private final Thread ownerThread=Thread.currentThread();
        private final DataSource source;
        private final ConnectionHolder holder;
        private final Connection connection;
        private final DirectoryTransactions.Context directoryContext;
        private final String sessionKeyHash;
        private final String action;
        private final AccessDecision.Allowed authorization;
        private final List<Runnable> validators = new ArrayList<>();
        private Instant expiresAt;
        private boolean active = true;
        private boolean acceptingValidators = true;
        private Context(DirectoryTransactions.Context directoryContext, String sessionKeyHash, String action, Validation validation) {
            this.directoryContext = directoryContext; this.sessionKeyHash = sessionKeyHash;
            this.action = action;
            this.expiresAt = validation.expiresAt(); this.authorization = validation.authorization();
            source=jdbc==null?null:jdbc.getDataSource();
            Object bound=source==null?null:TransactionSynchronizationManager.getResource(source);
            holder=bound instanceof ConnectionHolder value?value:null;
            Connection captured=null;
            if(holder!=null)try{captured=holder.getConnection();}catch(IllegalStateException ignored){/* Proof below fails closed. */}
            connection=captured;
        }
        private void requireActive() { if (!active||Thread.currentThread()!=ownerThread) throw new IllegalStateException("Authority context is no longer active"); }
        /** Exact current JDBC capability. JSON/principal fields and another live datasource are not proof. */
        public void requireJdbc(JdbcTemplate candidate){
            requireActive();
            if(source==null||holder==null||connection==null||candidate==null||candidate.getDataSource()!=source||jdbc.getDataSource()!=source
                    ||!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    ||TransactionSynchronizationManager.getResource(source)!=holder||!holder.isSynchronizedWithTransaction()||!new Presence(source).active())
                throw new IllegalStateException("authority_transaction_mismatch");
            try{if(holder.getConnection()!=connection||connection.getAutoCommit())throw new IllegalStateException("authority_transaction_mismatch");}
            catch(SQLException invalid){throw new IllegalStateException("authority_transaction_mismatch");}
        }
        public Instant now() { requireActive(); return clock.instant(); }
        public Instant startedAt() { requireActive(); return directoryContext.now(); }
        public Instant sessionExpiresAt() { requireActive(); return expiresAt; }
        public String directoryVersion() { requireActive(); return directoryContext.directoryVersion(); }
        public String sessionKeyHash() { requireActive(); return sessionKeyHash; }
        public String action() { requireActive(); return action; }
        public AccessDecision.Allowed authorization() { requireActive(); return authorization; }
        public void beforeCommit(Runnable validator) {
            requireActive();
            if (!acceptingValidators) throw new IllegalStateException("Authority validators are already running");
            validators.add(Objects.requireNonNull(validator));
        }
    }

    private Validation validate(AccountPrincipal principal, HttpSession session, String sessionId,
            String action, String facilityId, String studentId, boolean requireAssignedTeacher, boolean concurrent) {
        if (!sessionId.equals(sessionId(session)) || principal == null) throw unauthenticated();
        var rows = jdbc.query("SELECT PRINCIPAL_NAME, EXPIRY_TIME FROM SPRING_SESSION WHERE SESSION_ID=? FOR UPDATE",
                (row, index) -> new SessionRow(row.getString(1), row.getLong(2)), sessionId);
        if (!sessionId.equals(sessionId(session))) throw unauthenticated();
        return validateSession(principal, rows, action, facilityId, studentId, requireAssignedTeacher, concurrent);
    }

    private Validation validateQueuedStudyEnd(AccountPrincipal principal, String primaryId, String sessionKeyHash,
            String facilityId, String studentId, boolean lock) {
        // Lock only at final validation. If an HTTP request already holds this session row
        // while waiting for a device lock, roll back and let RabbitMQ retry instead of waiting on it.
        var rows = jdbc.query("""
                SELECT PRINCIPAL_NAME, EXPIRY_TIME FROM SPRING_SESSION
                WHERE PRIMARY_ID=? AND SHA2(SESSION_ID,256)=?
                """ + (lock ? " FOR UPDATE NOWAIT" : ""),
                (row, index) -> new SessionRow(row.getString(1), row.getLong(2)),
                primaryId, sessionKeyHash);
        return validateSession(principal, rows, "study.write", facilityId, studentId, false, true);
    }

    private Validation validateSession(AccountPrincipal principal, List<SessionRow> rows,
            String action, String facilityId, String studentId, boolean requireAssignedTeacher, boolean concurrent) {
        if (rows.size() != 1 || !principal.accountId().equals(rows.getFirst().principalName())) throw unauthenticated();
        // The row lock may have waited beyond expiry; never use a pre-wait time or principal check.
        Instant now = clock.instant();
        Instant absolute = principal.issuedAt().plus(policy.absoluteTimeout());
        if (!accounts.isCurrent(principal) || now.isBefore(principal.issuedAt()) || !now.isBefore(absolute)) {
            throw unauthenticated();
        }
        Instant idle = Instant.ofEpochMilli(rows.getFirst().expiryTime());
        Instant expiresAt = idle.isBefore(absolute) ? idle : absolute;
        if (!now.isBefore(expiresAt)) throw unauthenticated();
        var decision = requireAssignedTeacher
                ? access.authorizeLocked(principal.accountId(), action, facilityId, studentId, now, true)
                : concurrent ? access.authorizeConcurrentLocked(principal.accountId(), action, facilityId, studentId, now)
                : access.authorizeLocked(principal.accountId(), action, facilityId, studentId, now);
        if (!(decision instanceof AccessDecision.Allowed allowed))
            throw new AccessDeniedException("forbidden");
        return new Validation(expiresAt, allowed);
    }
    private record Validation(Instant expiresAt, AccessDecision.Allowed authorization) {}
    private record SessionRow(String principalName, long expiryTime) {}
    private static String sessionId(HttpSession session) {
        if (session == null) throw unauthenticated();
        try {
            String value = session.getId();
            if (value == null || value.isBlank()) throw unauthenticated();
            return value;
        } catch (IllegalStateException invalidated) { throw unauthenticated(); }
    }
    private static BadCredentialsException unauthenticated() { return new BadCredentialsException("unauthenticated"); }
    private static String hash(String sessionId) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sessionId.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable", impossible); }
    }
}
