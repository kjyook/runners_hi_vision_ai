package com.runnershigh.service.reports;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.runnershigh.service.aggregation.AggregationSupport.iso;
import static com.runnershigh.service.aggregation.AggregationSupport.ms;
import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Projects the original revisions of an immutable report. The source device is internal to the server. */
final class DayReportTimeline {
    private static final String UNKNOWN = "unknown";
    record Source(String deviceId, String sessionId) {}
    record Segment(long start, long end, String status, String reason, Source photo, List<String> observations) {
        Map<String,Object> wire(int index) {
            var result = map("index", index, "start", iso(start), "end", iso(end),
                    "status", status, "reason", reason, "photo", photo != null);
            if (observations.isEmpty()) return result;
            var withObservations = new LinkedHashMap<>(result);
            withObservations.put("observations", observations);
            return withObservations;
        }
    }
    private record Finding(long start, long last, String reason) {}
    record Lifecycle(long at, String session, String kind) {}

    private final MysqlStudyIntervalRepository intervals;
    private final JdbcTemplate jdbc;

    DayReportTimeline(MysqlStudyIntervalRepository intervals, JdbcTemplate jdbc) {
        this.intervals = intervals;
        this.jdbc = jdbc;
    }

    Optional<List<Segment>> read(SessionBoundTransactions.Context context, Map<String,Object> report, String student) {
        return read(context, report, student, false);
    }

    Optional<List<Segment>> read(SessionBoundTransactions.Context context, Map<String,Object> report, String student,
            boolean showObservations) {
        var document = object(report.get("document"));
        var period = object(object(report.get("header")).get("period"));
        var manifest = object(document.get("sourceManifest"));
        var refs = records(manifest.get("selected")).stream()
                .filter(ref -> "interval-v1".equals(ref.get("sourceKind"))).toList();
        var pinned = intervals.pinned(context, period, student,
                refs.stream().map(ref -> countValue(ref.get("rowId"))).toList());
        if (pinned.isEmpty()) return Optional.empty();
        var batches = pinned.orElseThrow();
        for (int i = 0; i < batches.size(); i++) {
            var stored = batches.get(i);
            var ref = refs.get(i);
            if (!stored.contentHash().equals(ref.get("contentHash"))
                    || !Objects.equals(stored.body().get("intervalId"), ref.get("intervalId"))
                    || !Objects.equals(stored.body().get("batchId"), ref.get("batchId"))
                    || countValue(stored.body().get("revision")) != countValue(ref.get("revision"))) {
                throw new IllegalStateException("report_timeline_source");
            }
        }
        var target = object(report.get("target"));
        var lifecycle = "student_end".equals(object(report.get("header")).get("publicationKind"))
                ? lifecycle(period, student, ms(manifest.get("dataCutoff")), target) : List.<Lifecycle>of();
        return Optional.of(project(period, object(document.get("facts")),
                batches.stream().map(MysqlStudyIntervalRepository.Stored::body).toList(), lifecycle, showObservations));
    }

    private List<Lifecycle> lifecycle(Map<String,Object> period, String student, long cutoff, Map<String,Object> target) {
        return jdbc.query("""
                SELECT e.occurred_at_ms,e.session_id,JSON_UNQUOTE(JSON_EXTRACT(e.record_json,'$.kind')) AS kind
                FROM rhv_study_event e
                WHERE e.facility_id=? AND e.student_id=? AND e.event_revision=1 AND e.provenance='study_command'
                  AND e.occurred_at_ms>=? AND e.occurred_at_ms<=? AND e.received_at_ms<=?
                  AND e.report_source_seq <= (
                      SELECT anchor.report_source_seq FROM rhv_report_student_data r
                      JOIN rhv_study_event anchor ON anchor.event_id=r.end_event_id AND anchor.event_revision=1
                      WHERE r.report_id=? AND r.revision=? AND r.record_kind='student')
                ORDER BY e.occurred_at_ms,e.report_source_seq LIMIT 257
                """, (rs, row) -> new Lifecycle(rs.getLong(1), rs.getString(2), rs.getString(3)),
                period.get("facilityId"), student, ms(period.get("start")), ms(period.get("end")), cutoff, target.get("reportId"), target.get("revision"));
    }

    static List<Segment> project(Map<String,Object> period, Map<String,Object> facts, List<Map<String,Object>> batches) {
        return project(period, facts, batches, List.of());
    }

    static List<Segment> project(Map<String,Object> period, Map<String,Object> facts,
            List<Map<String,Object>> batches, List<Lifecycle> lifecycle) {
        return project(period, facts, batches, lifecycle, false);
    }

