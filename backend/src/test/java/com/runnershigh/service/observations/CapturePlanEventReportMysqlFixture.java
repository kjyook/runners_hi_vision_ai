package com.runnershigh.service.observations;

import com.runnershigh.service.reports.ReportInputConfiguration;
import com.runnershigh.service.reports.ReportJobRegistry;
import com.runnershigh.service.reports.ReportJobTransactions;
import com.runnershigh.service.study.StudyWire;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import static com.runnershigh.service.observations.CapturePlanEventAssessment.epoch;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

/** Only the historical input facts are fixtures; MySQL, its limits, and job authority are real. */
final class CapturePlanEventReportMysqlFixture {
    private static final String DATE = "2026-11-07";
    private static final String FROM = DATE + "T00:00:00.000Z";
    private static final String END = DATE + "T12:00:00.000Z";
    private static final String FIRST = DATE + "T13:00:00.000Z";
    private static final String SUPPLEMENT = DATE + "T16:00:00.000Z";
    private static final String PREVIOUS = "2026-11-06";
    private final JdbcTemplate jdbc;
    private int revision = 100;
    private record Scope(String facility, String student, String device, String membership) {}
    private record Session(Scope scope, String id, long revision, String stream, String binding) {}

    CapturePlanEventReportMysqlFixture(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    void verify(CaptureClockHttpIntegrationTest.Active active) throws Exception {
        var owner = new Scope("facility", "student", active.device(), "membership-student");
        for (int i = 0; i < 7; i++) {
            var past = start(owner, "ended-" + i, PREVIOUS + "T10:00:00.000Z");
            pair(past, "old-plan-" + i, PREVIOUS + "T10:01:00.000Z", PREVIOUS + "T10:02:00.000Z");
            close(past, PREVIOUS + "T10:03:00.000Z", PREVIOUS + "T10:03:00.000Z");
        }
        var carry = start(owner, "carry-session", PREVIOUS + "T23:00:00.000Z");
        for (int i = 0; i < 7; i++)
            pair(carry, "old-in-carry-" + i, PREVIOUS + "T23:02:00.000Z", PREVIOUS + "T23:03:00.000Z");
        pair(carry, "carry", PREVIOUS + "T23:58:00.000Z", DATE + "T00:05:00.000Z");
        // The earlier day snapshot cannot see this end, even though it occurred before the day.
        close(carry, PREVIOUS + "T23:59:00.000Z", DATE + "T14:00:00.000Z");
        var current = start(owner, "current-session", DATE + "T01:00:00.000Z");
        pair(current, "current", DATE + "T01:01:00.000Z", DATE + "T01:03:00.000Z");
        // Report cutoff reads both legacy JSON numbers and the exact fractional storage form.
        assertEquals(1, jdbc.update("""
                UPDATE rhv_capture_plan_event
                SET submission_json=JSON_SET(submission_json,'$.reading.observedMonotonicMs',?)
                WHERE plan_id='current' AND event_kind='stop'
                """, Double.toHexString(11476.599999964237)));

        jdbc.update("INSERT INTO rhv_facility VALUES ('foreign-facility','Foreign fixture','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('foreign-student','foreign-facility','Foreign student','active')");
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','foreign-membership','student','foreign-facility','student','foreign-student',?,NULL)",
                java.sql.Timestamp.from(Instant.parse(PREVIOUS + "T00:00:00.000Z")));
        jdbc.update("""
                INSERT INTO rhv_device_registration
                SELECT 'foreign-device',enrollment_id,account_id,'foreign-facility','foreign-student','foreign-registration',
                       revision,registered_at,expires_at,revoked_at FROM rhv_device_registration WHERE device_id=?
                """, active.device());
        var foreign = start(new Scope("foreign-facility", "foreign-student", "foreign-device", "foreign-membership"),
                "foreign-session", DATE + "T01:00:00.000Z");
        pair(foreign, "foreign-plan", DATE + "T01:01:00.000Z", DATE + "T01:03:00.000Z");

        var config = configuration();
        var repo = new MysqlCapturePlanEventRepository(jdbc, 100, 5);
        var source = Objects.requireNonNull(jdbc.getDataSource());
        var jobs = new ReportJobTransactions(jdbc, new DataSourceTransactionManager(source),
                Clock.fixed(Instant.parse(SUPPLEMENT), ZoneOffset.UTC),
                () -> new ReportJobRegistry("fixture-jobs", List.of(map("jobId", "job", "facilityId", owner.facility(),
                        "serviceDate", DATE, "policyHash", config.policyHash(), "validFrom", FIRST,
                        "validUntil", DATE + "T17:00:00.000Z"))));
        var first = jobs.execute(owner.facility(), DATE, context -> {
            var wrongConnection = new MysqlCapturePlanEventRepository(new JdbcTemplate(new DelegatingDataSource(source)), 100, 5);
            assertThrows(IllegalStateException.class, () -> wrongConnection.read(context, config, owner.student(), FIRST));
            return repo.read(context, config, owner.student(), FIRST);
        });
        assertEquals(List.of("carry", "carry", "current", "current"), first.events().stream().map(CapturePlanEventRead.VerifiedEvent::planId).toList());
        assertEquals(List.of("carry", "current"), first.scheduledRanges().stream().map(range -> range.start().planId()).toList());
        assertEquals(FROM, first.scheduledRanges().getFirst().fromInclusive());
        assertEquals(PREVIOUS + "T23:58:00.000Z", first.events().getFirst().occurredAt());

        var later = jobs.execute(owner.facility(), DATE, context -> repo.read(context, config, owner.student(), SUPPLEMENT));
        assertEquals(List.of("current", "current"), later.events().stream().map(CapturePlanEventRead.VerifiedEvent::planId).toList());
        assertThrows(IllegalStateException.class, () -> jobs.execute("foreign-facility", DATE,
                context -> repo.read(context, config, "foreign-student", FIRST)));

        pair(current, "extra-one", DATE + "T01:04:00.000Z", DATE + "T01:05:00.000Z");
        pair(current, "extra-two", DATE + "T01:06:00.000Z", DATE + "T01:07:00.000Z");
        assertThrows(IllegalStateException.class, () -> jobs.execute(owner.facility(), DATE,
                context -> repo.read(context, config, owner.student(), SUPPLEMENT)));
    }

