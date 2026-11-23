package com.runnershigh.service.observations;

import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.map;
import static org.junit.jupiter.api.Assertions.*;

class CapturePlanEventCutoffTest {
    private static final String FROM = "2026-11-07T00:00:00.000Z";
    private static final String START = "2026-11-07T00:00:10.000Z";
    private static final String STOP = "2026-11-07T00:00:20.000Z";
    private static final String EARLY = "2026-11-07T00:01:00.000Z";
    private static final String LATE = "2026-11-07T00:02:00.000Z";
    private static final String UNTIL = "2026-11-08T00:00:00.000Z";

    private static CapturePlanEventCutoff.Committed fact(String plan, String student, String kind, String at,
            String received, boolean verified, boolean enabled, String policy) {
        var event = new LinkedHashMap<>(map("schemaVersion", 1, "kind", kind, "planId", plan, "facilityId", "facility",
                "studentId", student, "deviceId", "device", "sessionId", "session", "sessionRevision", 1,
                "clientInstanceId", "client", "captureStreamId", "stream", "bindingRevision", "binding",
                "settingsVersion", "settings", "policyReceiptId", policy, "policyHash", "a".repeat(64),
                "samplingPolicyVersion", "sampling", "analysisScheduleVersion", "analysis", "cadenceMs", 20000,
                "reading", verified ? map("capturedAt", at, "generation", "clock", "observedMonotonicMs", 1000,
                        "clockSyncId", "sync", "clockUncertaintyMs", 20) : null));
        if ("stop".equals(kind)) {
            event.put("reason", "user_stopped");
            event.put("captureEnabled", enabled);
        }
        return new CapturePlanEventCutoff.Committed("account", event,
                map("schemaVersion", 1, "kind", kind, "planId", plan, "receiptId", plan + "-" + kind, "receivedAt", received,
                    "verification", verified ? "verified" : "unverified", "occurredAt", verified ? at : null));
    }

    @Test void stopFirstDoesNotCloseBeforeStartReceiptAndKeepsOriginalReceiptAtCutoff() {
        var stop = fact("plan", "student", "stop", STOP, EARLY, true, true, "policy");
        var start = fact("plan", "student", "start", START, LATE, true, false, "policy");
        var facts = List.of(stop, start);
        assertEquals(List.of(), CapturePlanEventCutoff.snapshot(new CapturePlanEventRead.Query("facility", "student", FROM, UNTIL, EARLY), facts).events());
        var events = CapturePlanEventCutoff.snapshot(new CapturePlanEventRead.Query("facility", "student", FROM, UNTIL, LATE), facts).events();
        assertEquals(List.of(CapturePlanEventRead.Kind.START, CapturePlanEventRead.Kind.STOP), events.stream().map(CapturePlanEventRead.VerifiedEvent::kind).toList());
        assertEquals("plan-stop", events.getLast().receiptId());
        assertEquals(EARLY, events.getLast().receivedAt());
        assertEquals(STOP, events.getLast().occurredAt());
    }

    @Test void nullClockWrongScopeWrongPolicyAndMissingStopCannotInventAnEnd() {
        var start = fact("plan", "student", "start", START, EARLY, true, false, "policy");
        var query = new CapturePlanEventRead.Query("facility", "student", FROM, UNTIL, LATE);
        for (var facts : List.of(
                List.of(start),
                List.of(start, fact("plan", "student", "stop", STOP, LATE, false, true, "policy")),
                List.of(start, fact("plan", "other", "stop", STOP, LATE, true, true, "policy")),
                List.of(start, fact("plan", "student", "stop", STOP, LATE, true, true, "other-policy")),
                List.of(start, fact("plan", "student", "stop", FROM, LATE, true, true, "policy")))) {
            var events = CapturePlanEventCutoff.snapshot(query, facts).events();
            assertEquals(1, events.size());
            assertEquals(CapturePlanEventRead.Kind.START, events.getFirst().kind());
        }
    }

    @Test void priorWindowStartCanProveCancellationButEndOfWindowIsExclusive() {
        var start = fact("plan", "student", "start", START, EARLY, true, false, "policy");
        var cancel = fact("plan", "student", "stop", STOP, LATE, true, false, "policy");
        var events = CapturePlanEventCutoff.snapshot(new CapturePlanEventRead.Query("facility", "student", "2026-11-07T00:00:15.000Z", UNTIL, LATE), List.of(cancel, start)).events();
        assertEquals(2, events.size());
        assertEquals(CapturePlanEventRead.Kind.START, events.getFirst().kind());
        assertEquals(CapturePlanEventRead.Kind.STOP, events.getLast().kind());
        assertEquals(Boolean.FALSE, events.getLast().captureEnabled());
        assertTrue(CapturePlanEventCutoff.snapshot(new CapturePlanEventRead.Query("facility", "student", STOP, UNTIL, LATE), List.of(cancel, start)).events().isEmpty());
        assertEquals(1, CapturePlanEventCutoff.snapshot(new CapturePlanEventRead.Query("facility", "student", FROM, STOP, LATE), List.of(cancel, start)).events().size());
    }
    @Test void onlyVerifiedEnabledPairsCanProduceScheduledRanges() {
        var query = new CapturePlanEventRead.Query("facility", "student", FROM, UNTIL, LATE);
        var start = fact("plan", "student", "start", START, EARLY, true, false, "policy");
        var cancel = fact("plan", "student", "stop", STOP, LATE, true, false, "policy");
        var enabled = fact("plan", "student", "stop", STOP, LATE, true, true, "policy");
        assertTrue(CapturePlanEventCutoff.snapshot(query, List.of(start)).scheduledRanges().isEmpty());
        assertTrue(CapturePlanEventCutoff.snapshot(query, List.of(enabled)).events().isEmpty());
        var cancelled = CapturePlanEventCutoff.snapshot(query, List.of(start, cancel));
        assertEquals(2, cancelled.events().size());
        assertEquals(Boolean.FALSE, cancelled.events().getLast().captureEnabled());
        assertTrue(cancelled.scheduledRanges().isEmpty());
        assertEquals(1, CapturePlanEventCutoff.snapshot(query, List.of(start, enabled)).scheduledRanges().size());
    }
}
