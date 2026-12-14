package com.runnershigh.service.reports;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.aggregation.AggregationSupport.iso;
import static com.runnershigh.service.observations.ObservationValues.map;
import static org.junit.jupiter.api.Assertions.*;

class DayReportTimelineTest {
    private static final long AT = Instant.parse("2026-11-27T04:00:00Z").toEpochMilli();
    private static final long STEP = 20_000;

    @Test
    void separatesActualObservationRunsAndKeepsUnknownGaps() {
        var facts = map("episodes", List.of(episode("phone", "phone_interaction_observed", 40_000, 60_000)),
                "findings", List.of(map("episodeKeys", List.of("phone"))));
        var periods = DayReportTimeline.project(window(0, 180_000), facts, List.of(
                batch(0, 120_000, "device-1", List.of(run(0, 2, 84, true),
                    run(40_000, 2, 90, true), run(100_000, 1, null, false))),
                batch(140_000, 180_000, "device-2", List.of(run(140_000, 2, 84, true)))));
        assertEquals(List.of("normal", "attention", "unknown", "normal"),
                periods.stream().map(DayReportTimeline.Segment::status).toList());
        assertEquals("phone_interaction_observed", periods.get(1).reason());
        assertEquals(AT + 80_000, periods.get(2).start());
        assertEquals(AT + 140_000, periods.get(2).end());
        assertNull(periods.get(2).photo());
        assertEquals("device-2", periods.getLast().photo().deviceId());
    }

    @Test
    void leavesShortAbsenceUnknownAndUsesExistingLongEpisodeAcrossBatches() {
        var facts = map("episodes", List.of(
                episode("short", "absence_observed", 0, 300_000),
                episode("long", "absence_observed", 340_000, 1_240_000)),
                "findings", List.of(map("episodeKeys", List.of("short", "long"))));
        var periods = DayReportTimeline.project(window(0, 1_260_000), facts, List.of(
                batch(0, 900_000, "device-1", List.of(run(0, 16, 121, true), run(340_000, 28, 121, true))),
                batch(900_000, 1_260_000, "device-1", List.of(run(900_000, 18, 121, true)))));
        assertEquals(List.of("unknown", "unknown", "attention"), periods.stream().map(DayReportTimeline.Segment::status).toList());
        assertEquals(AT + 340_000, periods.getLast().start());
        assertEquals(AT + 1_260_000, periods.getLast().end());
        assertEquals("absence_observed", periods.getLast().reason());
    }

    @Test
    void marksUnconfirmedPhoneRestAndShortAbsenceIndependentlyOfFindings() {
        var batches = List.of(batch(0, 160_000, "device-1", List.of(
                run(0, 2, 90, true),
                run(40_000, 1, 27, true),
                run(60_000, 1, 30, true),
                run(80_000, 1, 121, true),
                run(100_000, 1, 240, true),
                run(140_000, 1, null, false))));
        var legacy = DayReportTimeline.project(window(0, 160_000), Map.of(), batches);
        assertTrue(legacy.stream().noneMatch(segment -> segment.wire(0).containsKey("observations")));

        var marked = DayReportTimeline.project(window(0, 160_000), Map.of(), batches, List.of(), true);
        assertEquals(List.of(
                List.of("phone_interaction_observed"),
                List.of("phone_interaction_observed", "desk_resting_observed"),
                List.of("desk_resting_observed"),
                List.of("absence_observed"),
                List.of(),
                List.of()), marked.stream().map(DayReportTimeline.Segment::observations).toList());
        assertTrue(marked.stream().allMatch(segment -> "unknown".equals(segment.status()) && segment.reason() == null));
        assertEquals(AT + 40_000, marked.getFirst().end());
        assertEquals(AT + 120_000, marked.getLast().start());
        assertEquals(List.of("phone_interaction_observed", "desk_resting_observed"),
                marked.get(1).wire(1).get("observations"));
    }

    @Test
    void anUnobservedSpanBeforeTheFirstLifecycleEventStaysUnknown() {
        var events = List.of(new DayReportTimeline.Lifecycle(AT + 20_000, "previous-day-session", "end"),
                new DayReportTimeline.Lifecycle(AT + 40_000, "new-session", "start"),
                new DayReportTimeline.Lifecycle(AT + 60_000, "new-session", "pause"),
                new DayReportTimeline.Lifecycle(AT + 80_000, "new-session", "resume"));
        var periods = DayReportTimeline.project(window(0, 100_000), Map.of(), List.of(), events);
        assertEquals(List.of("unknown", "inactive", "unknown", "inactive", "unknown"),
                periods.stream().map(DayReportTimeline.Segment::status).toList());
        assertEquals(AT + 20_000, periods.getFirst().end());
        assertEquals(AT + 40_000, periods.get(1).end());
        assertTrue(DayReportTimeline.project(window(0, 100_000), Map.of(), List.of(), events.subList(1, events.size()))
                .getFirst().status().equals("unknown"));
    }

    private static Map<String,Object> window(long start, long end) {
        return map("start", iso(AT + start), "end", iso(AT + end));
    }

    private static Map<String,Object> batch(long start, long end, String device, List<Map<String,Object>> runs) {
        return map("window", window(start, end), "scope", map("deviceId", device, "sessionId", "session"),
                "policy", map("cadenceMs", STEP), "runs", runs);
    }

    private static Map<String,Object> run(long first, int count, Integer code, boolean captured) {
        return map("firstAt", iso(AT + first), "count", count, "stepMs", count == 1 ? 0 : STEP,
                "status", captured ? "eligible" : "missing", "code", code, "captured", captured);
    }

    private static Map<String,Object> episode(String key, String reason, long first, long last) {
        return map("episodeKey", key, "reason", reason, "sessionId", "session",
                "firstObservedAt", iso(AT + first), "lastObservedAt", iso(AT + last));
    }
}
