package com.runnershigh.service.reports;

import com.runnershigh.service.aggregation.AggregationPreparation;
import com.runnershigh.service.aggregation.AggregationSupport;
import com.runnershigh.service.aggregation.StudySessionReplay;
import com.runnershigh.service.observations.CapturePlanEventRead;
import com.runnershigh.service.observations.CapturePlanEventRead.VerifiedEvent;
import java.util.*;

import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.observations.ObservationValues.*;

final class ReportTimeline {
    private static final Comparator<Map<String,Object>> ORDER = Comparator
            .comparing((Map<String,Object> row) -> text(row,"at"))
            .thenComparingInt(row -> order(text(row,"kind")))
            .thenComparing(AggregationSupport::canonical);
    private static final String[] FACTORS = {
        "person_visible", "phone_interaction", "head_down", "reading_or_writing", "desk_resting"
    };

    private ReportTimeline() {}

    private static int order(String kind) {
        return switch (kind) {
            case "study_start","study_resume" -> 0;
            case "capture_start" -> 1;
            case "capture_stop","capture_cancelled" -> 3;
            case "study_pause","study_end" -> 4;
            case "capture_end_unknown" -> 5;
            default -> 2;
        };
    }

    static Map<String,Object> project(Map<String,Object> input,String student,CapturePlanEventRead.Snapshot executions) {
        var day = object(input.get("period"));
        var prepared = AggregationPreparation.prepare(input,student);
        var sessions = sessions(input,student);
        var contexts = AggregationPreparation.visibleContextRevisions(input,student,context -> overlapsActive(context,sessions));
        var entries = new ArrayList<Map<String,Object>>();
        addSessions(entries,sessions,day);
        addExecutionEntries(entries,executions,day,sessions);

        var rows = records(prepared.get("rows"));
        addObservations(entries,rows,sessions,contexts,day,student);
        addMissing(entries,input,rows,executions.scheduledRanges(),sessions,contexts);
        entries.sort(ORDER);
        String state = switch (text(prepared,"sessionState")) {
            case "not_started" -> "no_study_start_record";
            case "end_unknown" -> "session_end_unknown";
            case "observed" -> "recorded";
            default -> sessionStatus(input,student,day,sessions);
        };
        return map("schemaVersion",1,"status","available","sessionStatus",state,"entries",entries);
    }

    private static Map<String,Map<String,Object>> sessions(Map<String,Object> input,String student) {
        var period = object(input.get("period"));
        var grouped = new LinkedHashMap<String,List<Map<String,Object>>>();
        for (var event : records(object(input.get("sessions")).get("events"))) {
            if (Objects.equals(event.get("facilityId"),period.get("facilityId"))
                    && Objects.equals(event.get("studentId"),student)) {
                grouped.computeIfAbsent(text(event,"sessionId"),ignored -> new ArrayList<>()).add(event);
            }
        }
        var result = new LinkedHashMap<String,Map<String,Object>>();
        grouped.forEach((id,events) -> {
            var replay = StudySessionReplay.replay(events,map("sessionId",id,"dataCutoff",input.get("dataCutoff")));
            boolean trusted = "resolved".equals(replay.get("status"))
                    || "session_end_unknown".equals(replay.get("endStatus"))
                    && records(replay.get("issues")).stream()
                            .allMatch(issue -> "session_end_unknown".equals(issue.get("code")));
            boolean touches = records(replay.get("intervals")).stream().anyMatch(interval ->
                    compare(interval.get("start"),period.get("end")) < 0
                            && (interval.get("end") == null || compare(interval.get("end"),period.get("start")) > 0));
            if (trusted && (touches || records(replay.get("selectedEvents")).stream()
                    .anyMatch(event -> inDay(event.get("occurredAt"),period)))) {
                result.put(id,replay);
            }
        });
        return result;
    }

    private static void addSessions(List<Map<String,Object>> entries,Map<String,Map<String,Object>> sessions,
            Map<String,Object> day) {
        for (var session : sessions.values()) {
            for (var event : records(session.get("selectedEvents"))) {
                if (inDay(event.get("occurredAt"),day)) {
                    entries.add(map("kind","study_" + event.get("kind"),"at",event.get("occurredAt"),
                            "sessionId",event.get("sessionId"),"eventId",event.get("eventId"),
                            "eventRevision",event.get("eventRevision")));
                }
            }
        }
    }

