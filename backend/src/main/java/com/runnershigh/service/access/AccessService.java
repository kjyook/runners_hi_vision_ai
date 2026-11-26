package com.runnershigh.service.access;

import com.runnershigh.service.shared.MembershipView;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Objects;
import java.util.TimeZone;

/**
 * Internal server guard. accountId must come from the verified authentication principal, never a
 * request body/header. Every invocation reads current records in a fresh consistent MySQL snapshot.
 * Callers must apply the returned scope to the actual resource query and reauthorize a later request;
 * an Allowed value is not a reusable bearer credential. The supplied time is the server request time.
 */
@Service
public class AccessService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate readTransaction;
    private final ConcurrentObservationAuthorization concurrentObservations;

    public AccessService(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.concurrentObservations = new ConcurrentObservationAuthorization(jdbc,
                new ConcurrentObservationAuthorization.Limits(128,512,129));
        this.readTransaction = new TransactionTemplate(transactions);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        // Do not inherit an earlier caller transaction's stale identity snapshot.
        this.readTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public AccessDecision authorize(String accountId, String action, String facilityId, String studentId, Instant now) {
        if (!AccessPolicy.validRequest(action, facilityId, studentId, now)) return AccessDecision.deny("invalid_request");
        if (!AccessPolicy.validId(accountId)) return AccessDecision.deny("unauthenticated");
        return Objects.requireNonNull(readTransaction.execute(ignored -> {
            var snapshot = load(accountId, facilityId);
            try { return AccessPolicy.decide(snapshot, action, facilityId, studentId, now); }
            catch (IllegalArgumentException invalidRecords) { throw invalidRecords(); }
        }));
    }

    /** Internal transaction boundary only: caller must already hold the directory revision lock. */
    AccessDecision authorizeLocked(String accountId, String action, String facilityId, String studentId, Instant now) {
        return authorizeLocked(accountId, action, facilityId, studentId, now, false);
    }

    /** Only the new exact-student observation path uses a bounded historical identity closure. */
    AccessDecision authorizeConcurrentLocked(String accountId,String action,String facilityId,String studentId,Instant now) {
        if ("observation.write".equals(action) && studentId != null)
            return concurrentObservations.authorizeLocked(accountId,facilityId,studentId,now);
        return authorizeLocked(accountId,action,facilityId,studentId,now);
    }

    AccessDecision authorizeLocked(String accountId, String action, String facilityId, String studentId, Instant now,
            boolean requireAssignedTeacher) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            throw new IllegalStateException("Directory authorization requires a writable transaction");
        if (!AccessPolicy.validRequest(action, facilityId, studentId, now)) return AccessDecision.deny("invalid_request");
        if (!AccessPolicy.validId(accountId)) return AccessDecision.deny("unauthenticated");
        try { return AccessPolicy.decide(load(accountId, facilityId), action, facilityId, studentId, now, requireAssignedTeacher); }
        catch (IllegalArgumentException invalidRecords) { throw invalidRecords(); }
    }

    public List<MembershipView> currentMemberships(String accountId, Instant now) {
        if (!AccessPolicy.validId(accountId) || now == null) throw new BadCredentialsException("Authentication required");
        return Objects.requireNonNull(readTransaction.execute(ignored -> {
            if (!"active".equals(accountStatus(accountId))) throw new DisabledException("Account unavailable");
            var facilityIds = jdbc.query("SELECT DISTINCT facility_id FROM rhv_access_grant WHERE grant_kind='membership' AND account_id = ? ORDER BY facility_id",
                    (row, index) -> row.getString(1), accountId);
            List<MembershipView> result = new ArrayList<>();
            for (String facilityId : facilityIds) {
                var snapshot = load(accountId, facilityId);
                try { AccessPolicy.validateSnapshot(snapshot); }
                catch (IllegalArgumentException invalidRecords) { throw invalidRecords(); }
                if (!"active".equals(snapshot.facilityStatus())) continue;
                for (var membership : snapshot.memberships()) {
                    if (!membership.accountId().equals(accountId)
                            || !AccessPolicy.effective(membership.validFrom(), membership.validUntil(), now)) continue;
                    if ("student".equals(membership.role()) && snapshot.students().stream().noneMatch(student ->
                            student.studentId().equals(membership.studentId()) && "active".equals(student.status()))) continue;
                    result.add(new MembershipView(membership.membershipId(), facilityId, snapshot.facilityName(),
                            membership.role(), membership.studentId()));
                }
            }
            return List.copyOf(result);
        }));
    }

    private String accountStatus(String accountId) {
        return jdbc.query("SELECT status FROM rhv_account WHERE account_id = ?",
                (row, index) -> row.getString(1), accountId).stream().findFirst().orElse(null);
    }
    private AccessSnapshot load(String accountId, String facilityId) {
        Long revision = jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0", Long.class);
        if (revision == null || revision < 1) throw invalidRecords();
        var facility = jdbc.query("SELECT status, display_name FROM rhv_facility WHERE facility_id = ?",
                (row, index) -> new String[] { row.getString("status"), row.getString("display_name") }, facilityId)
                .stream().findFirst().orElse(null);
        var students = jdbc.query("SELECT student_id, status FROM rhv_student WHERE facility_id = ? ORDER BY student_id",
                (row, index) -> new AccessSnapshot.Student(row.getString("student_id"), row.getString("status")), facilityId);
        // Include other bindings in this facility so ambiguous student/account bindings fail closed.
        var memberships = jdbc.query("SELECT membership_id, account_id, role, student_id, valid_from, valid_until "
                        + "FROM rhv_access_grant WHERE grant_kind='membership' AND facility_id = ? ORDER BY membership_id",
                (row, index) -> new AccessSnapshot.Membership(row.getString("membership_id"), row.getString("account_id"),
                        row.getString("role"), row.getString("student_id"), time(row, "valid_from"), time(row, "valid_until")), facilityId);
        var assignments = jdbc.query("SELECT assignment_id, account_id, student_id, valid_from, valid_until "
                        + "FROM rhv_access_grant WHERE grant_kind='student_assignment' AND facility_id = ? ORDER BY assignment_id",
                (row, index) -> new AccessSnapshot.Assignment(row.getString("assignment_id"), row.getString("account_id"),
                        row.getString("student_id"), time(row, "valid_from"), time(row, "valid_until")), facilityId);
        return new AccessSnapshot("directory-v" + revision, accountId, accountStatus(accountId), facilityId,
                facility == null ? null : facility[0], facility == null ? null : facility[1], students, memberships, assignments);
    }
    private static Instant time(ResultSet row, String column) throws SQLException {
        var timestamp = row.getTimestamp(column, Calendar.getInstance(TimeZone.getTimeZone("UTC")));
        return timestamp == null ? null : timestamp.toInstant();
    }
    private static DataIntegrityViolationException invalidRecords() {
        // Do not leak identity contents or database details in user-visible error messages.
        return new DataIntegrityViolationException("Authoritative identity records are unavailable");
    }
}
