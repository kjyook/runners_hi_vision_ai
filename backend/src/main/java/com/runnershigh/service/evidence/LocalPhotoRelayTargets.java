package com.runnershigh.service.evidence;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.reports.SessionBoundedReportReadService;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import com.runnershigh.service.supervision.SupervisionRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import static com.runnershigh.service.aggregation.AggregationSupport.ms;
import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;

@Component
final class LocalPhotoRelayTargets {
    record Owner(String facilityId, String studentId, String deviceId) {}
    record Request(String facilityId, String studentId, String kind, String evidenceId,
                   String serviceDate, String reportId, Long revision, String alertId, Long segment, String at) {
        Request(String facilityId, String studentId, String kind, String evidenceId,
                String serviceDate, String reportId, Long revision, String alertId) {
            this(facilityId, studentId, kind, evidenceId, serviceDate, reportId, revision, alertId, null, null);
        }
    }
    record Window(String sessionId, String start, String end, String at) {
        boolean contains(String capturedAt) {
            return instant(capturedAt) && capturedAt.compareTo(start) >= 0 && capturedAt.compareTo(end) < 0;
        }
    }
    record Photo(Owner owner, String captureId, String evidenceId, String capturedAt, String expectedHash, Integer byteSize, Window window) {
        Photo(Owner owner, String captureId, String evidenceId, String capturedAt, String expectedHash, Integer byteSize) {
            this(owner, captureId, evidenceId, capturedAt, expectedHash, byteSize, null);
        }
        Instant expiry() { return expires(window == null ? capturedAt : window.end()); }
        static Instant expires(String capturedAt) { return Instant.parse(capturedAt).plus(Duration.ofDays(7)); }
    }
    private record Candidate(Map<String, Object> source, Map<String, Object> photo) {
        String text(String key) { return (String) photo.get(key); }
        long bucket(Instant periodStart) {
            return Math.floorDiv(Duration.between(periodStart, Instant.parse(text("capturedAt"))).toMillis(), StudyIntervalWire.INTERVAL_MS);
        }
    }
    private static final Comparator<Candidate> ORDER = Comparator
            .comparing((Candidate c) -> c.text("capturedAt"))
            .thenComparing(c -> c.text("evidenceId")).thenComparing(c -> c.text("captureId"))
            .thenComparing(c -> c.text("episodeKey")).thenComparing(c -> c.text("reason"));

    private final SessionBoundTransactions sessions;
    private final SessionBoundedReportReadService reports;
    private final JdbcTemplate jdbc;
    private final SupervisionRepository supervision;
    private final Clock clock;

    LocalPhotoRelayTargets(SessionBoundTransactions sessions, SessionBoundedReportReadService reports, JdbcTemplate jdbc,
                           SupervisionRepository supervision, Clock clock) {
        this.sessions = sessions;
        this.reports = reports;
        this.jdbc = jdbc;
        this.supervision = supervision;
        this.clock = clock;
    }

    void requireAdmin(AccountPrincipal actor, HttpSession session, String facility, String student) {
        sessions.executeConcurrent(actor, session, "evidence.read", facility, student, ctx -> {
            if (!(ctx.authorization().scope() instanceof AccessDecision.FacilityScope scope)
                    || !facility.equals(scope.facilityId())) throw new AccessDeniedException("forbidden");
            return true;
        });
    }

    Photo resolve(AccountPrincipal actor, HttpSession session, Request request) {
        requireAdmin(actor, session, request.facilityId(), request.studentId());
        return switch (request.kind()) {
            case "report" -> report(actor, session, request);
            case "alert" -> alert(request);
            case "timeline" -> timeline(actor, session, request);
            case "live" -> live(request);
            default -> throw new LocalPhotoRelay.Failure(400, "invalid_request");
        };
    }

