package com.runnershigh.service.retention;

import com.runnershigh.service.observations.ObservationValues;
import com.runnershigh.service.reports.LegacyReportDetailStorage;
import com.runnershigh.service.reports.bounded.BoundedReportDetailStorage;
import com.runnershigh.service.reports.bounded.BoundedReportPreparation;
import com.runnershigh.service.shared.ServiceTime;
import com.runnershigh.service.studentnav.DayStatsService;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Physical retention. Expired-day visibility and intake fences apply independently of this backlog. */
public final class StudyRetentionCleanup {
    private static final String CANONICAL_EVENT = "^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}[.][0-9]{3}Z$";

    private static final String ORPHAN_OBSERVATION = """
            AND NOT EXISTS (SELECT 1 FROM rhv_capture c WHERE c.capture_id=candidate.capture_id
                AND c.facility_id=candidate.facility_id AND c.student_id=candidate.student_id AND c.device_id=candidate.device_id)
            """;

    private record Day(String facility, String date) {
        Object[] args() {
            return new Object[] {facility, date};
        }
    }

    // Drive the delete from a bounded list of physical keys. Scanning the detail view by
    // (report_id,revision) could lock another facility's rows even with disjoint logical keys.
    static final String DELETE_SELECTED_DETAILS = """
            DELETE /*+ NO_BNL(d) */ d
            FROM JSON_TABLE(?, '$[*]' COLUMNS (row_id BIGINT PATH '$')) AS selected
            STRAIGHT_JOIN rhv_report_student_data AS d FORCE INDEX (PRIMARY) ON d.row_id=selected.row_id
            WHERE d.record_kind='detail'
            """;

    private record FocusHourScope(String facility, String student, LocalDate date) {}

    private record StudentArchive(String studentId, boolean archiveDay, boolean archiveSpill) {}

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final int batchSize;
    private final DayStatsService studentDays;