    static List<Segment> project(Map<String,Object> period, Map<String,Object> facts,
            List<Map<String,Object>> batches, List<Lifecycle> lifecycle, boolean showObservations) {
        var results = new ArrayList<Segment>();
        var findings = findings(facts);
        long start = ms(period.get("start")), end = ms(period.get("end")), cursor = start;
        var ordered = batches.stream().sorted(Comparator.comparingLong(batch -> ms(object(batch.get("window")).get("start")))).toList();
        for (var batch : ordered) {
            var window = object(batch.get("window"));
            long from = ms(window.get("start")), to = ms(window.get("end"));
            if (from < cursor || to > end) throw new IllegalStateException("report_timeline_overlap");
            gap(results, cursor, from, lifecycle);
            var owner = object(batch.get("scope"));
            var source = new Source((String) owner.get("deviceId"), (String) owner.get("sessionId"));
            var relevant = findings.getOrDefault(source.sessionId(), List.of());
            long cadence = countValue(object(batch.get("policy")).get("cadenceMs"));
            var runs = records(batch.get("runs"));
            cursor = from;
            for (int i = 0; i < runs.size(); i++) {
                var run = runs.get(i);
                long first = ms(run.get("firstAt"));
                long limit = i + 1 == runs.size() ? to : ms(runs.get(i + 1).get("firstAt"));
                long step = countValue(run.get("stepMs")), count = countValue(run.get("count"));
                if (first < cursor || first >= to || first + step * (count - 1) >= limit) {
                    throw new IllegalStateException("report_timeline_run");
                }
                add(results, cursor, first, UNKNOWN, null, null);
                var factors = "eligible".equals(run.get("status")) && run.get("code") != null
                            ? StudyIntervalWire.factors(countValue(run.get("code"))) : Map.<String,Object>of();
                boolean captured = Boolean.TRUE.equals(run.get("captured"));
                var observed = showObservations && captured ? observations(factors) : List.<String>of();
                for (long j = 0; j < count; j++) {
                    long at = first + step * j;
                    long through = Math.min(at + cadence, j + 1 == count ? limit : at + step);
                    String reason = reason(factors, run, relevant, at);
                    boolean normal = yes(factors, "person_visible") && yes(factors, "reading_or_writing")
                            && "no".equals(factors.get("desk_resting"))
                            && ("no".equals(factors.get("phone_interaction"))
                                || Boolean.TRUE.equals(run.get("authorizedPhoneStudy")));
                    add(results, at, through, reason != null ? "attention" : normal ? "normal" : UNKNOWN, reason,
                            captured ? source : null, observed);
                    cursor = through;
                    if (j + 1 < count) add(results, through, at + step, UNKNOWN, null, null);
                }
            }
            add(results, cursor, to, UNKNOWN, null, null);
            cursor = to;
        }
        gap(results, cursor, end, lifecycle);
        return List.copyOf(results);
    }

    private static boolean yes(Map<String,Object> factors, String key) { return "yes".equals(factors.get(key)); }

    private static List<String> observations(Map<String,Object> factors) {
        if ("no".equals(factors.get("person_visible"))) return List.of("absence_observed");
        if (!yes(factors, "person_visible")) return List.of();
        var observed = new ArrayList<String>(2);
        if (yes(factors, "phone_interaction")) observed.add("phone_interaction_observed");
        if (yes(factors, "desk_resting")) observed.add("desk_resting_observed");
        return List.copyOf(observed);
    }

    private static String reason(Map<String,Object> factors, Map<String,Object> run, List<Finding> findings, long at) {
        for (var finding : findings) {
            if (at < finding.start() || at > finding.last()) continue;
            boolean matches = switch (finding.reason()) {
                case "absence_observed" -> "no".equals(factors.get("person_visible"));
                case "desk_resting_observed" -> yes(factors, "person_visible") && yes(factors, "desk_resting");
                case "phone_interaction_observed" -> yes(factors, "person_visible") && yes(factors, "phone_interaction")
                        && !Boolean.TRUE.equals(run.get("authorizedPhoneStudy"));
                default -> false;
            };
            if (matches) return finding.reason();
        }
        return null;
    }

    private static Map<String,List<Finding>> findings(Map<String,Object> facts) {
        var keys = new HashSet<>();
        if (facts.get("findings") instanceof List<?>) for (var finding : records(facts.get("findings"))) {
            if (finding.get("episodeKeys") instanceof List<?> episodes) keys.addAll(episodes);
        }
        var result = new HashMap<String,List<Finding>>();
        if (facts.get("episodes") instanceof List<?>) for (var episode : records(facts.get("episodes"))) {
            String reason = (String) episode.get("reason");
            long start = ms(episode.get("firstObservedAt")), last = ms(episode.get("lastObservedAt"));
            // The user-approved long absence rule is applied even if a generic rule is looser.
            if (keys.contains(episode.get("episodeKey")) && (!"absence_observed".equals(reason) || last - start >= 900_000)) {
                result.computeIfAbsent((String) episode.get("sessionId"), key -> new ArrayList<>()).add(new Finding(start, last, reason));
            }
        }
        return result;
    }

    private static void gap(List<Segment> result, long start, long end, List<Lifecycle> events) {
        if (events.size() > 256) {
            add(result, start, end, UNKNOWN, null, null);
            return;
        }
        String active = null;
        // A session may have started on a prior operating day. Until a transition
        // confirms the state, the absence of a local event is an observation gap.
        String state = UNKNOWN;
        long cursor = start;
        for (var event : events) {
            if (event.at() >= end) break;
            if (event.at() > cursor) {
                add(result, cursor, event.at(), state, null, null);
                cursor = event.at();
            }
            if ("start".equals(event.kind()) || "resume".equals(event.kind())) {
                active = event.session();
                state = UNKNOWN;
            } else if (active == null || active.equals(event.session())) {
                switch (event.kind()) {
                    case "pause" -> { active = event.session(); state = "inactive"; }
                    case "end" -> { active = null; state = "inactive"; }
                    default -> { }
                }
            }
        }
        add(result, cursor, end, state, null, null);
    }

    private static void add(List<Segment> result, long start, long end, String status, String reason, Source source) {
        add(result, start, end, status, reason, source, List.of());
    }

    private static void add(List<Segment> result, long start, long end, String status, String reason,
            Source source, List<String> observations) {
        if (start >= end) return;
        if (!result.isEmpty()) {
            var last = result.getLast();
            if (last.end() == start && last.status().equals(status) && Objects.equals(last.reason(), reason)
                    && Objects.equals(last.photo(), source) && last.observations().equals(observations)) {
                result.set(result.size() - 1, new Segment(last.start(), end, status, reason, source, observations));
                return;
            }
        }
        result.add(new Segment(start, end, status, reason, source, observations));
    }
}
