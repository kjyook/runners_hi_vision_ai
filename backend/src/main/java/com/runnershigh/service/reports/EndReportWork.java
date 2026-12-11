package com.runnershigh.service.reports;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.observations.StudyIntervalPolicyRegistry;
import com.runnershigh.service.reports.bounded.EndReportStorage;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.shared.ServiceTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import static com.runnershigh.service.observations.ObservationValues.*;

/** The committed study END is both the source of scope and the restart-safe work item. */
@Component
@EnableScheduling
@ConditionalOnProperty(prefix = "rhv", name = {"study-intervals.enabled", "end-report.enabled"}, havingValue = "true")
public final class EndReportWork {
    private static final long WAIT_MS = 120_000;
    private static final long RETRY_MS = 10_000;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final String WORKER = "student-end-report-v1";
    private static final String START = "2000-01-01T00:00:00.000Z";
    private static final String END = "9999-12-31T00:00:00.000Z";
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(EndReportWork.class);

    private record Work(String eventId, String facility, String date, String student, long sequence, long ended) {}

    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactions;
    private final Clock clock;
    private final StudyIntervalPolicyRegistry policies;
    private final MysqlStudyIntervalRepository intervals;
    private final StudyRetentionPolicy retention;
    private final EndReportStorage storage;

    public EndReportWork(JdbcTemplate jdbc, PlatformTransactionManager transactions, Clock clock,
            StudyIntervalPolicyRegistry policies, MysqlStudyIntervalRepository intervals, StudyRetentionPolicy retention) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.clock = clock;
        this.policies = policies;
        this.intervals = intervals;
        this.retention = retention;
        this.storage = new EndReportStorage(jdbc);
    }

    public void schedule(SessionBoundTransactions.Context context, Map<String, Object> event) {
        context.requireJdbc(jdbc);
        String facility = (String) event.get("facilityId"), student = (String) event.get("studentId");
        if (!"study.write".equals(context.action()) || !"end".equals(event.get("kind"))
                || !(context.authorization().scope() instanceof AccessDecision.StudentsScope scope)
                || !scope.facilityId().equals(facility) || !scope.studentIds().contains(student)) {
            throw new IllegalArgumentException("invalid_end_report_event");
        }
        var end = Instant.parse((String) event.get("occurredAt"));
        var operatingDay = policies.current(facility, ServiceTime.format(end.minusMillis(1)));
        if (operatingDay == null) operatingDay = policies.current(facility, ServiceTime.format(end));
        String date = operatingDay == null ? end.atZone(SEOUL).toLocalDate().toString()
                : (String) operatingDay.report().period().get("serviceDate");
        if (jdbc.update("""
                UPDATE rhv_study_event SET end_report_date=?,end_report_due_ms=?
                WHERE event_id=? AND event_revision=1 AND facility_id=? AND student_id=?
                """, date, end.toEpochMilli(), event.get("eventId"), facility, student) != 1) {
            throw new IllegalStateException("end_report_schedule_failed");
        }
    }

    public static boolean waitElapsed(long ended, long now) {
        return now >= ended + WAIT_MS;
    }

    /** Called only for a newly persisted interval, inside its transaction. */
    public static void intervalCommitted(JdbcTemplate jdbc, String facility, String student, String date,
            String session, long at) {
        wake(jdbc, facility, student, session, date, at);
    }

    /** A STOP may complete a job whose final interval arrived first. */
    public static void captureStopped(JdbcTemplate jdbc, String facility, String student, String session, long at) {
        var rows = jdbc.queryForList("""
                SELECT DISTINCT end_report_date FROM rhv_study_event
                WHERE session_id=? AND facility_id=? AND student_id=? AND end_report_date IS NOT NULL
                """, String.class, session, facility, student);
        rows.forEach(date -> wake(jdbc, facility, student, session, date, at));
    }

    private static void wake(JdbcTemplate jdbc, String facility, String student, String session, String date, long at) {
        // Every accepted window belongs to the authenticated device and session.
        // Only sessions that actually ended in this operating day may wake its current report.
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM rhv_study_event WHERE session_id=? AND facility_id=?
                    AND student_id=? AND end_report_date=?)
                """, Boolean.class, session, facility, student, date))) {
            jdbc.update("""
                    UPDATE rhv_study_event SET end_report_due_ms=LEAST(COALESCE(end_report_due_ms,?),?)
                    WHERE facility_id=? AND end_report_date=? AND student_id=?
                    ORDER BY report_source_seq DESC LIMIT 1
                    """, at, at, facility, date, student);
        }
    }

    @Scheduled(fixedDelayString = "${rhv.end-report.poll-delay:PT1S}")
    public void runDue() {
        // Return the shared scheduler to retention after at most 128 attempts.
        final int maxAttemptsPerRun = 128;
        var attempted = new ArrayList<String>();
        var queries = new NamedParameterJdbcTemplate(jdbc);
        while (attempted.size() < maxAttemptsPerRun) {
            int batchLimit = Math.min(32, maxAttemptsPerRun - attempted.size());
            long now = clock.millis();
            // A deferred event can become due again while a later batch is running.
            String skipAttempted = attempted.isEmpty() ? "" : "AND event_id NOT IN (:attempted)";
            var due = queries.query("""
                    SELECT event_id,facility_id,end_report_date,student_id,report_source_seq,occurred_at_ms
                    FROM rhv_study_event WHERE end_report_due_ms<=:now
                    %s
                    ORDER BY end_report_due_ms,report_source_seq LIMIT :batchLimit
                    """.formatted(skipAttempted), Map.of("now", now, "attempted", attempted, "batchLimit", batchLimit),
                    (row, i) -> new Work(row.getString(1), row.getString(2), row.getString(3),
                            row.getString(4), row.getLong(5), row.getLong(6)));
            if (due.isEmpty()) return;
            for (var job : due) {
                attempted.add(job.eventId());
                try {
                    process(job, now);
                } catch (RuntimeException unavailable) {
                    LOG.warn("End-report generation deferred ({})", unavailable.getClass().getSimpleName());
                    jdbc.update("""
                            UPDATE rhv_study_event SET end_report_due_ms=?
                            WHERE event_id=? AND event_revision=1 AND end_report_due_ms<=?
                            """, now + RETRY_MS, job.eventId(), now);
                }
            }
        }
    }

    private void process(Work job, long now) {
        if (retention.detailExpired(job.date(), clock.instant())) {
            clearExpired(job, now);
            return;
        }
        var entry = policies.forFacilityDate(job.facility(), job.date());
        if (entry == null) {
            jdbc.update("""
                    UPDATE rhv_study_event SET end_report_due_ms=?
                    WHERE event_id=? AND event_revision=1 AND end_report_due_ms<=?
                    """, now + 60_000, job.eventId(), now);
            return;
        }
        var config = entry.report();
        var registry = new ReportJobRegistry(policies.version(), java.util.List.of(map("jobId", WORKER,
                "facilityId", job.facility(), "serviceDate", job.date(), "policyHash", config.policyHash(),
                "validFrom", START, "validUntil", END)));
        var boundary = new ReportJobTransactions(jdbc, transactions, clock, () -> registry);
        boundary.executeBounded(job.facility(), job.date(), context -> {
            // A due END can cross the 02:00 cutoff while waiting for its facility or student.
            if (retention.detailExpired(job.date(), Instant.parse(context.now()))) {
                clearExpired(job, now);
                return null;
            }
            context.beforeCommit(() -> {
                if (retention.detailExpired(job.date(), Instant.parse(context.now()))) {
                    throw new IllegalStateException("end_report_expired");
                }
            });
            storage.generate(context, intervals, config, job.student(), job.eventId(),
                    job.sequence(), job.ended(), now, WAIT_MS, RETRY_MS);
            return null;
        });
    }

    private void clearExpired(Work job, long dueThrough) {
        jdbc.update("""
                UPDATE rhv_study_event SET end_report_due_ms=NULL
                WHERE event_id=? AND event_revision=1 AND end_report_due_ms<=?
                """, job.eventId(), dueThrough);
    }
}