    public StudyRetentionCleanup(JdbcTemplate jdbc, int batchSize, DayStatsService studentDays) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.namedJdbc = new NamedParameterJdbcTemplate(jdbc);
        if (batchSize < 1 || batchSize > 500) {
            throw new IllegalArgumentException("invalid_study_retention_batch_size");
        }
        this.batchSize = batchSize;
        this.studentDays = Objects.requireNonNull(studentDays);
    }

    int splitBoundedReports(String facility) {
        requireWriteTransaction();
        return new BoundedReportDetailStorage(jdbc).splitExisting(facility, Math.min(batchSize, 20));
    }

    int splitLegacyReports(String facility) {
        requireWriteTransaction();
        return new LegacyReportDetailStorage(jdbc).splitExisting(facility, Math.min(batchSize, 2));
    }

    int expireReportDetails(String facility, String cutoff) {
        requireWriteTransaction();
        var keys = jdbc.queryForList("""
                SELECT d.row_id FROM rhv_report_student s
                JOIN rhv_report_student_data d ON d.detail_report_id=s.report_id AND d.detail_revision=s.revision
                    AND d.record_kind='detail'
                WHERE s.facility_id=? AND s.service_date<=?
                ORDER BY s.service_date, s.report_id, s.revision LIMIT ?
                """, Long.class, facility, cutoff, batchSize);
        return deleteDetails(keys);
    }

    int expireIntervalStats(String facility, Instant now, StudyRetentionPolicy policy) {
        requireWriteTransaction();
        var days = jdbc.query("""
                SELECT facility_id, service_date FROM rhv_study_sync_control
                WHERE facility_id=? AND service_date<>'' AND service_date<=? ORDER BY service_date, student_id LIMIT 1
                """, (row, index) -> new Day(row.getString(1), row.getString(2)), facility, policy.detailCutoff(now));
        if (days.isEmpty()) {
            // Rejected-only submissions have a delivery row but no student/day aggregate.
            return deleteBatch("DELETE FROM rhv_study_interval WHERE facility_id=? AND interval_revision=-1 AND service_date<=?",
                    batchSize, facility, policy.detailCutoff(now));
        }
        var day = days.getFirst();
        lockSingleton("SELECT facility_id FROM rhv_study_sync_control WHERE facility_id=? AND student_id='' AND service_date='' FOR UPDATE",
                day.facility());

        // A separate committed poll precedes deletion. All source rows remain while any summary is missing.
        int archived = archiveStudentDays(day, now, LocalDate.parse(policy.reportCutoff(now)));
        if (archived > 0) return archived;

        // Keep the day key until all source and receipt rows have been removed.
        int remaining = batchSize;
        for (var table : List.of("rhv_study_recent", "rhv_study_interval_revision", "rhv_study_interval_root")) {
            // After a partial restore another student's day key does not authorize purging these sources.
            remaining -= deleteBatch("""
                    DELETE FROM %1$s WHERE facility_id=? AND service_date=? AND EXISTS (
                        SELECT 1 FROM rhv_study_sync_control d WHERE d.facility_id=%1$s.facility_id
                            AND d.student_id=%1$s.student_id AND d.service_date=%1$s.service_date)
                    """.formatted(table), remaining, day.args());
            if (remaining == 0) return batchSize;
        }
        remaining -= deleteDayRows("rhv_study_sync_control", remaining, day);
        return batchSize - remaining;
    }

    private int archiveStudentDays(Day day, Instant now, LocalDate summaryCutoff) {
        LocalDate date = LocalDate.parse(day.date());
        LocalDate next = date.plusDays(1);
        if (!next.isAfter(summaryCutoff)) return 0;
        var nextRange = StudyMetrics.dayRange(next);
        var students = jdbc.query("""
                SELECT d.student_id, (? AND COALESCE(a.archived, FALSE)=FALSE) AS archive_day,
                       (COALESCE(b.archived, FALSE)=FALSE AND EXISTS (
                           SELECT 1 FROM rhv_study_interval_root r
                           WHERE r.facility_id=d.facility_id AND r.student_id=d.student_id AND r.service_date=d.service_date
                             AND r.latest_revision>0 AND r.window_end_ms>? AND r.window_start_ms<?
                       )) AS archive_spill
                FROM rhv_study_sync_control d
                JOIN rhv_student s ON s.facility_id=d.facility_id AND s.student_id=d.student_id
                LEFT JOIN rhv_nav_focus_day a ON a.facility_id=d.facility_id AND a.student_id=d.student_id AND a.study_date=?
                LEFT JOIN rhv_nav_focus_day b ON b.facility_id=d.facility_id AND b.student_id=d.student_id AND b.study_date=?
                WHERE d.facility_id=? AND d.service_date=? AND d.interval_count>0
                HAVING archive_day OR archive_spill
                ORDER BY d.student_id LIMIT ?
                """, (row, index) -> new StudentArchive(row.getString(1), row.getBoolean(2), row.getBoolean(3)),
                date.isAfter(summaryCutoff), nextRange[0].toEpochMilli(), nextRange[1].toEpochMilli(),
                Date.valueOf(date), Date.valueOf(next), day.facility(), day.date(), Math.min(batchSize, 8));
        for (var student : students) {
            if (student.archiveDay()) studentDays.archive(day.facility(), student.studentId(), date, date, now);
            // At the first physical source expiry, preserve the adjacent calendar day's overnight observations.
            if (student.archiveSpill()) studentDays.archive(day.facility(), student.studentId(), next, date, now);
        }
        return students.size();
    }

    int expireStudentFocusHours(String facility, Instant now, StudyRetentionPolicy policy) {
        var detailCutoff = Date.valueOf(policy.detailCutoff(now));
        var summaryCutoff = LocalDate.parse(policy.reportCutoff(now));
        requireWriteTransaction();
        var candidates = jdbc.query("""
                SELECT facility_id, student_id, study_date FROM rhv_nav_focus_day
                WHERE facility_id=? AND study_date<=? AND hourly_stats IS NOT NULL ORDER BY study_date, student_id LIMIT ?
                """, (row, index) -> new FocusHourScope(row.getString(1), row.getString(2), row.getObject(3, LocalDate.class)),
                facility, detailCutoff, Math.min(batchSize, 8));
        for (var scope : candidates) {
            if (scope.date().isAfter(summaryCutoff)) {
                studentDays.archive(scope.facility(), scope.student(), scope.date(), scope.date(), now);
            } else {
                jdbc.update("UPDATE rhv_nav_focus_day SET hourly_stats=NULL WHERE facility_id=? AND student_id=? AND study_date=?",
                        scope.facility(), scope.student(), Date.valueOf(scope.date()));
            }
        }
        return candidates.size();
    }

    int expireConnectionRenewals(String facility, Instant eventLimit) {
        return clearRenewalMarkers(Objects.requireNonNull(facility), eventLimit);
    }

    // Archived versions survive deletion of their registration. They can no longer be assigned to a facility.
    int expireOrphanConnectionRenewals(Instant eventLimit) {
        return clearRenewalMarkers(null, eventLimit);
    }

    private int clearRenewalMarkers(String facility, Instant eventLimit) {
        requireWriteTransaction();
        String owner = facility == null
                ? "NOT EXISTS (SELECT 1 FROM rhv_device_registration d WHERE d.device_id=v.device_id)"
                : "EXISTS (SELECT 1 FROM rhv_device_registration d WHERE d.device_id=v.device_id AND d.facility_id=:facility)";
        var parameters = new MapSqlParameterSource()
                .addValue("facility", facility).addValue("limit", batchSize).addValue("eventLimit", eventLimit.toEpochMilli());
        // Pick keys without row locks so markers owned by another facility never enter the write set.
        var keys = namedJdbc.query("""
                SELECT connection_id, revision FROM rhv_device_connection_version v
                WHERE renewed_at_ms<:eventLimit AND %s ORDER BY renewed_at_ms,connection_id,revision LIMIT :limit
                """.formatted(owner), parameters, (row, index) -> new Object[] {row.getString(1), row.getLong(2)});
        if (keys.isEmpty()) return 0;
        parameters.addValue("keys", keys);
        return namedJdbc.update("""
                UPDATE rhv_device_connection_version v SET renewed_at_ms=NULL
                WHERE (connection_id,revision) IN (:keys) AND renewed_at_ms<:eventLimit AND %s
                """.formatted(owner), parameters);
    }

    boolean hasOrphanConnectionRenewals(Instant eventLimit) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM rhv_device_connection_version v WHERE renewed_at_ms<?
                    AND NOT EXISTS (SELECT 1 FROM rhv_device_registration d WHERE d.device_id=v.device_id))
                """, Boolean.class, eventLimit.toEpochMilli()));
    }

    int expireReports(String facility, String cutoff) {
        requireWriteTransaction();
        var days = jdbc.query("""
                SELECT facility_id, service_date FROM (
                    (SELECT facility_id, service_date FROM rhv_report_day
                        WHERE facility_id=? AND service_date<=? ORDER BY service_date LIMIT 1)
                    UNION ALL
                    (SELECT facility_id, service_date FROM rhv_report_student
                        WHERE facility_id=? AND service_date<=? AND facility_revision IS NULL
                        ORDER BY service_date, facility_id LIMIT 1)
                ) expired ORDER BY service_date, facility_id LIMIT 1
                """, (row, index) -> new Day(row.getString(1), row.getString(2)), facility, cutoff, facility, cutoff);
        if (days.isEmpty()) return 0;
        var day = days.getFirst();
        jdbc.queryForList("SELECT facility_id FROM rhv_report_day WHERE facility_id=? AND service_date=? FOR UPDATE",
                day.args());
        // Bound the outer side to this facility/day and probe confirmations by their composite key.
        // Freshly loaded tables can otherwise join all confirmations to each candidate report.
        var confirmations = jdbc.query("""
                SELECT /*+ NO_BNL(c) */ c.confirmation_id FROM rhv_report_student s
                STRAIGHT_JOIN rhv_report_confirmation c FORCE INDEX (PRIMARY)
                    ON c.report_id=s.report_id AND c.report_revision=s.revision
                WHERE s.facility_id=? AND s.service_date=? LIMIT ?
                """, (row, index) -> row.getString(1), day.facility(), day.date(), batchSize);
        int remaining = batchSize;
        if (!confirmations.isEmpty()) {
            remaining -= deleteKeys("rhv_report_confirmation", "confirmation_id", confirmations);
            if (remaining == 0) return batchSize;
        }

        remaining -= deleteBatch("""
                DELETE FROM rhv_report_publication_member
                WHERE job_id IN (SELECT job_id FROM rhv_report_publication_job
                    WHERE facility_id=? AND service_date=?)
                """, remaining, day.args());
        if (remaining == 0) return batchSize;

        remaining -= deleteReportDetailsForDay(remaining, day);
        if (remaining == 0) return batchSize;

        if (legacyObservationStoragePresent()) {
            for (var table : List.of("rhv_report_evidence_intent", "rhv_report_evidence_selection")) {
                remaining -= deleteDayRows(table, remaining, day);
                if (remaining == 0) return batchSize;
            }
        }
        for (var table : List.of("rhv_report_slot", "rhv_report_publication_job", "rhv_report_student",
                "rhv_report_bundle", "rhv_report_day")) {
            remaining -= deleteDayRows(table, remaining, day);
            if (remaining == 0) break;
        }
        return batchSize - remaining;
    }

    /** Cold audit only. A standalone report or compact intake row can outlive the directory entry.
     * Count distinct missing scopes and leave their data intact for reconciliation. */
    int unregisteredResidualScopes(Instant cutoffAt, StudyRetentionPolicy policy) {
        return namedJdbc.queryForObject("""
                SELECT COUNT(*) FROM (
                    SELECT s.facility_id FROM rhv_report_student s
                    WHERE s.facility_revision IS NULL AND (
                        s.service_date<=:reportCutoff
                        OR (s.service_date<=:detailCutoff AND EXISTS (
                            SELECT 1 FROM rhv_report_student_detail d WHERE d.report_id=s.report_id AND d.revision=s.revision))
                        OR (s.payload_schema=:boundedSchema AND s.summary_hash IS NULL))
                    UNION SELECT facility_id FROM rhv_study_sync_control WHERE service_date<>'' AND service_date<=:detailCutoff
                    UNION SELECT facility_id FROM rhv_study_interval WHERE service_date<=:detailCutoff
                    UNION SELECT facility_id FROM rhv_study_recent WHERE service_date<=:detailCutoff
                ) due WHERE NOT EXISTS (SELECT 1 FROM rhv_facility f WHERE f.facility_id=due.facility_id)
                """, Map.of("reportCutoff", policy.reportCutoff(cutoffAt), "detailCutoff", policy.detailCutoff(cutoffAt),
                        "boundedSchema", BoundedReportPreparation.PAYLOAD_SCHEMA), Integer.class);
    }

    /** An ordinary snapshot read: a competing worker holding the scope must remain visible to completion checks. */
    boolean hasRemaining(String facility, Instant cutoffAt, StudyRetentionPolicy policy) {
        var eventLimit = policy.detailEventLimit(cutoffAt);
        String detailCutoff = policy.detailCutoff(cutoffAt);
        var parameters = Map.of("facility", facility, "reportCutoff", policy.reportCutoff(cutoffAt),
                "detailCutoff", detailCutoff, "detailDate", Date.valueOf(detailCutoff),
                "eventLimit", eventLimit.toEpochMilli(), "boundedSchema", BoundedReportPreparation.PAYLOAD_SCHEMA);
        boolean remaining = Boolean.TRUE.equals(namedJdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM rhv_report_day
                         WHERE facility_id=:facility AND service_date<=:reportCutoff)
                    OR EXISTS (SELECT 1 FROM rhv_report_student
                         WHERE facility_id=:facility AND facility_revision IS NULL AND service_date<=:reportCutoff)
                    OR EXISTS (SELECT 1 FROM rhv_report_student s JOIN rhv_report_student_detail d
                         ON d.report_id=s.report_id AND d.revision=s.revision
                         WHERE s.facility_id=:facility AND s.service_date<=:detailCutoff)
                    OR EXISTS (SELECT 1 FROM rhv_report_student
                         WHERE facility_id=:facility AND payload_schema=:boundedSchema AND summary_hash IS NULL)
                    OR EXISTS (SELECT 1 FROM rhv_report_bundle
                         WHERE facility_id=:facility AND storage_kind='raw-full-v1'
                           AND publication_state='committed' AND summary_hash IS NULL)
                    OR EXISTS (SELECT 1 FROM rhv_study_sync_control
                         WHERE facility_id=:facility AND service_date<>'' AND service_date<=:detailCutoff)
                    OR EXISTS (SELECT 1 FROM rhv_study_interval
                         WHERE facility_id=:facility AND service_date<=:detailCutoff)
                    OR EXISTS (SELECT 1 FROM rhv_study_recent
                         WHERE facility_id=:facility AND service_date<=:detailCutoff)
                    OR EXISTS (SELECT 1 FROM rhv_nav_focus_day
                         WHERE facility_id=:facility AND study_date<=:detailDate AND hourly_stats IS NOT NULL)
                    OR EXISTS (SELECT 1 FROM rhv_device_connection_version v JOIN rhv_device_registration d
                         ON v.device_id=d.device_id WHERE d.facility_id=:facility AND v.renewed_at_ms<:eventLimit)
                """, parameters, Boolean.class));
        if (remaining) return true;
        return legacyObservationStoragePresent()
                && (!expiredRawKeys(facility, "rhv_capture", "capture_id", "", eventLimit, 1).isEmpty()
                    || !expiredRawKeys(facility, "rhv_observation", "observation_id", ORPHAN_OBSERVATION, eventLimit, 1).isEmpty());
    }

    boolean legacyObservationStoragePresent() {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM information_schema.TABLES
                    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='rhv_intake_revision' AND TABLE_TYPE='BASE TABLE')
                """, Boolean.class));
    }

    private int deleteReportDetailsForDay(int limit, Day day) {
        var keys = jdbc.queryForList("""
                SELECT d.row_id FROM rhv_report_student s
                JOIN rhv_report_student_data d ON d.detail_report_id=s.report_id AND d.detail_revision=s.revision
                    AND d.record_kind='detail'
                WHERE s.facility_id=? AND s.service_date=? ORDER BY s.report_id,s.revision LIMIT ?
                """, Long.class, day.facility(), day.date(), limit);
        return deleteDetails(keys);
    }

    private int deleteDetails(List<Long> rowIds) {
        return rowIds.isEmpty() ? 0 : jdbc.update(DELETE_SELECTED_DETAILS, ObservationValues.encode(rowIds));
    }

    int expireRawCaptures(String facility, Instant eventLimit) {
        requireWriteTransaction();
        lockLegacyIntakeForRead();
        var captures = expiredRawKeys(facility, "rhv_capture", "capture_id", "", eventLimit, batchSize);
        if (captures.isEmpty()) return 0;
        var candidates = new ArrayList<Object>(captures);
        candidates.add(batchSize);
        var observations = jdbc.queryForList("""
                SELECT o.observation_id FROM rhv_observation o
                JOIN rhv_capture c ON c.capture_id=o.capture_id AND c.facility_id=o.facility_id
                    AND c.student_id=o.student_id AND c.device_id=o.device_id
                WHERE c.capture_id IN (%s) LIMIT ?
                """.formatted(placeholders(captures.size())), String.class, candidates.toArray());
        if (!observations.isEmpty()) return deleteObservationDependencies(observations);
        int audits = deleteKeys("rhv_capture_assessment_audit", "capture_id", captures);
        return audits + deleteKeys("rhv_capture", "capture_id", captures);
    }

    int expireOrphanObservations(String facility, Instant eventLimit) {
        requireWriteTransaction();
        lockLegacyIntakeForRead();
        var observations = expiredRawKeys(facility, "rhv_observation", "observation_id", ORPHAN_OBSERVATION, eventLimit, batchSize);
        return observations.isEmpty() ? 0 : deleteObservationDependencies(observations);
    }

    private int deleteObservationDependencies(List<String> observations) {
        var arguments = new ArrayList<Object>(observations);
        arguments.add(batchSize);
        var aliases = jdbc.queryForList("""
                SELECT alias_id FROM rhv_observation_alias WHERE canonical_id IN (%s) LIMIT ?
                """.formatted(placeholders(observations.size())), String.class, arguments.toArray());
        if (!aliases.isEmpty()) {
            int removed = deleteKeys("rhv_observation_alias", "alias_id", aliases);
            return removed + deleteKeys("rhv_observation_key", "observation_id", aliases);
        }
        int removed = deleteKeys("rhv_observation_state", "observation_id", observations);
        removed += deleteKeys("rhv_observation_assessment_audit", "observation_id", observations);
        removed += deleteKeys("rhv_observation", "observation_id", observations);
        return removed + deleteKeys("rhv_observation_key", "observation_id", observations);
    }

    private List<String> expiredRawKeys(String facility, String table, String key, String restrict, Instant eventLimit, int limit) {
        // New writes validate the UTC timestamp on intake. Old rows with no wire timestamp use their receipt date.
        var events = jdbc.queryForList("""
                SELECT candidate.%s FROM %s candidate WHERE candidate.facility_id=? AND candidate.retention_event_at<?
                    AND REGEXP_LIKE(candidate.retention_event_at, ?, 'c') %s
                ORDER BY candidate.retention_event_at LIMIT ?
                """.formatted(key, table, restrict), String.class, facility, ServiceTime.format(eventLimit), CANONICAL_EVENT, limit);
        if (events.size() == limit) return events;
        var result = new ArrayList<>(events);
        result.addAll(jdbc.queryForList("""
                SELECT candidate.%s FROM %s candidate WHERE candidate.facility_id=? AND candidate.received_at_ms<?
                    AND (candidate.retention_event_at IS NULL OR NOT REGEXP_LIKE(candidate.retention_event_at, ?, 'c')) %s
                ORDER BY candidate.received_at_ms LIMIT ?
                """.formatted(key, table, restrict), String.class,
                facility, eventLimit.toEpochMilli(), CANONICAL_EVENT, limit - events.size()));
        return result;
    }

    private void lockLegacyIntakeForRead() {
        lockSingleton("SELECT singleton FROM rhv_intake_revision WHERE singleton=1 FOR SHARE");
    }

    private void lockSingleton(String sql, Object... args) {
        if (jdbc.queryForList(sql, args).size() != 1) throw new IllegalStateException("study_retention_lock_unavailable");
    }

    private void requireWriteTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("study_retention_requires_claim_transaction");
        }
    }

    private int deleteDayRows(String table, int limit, Day day) {
        return deleteBatch("DELETE FROM " + table + " WHERE facility_id=? AND service_date=?", limit, day.args());
    }

    private int deleteBatch(String predicate, int limit, Object... args) {
        var parameters = new ArrayList<Object>();
        Collections.addAll(parameters, args);
        parameters.add(limit);
        return jdbc.update(predicate + " LIMIT ?", parameters.toArray());
    }

    private int deleteKeys(String table, String key, List<String> identifiers) {
        return jdbc.update("DELETE FROM " + table + " WHERE " + key + " IN (" + placeholders(identifiers.size()) + ")",
                identifiers.toArray());
    }

    private static String placeholders(int size) {
        return String.join(",", Collections.nCopies(size, "?"));
    }
}
