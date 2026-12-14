package com.runnershigh.service.observations;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.reports.ReportInputConfiguration;
import com.runnershigh.service.reports.ReportJobTransactions;
import com.runnershigh.service.reports.EndReportWork;
import com.runnershigh.service.study.StudyWire;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.runnershigh.service.observations.CapturePlanEventAssessment.epoch;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Append-only facts, serialized with the existing directory authority lock. */
public final class MysqlCapturePlanEventRepository implements CapturePlanEventRead {
    private final JdbcTemplate jdbc;
    private final int maxRecords;
    private final int maxReadRows;
    private final boolean endReportTracking;

    public MysqlCapturePlanEventRepository(JdbcTemplate jdbc, int maxRecords, int maxReadRows) {
        this(jdbc, maxRecords, maxReadRows, false);
    }

    MysqlCapturePlanEventRepository(JdbcTemplate jdbc, int maxRecords, int maxReadRows, boolean endReportTracking) {
        this.jdbc = Objects.requireNonNull(jdbc);
        if (maxRecords < 1 || maxReadRows < 1 || maxReadRows == Integer.MAX_VALUE)
            throw new IllegalArgumentException("invalid_capture_plan_event_budget");
        this.maxRecords = maxRecords;
        this.maxReadRows = maxReadRows;
        this.endReportTracking = endReportTracking;
    }

    static final class CapacityExceeded extends IllegalStateException {
        CapacityExceeded() { super("capacity_exceeded"); }
    }

    private static void require(boolean yes) {
        if (!yes) throw new IllegalStateException("capture_plan_event_dependency");
    }

    private void writable(SessionBoundTransactions.Context context, Map<String, Object> event) {
        context.requireJdbc(jdbc);
        require("observation.write".equals(context.action())
                && context.authorization().scope() instanceof AccessDecision.StudentsScope students
                && students.facilityId().equals(event.get("facilityId")) && students.studentIds().contains(event.get("studentId")));
    }

    List<CapturePlanEventCutoff.Committed> byPlan(SessionBoundTransactions.Context context, Map<String, Object> event) {
        writable(context, event);
        try (var bound = ObservationJdbcBoundary.capture(jdbc)) {
            var rows = jdbc.queryForList("SELECT * FROM rhv_capture_plan_event WHERE plan_id=? FOR UPDATE", event.get("planId"));
            bound.check();
            var account = context.authorization().accountId();
            var facts = new ArrayList<CapturePlanEventCutoff.Committed>();
            for (var row : rows) {
                var fact = checked(row);
                if (!account.equals(fact.accountId()) || !sameScope(event, fact.submission())) throw new CapturePlanEventAssessment.Conflict();
                facts.add(fact);
            }
            return List.copyOf(facts);
        }
    }

