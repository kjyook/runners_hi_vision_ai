package com.runnershigh.service.reports.bounded;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.reports.EndReportWork;
import com.runnershigh.service.reports.ReportInputConfiguration;
import com.runnershigh.service.reports.ReportJobTransactions;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.shared.ServiceTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.reports.bounded.BoundedReportPorts.*;

/** Student/day END publication, backed by the existing immutable student report store. */
public final class EndReportStorage {
    private static final int SOURCE_ROWS = 2048;
    private static final int PAYLOAD_BYTES = 4_000_000;

    private record End(String eventId, long sequence, Long due) {}
    private record Session(String device, long end) {}
    private record Plan(String id, String session, String device, long start, Long stop) {}
    private record Window(long start, long end, boolean observed) {}
    private record Published(String eventId, long revision, String inputHash) {}

    private final JdbcTemplate jdbc;

    public EndReportStorage(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    public Map<String, Object> index(SessionBoundTransactions.Context context, StudyRetentionPolicy retention,
            String facility, String date, String after) {
        context.requireJdbc(jdbc);
        var scope = scope(context, facility);
        if (retention.reportExpired(date, context.now())) return map("status", "not_found");
        // Bounded indexed page; report revisions are read only when a teacher opens a student.
        var rows = jdbc.query("""
                SELECT e.student_id,s.display_name,e.occurred_at_ms,e.event_id,r.report_id,r.revision,
                       r.end_event_id,r.limited,r.finding_reasons
                FROM (
                    SELECT student_id,MAX(report_source_seq) latest_end
                    FROM rhv_study_event
                    WHERE facility_id=? AND end_report_date=? AND student_id>?
                        AND (? OR student_id IN (
                            SELECT j.student_id FROM JSON_TABLE(?, '$[*]' COLUMNS(student_id VARCHAR(128) PATH '$')) j))
                    GROUP BY student_id ORDER BY student_id LIMIT 51
                ) page
                JOIN rhv_study_event e ON e.report_source_seq=page.latest_end
                JOIN rhv_student s ON s.student_id=e.student_id AND s.facility_id=e.facility_id
                LEFT JOIN LATERAL (
                    SELECT p.report_id,p.revision,p.end_event_id,p.limited,p.finding_reasons
                    FROM rhv_report_student_data p
                    WHERE p.facility_id=e.facility_id AND p.service_date=e.end_report_date
                        AND p.student_id=e.student_id AND p.end_event_id IS NOT NULL
                    ORDER BY p.revision DESC LIMIT 1
                ) r ON TRUE
                ORDER BY e.student_id
                """, (row, i) -> {
            boolean updating = !row.getString("event_id").equals(row.getString("end_event_id"));
            long ended = row.getLong("occurred_at_ms");
            var status = updating && !EndReportWork.waitElapsed(ended, context.now().toEpochMilli())
                    ? "processing" : updating || row.getBoolean("limited") ? "limited" : "ready";
            String reasons = row.getString("finding_reasons");
            return map("studentId", row.getString("student_id"), "displayName", row.getString("display_name"),
                    "endedAt", time(ended), "status", status, "reportId", row.getString("report_id"),
                    "revision", row.getObject("revision", Long.class),
                    "findingReasons", reasons == null ? List.of() : strings(json(reasons)));
        }, facility, date, after == null ? "" : after, scope.all(), encode(scope.students()));
        if (retention.reportExpired(date, context.now())) return map("status", "not_found");
        var page = rows.size() > 50 ? rows.subList(0, 50) : rows;
        return map("schemaVersion", 1, "status", "available", "items", page,
                "nextStudentId", rows.size() > 50 ? page.getLast().get("studentId") : null);
    }

    public Map<String, Object> detail(SessionBoundTransactions.Context context, StudyRetentionPolicy retention,
            String facility, String date, String student, String reportId, long revision) {
        context.requireJdbc(jdbc);
        var scope = scope(context, facility);
        if (!scope.all() && !scope.students().contains(student)) throw new AccessDeniedException("forbidden");
        if (retention.reportExpired(date, context.now())) return map("status", "not_found");
        var metadata = jdbc.queryForList("""
                SELECT end_event_id,end_published_at_ms,summary_hash,detail_hash,payload_hash,
                       OCTET_LENGTH(record_json) summary_bytes
                FROM rhv_report_student_data
                WHERE report_id=? AND revision=? AND facility_id=? AND service_date=? AND student_id=?
                    AND end_event_id IS NOT NULL FOR SHARE
                """, reportId, revision, facility, date, student);
        if (metadata.isEmpty()) return map("status", "not_found");
        require(metadata.size() == 1);
        var meta = metadata.getFirst();
        require(count(meta.get("summary_bytes"), 1) && countValue(meta.get("summary_bytes")) <= PAYLOAD_BYTES);
        var raw = jdbc.queryForObject("""
                SELECT record_json FROM rhv_report_student_data
                WHERE report_id=? AND revision=? AND end_event_id=?
                """, String.class, reportId, revision, meta.get("end_event_id"));
        var payload = BoundedReportRecords.payload(json(raw));
        require(manifestHash(payload).equals(meta.get("summary_hash")));
        boolean expired = retention.detailExpired(date, context.now());
        if (!expired) {
            var sizes = jdbc.queryForList("""
                    SELECT OCTET_LENGTH(detail_json) FROM rhv_report_student_detail
                    WHERE report_id=? AND revision=? FOR SHARE
                    """, Long.class, reportId, revision);
            if (sizes.isEmpty()) {
                expired = retention.detailExpired(date, context.now());
                require(expired);
            } else {
                require(sizes.size() == 1 && sizes.getFirst() <= PAYLOAD_BYTES);
                var detail = jdbc.queryForObject("""
                        SELECT detail_json FROM rhv_report_student_detail WHERE report_id=? AND revision=?
                        """, String.class, reportId, revision);
                require(manifestHash(json(detail)).equals(meta.get("detail_hash")));
                payload = BoundedReportDetailStorage.restore(payload, json(detail), (String) meta.get("payload_hash"));
            }
        }
        var target = object(payload.get("target"));
        require(Objects.equals(target.get("reportId"), reportId) && Objects.equals(target.get("revision"), revision)
                && Objects.equals(target.get("facilityId"), facility) && Objects.equals(target.get("serviceDate"), date)
                && Objects.equals(target.get("studentId"), student));
        String publishedAt = time(countValue(meta.get("end_published_at_ms")));
        var revisions = jdbc.query("""
                SELECT revision,end_published_at_ms FROM rhv_report_student_data
                WHERE facility_id=? AND service_date=? AND student_id=? AND end_event_id IS NOT NULL
                ORDER BY revision DESC LIMIT 100
                """, (row, i) -> map("revision", row.getLong(1), "publishedAt", time(row.getLong(2))),
                facility, date, student);
        var readAt = context.now();
        if (retention.reportExpired(date, readAt)) return map("status", "not_found");
        if (!expired && retention.detailExpired(date, readAt)) {
            expired = true;
            payload = BoundedReportDetailStorage.split(payload).summary();
        }
        var facts = object(payload.get("facts"));
        var document = new LinkedHashMap<>(map("sourceKind", payload.get("sourceKind"), "ruleVersion", payload.get("ruleVersion"),
                "facts", facts, "content", payload.get("content"), "timeline", expired ? null : payload.get("timeline"),
                "sourceManifest", payload.get("sourceManifest"), "generatedAt", publishedAt, "publishedAt", publishedAt));
        if (expired) document.put("timelineStatus", "expired");
        return map("schemaVersion", 2, "status", "available",
                "header", map("period", facts.get("period"), "publicationKind", "student_end", "publishedAt", publishedAt,
                        "publicationState", "sufficient".equals(facts.get("quality")) ? "published" : "limited"),
                "target", target, "supersedes", payload.get("supersedes"), "revisions", revisions, "document", document);
    }

    private record Scope(boolean all, List<String> students) {}

    private Scope scope(SessionBoundTransactions.Context context, String facility) {
        if (!"report.read".equals(context.action())) throw new AccessDeniedException("forbidden");
        return switch (context.authorization().scope()) {
            case AccessDecision.FacilityScope s when s.facilityId().equals(facility) -> new Scope(true, List.of());
            case AccessDecision.StudentsScope s when s.facilityId().equals(facility) -> new Scope(false, s.studentIds());
            default -> throw new AccessDeniedException("forbidden");
        };
    }

    public void generate(ReportJobTransactions.Context context, MysqlStudyIntervalRepository intervals,
            ReportInputConfiguration config, String student, String eventId, long sequence, long ended,
            long dueThrough, long waitMs, long retryMs) {
        context.requireJdbc(jdbc);
        String facility = context.facilityId(), date = context.serviceDate();
        // All workers lock these same student/day rows in the same order. Even retried or
        // duplicate turns cannot publish a second row for an identical snapshot.
        var ends = jdbc.query("""
                SELECT event_id,report_source_seq,end_report_due_ms FROM rhv_study_event
                WHERE facility_id=? AND end_report_date=? AND student_id=?
                ORDER BY report_source_seq LIMIT ? FOR UPDATE
                """, (row, index) -> new End(row.getString(1), row.getLong(2), row.getObject(3, Long.class)),
                facility, date, student, SOURCE_ROWS + 1);
        require(ends.size() <= SOURCE_ROWS);
        var job = ends.stream().filter(e -> e.eventId().equals(eventId) && e.sequence() == sequence)
                .findFirst().orElse(null);
        if (job == null || job.due() == null || job.due() > dueThrough) return;

        String reportId = BoundedReportPreparation.reportId(facility, date, student);
        var published = jdbc.query("""
                SELECT end_event_id,revision,end_input_hash FROM rhv_report_student_data
                WHERE report_id=? AND record_kind='student' ORDER BY revision DESC LIMIT 1 FOR SHARE
                """, (row, index) -> new Published(row.getString(1), row.getLong(2), row.getString(3)), reportId);
        Published prior = published.isEmpty() ? null : published.getFirst();
        if (earlierUnpublished(facility, date, student, sequence)) {
            setDue(eventId, dueThrough + retryMs);
            return;
        }
        // If a later END already published, its source includes this earlier session.
        // New inputs wake the latest END, so older revisions remain immutable.
        if (prior != null && prior.eventId() != null
                && ends.stream().anyMatch(e -> e.eventId().equals(prior.eventId()) && e.sequence() > sequence)) {
            setDue(eventId, null);
            return;
        }
        var period = config.period();
        long periodStart = ms(period.get("start")), periodEnd = ms(period.get("end"));
        var sessions = completed(facility, date, student, sequence, periodStart, periodEnd);
        var cutoff = context.now();
        var stored = intervals.asOf(context, period, student, cutoff, MAX).stream()
                .filter(s -> belongs(s, sessions, ended)).toList();
        var incomplete = incompleteSessions(facility, student, sessions, stored, periodStart, periodEnd, ended);
        String closingSession = jdbc.queryForObject("SELECT session_id FROM rhv_study_event WHERE event_id=? AND event_revision=1",
                String.class, eventId);
        if (incomplete.contains(closingSession) && dueThrough < ended + waitMs) {
            // STOP and interval commits can wake the job earlier. Do one expiry turn
            // when neither arrives, without repeatedly reading the same student's day.
            setDue(eventId, ended + waitMs);
            return;
        }
        String inputs = manifestHash(map("endEventId", eventId, "incompleteFinal", !incomplete.isEmpty(),
                "intervals", stored.stream().map(s -> List.of(s.body().get("intervalId"), s.contentHash())).toList()));
        if (prior != null && inputs.equals(prior.inputHash())) {
            setDue(eventId, null);
            return;
        }
        long previous = prior == null ? 0 : prior.revision(), revision = previous + 1;
        var snapshot = new JobSnapshot(eventId, context.jobId(), context.registryVersion(), facility, date,
                "student_end", config.policyHash(), cutoff, time(ended), cutoff, config.schedule(),
                config.aggregationPolicy(), config.evidencePolicy(), new FrozenInput(0, MAX, sequence, 0, Map.of()),
                previous, revision);
        var member = new Member(map("studentId", student, "facilityId", facility), reportId, revision,
                previous == 0 ? null : map("reportId", reportId, "revision", previous));
        var prepared = BoundedReportPreparation.prepare(snapshot, member,
                new StudentSources(stored, null, null, List.of(), false), true, !incomplete.isEmpty());
        var split = BoundedReportDetailStorage.split(prepared.payload());
        require(encodedBytes(split.summary()) <= PAYLOAD_BYTES && encodedBytes(split.detail()) <= PAYLOAD_BYTES);
        require(jdbc.update("""
                INSERT INTO rhv_report_student_data
                    (report_id,revision,facility_id,service_date,student_id,record_json,payload_schema,source_kind,
                     payload_hash,summary_hash,detail_hash,semantic_hash,limited,no_data,finding_reasons,
                     end_event_id,end_input_hash,end_published_at_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, reportId, revision, facility, date, student, encode(split.summary()),
                BoundedReportPreparation.PAYLOAD_SCHEMA, prepared.payload().get("sourceKind"),
                prepared.payloadHash(), split.summaryHash(), split.detailHash(), prepared.semanticHash(),
                prepared.limited(), prepared.noData(), encode(MysqlBoundedReportStore.findingReasons(prepared.payload())),
                eventId, inputs, ms(cutoff)) == 1);
        new BoundedReportDetailStorage(jdbc).insertDetail(reportId, revision, split);
        setDue(eventId, null);
    }

    private boolean earlierUnpublished(String facility, String date, String student, long sequence) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM rhv_study_event e
                    WHERE e.facility_id=? AND e.end_report_date=? AND e.student_id=? AND e.report_source_seq<?
                        AND NOT EXISTS (SELECT 1 FROM rhv_report_student_data r
                            WHERE r.facility_id=e.facility_id AND r.service_date=e.end_report_date
                                AND r.student_id=e.student_id AND r.end_event_id=e.event_id))
                """, Boolean.class, facility, date, student, sequence));
    }

    private Map<String, Session> completed(String facility, String date, String student, long sequence,
            long periodStart, long periodEnd) {
        var result = new HashMap<String, Session>();
        // Include previously ended sessions on deployment day, only inside the exact operating period.
        jdbc.query("""
                SELECT session_id,device_id,occurred_at_ms FROM rhv_study_event
                WHERE facility_id=? AND student_id=? AND provenance='study_command' AND event_revision=1
                    AND report_source_seq<=? AND (end_report_date=? OR
                        (end_report_date IS NULL AND occurred_at_ms>=? AND occurred_at_ms<=?
                         AND JSON_UNQUOTE(JSON_EXTRACT(record_json, '$.kind'))='end'))
                ORDER BY report_source_seq LIMIT ?
                """, row -> {
            require(result.put(row.getString(1), new Session(row.getString(2), row.getLong(3))) == null);
        }, facility, student, sequence, date, periodStart, periodEnd, SOURCE_ROWS + 1);
        require(result.size() <= SOURCE_ROWS);
        return result;
    }

    private static boolean belongs(MysqlStudyIntervalRepository.Stored row, Map<String, Session> sessions,
            long publicationEnd) {
        var scope = object(row.body().get("scope"));
        var session = sessions.get(scope.get("sessionId"));
        return session != null && session.device().equals(scope.get("deviceId"))
                && ms(object(row.body().get("window")).get("end")) <= Math.min(session.end(), publicationEnd);
    }

    private HashSet<String> incompleteSessions(String facility, String student, Map<String, Session> sessions,
            List<MysqlStudyIntervalRepository.Stored> stored, long periodStart, long periodEnd, long ended) {
        var plans = jdbc.query("""
                SELECT p.plan_id,p.session_id,p.device_id,p.occurred_at_ms,z.occurred_at_ms
                FROM rhv_capture_plan_event p LEFT JOIN rhv_capture_plan_event z
                    ON z.plan_id=p.plan_id AND z.event_kind='stop' AND z.facility_id=p.facility_id
                        AND z.student_id=p.student_id AND z.device_id=p.device_id AND z.session_id=p.session_id
                        AND z.capture_stream_id=p.capture_stream_id
                        AND JSON_UNQUOTE(JSON_EXTRACT(z.receipt_json,'$.verification'))='verified'
                WHERE p.facility_id=? AND p.student_id=? AND p.event_kind='start'
                    AND p.occurred_at_ms>=? AND p.occurred_at_ms<?
                    AND JSON_UNQUOTE(JSON_EXTRACT(p.receipt_json,'$.verification'))='verified'
                ORDER BY p.occurred_at_ms LIMIT ?
                """, (row, i) -> new Plan(row.getString(1), row.getString(2), row.getString(3),
                        row.getLong(4), row.getObject(5, Long.class)),
                facility, student, periodStart, Math.min(periodEnd, ended), SOURCE_ROWS + 1);
        require(plans.size() <= SOURCE_ROWS);
        var windows = new HashMap<String, List<Window>>();
        for (var row : stored) {
            var plan = (String) object(row.body().get("scope")).get("planId");
            var range = object(row.body().get("window"));
            windows.computeIfAbsent(plan, key -> new ArrayList<>()).add(new Window(ms(range.get("start")),
                    ms(range.get("end")), "observed".equals(row.body().get("sessionState"))));
        }
        var found = new HashSet<String>();
        var incomplete = new HashSet<String>();
        for (var plan : plans) {
            var session = sessions.get(plan.session());
            if (session == null || !session.device().equals(plan.device()) || plan.start() >= session.end()) continue;
            found.add(plan.session());
            if (!completePlan(plan, windows.getOrDefault(plan.id(), List.of()), Math.min(periodEnd, session.end()))) {
                incomplete.add(plan.session());
            }
        }
        for (var session : sessions.keySet()) if (!found.contains(session)) incomplete.add(session);
        return incomplete;
    }

    private static boolean completePlan(Plan plan, List<Window> windows, long authorityEnd) {
        if (plan.stop() == null || plan.stop() < plan.start()) return false;
        long end = Math.min(plan.stop(), authorityEnd), through = plan.start();
        for (var window : windows.stream().sorted(Comparator.comparingLong(Window::start)).toList()) {
            if (window.start() > through || !window.observed()) return false;
            through = Math.max(through, window.end());
        }
        return through >= end;
    }

    private void setDue(String eventId, Long due) {
        require(jdbc.update("UPDATE rhv_study_event SET end_report_due_ms=? WHERE event_id=? AND event_revision=1",
                due, eventId) == 1);
    }

    private static long ms(Object value) { return Instant.parse((String) value).toEpochMilli(); }
    private static String time(long ms) { return ServiceTime.format(Instant.ofEpochMilli(ms)); }
    private static int encodedBytes(Object value) { return encode(value).getBytes(java.nio.charset.StandardCharsets.UTF_8).length; }
    private static void require(boolean condition) {
        if (!condition) throw new IllegalStateException("end_report_storage_inconsistent");
    }
}
