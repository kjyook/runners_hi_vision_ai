package com.runnershigh.service.reports;

import com.runnershigh.service.aggregation.AggregationInput;
import com.runnershigh.service.aggregation.AggregationPreparation;
import com.runnershigh.service.observations.CapturePlanEventRead;
import com.runnershigh.service.observations.CapturePlanEventRead.Kind;
import com.runnershigh.service.observations.CapturePlanEventRead.ScheduledRange;
import com.runnershigh.service.observations.CapturePlanEventRead.VerifiedEvent;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.map;
import static com.runnershigh.service.observations.ObservationValues.object;
import static com.runnershigh.service.reports.ReportPublicationEngineTest.change;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReportTimelineSlotPolicyTest {
    private static final String STUDENT = "student-a";
    private static final String FACILITY = "facility-a";
    private static final String SESSION = "fixture-study-a";
    private static final String PLAN = "plan-a";
    private static final String SLOT = "plan-a_0";
    private static final String START = at("00:00:00");
    private static final String STOP = at("00:01:00");

    @Test void captureAfterPauseCannotFillSlotInPreviousActiveInterval() throws Exception {
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            var sessions = object(fixture.input.get("sessions"));
            var events = records(sessions.get("events"));
            var pause = change(events.getFirst(), "eventId", "pause", "kind", "pause", "sequence", 2L,
                    "occurredAt", at("00:00:30"), "receivedAt", at("00:00:30"));
            var end = change(events.getLast(), "sequence", 3L);
            var original = records(fixture.input.get("captures")).getFirst();
            var afterPause = change(object(original.get("submission")), "analysisSlotId", SLOT,
                    "capturedAt", at("00:00:40"));
            var afterPauseReceipt = change(original, "submission", afterPause, "receivedAt", at("00:00:41"));
            var input = validated(change(oneSlotInput(fixture.input),
                    "sessions", change(sessions, "events", List.of(events.getFirst(), pause, end)),
                    "captures", List.of(afterPauseReceipt)));

            assertEquals(List.of(PLAN + ":0"), aggregateMissingSlots(input));
            var timeline = ReportTimeline.project(input, STUDENT, executions(input));
            assertEquals(List.of(SLOT), timelineMissingSlots(timeline));
            assertTrue(records(timeline.get("entries")).stream().noneMatch(entry ->
                    afterPause.get("captureId").equals(entry.get("captureId"))));
        }
    }

    @Test void movedBreakRestoresMissingSlotOnlyAfterCorrectedRevisionIsVisible() throws Exception {
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            var history = List.of(breakRevision(1, START, STOP, at("00:02:00")),
                    breakRevision(2, at("00:02:00"), at("00:03:00"), at("14:00:00")),
                    breakRevision(3, START, STOP, at("18:00:00")));
            var initial = change(oneSlotInput(fixture.input), "context", history);
            var firstCutoff = validated(initial);
            var supplementCutoff = validated(change(initial, "dataCutoff", at("17:00:00")));

            assertTrue(aggregateMissingSlots(firstCutoff).isEmpty());
            assertTrue(timelineMissingSlots(ReportTimeline.project(firstCutoff, STUDENT, executions(firstCutoff))).isEmpty());
            assertEquals(List.of(PLAN + ":0"), aggregateMissingSlots(supplementCutoff));
            assertEquals(List.of(SLOT),
                    timelineMissingSlots(ReportTimeline.project(supplementCutoff, STUDENT, executions(supplementCutoff))));
        }
    }

    @Test void pausedInstantsDoNotConsumeScheduleBudgetOrResetSlotOrdinals() throws Exception {
        try (var fixture = new ReportPublicationEngineTest.Fixture()) {
            var sessions = object(fixture.input.get("sessions"));
            var events = records(sessions.get("events"));
            var pause = change(events.getFirst(), "eventId", "pause", "kind", "pause", "sequence", 2L,
                    "occurredAt", at("00:01:00"), "receivedAt", at("00:01:00"));
            var resume = change(events.getFirst(), "eventId", "resume", "kind", "resume", "sequence", 3L,
                    "occurredAt", at("00:09:15"), "receivedAt", at("00:09:15"));
            var end = change(events.getLast(), "sequence", 4L, "occurredAt", at("00:12:00"),
                    "receivedAt", at("00:12:00"));
            var base = oneSlotInput(fixture.input);
            var input = validated(change(base,
                    "sessions", change(sessions, "events", List.of(events.getFirst(), pause, resume, end)),
                    "plans", List.of(change(records(base.get("plans")).getFirst(), "end", at("00:11:00"),
                            "receivedAt", at("00:11:00"))),
                    "policy", change(object(base.get("policy")), "maxExpectedSlots", 2L)));

            assertEquals(List.of(PLAN + ":0", PLAN + ":10"), aggregateMissingSlots(input));
            var timeline = ReportTimeline.project(input, STUDENT, executions(input));
            assertEquals(List.of(SLOT, PLAN + "_10"), timelineMissingSlots(timeline));
        }
    }

    private static Map<String, Object> oneSlotInput(Map<String, Object> input) {
        var plan = change(records(input.get("plans")).getFirst(), "slotIdPrefix", PLAN, "end", STOP,
                "receivedAt", STOP);
        return change(input, "plans", List.of(plan), "captures", List.of(), "observations", List.of());
    }

    private static CapturePlanEventRead.Snapshot executions(Map<String, Object> input) {
        var plan = records(input.get("plans")).getFirst();
        var start = execution(plan, Kind.START, START, null);
        String until = (String) plan.get("end");
        var stop = execution(plan, Kind.STOP, until, true);
        return new CapturePlanEventRead.Snapshot(List.of(start, stop),
                List.of(new ScheduledRange(start, stop, START, until)), Set.of(PLAN));
    }

    private static VerifiedEvent execution(Map<String, Object> plan, Kind kind, String occurredAt, Boolean enabled) {
        return new VerifiedEvent("receipt-" + kind.name(), PLAN, kind, SESSION, 1L,
                (String) plan.get("deviceId"), (String) plan.get("captureStreamId"), "binding", "policy-receipt",
                (String) plan.get("samplingPolicyVersion"), (String) plan.get("analysisScheduleVersion"), 60_000L,
                occurredAt, occurredAt, enabled);
    }

    private static Map<String, Object> breakRevision(long revision, String start, String end, String receivedAt) {
        return map("exclusionId", "teacher-break", "facilityId", FACILITY, "studentId", STUDENT, "sessionId", SESSION,
                "start", start, "end", end, "receivedAt", receivedAt, "reason", "authorized_break", "revision", revision);
    }

    private static Map<String, Object> validated(Map<String, Object> input) {
        var result = AggregationInput.validate(input);
        assertEquals(Boolean.TRUE, result.get("ok"), result::toString);
        return object(result.get("value"));
    }

    private static List<Object> aggregateMissingSlots(Map<String, Object> input) {
        return records(AggregationPreparation.prepare(input, STUDENT).get("rows")).stream()
                .filter(row -> "missing".equals(row.get("kind")))
                .map(row -> row.get("expectedSlotId"))
                .toList();
    }

    private static List<Object> timelineMissingSlots(Map<String, Object> timeline) {
        return records(timeline.get("entries")).stream()
                .filter(entry -> "scheduled_capture_missing".equals(entry.get("kind")))
                .map(entry -> entry.get("slotId"))
                .toList();
    }

    private static String at(String time) {
        return "2026-11-03T" + time + ".000Z";
    }
}