    private Photo report(AccountPrincipal actor, HttpSession session, Request request) {
        var result = reports.detail(actor, session, request.facilityId(), request.serviceDate(), request.studentId(),
                request.reportId(), request.revision());
        if ("forbidden".equals(result.get("status"))) throw new AccessDeniedException("forbidden");
        if ("retryable_error".equals(result.get("status"))) throw new LocalPhotoRelay.Failure(503, "dependency_failure");
        if (!"available".equals(result.get("status"))) return null;
        var document = object(result.get("document"));
        if (!"interval-v1".equals(document.get("sourceKind"))) return null;
        var period = object(object(result.get("header")).get("period"));
        var selected = select(records(object(document.get("sourceManifest")).get("selected")),
                Instant.parse((String) period.get("start")));
        for (var candidate : selected) {
            if (!request.evidenceId().equals(candidate.text("evidenceId"))) continue;
            var source = candidate.source();
            var devices = jdbc.queryForList("""
                    SELECT device_id FROM rhv_study_interval
                    WHERE row_id=? AND facility_id=? AND student_id=? AND interval_id=? AND interval_revision=?
                      AND batch_id=? AND content_hash=? AND service_date=?
                    """, String.class, source.get("rowId"), request.facilityId(), request.studentId(), source.get("intervalId"),
                    source.get("revision"), source.get("batchId"), source.get("contentHash"), request.serviceDate());
            if (devices.size() != 1 || !id(devices.getFirst())) return null;
            return new Photo(new Owner(request.facilityId(), request.studentId(), devices.getFirst()),
                    candidate.text("captureId"), candidate.text("evidenceId"), candidate.text("capturedAt"),
                    candidate.text("contentHash"), Math.toIntExact(countValue(candidate.photo().get("byteSize"))));
        }
        return null;
    }

    private Photo timeline(AccountPrincipal actor, HttpSession session, Request request) {
        var result = reports.photoSegment(actor, session, request.facilityId(), request.serviceDate(), request.studentId(),
                request.reportId(), request.revision(), request.segment(), ms(request.at()));
        if ("forbidden".equals(result.get("status"))) throw new AccessDeniedException("forbidden");
        if ("retryable_error".equals(result.get("status"))) throw new LocalPhotoRelay.Failure(503, "dependency_failure");
        if (!"available".equals(result.get("status"))) return null;
        return new Photo(new Owner(request.facilityId(), request.studentId(), (String) result.get("deviceId")),
                null, null, null, null, null, new Window((String) result.get("sessionId"),
                        (String) result.get("start"), (String) result.get("end"), request.at()));
    }

    private SupervisionRepository.StudySession activeSession(Request request) {
        return supervision.studySession(request.facilityId(), request.studentId())
                .filter(session -> "active".equals(session.state()) && id(session.sessionId())
                        && id(session.deviceId()) && !"null".equals(session.deviceId()))
                .orElse(null);
    }

    private Photo live(Request request) {
        var session = activeSession(request);
        if (session == null) return null;
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant start = now.minusSeconds(60);
        if (session.changedAt() != null && session.changedAt().isAfter(start)) {
            start = session.changedAt();
        }
        if (request.at() != null) {
            Instant after = Instant.parse(request.at()).plusMillis(1);
            if (after.isAfter(start)) start = after;
        }
        if (start.isAfter(now)) return null;
        return new Photo(new Owner(request.facilityId(), request.studentId(), session.deviceId()), null, null, null, null, null,
                new Window(session.sessionId(), ServiceTime.format(start), ServiceTime.format(now.plusMillis(1)), ServiceTime.format(now)));
    }

