package com.runnershigh.supervisor.classroom;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.classroom.ClassroomViews.ClassroomOverviewResponse;
import com.runnershigh.supervisor.classroom.ClassroomViews.ClassroomSummary;
import com.runnershigh.supervisor.classroom.ClassroomViews.OverviewSummary;
import com.runnershigh.supervisor.classroom.ClassroomViews.StudentReportResponse;
import com.runnershigh.supervisor.classroom.ClassroomViews.StudentRow;
import com.runnershigh.supervisor.classroom.ClassroomViews.TimelineCell;
import com.runnershigh.supervisor.classroom.ClassroomViews.TrendPoint;
import com.runnershigh.supervisor.metrics.FocusMetrics;
import com.runnershigh.supervisor.metrics.FocusMetrics.Frame;
import com.runnershigh.supervisor.metrics.FocusMetrics.FrameState;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.monitoring.BehaviorEpisodeEntity;
import com.runnershigh.supervisor.monitoring.BehaviorEpisodeRepository;
import com.runnershigh.supervisor.monitoring.NonFocusEvent;
import com.runnershigh.supervisor.monitoring.NonFocusEventRepository;
import com.runnershigh.supervisor.monitoring.StudentMonitoringState;
import com.runnershigh.supervisor.monitoring.StudentMonitoringStateRepository;
import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.MonitoringEngine;
import com.runnershigh.supervisor.monitoring.engine.MonitoringStatus;
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import com.runnershigh.supervisor.vision.InvalidFrameDataException;
import com.runnershigh.supervisor.vision.MonitoringSession;
import com.runnershigh.supervisor.vision.MonitoringSessionRepository;
import com.runnershigh.supervisor.vision.SessionState;
import com.runnershigh.supervisor.vision.VisionFrame;
import com.runnershigh.supervisor.vision.VisionFrameRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 반 단위 화면 집계(SPEC-004). 저장된 프레임·판정 상태·행동 구간을 읽기만 하고 판정 규칙은 바꾸지 않는다.
 * 모든 조회는 감독관 토큰의 기관으로 제한한다(다른 기관의 반·학생은 404).
 */
@Service
@Transactional(readOnly = true)
public class ClassroomStatsService {

    /** 오늘·시간대 경계(학원 현지 시각) */
    static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    static final Duration RECENT = Duration.ofMinutes(10);

    private final ClassroomRepository classrooms;
    private final ClassroomStudentRepository members;
    private final StudentRepository students;
    private final StudentMonitoringStateRepository states;
    private final MonitoringSessionRepository sessions;
    private final VisionFrameRepository frames;
    private final BehaviorEpisodeRepository episodes;
    private final NonFocusEventRepository events;
    private final MonitoringEngine engine;
    private final Clock clock;
    private Duration expectedInterval = Duration.ofSeconds(20);

    public ClassroomStatsService(ClassroomRepository classrooms, ClassroomStudentRepository members,
                                 StudentRepository students, StudentMonitoringStateRepository states,
                                 MonitoringSessionRepository sessions, VisionFrameRepository frames,
                                 BehaviorEpisodeRepository episodes, NonFocusEventRepository events,
                                 MonitoringEngine engine, Clock clock) {
        this.classrooms = classrooms;
        this.members = members;
        this.students = students;
        this.states = states;
        this.sessions = sessions;
        this.frames = frames;
        this.episodes = episodes;
        this.events = events;
        this.engine = engine;
        this.clock = clock;
    }

    /** 몰입률 "데이터 부족" 판단에 쓰는 예상 캡처 간격(학생 기기 기본 20초) */
    @Value("${monitoring.metrics.expected-frame-interval:PT20S}")
    void setExpectedInterval(Duration expectedInterval) {
        this.expectedInterval = expectedInterval;
    }

    public List<ClassroomSummary> classrooms(AuthPrincipal p) {
        Instant now = clock.instant();
        List<Classroom> list = classrooms.findByInstitutionIdOrderByDisplayOrderAscIdAsc(p.institutionId());
        Map<Long, List<Long>> idsByClass = studentIdsByClass(list);
        List<Long> all = idsByClass.values().stream().flatMap(List::stream).toList();
        Map<Long, List<Frame>> recent = framesByStudent(all, now.minus(RECENT));
        Map<Long, Boolean> active = activeByStudent(all);
        return list.stream().map(c -> summary(c, idsByClass.getOrDefault(c.getId(), List.of()), recent, active, now)).toList();
    }

