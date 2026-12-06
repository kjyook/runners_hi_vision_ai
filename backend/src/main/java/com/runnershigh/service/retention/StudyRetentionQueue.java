package com.runnershigh.service.retention;

import java.sql.Date;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The InnoDB transaction is the claim. There is no process-owned lease to expire after a crash. */
final class StudyRetentionQueue {
    private record Work(long id, String facility, long turns, int failures, Date verified) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private final TransactionTemplate snapshot;

    StudyRetentionQueue(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        write = new TransactionTemplate(transactions);
        write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        snapshot = new TransactionTemplate(transactions);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    StudyRetentionJob.Result claim(Instant now, LocalDate cutoff, Instant nextCheck,
            BiFunction<String, TransactionStatus, StudyRetentionJob.Result> work) {
        requireOutermost();
        Work[] claimed = {null};
        try {
            return Objects.requireNonNull(write.execute(tx -> {
                var rows = jdbc.query("""
                        SELECT work_id,facility_id,turns,failures,verified_detail_cutoff
                        FROM rhv_study_retention_work FORCE INDEX (ix_study_retention_ready)
                        WHERE available_at_ms<=? ORDER BY available_at_ms,turns,orphan_scope,work_id
                        LIMIT 1 FOR UPDATE SKIP LOCKED
                        """, StudyRetentionQueue::read, now.toEpochMilli());
                if (rows.isEmpty()) return StudyRetentionJob.Result.idle();
                var row = rows.getFirst();
                claimed[0] = row;
                if (row.facility() != null) {
                    jdbc.queryForObject("SELECT facility_id FROM rhv_facility WHERE facility_id=? FOR UPDATE",
                            String.class, row.facility());
                }
                var result = work.apply(row.facility(), tx);
                if (result.outcome() == StudyRetentionJob.Outcome.RETRY) {
                    delay(row, now);
                } else {
                    boolean drained = result.outcome() == StudyRetentionJob.Outcome.SCOPE_DRAINED;
                    jdbc.update("""
                            UPDATE rhv_study_retention_work SET turns=turns+1,failures=0,
                                available_at_ms=?,verified_detail_cutoff=? WHERE work_id=?
                            """, (drained ? nextCheck : now).toEpochMilli(), drained ? Date.valueOf(cutoff) : null, row.id());
                }
                return result;
            }));
        } catch (RuntimeException failure) {
            // A deadlock can roll back the entire transaction, including its savepoints.
            // Delay only this exact attempt when another worker has not already claimed it.
            Work row = claimed[0];
            if (row == null) throw failure;
            write.executeWithoutResult(tx -> {
                var available = jdbc.queryForList("""
                        SELECT work_id FROM rhv_study_retention_work
                        WHERE work_id=? AND turns=? FOR UPDATE SKIP LOCKED
                        """, Long.class, row.id(), row.turns());
                if (!available.isEmpty()) delay(row, now);
            });
            return StudyRetentionJob.Result.transactionFailure(row.facility(), failure);
        }
    }

    private void delay(Work row, Instant now) {
        int failures = Math.min(row.failures() + 1, 7);
        long seconds = Math.min(300, 5L << (failures - 1));
        jdbc.update("""
                UPDATE rhv_study_retention_work SET turns=turns+1,failures=?,available_at_ms=?,
                    verified_detail_cutoff=NULL WHERE work_id=?
                """, failures, now.plus(Duration.ofSeconds(seconds)).toEpochMilli(), row.id());
    }

    /** Explicit audit, separate from the hot claim path. Read one stable snapshot, then briefly verify
     * that no scope was claimed or committed a turn while that snapshot was being inspected. */
    StudyRetentionJob.Inspection inspect(LocalDate cutoff, Predicate<String> hasRemaining, IntSupplier unregisteredResidualScopes) {
        requireOutermost();
        return Objects.requireNonNull(snapshot.execute(tx -> {
            List<Work> rows = jdbc.query("""
                    SELECT work_id,facility_id,turns,failures,verified_detail_cutoff
                    FROM rhv_study_retention_work
                    """, StudyRetentionQueue::read);
            var versions = new HashMap<Long, Long>();
            int unverified = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM rhv_facility f WHERE NOT EXISTS
                        (SELECT 1 FROM rhv_study_retention_work w WHERE w.facility_id=f.facility_id)
                    """, Integer.class);
            if (rows.stream().noneMatch(row -> row.facility() == null)) unverified++;
            int unregistered = unregisteredResidualScopes.getAsInt();
            int residual = unregistered;
            for (var row : rows) {
                versions.put(row.id(), row.turns());
                if (row.failures() != 0 || row.verified() == null || row.verified().toLocalDate().isBefore(cutoff)) unverified++;
                if (hasRemaining.test(row.facility())) residual++;
            }
            // These point-in-time locks last only until this diagnostic returns.
            var unchanged = jdbc.query("""
                    SELECT work_id,turns FROM rhv_study_retention_work ORDER BY work_id FOR SHARE SKIP LOCKED
                    """, (rs, n) -> Objects.equals(versions.get(rs.getLong(1)), rs.getLong(2)));
            int matching = (int) unchanged.stream().filter(Boolean.TRUE::equals).count();
            int busyOrChanged = Math.max(rows.size(), unchanged.size()) - matching;
            return new StudyRetentionJob.Inspection(cutoff, rows.size(), unverified, residual, busyOrChanged, unregistered);
        }));
    }

    private static Work read(java.sql.ResultSet rs, int ignored) throws java.sql.SQLException {
        return new Work(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getDate(5));
    }

    private static void requireOutermost() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("study_retention_requires_outermost_transaction");
        }
    }
}
