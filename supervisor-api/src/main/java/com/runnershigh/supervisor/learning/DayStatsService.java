package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.learning.LearningEnums.SessionType;
import com.runnershigh.supervisor.metrics.FocusMetrics;
import com.runnershigh.supervisor.metrics.FocusMetrics.Cell;
import com.runnershigh.supervisor.metrics.FocusMetrics.Frame;
import com.runnershigh.supervisor.metrics.FocusMetrics.FrameState;
import com.runnershigh.supervisor.metrics.StudyMetrics;
import com.runnershigh.supervisor.metrics.StudyMetrics.Counts;
import com.runnershigh.supervisor.monitoring.BehaviorEpisodeEntity;
import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.MonitoringEngine;
import com.runnershigh.supervisor.vision.VisionFrame;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 학생 하루 집계(SPEC-005 WI-07·08, 데이터·알고리즘 설계 §3·§5). 학습 세션·휴식으로 공부·순공시간을, 연결된 카메라 세션의
 * 판정 반영 프레임으로 AI 추정 지표를 시간(서울)별로 만든다.
 * <p>
 * 지난 날짜는 학습일이 끝나고 1시간 지난 뒤 계산한 프레임 집계를 {@code nav_focus_hourly}·{@code nav_focus_days} 에 저장해
 * 다시 쓴다(그 전에 계산한 캐시는 다시 계산). 공부·순공·과목·세션 종류는 세션 테이블에서 매번 계산한다.
 */
@Service
@Transactional
public class DayStatsService {

    static final Duration STABLE_AFTER = Duration.ofHours(1);
    static final Duration CELL = Duration.ofMinutes(5);

    private final StudySessionRepository sessions;
    private final StudyBreakRepository breaks;
    private final LearningFrameRepository frames;
    private final MonitoringEngine engine;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private Duration expectedInterval = Duration.ofSeconds(20);

    public DayStatsService(StudySessionRepository sessions, StudyBreakRepository breaks, LearningFrameRepository frames,
                           MonitoringEngine engine, JdbcTemplate jdbc, Clock clock) {
        this.sessions = sessions;
        this.breaks = breaks;
        this.frames = frames;
        this.engine = engine;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Value("${monitoring.metrics.expected-frame-interval:PT20S}")
    void setExpectedInterval(Duration expectedInterval) {
        this.expectedInterval = expectedInterval;
    }

    public Duration expectedInterval() {
        return expectedInterval;
    }

    // ------------------------------------------------------------------ 결과 타입

    /** 한 시간(서울) 집계. stateSeconds·cells 는 자세히 계산한 날만 있다 */
    public record HourStats(int hour, Counts counts, long focusedSeconds, long observedSeconds, long studySeconds,
                            long netSeconds, long cameraNetSeconds, Map<FrameState, Long> stateSeconds, List<Cell> cells) {
    }

    public record SubjectStats(Long subjectId, long studySeconds, long netSeconds, long cameraNetSeconds, Counts counts) {
    }

    public record DayStats(LocalDate date, List<HourStats> hours, long longestStreakSeconds, int absenceCount,
                           long breakSeconds, List<SubjectStats> subjects, Map<SessionType, Long> studyByType,
                           List<Long> sessionLongestStreaks, boolean detailed) {

        public long studySeconds() {
            return hours.stream().mapToLong(HourStats::studySeconds).sum();
        }

        public long netSeconds() {
            return hours.stream().mapToLong(HourStats::netSeconds).sum();
        }

        public long cameraNetSeconds() {
            return hours.stream().mapToLong(HourStats::cameraNetSeconds).sum();
        }

        public Counts counts() {
            Counts c = Counts.EMPTY;
            for (HourStats h : hours) {
                c = c.plus(h.counts());
            }
            return c;
        }

        public long focusedSeconds() {
            return hours.stream().mapToLong(HourStats::focusedSeconds).sum();
        }

        public long observedSeconds() {
            return hours.stream().mapToLong(HourStats::observedSeconds).sum();
        }

        public Map<FrameState, Long> stateSeconds() {
            Map<FrameState, Long> out = new EnumMap<>(FrameState.class);
            for (FrameState s : FrameState.values()) {
                out.put(s, 0L);
            }
            for (HourStats h : hours) {
                if (h.stateSeconds() != null) {
                    h.stateSeconds().forEach((k, v) -> out.merge(k, v, Long::sum));
                }
            }
            return out;
        }

        public boolean hasStudy() {
            return studySeconds() > 0 || counts().total() > 0;
        }
    }

    // ------------------------------------------------------------------ 조회

    /** 자세한 하루(시간별 상태 시간·5분 칸 포함). 항상 원천에서 계산한다 */
    public DayStats detailed(long studentId, LocalDate date) {
        DayStats d = compute(studentId, date, true);
        maybeStore(studentId, d);
        return d;
    }

    /** 요약 하루(주간·월간·경향). 확정된 지난 날짜는 캐시를 쓴다 */
    public DayStats summary(long studentId, LocalDate date) {
        Instant[] r = StudyMetrics.dayRange(date);
        Instant now = clock.instant();
        if (now.isBefore(r[1].plus(STABLE_AFTER))) {
            return compute(studentId, date, false);
        }
        DayStats sessionsOnly = compute(studentId, date, false, false);
        Map<String, Object> day = cachedDay(studentId, date, r[1].plus(STABLE_AFTER));
        if (day == null) {
            DayStats full = compute(studentId, date, false);
            maybeStore(studentId, full);
            return full;
        }
        Map<Integer, long[]> hourly = new HashMap<>();
        jdbc.query("""
                select hour, focused_frames, lying_frames, phone_frames, absence_frames, undetermined_frames,
                       focused_seconds, observed_seconds from nav_focus_hourly where student_id = ? and study_date = ?
                """, rs -> {
            hourly.put(rs.getInt(1), new long[] {rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6),
                    rs.getLong(7), rs.getLong(8)});
        }, studentId, date);
        List<HourStats> hours = new ArrayList<>();
        for (HourStats h : sessionsOnly.hours()) {
            long[] c = hourly.getOrDefault(h.hour(), new long[7]);
            hours.add(new HourStats(h.hour(), new Counts(c[0], c[1], c[2], c[3], c[4]), c[5], c[6], h.studySeconds(),
                    h.netSeconds(), h.cameraNetSeconds(), null, null));
        }
        return new DayStats(date, hours, ((Number) day.get("longest_streak_seconds")).longValue(),
                ((Number) day.get("absence_count")).intValue(), sessionsOnly.breakSeconds(), sessionsOnly.subjects(),
                sessionsOnly.studyByType(), sessionsOnly.sessionLongestStreaks(), false);
    }