    private static String sessionStatus(Map<String,Object> input,String student,Map<String,Object> day,
            Map<String,Map<String,Object>> sessions) {
        var catalog = object(input.get("sessions"));
        if (!"available".equals(catalog.get("status")) || !sessions.isEmpty()) return "session_record_unavailable";
        boolean hasEvents = records(catalog.get("events")).stream().anyMatch(event ->
                Objects.equals(student,event.get("studentId")) && Objects.equals(day.get("facilityId"),event.get("facilityId"))
                        && inDay(event.get("occurredAt"),day) && compare(event.get("receivedAt"),input.get("dataCutoff")) <= 0);
        return hasEvents ? "session_record_unavailable" : "no_study_start_record";
    }

    private static void addExecutionEntries(List<Map<String,Object>> entries,CapturePlanEventRead.Snapshot executions,
            Map<String,Object> day,Map<String,Map<String,Object>> sessions) {
        for (var event : executions.events()) {
            if (!sameSession(sessions,event)) continue;
            if (event.kind() == CapturePlanEventRead.Kind.START) {
                if (inDay(event.occurredAt(),day)) entries.add(executionEntry("capture_start",event,event.occurredAt()));
                if (!executions.closedPlanIds().contains(event.planId())) {
                    entries.add(executionEntry("capture_end_unknown",event,
                            inDay(event.occurredAt(),day) ? event.occurredAt() : day.get("start")));
                }
            } else if (inDay(event.occurredAt(),day)) {
                entries.add(executionEntry(Boolean.TRUE.equals(event.captureEnabled()) ? "capture_stop" : "capture_cancelled",
                        event,event.occurredAt()));
            }
        }
    }

    private static boolean sameSession(Map<String,Map<String,Object>> sessions,VerifiedEvent event) {
        var session = sessions.get(event.sessionId());
        return session != null && Objects.equals(object(session.get("identity")).get("deviceId"),event.deviceId());
    }

    private static Map<String,Object> executionEntry(String kind,VerifiedEvent event,Object at) {
        return map("kind",kind,"at",at,"sessionId",event.sessionId(),"planId",event.planId());
    }

    private static void addObservations(List<Map<String,Object>> entries,List<Map<String,Object>> rows,
            Map<String,Map<String,Object>> sessions,List<Map<String,Object>> contexts,Map<String,Object> day,String student) {
        var seen = new HashSet<List<Object>>();
        for (var row : rows) {
            if (row.get("capture") == null || !inDay(row.get("at"),day)) continue;
            var capture = object(object(row.get("capture")).get("submission"));
            if (!Objects.equals(day.get("facilityId"),capture.get("facilityId"))
                    || !Objects.equals(student,capture.get("studentId")) || !id(capture.get("sessionId"))) continue;
            if (!eligibleCapture(row,capture,sessions,contexts)
                    || !seen.add(List.of(student,capture.get("sessionId"),capture.get("captureId")))) continue;
            boolean wrongScope = strings(row.get("exclusionReasons")).contains("observation_scope_or_receipt_mismatch");
            var selected = row.get("revision") == null || wrongScope ? null : object(row.get("revision"));
            var observation = selected == null ? Map.<String,Object>of() : object(selected.get("submission"));
            Object factors = row.get("factors");
            String kind;
            if (selected == null) {
                kind = Boolean.TRUE.equals(row.get("hasReceivedObservation")) ? "analysis_withheld" : "analysis_not_received";
            } else if (!"compatible".equals(selected.get("compatibility")) || factors != null && inconsistent(object(factors))) {
                kind = "analysis_withheld";
            } else {
                kind = switch (text(observation,"inferenceStatus")) {
                    case "failed" -> "analysis_failed";
                    case "success" -> "no".equals(object(factors).get("person_visible")) ? "empty_seat" : "observation";
                    default -> "analysis_withheld";
                };
            }
            entries.add(map("kind",kind,"at",row.get("at"),"sessionId",capture.get("sessionId"),
                    "captureId",capture.get("captureId"),"observationId",observation.get("observationId"),
                    "analysisRevision",observation.get("analysisRevision"),
                    "factors",member(kind,"empty_seat","observation") ? factors : null));
        }
    }

