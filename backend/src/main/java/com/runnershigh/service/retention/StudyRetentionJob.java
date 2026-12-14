package com.runnershigh.service.retention;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.TransactionStatus;

/** One poll owns at most one facility, or the separate historical orphan-marker scope. */
public final class StudyRetentionJob {
    private static final Logger LOG = LoggerFactory.getLogger(StudyRetentionJob.class);
    private static final int MAX_CHUNKS_PER_WAKE = 16;
    private static final long WAKE_BUDGET_NANOS = Duration.ofSeconds(1).toNanos();
    public enum Outcome { DISABLED, IDLE, PROGRESSED, SCOPE_DRAINED, RETRY }

    public record Result(Outcome outcome, String facilityId, Map<String, Integer> updated, Set<String> failedPhases) {
        public Result {
            updated = Map.copyOf(updated);
            failedPhases = Set.copyOf(failedPhases);
        }
        static Result idle() { return new Result(Outcome.IDLE, null, Map.of(), Set.of()); }
        static Result transactionFailure(String facility, RuntimeException failure) {
            LOG.warn("study_retention_transaction_unavailable facility={} failure={}", facility, failure.getClass().getSimpleName());
            return new Result(Outcome.RETRY, facility, Map.of(), Set.of("transaction"));
        }
    }

    /** residualScopes includes the distinct unregisteredResidualScopes that require directory reconciliation. */
    public record Inspection(LocalDate detailCutoff, int scopes, int unverifiedScopes, int residualScopes,
            int busyOrChangedScopes, int unregisteredResidualScopes) {
        public boolean complete() {
            return scopes > 0 && unverifiedScopes == 0 && residualScopes == 0 && busyOrChangedScopes == 0;
        }
    }

    private final StudyRetentionQueue queue;
    private final StudyRetentionCleanup cleanup;
    private final StudyRetentionPolicy policy;
    private final Clock clock;

    StudyRetentionJob(StudyRetentionQueue queue, StudyRetentionCleanup cleanup, StudyRetentionPolicy policy, Clock clock) {
        this.queue = Objects.requireNonNull(queue);
        this.cleanup = Objects.requireNonNull(cleanup);
        this.policy = Objects.requireNonNull(policy);
        this.clock = Objects.requireNonNull(clock);
    }

    @Scheduled(fixedDelayString = "${rhv.study-retention.poll-delay:PT15S}",
            initialDelayString = "${rhv.study-retention.poll-delay:PT15S}")
    public void runScheduled() {
        pollAvailable(System::nanoTime);
    }

    void pollAvailable(LongSupplier monotonicNanos) {
        long start = monotonicNanos.getAsLong();
        for (int chunk = 0; chunk < MAX_CHUNKS_PER_WAKE; chunk++) {
            var result = runOnce();
            if (result.outcome() == Outcome.IDLE || result.outcome() == Outcome.DISABLED
                    || result.failedPhases().contains("transaction")) return;
            if (!result.updated().isEmpty()) {
                LOG.info("study_retention_chunk outcome={} facility={} counts={}", result.outcome(), result.facilityId(), result.updated());
            }
            if (monotonicNanos.getAsLong() - start >= WAKE_BUDGET_NANOS) return;
        }
    }

    public Result runOnce() {
        if (!policy.enabled()) return new Result(Outcome.DISABLED, null, Map.of(), Set.of());
        var at = clock.instant();
        var cutoff = LocalDate.parse(policy.detailCutoff(at));
        // Revisit apparently clean scopes for restored or late material. A new 02:00 boundary always wakes them earlier.
        var audit = at.plus(Duration.ofMinutes(5));
        var nextClose = policy.nextCutoffAt(at);
        return queue.claim(at, cutoff, audit.isBefore(nextClose) ? audit : nextClose,
                (facility, tx) -> process(facility, at, tx));
    }

    /** Global completion is an explicit, read-only diagnostic for a fixed instant, never an idle poll. */
    public Inspection inspect(Instant cutoffAt) {
        Objects.requireNonNull(cutoffAt);
        if (!policy.enabled()) throw new IllegalStateException("study_retention_disabled");
        return queue.inspect(LocalDate.parse(policy.detailCutoff(cutoffAt)), facility -> hasRemaining(facility, cutoffAt),
                () -> cleanup.unregisteredResidualScopes(cutoffAt, policy));
    }

    private boolean hasRemaining(String facility, Instant at) {
        return facility == null ? cleanup.hasOrphanConnectionRenewals(policy.detailEventLimit(at))
                : cleanup.hasRemaining(facility, at, policy);
    }

    private Result process(String facility, Instant at, TransactionStatus tx) {
        var phases = new Phases(tx, facility);
        var eventLimit = policy.detailEventLimit(at);
        if (facility == null) {
            phases.run("orphan_connection_renewals", () -> cleanup.expireOrphanConnectionRenewals(eventLimit));
        } else {
            phases.run("reports", () -> cleanup.expireReports(facility, policy.reportCutoff(at)));
            phases.run("split_bounded", () -> cleanup.splitBoundedReports(facility));
            phases.run("split_legacy", () -> cleanup.splitLegacyReports(facility));
            phases.run("report_details", () -> cleanup.expireReportDetails(facility, policy.detailCutoff(at)));
            phases.run("interval_stats", () -> cleanup.expireIntervalStats(facility, at, policy));
            phases.run("student_focus_hours", () -> cleanup.expireStudentFocusHours(facility, at, policy));
            phases.run("connection_renewals", () -> cleanup.expireConnectionRenewals(facility, eventLimit));
            if (cleanup.legacyObservationStoragePresent()) {
                phases.run("raw_capture", () -> cleanup.expireRawCaptures(facility, eventLimit));
                phases.run("raw_orphan", () -> cleanup.expireOrphanObservations(facility, eventLimit));
            }
        }
        if (phases.failed.isEmpty() && phases.updated.isEmpty() && hasRemaining(facility, at)) {
            // A row skipped by a bounded operation is unfinished work even when the operation changed zero rows.
            phases.failed.add("residual_work");
        }
        Outcome outcome = !phases.failed.isEmpty() ? Outcome.RETRY :
                phases.updated.isEmpty() ? Outcome.SCOPE_DRAINED : Outcome.PROGRESSED;
        return new Result(outcome, facility, phases.updated, phases.failed);
    }

    private static final class Phases {
        final TransactionStatus tx;
        final String facility;
        final Map<String, Integer> updated = new LinkedHashMap<>();
        final Set<String> failed = new LinkedHashSet<>();

        Phases(TransactionStatus tx, String facility) {
            this.tx = tx;
            this.facility = facility;
        }

        void run(String name, IntSupplier action) {
            var savepoint = tx.createSavepoint();
            try {
                int count = action.getAsInt();
                if (count > 0) updated.put(name, count);
            } catch (RuntimeException failure) {
                // Record the statement failure before a deadlock or lost connection can invalidate the savepoint.
                SQLException sql = null;
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    if (cause instanceof SQLException dbFailure) {
                        sql = dbFailure;
                        break;
                    }
                }
                LOG.warn("study_retention_phase_unavailable facility={} phase={} failure={} sqlState={} dbCode={}",
                        facility, name, failure.getClass().getSimpleName(),
                        sql == null ? null : sql.getSQLState(), sql == null ? null : sql.getErrorCode());
                tx.rollbackToSavepoint(savepoint);
                failed.add(name);
            }
            tx.releaseSavepoint(savepoint);
        }
    }
}