    public ClassroomOverviewResponse overview(AuthPrincipal p, long classroomId) {
        Instant now = clock.instant();
        Classroom classroom = classrooms.findByIdAndInstitutionId(classroomId, p.institutionId())
                .orElseThrow(() -> ApiException.notFound("반"));
        List<Classroom> all = classrooms.findByInstitutionIdOrderByDisplayOrderAscIdAsc(p.institutionId());
        Map<Long, List<Long>> idsByClass = studentIdsByClass(all);
        List<Long> ids = idsByClass.getOrDefault(classroomId, List.of());
        List<Long> allIds = idsByClass.values().stream().flatMap(List::stream).toList();

        Instant dayStart = LocalDate.ofInstant(now, ZONE).atStartOfDay(ZONE).toInstant();
        Instant from = dayStart.isBefore(now.minus(RECENT)) ? dayStart : now.minus(RECENT);
        Map<Long, List<Frame>> today = framesByStudent(ids, from);
        Map<Long, List<Frame>> recentAll = framesByStudent(allIds, now.minus(RECENT));
        Map<Long, Boolean> activeAll = activeByStudent(allIds);

        Map<Long, Student> studentById = students.findAllById(ids).stream()
                .collect(Collectors.toMap(Student::getId, Function.identity()));
        Map<Long, StudentMonitoringState> stateById = states.findAllById(ids).stream()
                .collect(Collectors.toMap(StudentMonitoringState::getStudentId, Function.identity()));
        Map<String, MonitoringSession> sessionById = sessions.findAllById(
                        stateById.values().stream().map(StudentMonitoringState::getSessionId).toList()).stream()
                .collect(Collectors.toMap(MonitoringSession::getSessionId, Function.identity()));
        Map<Long, Integer> absenceToday = absenceCounts(ids, dayStart);
        Map<Long, Long> openAlert = new HashMap<>();
        for (NonFocusEvent e : events.findByInstitutionIdAndNotifiedTrueAndAcknowledgedAtIsNull(p.institutionId())) {
            openAlert.merge(e.getStudentId(), e.getId(), Math::max);
        }

        Duration maxGap = engine.config().maxFrameGap();
        List<StudentRow> rows = new ArrayList<>();
        for (Long id : ids) {
            Student s = studentById.get(id);
            if (s == null) {
                continue; // 공동 DB 에서 학생이 빠진 경우
            }
            List<Frame> fs = today.getOrDefault(id, List.of());
            StudentMonitoringState st = stateById.get(id);
            MonitoringSession session = st == null ? null : sessionById.get(st.getSessionId());
            String sessionState = session == null ? "NONE" : session.getState().name();
            boolean active = session != null && session.getState() == SessionState.ACTIVE;
            MonitoringStatus status = st == null ? null : st.getStatus();
            boolean attention = active && status != null && status != MonitoringStatus.FOCUSED;
            rows.add(new StudentRow(id, s.getName(), s.getSeatLabel(), sessionState, label(active, status, fs),
                    attention, active ? status : null, active && st != null ? st.getReason() : null,
                    FocusMetrics.focusRate(fs, now.minus(RECENT), now, expectedInterval),
                    fs.isEmpty() ? null : fs.get(fs.size() - 1).at(),
                    active ? FocusMetrics.currentStreakSeconds(fs, now, maxGap) : 0,
                    FocusMetrics.studySeconds(fs.stream().filter(f -> !f.at().isBefore(dayStart)).toList(), maxGap),
                    absenceToday.getOrDefault(id, 0), openAlert.get(id)));
        }
        rows.sort(Comparator.comparing((StudentRow r) -> !r.attention())
                .thenComparing(r -> -severity(r.status()))
                .thenComparing(r -> "INACTIVE".equals(r.label()))
                .thenComparing(r -> r.name() == null ? "" : r.name()));

        List<StudentRow> activeRows = rows.stream().filter(r -> "ACTIVE".equals(r.sessionState())).toList();
        Double classRate = FocusMetrics.average(activeRows.stream().map(StudentRow::focusRate10m).toList());
        List<Long> streaks = activeRows.stream().filter(r -> r.lastFrameAt() != null).map(StudentRow::currentStreakSeconds).toList();
        Long avgStreak = streaks.isEmpty() ? null : Math.round(streaks.stream().mapToLong(Long::longValue).average().orElse(0));
        OverviewSummary summary = new OverviewSummary(activeRows.size(), rows.size(), classRate,
                (int) rows.stream().filter(StudentRow::attention).count(), avgStreak);

        List<Frame> pooled = today.values().stream().flatMap(List::stream).filter(f -> !f.at().isBefore(dayStart)).toList();
        List<TrendPoint> trend = FocusMetrics.buckets(pooled, dayStart, 8, 22, 2, expectedInterval).stream()
                .map(b -> new TrendPoint(b.hour(), b.focusRate())).toList();

        List<ClassroomSummary> comparison = all.stream()
                .map(c -> summary(c, idsByClass.getOrDefault(c.getId(), List.of()), recentAll, activeAll, now)).toList();
        ClassroomSummary self = comparison.stream().filter(c -> c.classroomId() == classroomId).findFirst().orElseThrow();
        return new ClassroomOverviewResponse(now, self, summary, comparison, rows, trend);
    }