    private static boolean inconsistent(Map<String,Object> factors) {
        return "no".equals(factors.get("person_visible")) && List.of("phone_interaction","head_down",
                "reading_or_writing","desk_resting").stream().anyMatch(key -> "yes".equals(factors.get(key)));
    }

    private static void addMissing(List<Map<String,Object>> entries,Map<String,Object> input,
            List<Map<String,Object>> rows,List<CapturePlanEventRead.ScheduledRange> ranges,
            Map<String,Map<String,Object>> sessions,List<Map<String,Object>> contexts) {
        if (ranges.isEmpty()) return;
        var capturedSlots = new HashMap<Object,List<Map<String,Object>>>();
        for (var row : rows) {
            if (row.get("capture") == null) continue;
            var capture = object(object(row.get("capture")).get("submission"));
            if (capture.get("analysisSlotId") != null && eligibleCapture(row,capture,sessions,contexts)) {
                capturedSlots.computeIfAbsent(capture.get("analysisSlotId"),ignored -> new ArrayList<>()).add(capture);
            }
        }
        long limit = countValue(object(input.get("policy")).get("maxExpectedSlots"));
        long evaluated = 0;
        var day = object(input.get("period"));
        for (var range : ranges) {
            var start = range.start();
            if (!sameSession(sessions,start)) continue;
            var session = sessions.get(start.sessionId());
            long anchor = ms(start.occurredAt());
            long cadence = start.cadenceMs();
            long from = Math.max(ms(range.fromInclusive()),ms(day.get("start")));
            long until = Math.min(ms(range.untilExclusive()),ms(day.get("end")));
            for (var interval : records(session.get("intervals"))) {
                if (!"active".equals(interval.get("state"))) continue;
                long activeFrom = Math.max(from,ms(interval.get("start")));
                long activeUntil = interval.get("end") == null ? until : Math.min(until,ms(interval.get("end")));
                // Skip paused spans without losing the original capture-plan ordinal after a resume.
                long ordinal = Math.ceilDiv(activeFrom - anchor,cadence);
                for (long scheduled = anchor + ordinal * cadence; scheduled < activeUntil; scheduled += cadence,ordinal++) {
                    if (++evaluated > limit) throw new IllegalStateException("timeline_schedule_limit");
                    String at = iso(scheduled);
                    if (authorizedBreak(contexts,start.sessionId(),at)) continue;
                    String slot = start.planId() + "_" + ordinal;
                    String upper = iso(Math.min(activeUntil,scheduled + cadence));
                    if (capturedSlots.getOrDefault(slot,List.of()).stream().anyMatch(capture ->
                            sameCaptureSource(start,capture) && between(capture.get("capturedAt"),at,upper))) continue;
                    entries.add(map("kind","scheduled_capture_missing","at",at,"sessionId",start.sessionId(),
                            "planId",start.planId(),"slotId",slot));
                }
            }
        }
    }

    private static Map<String,Object> activeInterval(Map<String,Object> session,Object at) {
        if (session == null) return null;
        return records(session.get("intervals")).stream().filter(interval ->
                "active".equals(interval.get("state")) && compare(interval.get("start"),at) <= 0
                        && (interval.get("end") == null || compare(at,interval.get("end")) < 0)).findFirst().orElse(null);
    }

    private static boolean overlapsActive(Map<String,Object> context,Map<String,Map<String,Object>> sessions) {
        var session = sessions.get(context.get("sessionId"));
        return session != null && records(session.get("intervals")).stream().anyMatch(interval ->
                "active".equals(interval.get("state")) && compare(context.get("end"),interval.get("start")) > 0
                        && (interval.get("end") == null || compare(context.get("start"),interval.get("end")) < 0));
    }

    private static boolean eligibleCapture(Map<String,Object> row,Map<String,Object> capture,
            Map<String,Map<String,Object>> sessions,List<Map<String,Object>> contexts) {
        Object sessionId = capture.get("sessionId"), at = row.get("at");
        if (authorizedBreak(contexts,sessionId,at)) return false;
        if (Boolean.TRUE.equals(row.get("targetEligible"))) return true;
        // Keep valid observed frames in a known open interval without treating the study end as verified.
        if (!List.of("outside_verified_active_interval").equals(row.get("exclusionReasons"))) return false;
        var session = sessions.get(sessionId);
        var interval = activeInterval(session,at);
        return interval != null && interval.get("end") == null
                && Objects.equals(object(session.get("identity")).get("deviceId"),capture.get("deviceId"))
                && sessions.values().stream().filter(other -> activeInterval(other,at) != null).count() == 1;
    }