    private ReportInputConfiguration configuration() throws Exception {
        try (var resource = Objects.requireNonNull(getClass().getResourceAsStream("/report-publication-golden.json"))) {
            var first = object(((List<?>) object(json(new String(resource.readAllBytes(), StandardCharsets.UTF_8))).get("cases")).getFirst());
            var input = ((List<?>) first.get("events")).stream().map(ObservationValues::object)
                    .filter(e -> "input".equals(e.get("name"))).findFirst().orElseThrow();
            var period = map("facilityId", "facility", "serviceDate", DATE, "start", FROM, "end", END, "timezone", "Asia/Seoul", "dayPolicyVersion", "fixture");
            return new ReportInputConfiguration(map("period", period, "firstDataCutoff", FIRST, "supplementDataCutoff", SUPPLEMENT),
                    object(input.get("result")).get("policy"), null);
        }
    }

    private Session start(Scope scope, String id, String at) {
        var session = new Session(scope, id, ++revision, "stream-" + id, "binding-" + id);
        command(session, "start", at, at, session.revision());
        jdbc.update("""
                INSERT INTO rhv_capture_stream_binding
                (capture_stream_id,binding_revision,account_id,request_id,facility_id,student_id,device_id,session_id,session_revision,
                 membership_id,connection_id,connection_revision,opening_command_id,opening_event_id,opening_event_revision,
                 issued_at_ms,valid_until_ms,record_json)
                VALUES (?,?,'student',?,?,?,?,?,?,?,'history-connection',1,?,?,1,?,?,?)
                """, session.stream(), session.binding(), "request-" + id, scope.facility(), scope.student(), scope.device(), id,
                session.revision(), scope.membership(), "command-start-" + id, "event-start-" + id, epoch(at), epoch(at) + 60_000,
                encode(map("binding", map("captureStreamId", session.stream()), "accountId", "student", "request", map("requestId", "request-" + id))));
        return session;
    }