    public StudentReportResponse report(AuthPrincipal p, long studentId, int minutes) {
        Instant now = clock.instant();
        int m = Math.max(10, Math.min(minutes, 180));
        Student s = students.findByIdAndInstitutionId(studentId, p.institutionId())
                .orElseThrow(() -> ApiException.notFound("학생"));
        Instant from = now.minus(Duration.ofMinutes(m));
        List<Frame> fs = framesByStudent(List.of(studentId), from).getOrDefault(studentId, List.of());
        Duration maxGap = engine.config().maxFrameGap();
        List<TimelineCell> timeline = FocusMetrics.timeline(fs, now, m).stream()
                .map(c -> new TimelineCell(c.start(), c.state() == null ? null : c.state().name())).toList();
        return new StudentReportResponse(now, studentId, s.getName(), m,
                FocusMetrics.focusRate(fs, from, now, expectedInterval),
                FocusMetrics.focusedSeconds(fs, maxGap), FocusMetrics.longestStreakSeconds(fs, maxGap),
                absenceCounts(List.of(studentId), from).getOrDefault(studentId, 0), timeline);
    }

    // ------------------------------------------------------------------

    /** 상태 라벨: 학습 중이 아니면 INACTIVE, 판정이 카메라·연결 문제면 CHECK_NEEDED, 그 외에는 가장 최근 프레임 상태 */
    static String label(boolean active, MonitoringStatus status, List<Frame> frames) {
        if (!active) {
            return "INACTIVE";
        }
        if (status == MonitoringStatus.CHECK_REQUIRED) {
            return "CHECK_NEEDED";
        }
        if (frames.isEmpty()) {
            return null; // 측정 전
        }
        FrameState last = frames.get(frames.size() - 1).state();
        return last == FrameState.UNDETERMINED ? "CHECK_NEEDED" : last.name();
    }

    private static int severity(MonitoringStatus status) {
        if (status == null) {
            return 0;
        }
        return switch (status) {
            case NON_FOCUSED -> 3;
            case CHECK_REQUIRED -> 2;
            case SUSPECTED -> 1;
            case FOCUSED -> 0;
        };
    }

    private ClassroomSummary summary(Classroom c, List<Long> ids, Map<Long, List<Frame>> recent,
                                     Map<Long, Boolean> active, Instant now) {
        List<Long> activeIds = ids.stream().filter(id -> active.getOrDefault(id, false)).toList();
        Double rate = FocusMetrics.average(activeIds.stream()
                .map(id -> FocusMetrics.focusRate(recent.getOrDefault(id, List.of()), now.minus(RECENT), now, expectedInterval))
                .toList());
        return new ClassroomSummary(c.getId(), c.getName(), ids.size(), activeIds.size(), rate);
    }

    private Map<Long, List<Long>> studentIdsByClass(List<Classroom> list) {
        if (list.isEmpty()) {
            return Map.of();
        }
        return members.findByClassroomIdIn(list.stream().map(Classroom::getId).toList()).stream()
                .sorted(Comparator.comparing(ClassroomStudent::getStudentId))
                .collect(Collectors.groupingBy(ClassroomStudent::getClassroomId,
                        Collectors.mapping(ClassroomStudent::getStudentId, Collectors.toList())));
    }

    private Map<Long, Boolean> activeByStudent(Collection<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<StudentMonitoringState> st = states.findAllById(ids);
        Map<String, MonitoringSession> byId = sessions.findAllById(st.stream().map(StudentMonitoringState::getSessionId).toList())
                .stream().collect(Collectors.toMap(MonitoringSession::getSessionId, Function.identity()));
        Map<Long, Boolean> out = new HashMap<>();
        for (StudentMonitoringState s : st) {
            MonitoringSession session = byId.get(s.getSessionId());
            out.put(s.getStudentId(), session != null && session.getState() == SessionState.ACTIVE);
        }
        return out;
    }

    private Map<Long, List<Frame>> framesByStudent(Collection<Long> ids, Instant from) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<Frame>> out = new HashMap<>();
        for (VisionFrame f : frames.findAppliedSince(ids, from)) {
            out.computeIfAbsent(f.getStudentId(), k -> new ArrayList<>()).add(new Frame(f.getCapturedAt(), stateOf(f)));
        }
        return out;
    }

    private static FrameState stateOf(VisionFrame f) {
        try {
            return FocusMetrics.stateOf(f.getFrameStatus(), f.categories());
        } catch (InvalidFrameDataException e) {
            return FrameState.UNDETERMINED;
        }
    }

    private Map<Long, Integer> absenceCounts(Collection<Long> ids, Instant from) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        Duration threshold = engine.config().threshold(Behavior.ABSENCE).suspectAfter();
        if (threshold == null) {
            threshold = Duration.ofSeconds(120);
        }
        Map<Long, List<Duration>> byStudent = new HashMap<>();
        for (BehaviorEpisodeEntity e : episodes.findByStudentIdInAndBehaviorTypeAndStartedAtGreaterThanEqual(ids, Behavior.ABSENCE, from)) {
            byStudent.computeIfAbsent(e.getStudentId(), k -> new ArrayList<>())
                    .add(Duration.between(e.getStartedAt(), e.getLastSeenAt()));
        }
        Map<Long, Integer> out = new HashMap<>();
        for (Map.Entry<Long, List<Duration>> en : byStudent.entrySet()) {
            out.put(en.getKey(), FocusMetrics.absenceCount(en.getValue(), threshold));
        }
        return out;
    }
}