    private static boolean authorizedBreak(List<Map<String,Object>> contexts,Object sessionId,Object at) {
        return contexts.stream().anyMatch(context -> "authorized_break".equals(context.get("reason"))
                && Objects.equals(sessionId,context.get("sessionId")) && between(at,context.get("start"),context.get("end")));
    }

    private static boolean sameCaptureSource(VerifiedEvent start,Map<String,Object> capture) {
        return start.sessionId().equals(capture.get("sessionId")) && start.deviceId().equals(capture.get("deviceId"))
                && start.captureStreamId().equals(capture.get("captureStreamId"))
                && start.samplingPolicyVersion().equals(capture.get("samplingPolicyVersion"))
                && start.analysisScheduleVersion().equals(capture.get("analysisScheduleVersion"));
    }

    private static boolean inDay(Object at,Map<String,Object> day) {
        return between(at,day.get("start"),day.get("end"));
    }

    private static String text(Map<String,Object> value,String key) {
        return (String) value.get(key);
    }

    static void validate(Object raw,Map<String,Object> day) {
        var timeline = object(raw);
        require(keys(timeline,"schemaVersion","status","sessionStatus","entries")
                && count(timeline.get("schemaVersion"),1) && countValue(timeline.get("schemaVersion")) == 1
                && "available".equals(timeline.get("status"))
                && member(timeline.get("sessionStatus"),"no_study_start_record","session_record_unavailable",
                        "session_end_unknown","recorded"));
        Map<String,Object> previous = null;
        var identities = new HashSet<List<Object>>();
        for (var entry : records(timeline.get("entries"))) {
            require(instant(entry.get("at")) && inDay(entry.get("at"),day) && id(entry.get("sessionId"))
                    && (previous == null || ORDER.compare(previous,entry) < 0));
            previous = entry;
            String kind = text(entry,"kind");
            List<Object> identity;
            switch (kind) {
                case "study_start","study_pause","study_resume","study_end" -> {
                    require(keys(entry,"kind","at","sessionId","eventId","eventRevision") && id(entry.get("eventId"))
                            && count(entry.get("eventRevision"),1));
                    identity = List.of("study",entry.get("eventId"));
                }
                case "capture_start","capture_stop","capture_cancelled","capture_end_unknown" -> {
                    require(keys(entry,"kind","at","sessionId","planId") && id(entry.get("planId")));
                    identity = List.of(kind,entry.get("planId"));
                }
                case "scheduled_capture_missing" -> {
                    require(keys(entry,"kind","at","sessionId","planId","slotId") && id(entry.get("planId"))
                            && entry.get("slotId") instanceof String slot && slot.matches("[A-Za-z0-9_-]{1,150}"));
                    identity = List.of(kind,entry.get("planId"),entry.get("slotId"));
                }
                case "observation","empty_seat","analysis_failed","analysis_withheld","analysis_not_received" -> {
                    require(keys(entry,"kind","at","sessionId","captureId","observationId","analysisRevision","factors")
                            && id(entry.get("captureId")) && nullableId(entry.get("observationId"))
                            && (entry.get("observationId") == null ? entry.get("analysisRevision") == null
                                    : count(entry.get("analysisRevision"),1)));
                    if (member(kind,"observation","empty_seat")) {
                        require(entry.get("observationId") != null && keys(entry.get("factors"),FACTORS));
                        var factors = object(entry.get("factors"));
                        require(factors.values().stream().allMatch(value -> member(value,"yes","no","unknown"))
                                && ("empty_seat".equals(kind) == "no".equals(factors.get("person_visible")))
                                && !inconsistent(factors));
                    } else {
                        require(entry.get("factors") == null
                                && (!"analysis_failed".equals(kind) || entry.get("observationId") != null)
                                && (!"analysis_not_received".equals(kind) || entry.get("observationId") == null));
                    }
                    identity = List.of("capture",entry.get("sessionId"),entry.get("captureId"));
                }
                default -> throw new IllegalStateException("invalid_report_timeline");
            }
            require(identities.add(identity));
        }
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalStateException("invalid_report_timeline");
    }
}
