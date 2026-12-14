package com.runnershigh.service.reports;

import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.shared.ServiceTime;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;

import static com.runnershigh.service.observations.ObservationValues.MAX;
import static com.runnershigh.service.observations.ObservationValues.id;
import static com.runnershigh.service.observations.ObservationValues.instant;

/** Storage for the caller's confirmation within the caller's live transaction. */
public final class MysqlReportConfirmationRepository {
    public record Target(String facilityId, String studentId, String reportId, long revision) {
        public Target {
            if (!id(facilityId) || !id(studentId) || !id(reportId) || revision < 1 || revision > MAX) {
                throw new IllegalArgumentException("invalid_report_confirmation_target");
            }
        }
    }

    public record Confirmation(int schemaVersion, String confirmationId, Target target,
            String confirmedByAccountId, String confirmedAt) {
        public Confirmation {
            Objects.requireNonNull(target);
            if (schemaVersion != 1 || !id(confirmationId) || !id(confirmedByAccountId) || !instant(confirmedAt)) {
                throw new IllegalArgumentException("invalid_report_confirmation");
            }
        }
    }

    public sealed interface State permits Confirmed, Missing {}
    public record Confirmed(Confirmation confirmation) implements State {}
    public enum Missing implements State { UNCONFIRMED, TARGET_NOT_FOUND }

    private static final String SELECT = """
            SELECT r.service_date, c.confirmation_id, c.confirmed_at_ms
            FROM rhv_report_student r
            LEFT JOIN rhv_report_bundle b ON b.facility_id=r.facility_id AND b.service_date=r.service_date
              AND b.revision=r.facility_revision AND b.publication_state='committed'
            LEFT JOIN rhv_report_confirmation c
              ON c.report_id=r.report_id AND c.report_revision=r.revision
              AND c.confirmed_by_account_id=?
            WHERE r.report_id=? AND r.revision=? AND r.facility_id=? AND r.student_id=?
              AND (r.facility_revision IS NULL OR b.revision IS NOT NULL)
            """;
    private final JdbcTemplate jdbc;
    private final StudyRetentionPolicy retention;

    public MysqlReportConfirmationRepository(JdbcTemplate jdbc) {
        this(jdbc, StudyRetentionPolicy.disabled());
    }

    public MysqlReportConfirmationRepository(JdbcTemplate jdbc, StudyRetentionPolicy retention) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.retention = Objects.requireNonNull(retention);
    }

    public State read(SessionBoundTransactions.Context context, Target target) {
        String accountId = requireScope(context, target, "report.read");
        State state = select(context, target, accountId, false);
        context.requireJdbc(jdbc);
        return state;
    }

    public State confirm(SessionBoundTransactions.Context context, Target target) {
        String accountId = requireScope(context, target, "review.write");
        // The exact report row lock serializes the read and first insert.
        State existing = select(context, target, accountId, true);
        context.requireJdbc(jdbc);
        if (existing != Missing.UNCONFIRMED) return existing;

        long millis = context.now().toEpochMilli();
        var first = new Confirmation(1, UUID.randomUUID().toString(), target, accountId, format(millis));
        int written = jdbc.update("""
                INSERT INTO rhv_report_confirmation
                    (report_id, report_revision, confirmed_by_account_id, confirmation_id, confirmed_at_ms)
                VALUES (?, ?, ?, ?, ?)
                """, target.reportId(), target.revision(), accountId, first.confirmationId(), millis);
        if (written != 1) throw new IllegalStateException("report_confirmation_write_failed");
        context.requireJdbc(jdbc);
        return new Confirmed(first);
    }

    private State select(SessionBoundTransactions.Context context, Target target, String accountId, boolean forUpdate) {
        var rows = jdbc.<State>query(SELECT + (forUpdate ? " FOR UPDATE" : " FOR SHARE"), (row, index) -> {
            if (retention.enabled() && retention.reportExpired(row.getString("service_date"), context.now())) {
                return Missing.TARGET_NOT_FOUND;
            }
            String confirmationId = row.getString("confirmation_id");
            if (confirmationId == null) return Missing.UNCONFIRMED;
            return new Confirmed(new Confirmation(1, confirmationId, target, accountId,
                    format(row.getLong("confirmed_at_ms"))));
        }, accountId, target.reportId(), target.revision(), target.facilityId(), target.studentId());
        if (rows.isEmpty()) return Missing.TARGET_NOT_FOUND;
        if (rows.size() != 1) throw new IllegalStateException("invalid_report_confirmation_count");
        return rows.getFirst();
    }

    private String requireScope(SessionBoundTransactions.Context context, Target target, String action) {
        Objects.requireNonNull(context).requireJdbc(jdbc);
        Objects.requireNonNull(target);
        var authorization = context.authorization();
        boolean matches = switch (authorization.scope()) {
            case AccessDecision.FacilityScope scope -> scope.facilityId().equals(target.facilityId());
            case AccessDecision.StudentsScope scope -> scope.facilityId().equals(target.facilityId())
                    && scope.studentIds().contains(target.studentId());
        };
        if (!action.equals(context.action()) || !matches || !id(authorization.accountId())) {
            throw new AccessDeniedException("forbidden");
        }
        return authorization.accountId();
    }

    private static String format(long millis) {
        return ServiceTime.format(Instant.ofEpochMilli(millis));
    }
}