    // Same deterministic rules as the report's three displayed references.
    private static List<Candidate> select(List<Map<String, Object>> sources, Instant periodStart) {
        var candidates = new ArrayList<Candidate>();
        for (var source : sources) {
            if (!"interval-v1".equals(source.get("sourceKind")) || !(source.get("candidates") instanceof List<?> list)
                    || list.size() > StudyIntervalWire.MAX_CANDIDATES) continue;
            for (var photo : records(list)) {
                if (id(photo.get("evidenceId")) && id(photo.get("captureId")) && hash(photo.get("contentHash"))
                        && instant(photo.get("capturedAt")) && photo.get("episodeKey") instanceof String episode
                        && !episode.isEmpty() && episode.length() <= 1_024
                        && member(photo.get("reason"), StudyIntervalWire.REASONS) && "image/jpeg".equals(photo.get("mimeType"))
                        && count(photo.get("byteSize"), 1) && countValue(photo.get("byteSize")) <= LocalPhotoRelay.MAX_IMAGE_BYTES) {
                    candidates.add(new Candidate(source, photo));
                }
            }
        }
        candidates.sort(ORDER);
        var selected = new ArrayList<Candidate>();
        var evidence = new HashSet<String>();
        var captures = new HashSet<String>();
        var episodes = new HashSet<String>();
        var reasons = new HashSet<String>();
        var buckets = new HashSet<Long>();
        while (selected.size() < StudyIntervalWire.MAX_CANDIDATES) {
            Candidate best = null;
            int score = -1;
            for (var photo : candidates) {
                if (evidence.contains(photo.text("evidenceId")) || captures.contains(photo.text("captureId"))
                        || episodes.contains(photo.text("episodeKey"))) continue;
                int nextScore = (reasons.contains(photo.text("reason")) ? 0 : 2)
                        + (buckets.contains(photo.bucket(periodStart)) ? 0 : 1);
                if (nextScore > score) { best = photo; score = nextScore; }
            }
            if (best == null) break;
            selected.add(best);
            evidence.add(best.text("evidenceId"));
            captures.add(best.text("captureId"));
            episodes.add(best.text("episodeKey"));
            reasons.add(best.text("reason"));
            buckets.add(best.bucket(periodStart));
        }
        return selected;
    }

    boolean stillSelected(Request request, Photo photo) {
        // Alert sources may be removed while the device is reading. Report revisions are immutable,
        // their source retention is longer than this relay's photo window.
        if ("live".equals(request.kind())) {
            var session = activeSession(request);
            return session != null && session.sessionId().equals(photo.window().sessionId())
                    && session.deviceId().equals(photo.owner().deviceId())
                    && (session.changedAt() == null || !session.changedAt().isAfter(Instant.parse(photo.window().start())));
        }
        return !"alert".equals(request.kind()) || Objects.equals(alert(request), photo);
    }

    private Photo alert(Request request) {
        var refs = jdbc.query("""
                SELECT s.captured_at, JSON_UNQUOTE(JSON_EXTRACT(st.record_json,'$.session.deviceId')) AS device_id
                FROM rhv_supervision_alert a
                JOIN JSON_TABLE(a.evidence_json, '$[*]' COLUMNS(
                    report_id VARCHAR(128) PATH '$.reportId',
                    capture_id VARCHAR(128) PATH '$.evidenceRef'
                )) e
                JOIN rhv_supervision_status_sample s
                    ON s.facility_id=a.facility_id AND s.student_id=a.student_id AND s.session_id=a.session_id
                    AND s.report_id COLLATE ascii_bin=CONVERT(e.report_id USING ascii) COLLATE ascii_bin
                    AND s.evidence_ref COLLATE ascii_bin=CONVERT(e.capture_id USING ascii) COLLATE ascii_bin
                JOIN rhv_study_session st
                    ON st.session_id=a.session_id AND st.facility_id=a.facility_id AND st.student_id=a.student_id
                WHERE a.alert_id=? AND a.facility_id=? AND a.student_id=? AND a.notified=TRUE
                    AND s.evidence_ref=? AND s.outcome='applied'
                """, (rs, row) -> {
                    Instant capturedAt = rs.getTimestamp("captured_at", Calendar.getInstance(TimeZone.getTimeZone("UTC"))).toInstant();
                    return new Photo(new Owner(request.facilityId(), request.studentId(), rs.getString("device_id")),
                            request.evidenceId(), null, ServiceTime.format(capturedAt), null, null);
                }, request.alertId(), request.facilityId(), request.studentId(), request.evidenceId());
        if (refs.isEmpty() || refs.stream().anyMatch(ref -> !refs.getFirst().equals(ref))) return null;
        var ref = refs.getFirst();
        return id(ref.owner().deviceId()) && !"null".equals(ref.owner().deviceId()) ? ref : null;
    }
}