    /** 과목별 AI 지표까지 필요한 요약(월간). 캐시가 과목 단위를 갖지 않으므로 원천에서 계산하고 캐시는 갱신한다 */
    public DayStats withSubjects(long studentId, LocalDate date) {
        DayStats d = compute(studentId, date, false);
        maybeStore(studentId, d);
        return d;
    }

    public List<DayStats> summaries(long studentId, LocalDate from, LocalDate toInclusive) {
        List<DayStats> out = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(toInclusive); d = d.plusDays(1)) {
            out.add(summary(studentId, d));
        }
        return out;
    }

    // ------------------------------------------------------------------ 계산

    DayStats compute(long studentId, LocalDate date, boolean detailed) {
        return compute(studentId, date, detailed, true);
    }

    private record Span(Instant from, Instant to) {
        boolean contains(Instant t) {
            return !t.isBefore(from) && t.isBefore(to);
        }
    }

    DayStats compute(long studentId, LocalDate date, boolean detailed, boolean withFrames) {
        Instant[] r = StudyMetrics.dayRange(date);
        Instant now = clock.instant();
        Instant end = now.isBefore(r[1]) ? now : r[1];
        long[] study = new long[24];
        long[] net = new long[24];
        long[] camNet = new long[24];
        long breakTotal = 0;
        Map<Long, long[]> subj = new LinkedHashMap<>(); // subjectId(null=-1) → study, net, camNet
        Map<SessionType, Long> byType = new EnumMap<>(SessionType.class);
        List<StudySession> ss = end.isAfter(r[0]) ? sessions.findOverlapping(studentId, r[0], end) : List.of();
        Map<Long, List<Span>> breakSpans = new HashMap<>();
        if (!ss.isEmpty()) {
            for (StudyBreak b : breaks.findBySessionIdInOrderByStartedAtAsc(ss.stream().map(StudySession::getId).toList())) {
                breakSpans.computeIfAbsent(b.getSessionId(), k -> new ArrayList<>())
                        .add(new Span(b.getStartedAt(), b.getEndedAt() == null ? now : b.getEndedAt()));
            }
        }
        Map<String, StudySession> byCamera = new HashMap<>();
        Map<Long, Span> spans = new HashMap<>();
        for (StudySession s : ss) {
            Instant sEnd = s.getEndedAt() == null ? now : s.getEndedAt();
            Span span = new Span(s.getStartedAt().isBefore(r[0]) ? r[0] : s.getStartedAt(), sEnd.isAfter(end) ? end : sEnd);
            if (!span.to().isAfter(span.from())) {
                continue;
            }
            spans.put(s.getId(), span);
            if (s.getMonitoringSessionId() != null) {
                byCamera.put(s.getMonitoringSessionId(), s);
            }
            long[] acc = subj.computeIfAbsent(s.getSubjectId() == null ? -1L : s.getSubjectId(), k -> new long[3]);
            for (int h = 0; h < 24; h++) {
                Instant hs = r[0].plus(Duration.ofHours(h));
                Instant he = hs.plus(Duration.ofHours(1));
                long st = StudyMetrics.overlapSeconds(span.from(), span.to(), hs, he);
                if (st == 0) {
                    continue;
                }
                long b = 0;
                for (Span bs : breakSpans.getOrDefault(s.getId(), List.of())) {
                    Instant a = bs.from().isBefore(span.from()) ? span.from() : bs.from();
                    Instant z = bs.to().isAfter(span.to()) ? span.to() : bs.to();
                    b += StudyMetrics.overlapSeconds(a, z, hs, he);
                }
                b = Math.min(b, st);
                study[h] += st;
                net[h] += st - b;
                breakTotal += b;
                acc[0] += st;
                acc[1] += st - b;
                if (s.getMonitoringSessionId() != null) {
                    camNet[h] += st - b;
                    acc[2] += st - b;
                }
                byType.merge(s.getSessionType(), st, Long::sum);
            }
        }

        Map<Long, List<Frame>> perSession = new LinkedHashMap<>();
        int absences = 0;
        Duration maxGap = engine.config().maxFrameGap();
        if (withFrames && !byCamera.isEmpty()) {
            for (VisionFrame f : frames.findAppliedIn(studentId, byCamera.keySet(), r[0].minus(maxGap), end)) {
                StudySession s = byCamera.get(f.getSessionId());
                Instant at = f.getCapturedAt();
                Span span = s == null ? null : spans.get(s.getId());
                Instant sStart = s == null ? null : s.getStartedAt();
                Instant sEnd = s == null ? null : (s.getEndedAt() == null ? now : s.getEndedAt());
                if (span == null || at.isBefore(sStart) || !at.isBefore(sEnd)) {
                    continue;
                }
                if (breakSpans.getOrDefault(s.getId(), List.of()).stream().anyMatch(b -> b.contains(at))) {
                    continue;
                }
                perSession.computeIfAbsent(s.getId(), k -> new ArrayList<>()).add(new Frame(at, StudentFrameService.stateOf(f)));
            }
            Duration threshold = engine.config().threshold(Behavior.ABSENCE).suspectAfter();
            if (threshold == null) {
                threshold = Duration.ofSeconds(120);
            }
            List<Duration> ds = new ArrayList<>();
            for (BehaviorEpisodeEntity e : frames.findAbsencesIn(studentId, byCamera.keySet(), r[0], end)) {
                ds.add(Duration.between(e.getStartedAt(), e.getLastSeenAt()));
            }
            absences = FocusMetrics.absenceCount(ds, threshold);
        }

        List<Frame> inDay = new ArrayList<>();
        List<List<Frame>> sessionLists = new ArrayList<>();
        List<Long> sessionStreaks = new ArrayList<>();
        Map<Long, Counts> subjCounts = new HashMap<>();
        for (Map.Entry<Long, List<Frame>> e : perSession.entrySet()) {
            sessionLists.add(e.getValue());
            List<Frame> mine = e.getValue().stream().filter(f -> !f.at().isBefore(r[0])).toList();
            inDay.addAll(mine);
            sessionStreaks.add(FocusMetrics.longestStreakSeconds(mine, maxGap));
            StudySession s = ss.stream().filter(x -> x.getId().equals(e.getKey())).findFirst().orElseThrow();
            subjCounts.merge(s.getSubjectId() == null ? -1L : s.getSubjectId(), StudyMetrics.count(mine), Counts::plus);
        }
        inDay.sort((a, b) -> a.at().compareTo(b.at()));

        List<HourStats> hours = new ArrayList<>();
        int fi = 0;
        for (int h = 0; h < 24; h++) {
            Instant hs = r[0].plus(Duration.ofHours(h));
            Instant he = hs.plus(Duration.ofHours(1));
            List<Frame> inHour = new ArrayList<>();
            while (fi < inDay.size() && inDay.get(fi).at().isBefore(he)) {
                inHour.add(inDay.get(fi++));
            }
            Map<FrameState, Long> sec = StudyMetrics.totalStateSeconds(sessionLists, hs, he, maxGap);
            long observed = sec.values().stream().mapToLong(Long::longValue).sum();
            hours.add(new HourStats(h, StudyMetrics.count(inHour), sec.get(FrameState.FOCUSED), observed, study[h], net[h],
                    camNet[h], detailed ? sec : null, detailed ? StudyMetrics.groupedCells(inHour, hs, CELL, 12) : null));
        }
        List<SubjectStats> subjects = new ArrayList<>();
        subj.forEach((k, v) -> subjects.add(new SubjectStats(k == -1L ? null : k, v[0], v[1], v[2],
                subjCounts.getOrDefault(k, Counts.EMPTY))));
        return new DayStats(date, hours, StudyMetrics.longestStreakSeconds(sessionLists.stream()
                .map(l -> l.stream().filter(f -> !f.at().isBefore(r[0])).toList()).toList(), maxGap),
                absences, breakTotal, subjects, byType, sessionStreaks, detailed);
    }

    // ------------------------------------------------------------------ 캐시

    private Map<String, Object> cachedDay(long studentId, LocalDate date, Instant stableAt) {
        List<Map<String, Object>> rows = jdbc.query(
                "select longest_streak_seconds, absence_count, computed_at from nav_focus_days where student_id = ? and study_date = ?",
                (rs, i) -> {
                    Map<String, Object> m = new HashMap<>();
                    m.put("longest_streak_seconds", rs.getLong(1));
                    m.put("absence_count", rs.getInt(2));
                    m.put("computed_at", UtcTime.read(rs, 3));
                    return m;
                }, studentId, date);
        if (rows.isEmpty()) {
            return null;
        }
        Instant computed = (Instant) rows.get(0).get("computed_at");
        return computed != null && !computed.isBefore(stableAt) ? rows.get(0) : null;
    }

    private void maybeStore(long studentId, DayStats d) {
        Instant now = clock.instant();
        Instant[] r = StudyMetrics.dayRange(d.date());
        if (now.isBefore(r[1].plus(STABLE_AFTER))) {
            return;
        }
        java.time.LocalDateTime ts = UtcTime.of(now);
        for (HourStats h : d.hours()) {
            Counts c = h.counts();
            jdbc.update("""
                    insert into nav_focus_hourly (student_id, study_date, hour, focused_frames, lying_frames, phone_frames,
                      absence_frames, undetermined_frames, focused_seconds, observed_seconds, study_seconds, net_seconds,
                      camera_net_seconds, computed_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    on duplicate key update focused_frames = values(focused_frames), lying_frames = values(lying_frames),
                      phone_frames = values(phone_frames), absence_frames = values(absence_frames),
                      undetermined_frames = values(undetermined_frames), focused_seconds = values(focused_seconds),
                      observed_seconds = values(observed_seconds), study_seconds = values(study_seconds),
                      net_seconds = values(net_seconds), camera_net_seconds = values(camera_net_seconds),
                      computed_at = values(computed_at)
                    """, studentId, d.date(), h.hour(), c.focused(), c.lyingDown(), c.phoneUsage(), c.absence(),
                    c.undetermined(), h.focusedSeconds(), h.observedSeconds(), h.studySeconds(), h.netSeconds(),
                    h.cameraNetSeconds(), ts);
        }
        jdbc.update("""
                insert into nav_focus_days (student_id, study_date, longest_streak_seconds, absence_count, computed_at)
                values (?,?,?,?,?) on duplicate key update longest_streak_seconds = values(longest_streak_seconds),
                  absence_count = values(absence_count), computed_at = values(computed_at)
                """, studentId, d.date(), d.longestStreakSeconds(), d.absenceCount(), ts);
    }
}