    private void close(Session session, String occurred, String received) { command(session, "end", occurred, received, ++revision); }

    private void command(Session session, String kind, String occurred, String received, long rev) {
        var s = session.scope();
        var commandId = "command-" + kind + "-" + session.id();
        var eventId = "event-" + kind + "-" + session.id();
        boolean start = "start".equals(kind);
        var event = StudyWire.event(map("schemaVersion", 1, "eventId", eventId, "sessionId", session.id(),
                "facilityId", s.facility(), "studentId", s.student(), "deviceId", s.device(), "sequence", start ? 1 : 2,
                "eventRevision", 1, "kind", kind, "occurredAt", occurred, "receivedAt", received, "timeTrust", "verified",
                "reason", map("origin", "manual", "code", "student_command"), "clockSyncId", "server-study-command", "clockUncertaintyMs", 0));
        var command = map("schemaVersion", 1, "commandId", commandId, "kind", kind, "expectedRevision", rev - 1,
                "sessionId", start ? null : session.id(), "facilityId", s.facility(), "studentId", s.student(),
                "deviceId", s.device(), "clientInstanceId", "tab");
        var stored = StudyWire.stored(map("accountId", "student", "command", command,
                "receipt", map("commandId", commandId, "appliedRevision", rev, "sessionId", session.id(), "eventId", eventId)));
        if("start".equals(kind))jdbc.update("INSERT INTO rhv_study_session(session_id,facility_id,student_id) VALUES (?,?,?)",
                session.id(),s.facility(),s.student());
        jdbc.update("""
                INSERT INTO rhv_study_event
                (event_id,event_revision,session_id,sequence,facility_id,student_id,device_id,provenance,occurred_at_ms,received_at_ms,
                 record_json,command_id,account_id,command_device_id,applied_revision,command_json)
                VALUES (?,1,?,?,?,?,?,'study_command',?,?,?,?,'student',?,?,?)
                """,eventId,session.id(),event.get("sequence"),s.facility(),s.student(),s.device(),epoch(occurred),epoch(received),encode(event),
                commandId,s.device(),rev,encode(stored));
    }

    private void pair(Session session, String plan, String start, String stop) {
        fact(session, plan, "start", start); fact(session, plan, "stop", stop);
    }

    private void fact(Session session, String plan, String kind, String at) {
        var s = session.scope();
        var event = new LinkedHashMap<>(map("schemaVersion", 1, "kind", kind, "planId", plan, "facilityId", s.facility(),
                "studentId", s.student(), "deviceId", s.device(), "sessionId", session.id(), "sessionRevision", session.revision(),
                "clientInstanceId", "tab", "captureStreamId", session.stream(), "bindingRevision", session.binding(),
                "settingsVersion", "settings", "policyReceiptId", "policy", "policyHash", "a".repeat(64),
                "samplingPolicyVersion", "sampling", "analysisScheduleVersion", "schedule", "cadenceMs", 20000,
                "reading", map("capturedAt", at, "generation", "generation", "observedMonotonicMs", 200, "clockSyncId", "clock", "clockUncertaintyMs", 20)));
        if ("stop".equals(kind)) event.putAll(map("reason", "user_stopped", "captureEnabled", true));
        String receipt = plan + "-" + kind;
        var ack = CapturePlanEventWire.receipt(map("schemaVersion", 1, "kind", kind, "planId", plan, "receiptId", receipt,
                "receivedAt", at, "verification", "verified", "occurredAt", at));
        jdbc.update("INSERT INTO rhv_capture_plan_event (plan_id,event_kind,receipt_id,account_id,facility_id,student_id,device_id,session_id,capture_stream_id,received_at_ms,occurred_at_ms,submission_json,receipt_json) VALUES (?,?,?,'student',?,?,?,?,?,?,?,?,?)",
                plan, kind, receipt, s.facility(), s.student(), s.device(), session.id(), session.stream(), epoch(at), epoch(at),
                encode(CapturePlanEventWire.submission(event)), encode(ack));
    }
}