    void insert(SessionBoundTransactions.Context context, CapturePlanEventCutoff.Committed fact) {
        var event = fact.submission();
        var receipt = fact.receipt();
        writable(context, event);
        require(fact.accountId().equals(context.authorization().accountId()));
        try (var bound = ObservationJdbcBoundary.capture(jdbc)) {
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_plan_event", Long.class);
            require(count != null && count >= 0);
            if (count >= maxRecords) throw new CapacityExceeded();
            bound.check();
            require(jdbc.update("""
                    INSERT INTO rhv_capture_plan_event
                    (plan_id,event_kind,receipt_id,account_id,facility_id,student_id,device_id,session_id,capture_stream_id,
                     received_at_ms,occurred_at_ms,submission_json,receipt_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, event.get("planId"), event.get("kind"), receipt.get("receiptId"), fact.accountId(), event.get("facilityId"),
                    event.get("studentId"), event.get("deviceId"), event.get("sessionId"), event.get("captureStreamId"),
                    epoch(receipt.get("receivedAt")), receipt.get("occurredAt") == null ? null : epoch(receipt.get("occurredAt")),
                    encode(ObservationStoredNumbers.encode(event, "reading", "observedMonotonicMs")), encode(receipt)) == 1);
            if (endReportTracking && "stop".equals(event.get("kind")) && "verified".equals(receipt.get("verification"))) {
                EndReportWork.captureStopped(jdbc, (String)event.get("facilityId"), (String)event.get("studentId"),
                        (String)event.get("sessionId"), epoch(receipt.get("receivedAt")));
            }
            bound.check();
        }
    }

    // Resolve overlap in SQL before LIMIT. A late END is invisible to an earlier report cutoff.
    private static final String SESSIONS = """
            WITH ledger AS (
                SELECT r.session_id,r.device_id,r.event_id,r.command_id,r.account_id,r.command_device_id command_device,r.command_json,
                       r.event_revision,r.applied_revision,r.occurred_at_ms,
                       r.received_at_ms,r.record_json,JSON_UNQUOTE(JSON_EXTRACT(r.record_json,'$.kind')) AS kind
                FROM rhv_study_event r
                WHERE r.facility_id=? AND r.student_id=? AND r.provenance='study_command' AND r.received_at_ms<=?
            ), eligible_sessions AS (
                SELECT a.session_id,a.device_id FROM ledger a WHERE a.kind='start' AND a.occurred_at_ms<?
                AND NOT EXISTS (SELECT 1 FROM ledger z WHERE z.session_id=a.session_id AND z.device_id=a.device_id
                                AND z.kind='end' AND z.occurred_at_ms<=?)
            )
            """;

    @Override public Snapshot read(ReportJobTransactions.Context context, ReportInputConfiguration configuration, String studentId, String cutoff) {
        return read(context,configuration,studentId,cutoff,null,null);
    }
    /** Frozen internal job sequence bounds also exclude same-ms receipts committed after the snapshot. */
    public Snapshot read(ReportJobTransactions.Context context,ReportInputConfiguration configuration,String studentId,String cutoff,Long eventMaxSeq,Long planMaxSeq){
        if(eventMaxSeq!=null&&!count(eventMaxSeq,0)||planMaxSeq!=null&&!count(planMaxSeq,0))throw new IllegalArgumentException("invalid_capture_plan_read");
        String ledger=eventMaxSeq==null?SESSIONS:SESSIONS.replace("r.received_at_ms<=?","r.received_at_ms<=? AND r.report_source_seq<="+eventMaxSeq);
        context.requireJdbc(jdbc);
        var period = configuration.period();
        configuration.requireRequest(map("period", period, "dataCutoff", cutoff));
        require(Objects.equals(period.get("facilityId"), context.facilityId())
                && Objects.equals(period.get("serviceDate"), context.serviceDate())
                && configuration.policyHash().equals(context.policyHash()) && compare(cutoff, context.now()) <= 0);
        var query = new Query(context.facilityId(), studentId, (String) period.get("start"), (String) period.get("end"), cutoff);
        try (var bound = ObservationJdbcBoundary.capture(jdbc)) {
            // The job and intake hold the same directory lock. The session ledger and immutable receipts
            // are read on this exact connection, with the same original receipt cutoff.
            var sessions = sessions(query, bound,ledger);
            if (sessions.isEmpty()) return new Snapshot(List.of(), List.of(), Set.of());
            long received = epoch(cutoff), from = epoch(query.occurredFrom()), until = epoch(query.occurredUntil());
            String eventSql=ledger + """
                    SELECT p.*, b.account_id stream_account, b.facility_id stream_facility, b.student_id stream_student,
                           b.device_id stream_device, b.session_id stream_session, b.session_revision stream_session_revision,
                           b.binding_revision stream_binding_revision
                    FROM rhv_capture_plan_event p JOIN eligible_sessions es ON es.session_id=p.session_id AND es.device_id=p.device_id
                      JOIN rhv_capture_stream_binding b ON b.capture_stream_id=p.capture_stream_id
                      JOIN rhv_capture_plan_event a ON a.plan_id=p.plan_id AND a.event_kind='start'
                         AND a.account_id=p.account_id AND a.facility_id=p.facility_id AND a.student_id=p.student_id
                         AND a.session_id=p.session_id AND a.device_id=p.device_id AND a.capture_stream_id=p.capture_stream_id
                    WHERE p.facility_id=? AND p.student_id=? AND p.received_at_ms<=? AND p.occurred_at_ms>=a.occurred_at_ms
                      AND a.received_at_ms<=? AND a.occurred_at_ms<?
                      AND (a.occurred_at_ms>=? OR NOT EXISTS (
                          SELECT 1 FROM rhv_capture_plan_event z WHERE z.plan_id=a.plan_id AND z.event_kind='stop'
                            AND z.account_id=a.account_id AND z.facility_id=a.facility_id AND z.student_id=a.student_id
                            AND z.session_id=a.session_id AND z.device_id=a.device_id AND z.capture_stream_id=a.capture_stream_id
                            AND z.received_at_ms<=? AND z.occurred_at_ms BETWEEN a.occurred_at_ms AND ?))
                    ORDER BY p.received_at_ms,p.plan_id,p.event_kind LIMIT ?
                    """;
            if(planMaxSeq!=null)eventSql=eventSql.replace("WHERE p.facility_id=?","WHERE p.report_source_seq<="+planMaxSeq+" AND a.report_source_seq<="+planMaxSeq+" AND p.facility_id=?").replace("AND z.received_at_ms<=?","AND z.report_source_seq<="+planMaxSeq+" AND z.received_at_ms<=?");
            var events=jdbc.queryForList(eventSql,query.facilityId(), query.studentId(), received, until, from,
                    query.facilityId(), query.studentId(), received, received, until, from, received, from, maxReadRows + 1);
            bound.check();
            require(events.size() <= maxReadRows);
            var facts = new ArrayList<CapturePlanEventCutoff.Committed>();
            for (var row : events) {
                var fact = checked(row);
                var event = fact.submission();
                require(Objects.equals(fact.accountId(), row.get("stream_account"))
                        && Objects.equals(event.get("facilityId"), row.get("stream_facility"))
                        && Objects.equals(event.get("studentId"), row.get("stream_student"))
                        && Objects.equals(event.get("deviceId"), row.get("stream_device"))
                        && Objects.equals(event.get("sessionId"), row.get("stream_session"))
                        && countValue(event.get("sessionRevision")) == countValue(row.get("stream_session_revision"))
                        && Objects.equals(event.get("bindingRevision"), row.get("stream_binding_revision")));
                var session = sessions.get(event.get("sessionId"));
                if (session != null && session.includes((String) event.get("deviceId"), fact.occurredAt())) facts.add(fact);
            }
            context.requireJdbc(jdbc);
            context.now();
            return CapturePlanEventCutoff.snapshot(query, facts);
        }
    }

    private record StudySession(String device, String start, String end) {
        boolean includes(String device, String occurredAt) {
            return this.device.equals(device) && occurredAt.compareTo(start) >= 0 && (end == null || occurredAt.compareTo(end) <= 0);
        }
    }

    private Map<String, StudySession> sessions(Query query, ObservationJdbcBoundary.Bound bound,String ledger) {
        var rows = jdbc.queryForList(ledger + """
                SELECT e.* FROM ledger e JOIN eligible_sessions s ON s.session_id=e.session_id AND s.device_id=e.device_id
                WHERE e.kind IN ('start','end') ORDER BY e.applied_revision LIMIT ?
                """, query.facilityId(), query.studentId(), epoch(query.receivedThrough()),
                epoch(query.occurredUntil()), epoch(query.occurredFrom()), maxReadRows + 1);
        bound.check();
        require(rows.size() <= maxReadRows);
        var sessions = new HashMap<String, StudySession>();
        for (var row : rows) {
            var event = StudyWire.event(json((String) row.get("record_json")));
            var stored = StudyWire.stored(json((String) row.get("command_json")));
            var command = object(stored.get("command"));
            var receipt = object(stored.get("receipt"));
            require(Objects.equals(stored.get("accountId"), row.get("account_id")) && Objects.equals(command.get("commandId"), row.get("command_id"))
                    && Objects.equals(command.get("deviceId"), row.get("command_device")) && Objects.equals(command.get("kind"), event.get("kind"))
                    && Objects.equals(command.get("facilityId"), event.get("facilityId")) && Objects.equals(command.get("studentId"), event.get("studentId"))
                    && Objects.equals(receipt.get("eventId"), event.get("eventId")) && Objects.equals(receipt.get("sessionId"), event.get("sessionId"))
                    && countValue(receipt.get("appliedRevision")) == countValue(row.get("applied_revision"))
                    && (!"start".equals(event.get("kind")) || Objects.equals(command.get("deviceId"), event.get("deviceId"))));
            require("verified".equals(event.get("timeTrust")) && "server-study-command".equals(event.get("clockSyncId"))
                    && query.facilityId().equals(event.get("facilityId")) && query.studentId().equals(event.get("studentId"))
                    && event.get("sessionId").equals(row.get("session_id")) && event.get("deviceId").equals(row.get("device_id"))
                    && event.get("eventId").equals(row.get("event_id")) && countValue(row.get("event_revision")) == 1
                    && countValue(event.get("eventRevision")) == 1 && countValue(row.get("occurred_at_ms")) == epoch(event.get("occurredAt"))
                    && countValue(row.get("received_at_ms")) == epoch(event.get("receivedAt")));
            String id = (String) event.get("sessionId"), at = (String) event.get("occurredAt"), device = (String) event.get("deviceId");
            if ("start".equals(event.get("kind"))) require(sessions.putIfAbsent(id, new StudySession(device, at, null)) == null);
            else {
                var start = sessions.get(id);
                require("end".equals(event.get("kind")) && start != null && start.end() == null && start.includes(device, at));
                sessions.put(id, new StudySession(device, start.start(), at));
            }
        }
        sessions.values().removeIf(session -> session.start().compareTo(query.occurredUntil()) >= 0
                || session.end() != null && session.end().compareTo(query.occurredFrom()) <= 0);
        return sessions;
    }

    private static boolean sameScope(Map<String, Object> a, Map<String, Object> b) {
        return List.of("facilityId", "studentId", "deviceId").stream().allMatch(key -> Objects.equals(a.get(key), b.get(key)));
    }

    private static CapturePlanEventCutoff.Committed checked(Map<String, Object> row) {
        var fact = new CapturePlanEventCutoff.Committed((String) row.get("account_id"),
                ObservationStoredNumbers.decode(object(json((String) row.get("submission_json"))), "reading", "observedMonotonicMs"),
                object(json((String) row.get("receipt_json"))));
        var event = fact.submission();
        var receipt = fact.receipt();
        require(event.get("planId").equals(row.get("plan_id")) && event.get("kind").equals(row.get("event_kind"))
                && receipt.get("receiptId").equals(row.get("receipt_id")) && event.get("facilityId").equals(row.get("facility_id"))
                && event.get("studentId").equals(row.get("student_id")) && event.get("deviceId").equals(row.get("device_id"))
                && event.get("sessionId").equals(row.get("session_id")) && event.get("captureStreamId").equals(row.get("capture_stream_id"))
                && epoch(receipt.get("receivedAt")) == countValue(row.get("received_at_ms"))
                && (receipt.get("occurredAt") == null ? row.get("occurred_at_ms") == null
                    : row.get("occurred_at_ms") != null && epoch(receipt.get("occurredAt")) == countValue(row.get("occurred_at_ms"))));
        return fact;
    }
}
