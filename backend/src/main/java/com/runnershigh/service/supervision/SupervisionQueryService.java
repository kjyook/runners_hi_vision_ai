package com.runnershigh.service.supervision;

import com.runnershigh.service.supervision.SupervisionAccess.Viewer;
import com.runnershigh.service.supervision.SupervisionRepository.Alert;
import com.runnershigh.service.supervision.SupervisionRepository.Classroom;
import com.runnershigh.service.supervision.SupervisionRepository.LiveRow;
import com.runnershigh.service.supervision.SupervisionRepository.Sample;
import com.runnershigh.service.supervision.SupervisionRepository.StudentName;
import com.runnershigh.service.supervision.SupervisionRepository.StudentSample;
import com.runnershigh.service.supervision.SupervisionRepository.StudySession;
import com.runnershigh.service.supervision.engine.BehaviorProgress;
import com.runnershigh.service.supervision.engine.MonitoringEngine;
import com.runnershigh.service.supervision.engine.MonitoringStatus;
import com.runnershigh.service.supervision.engine.Observation;
import com.runnershigh.service.supervision.engine.StudyFactors;
import com.runnershigh.service.supervision.metrics.FocusMetrics;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 감독관 화면 조회(반 현황·학생 상세·알림). 수치는 1분 최신 상태 보고에서 계산한 실시간 값이며
 * 화면 이름은 "몰입 관찰 비율(AI 추정)"이다(ADR-0011 결정 8). 데이터가 부족하면 null 이고 0 으로 바꾸지 않는다.
 */
@Service
public class SupervisionQueryService {

    static final Duration REPORT_INTERVAL = Duration.ofMinutes(1);

    private final SupervisionAccess access;
    private final SupervisionRepository repo;
    private final MonitoringEngine engine;
    private final SupervisionProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    public SupervisionQueryService(SupervisionAccess access, SupervisionRepository repo, MonitoringEngine engine,
                                   SupervisionProperties props, PlatformTransactionManager transactions, Clock clock) {
        this.access = access;
        this.repo = repo;
        this.engine = engine;
        this.props = props;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setReadOnly(true);
        this.clock = clock;
    }

    public SupervisionResult classrooms(String accountId, String facilityId) {
        Instant now = clock.instant();
        Viewer v = access.viewer(accountId, facilityId, now);
        if (v == null) return SupervisionResult.forbidden();
        return tx.execute(st -> {
            Map<String, Integer> sizes = repo.classroomSizes(facilityId);
            List<Map<String, Object>> rooms = new ArrayList<>();
            for (Classroom c : repo.classrooms(facilityId, v.admin() ? null : accountId)) {
                List<String> visible = v.filter(repo.classroomStudentIds(c.classroomId()));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("classroomId", c.classroomId());
                m.put("displayName", c.displayName());
                m.put("studentCount", v.admin() ? sizes.getOrDefault(c.classroomId(), 0) : visible.size());
                rooms.add(m);
            }
            Map<String, Object> body = base(now);
            body.put("role", v.admin() ? "facility_admin" : "teacher");
            body.put("classrooms", rooms);
            return SupervisionResult.ok(body);
        });
    }

    public SupervisionResult classroom(String accountId, String facilityId, String classroomId) {
        Instant now = clock.instant();
        Viewer v = access.viewer(accountId, facilityId, now);
        if (v == null) return SupervisionResult.forbidden();
        return tx.execute(st -> {
            Classroom c = repo.classroom(facilityId, classroomId, false).filter(x -> "active".equals(x.status())).orElse(null);
            if (c == null || (!v.admin() && !repo.teacherOf(classroomId, accountId))) return SupervisionResult.notFound();
            List<String> ids = v.filter(repo.classroomStudentIds(classroomId));
            List<Map<String, Object>> rows = rows(facilityId, ids, now);
            Map<String, Object> body = base(now);
            Map<String, Object> room = new LinkedHashMap<>();
            room.put("classroomId", c.classroomId());
            room.put("displayName", c.displayName());
            body.put("classroom", room);
            body.put("summary", summary(rows));
            body.put("students", rows);
            body.put("comparison", comparison(facilityId, v, accountId, now));
            body.put("hourlyTrend", trend(facilityId, ids, now));
            return SupervisionResult.ok(body);
        });
    }

    public SupervisionResult student(String accountId, String facilityId, String studentId) {
        Instant now = clock.instant();
        Viewer v = access.viewer(accountId, facilityId, now);
        if (v == null || !LiveReport.ID.matcher(studentId).matches()) return SupervisionResult.forbidden();
        if (!v.canSee(studentId)) return SupervisionResult.forbidden();
        return tx.execute(st -> {
            List<Map<String, Object>> rows = rows(facilityId, List.of(studentId), now);
            if (rows.isEmpty()) return SupervisionResult.notFound();
            Instant dayStart = StudyMetrics.dayRange(LocalDate.ofInstant(now, StudyMetrics.ZONE))[0];
            List<Frame> frames = repo.appliedSamples(facilityId, studentId, dayStart, now).stream()
                    .map(s -> new Frame(s.capturedAt(), s.frameState())).toList();
            Map<String, Object> body = base(now);
            body.put("student", rows.get(0));
            body.put("timeline", timeline(frames, dayStart, now));
            body.put("alerts", repo.alerts(facilityId, List.of(studentId), null, dayStart, 50).stream().map(this::alertView).toList());
            return SupervisionResult.ok(body);
        });
    }

    /** @param status open·acknowledged·all */
    public SupervisionResult alerts(String accountId, String facilityId, String status, int limit) {
        Instant now = clock.instant();
        Viewer v = access.viewer(accountId, facilityId, now);
        if (v == null) return SupervisionResult.forbidden();
        Boolean ack = switch (status) {
            case "open" -> false;
            case "acknowledged" -> true;
            case "all" -> null;
            default -> Boolean.FALSE;
        };
        if (!List.of("open", "acknowledged", "all").contains(status) || limit < 1 || limit > 200) return SupervisionResult.invalid();
        return tx.execute(st -> {
            Instant since = now.minus(Duration.ofDays(7));
            List<Alert> list = repo.alerts(facilityId, v.admin() ? null : v.studentIds(), ack, since, limit);
            Map<String, String> names = names(facilityId, list.stream().map(Alert::studentId).distinct().toList());
            List<Map<String, Object>> views = new ArrayList<>();
            for (Alert a : list) {
                Map<String, Object> m = alertView(a);
                m.put("studentName", names.get(a.studentId()));
                views.add(m);
            }
            Map<String, Object> body = base(now);
            body.put("alerts", views);
            return SupervisionResult.ok(body);
        });
    }

    /** 최근 minutes 분 지표와 1분 칸 타임라인(1분 보고 기준) */
    public SupervisionResult report(String accountId, String facilityId, String studentId, int minutes) {
        Instant now = clock.instant();
        Viewer v = access.viewer(accountId, facilityId, now);
        if (v == null || !LiveReport.ID.matcher(studentId).matches() || !v.canSee(studentId)) return SupervisionResult.forbidden();
        if (minutes < 1 || minutes > 600) return SupervisionResult.invalid();
        return tx.execute(st -> {
            List<StudentName> s = repo.students(facilityId, List.of(studentId));
            if (s.isEmpty()) return SupervisionResult.notFound();
            Instant from = now.minus(Duration.ofMinutes(minutes));
            List<Frame> frames = frames(repo.appliedSamples(facilityId, studentId, from, now));
            Map<String, Object> body = base(now);
            body.put("studentId", studentId);
            body.put("displayName", s.get(0).displayName());
            body.put("minutes", minutes);
            body.put("focusRate", FocusMetrics.focusRate(frames, from, now, REPORT_INTERVAL));
            body.put("focusedSeconds", FocusMetrics.focusedSeconds(frames, props.maxReportGap()));
            body.put("longestStreakSeconds", FocusMetrics.longestStreakSeconds(frames, props.maxReportGap()));
            body.put("absenceCount", absences(frames));
            body.put("timeline", FocusMetrics.timeline(frames, now, minutes).stream().map(c -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("start", c.start().toString());
                m.put("state", c.state() == null ? null : c.state().name());
                return m;
            }).toList());
            return SupervisionResult.ok(body);
        });
    }

    /** 보이는 반들의 최근 10분 몰입 관찰 비율(학생 평균) */
    private List<Map<String, Object>> comparison(String facilityId, Viewer v, String accountId, Instant now) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Classroom c : repo.classrooms(facilityId, v.admin() ? null : accountId)) {
            List<String> ids = v.filter(repo.classroomStudentIds(c.classroomId()));
            Map<String, List<Frame>> byStudent = new HashMap<>();
            for (StudentSample x : repo.appliedSamples(facilityId, ids, now.minus(Duration.ofMinutes(10)), now))
                byStudent.computeIfAbsent(x.studentId(), k -> new ArrayList<>()).add(new Frame(x.sample().capturedAt(), x.sample().frameState()));
            List<Double> rates = new ArrayList<>();
            for (List<Frame> f : byStudent.values()) {
                Double r = FocusMetrics.focusRate(f, now.minus(Duration.ofMinutes(10)), now, REPORT_INTERVAL);
                if (r != null) rates.add(r);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("classroomId", c.classroomId());
            m.put("displayName", c.displayName());
            m.put("focusRate10m", FocusMetrics.average(rates));
            out.add(m);
        }
        return out;
    }

    /** 오늘 08~22시 2시간 칸별 반 몰입 관찰 비율(학생별 비율의 평균, 데이터 부족 칸은 null) */
    private List<Map<String, Object>> trend(String facilityId, List<String> ids, Instant now) {
        Instant dayStart = StudyMetrics.dayRange(LocalDate.ofInstant(now, StudyMetrics.ZONE))[0];
        Map<String, List<Frame>> byStudent = new HashMap<>();
        for (StudentSample x : repo.appliedSamples(facilityId, ids, dayStart, now))
            byStudent.computeIfAbsent(x.studentId(), k -> new ArrayList<>()).add(new Frame(x.sample().capturedAt(), x.sample().frameState()));
        List<Map<String, Object>> out = new ArrayList<>();
        for (int h = 8; h < 22; h += 2) {
            Instant from = dayStart.plus(Duration.ofHours(h)), to = from.plus(Duration.ofHours(2));
            List<Double> rates = new ArrayList<>();
            for (List<Frame> f : byStudent.values()) {
                Double r = rateIn(f, from, to);
                if (r != null) rates.add(r);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("hour", h);
            m.put("focusRate", FocusMetrics.average(rates));
            out.add(m);
        }
        return out;
    }

    /** 칸 안 판정 가능 보고가 10건(10분) 이상일 때 비율 */
    private static Double rateIn(List<Frame> frames, Instant from, Instant to) {
        List<Frame> in = frames.stream().filter(f -> !f.at().isBefore(from) && f.at().isBefore(to)).toList();
        StudyMetrics.Counts c = StudyMetrics.count(in);
        return c.determinate() < 10 ? null : (double) c.focused() / c.determinate();
    }

    /** 이탈 횟수: 이어진 이탈 보고가 이탈 의심 기준(설정값) 이상 지속된 구간 수 */
    private int absences(List<Frame> frames) {
        List<Duration> eps = new ArrayList<>();
        Instant start = null, last = null;
        for (Frame f : frames) {
            boolean absent = f.state() == FrameState.ABSENCE;
            boolean gap = last != null && Duration.between(last, f.at()).compareTo(props.maxReportGap()) > 0;
            if (start != null && (!absent || gap)) {
                eps.add(Duration.between(start, last));
                start = null;
            }
            if (absent && start == null) start = f.at();
            last = f.at();
        }
        if (start != null) eps.add(Duration.between(start, last));
        return FocusMetrics.absenceCount(eps, props.absenceSuspect());
    }

    // ------------------------------------------------------------------ 계산

    private List<Map<String, Object>> rows(String facilityId, List<String> ids, Instant now) {
        List<StudentName> students = repo.students(facilityId, ids);
        if (students.isEmpty()) return List.of();
        List<String> found = students.stream().map(StudentName::studentId).toList();
        Map<String, StudySession> sessions = repo.studySessions(facilityId, found);
        Map<String, LiveRow> live = new HashMap<>();
        for (LiveRow r : repo.liveRows(facilityId, found)) {
            StudySession session = sessions.get(r.studentId());
            if (session != null && session.sessionId().equals(r.sessionId())) live.put(r.studentId(), r);
        }
        Instant dayStart = StudyMetrics.dayRange(LocalDate.ofInstant(now, StudyMetrics.ZONE))[0];
        Map<String, List<Frame>> frames = new HashMap<>();
        Map<String, List<Frame>> currentFrames = new HashMap<>();
        for (StudentSample s : repo.appliedSamples(facilityId, found, dayStart, now)) {
            Sample sample = s.sample();
            Frame frame = new Frame(sample.capturedAt(), sample.frameState());
            frames.computeIfAbsent(s.studentId(), k -> new ArrayList<>()).add(frame);
            StudySession session = sessions.get(s.studentId());
            if (session != null && session.sessionId().equals(sample.sessionId())) {
                currentFrames.computeIfAbsent(s.studentId(), k -> new ArrayList<>()).add(frame);
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (StudentName s : students) {
            StudySession session = sessions.get(s.studentId());
            rows.add(row(s, session == null ? null : session.state(), live.get(s.studentId()),
                    frames.getOrDefault(s.studentId(), List.of()), currentFrames.getOrDefault(s.studentId(), List.of()), now));
        }
        return rows;
    }

    private Map<String, Object> row(StudentName s, String sessionState, LiveRow live, List<Frame> today,
                                    List<Frame> currentFrames, Instant now) {
        boolean active = "active".equals(sessionState);
        MonitoringStatus status = live == null ? null : live.snapshot().status();
        StudyFactors observed = live == null ? null : live.factors();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("studentId", s.studentId());
        m.put("displayName", s.displayName());
        m.put("sessionState", sessionState == null ? "none" : sessionState);
        m.put("label", label(sessionState, status, live == null ? null : live.frameState(), observed));
        m.put("status", active && status != null ? status.name() : null);
        m.put("reason", active && live != null && live.snapshot().reason() != null ? live.snapshot().reason().name() : null);
        m.put("attention", active && status != null && status != MonitoringStatus.FOCUSED);
        m.put("progress", active && live != null ? progress(engine.progress(live.snapshot())) : List.of());
        m.put("factors", factors(observed));
        m.put("lastReportAt", live == null || live.lastReceivedAt() == null ? null : live.lastReceivedAt().toString());
        m.put("openAlertId", live == null ? null : live.openAlertId());
        StudyMetrics.Counts counts = StudyMetrics.count(today);
        long studySeconds = FocusMetrics.studySeconds(today, props.maxReportGap());
        long expected = StudyMetrics.expectedFrames(studySeconds + REPORT_INTERVAL.toSeconds(), REPORT_INTERVAL);
        m.put("focusRate10m", FocusMetrics.focusRate(today, now.minus(Duration.ofMinutes(10)), now, REPORT_INTERVAL));
        m.put("focusRateToday", today.isEmpty() ? null : StudyMetrics.focusRate(counts, expected));
        m.put("coverageToday", today.isEmpty() ? null : StudyMetrics.coverage(counts, expected));
        m.put("studySecondsToday", studySeconds);
        m.put("currentStreakSeconds", active ? FocusMetrics.currentStreakSeconds(currentFrames, now, props.maxReportGap()) : 0);
        m.put("absenceCountToday", absences(today));
        return m;
    }

    /** 재석이 확인된 판단 보류 프레임에는 화면에만 재석을 표시한다. */
    private static String label(String sessionState, MonitoringStatus status, FrameState last, StudyFactors observed) {
        if (!"active".equals(sessionState) && !"paused".equals(sessionState)) return "INACTIVE";
        if ("paused".equals(sessionState)) return "PAUSED";
        if (status == MonitoringStatus.CHECK_REQUIRED) return "CHECK_NEEDED";
        if (last == null) return null;
        if (last == FrameState.UNDETERMINED) {
            return observed != null && observed.personVisible() == Observation.YES ? "PRESENT" : "CHECK_NEEDED";
        }
        return last.name();
    }

    private static Map<String, Object> summary(List<Map<String, Object>> rows) {
        int studying = 0, attention = 0;
        List<Double> rates = new ArrayList<>();
        long streakSum = 0;
        for (Map<String, Object> r : rows) {
            if ("active".equals(r.get("sessionState"))) {
                studying++;
                streakSum += ((Number) r.get("currentStreakSeconds")).longValue();
            }
            if (Boolean.TRUE.equals(r.get("attention"))) attention++;
            if (r.get("focusRate10m") instanceof Double d) rates.add(d);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalStudents", rows.size());
        m.put("studyingStudents", studying);
        m.put("attentionCount", attention);
        m.put("focusRate10m", FocusMetrics.average(rates));
        m.put("avgCurrentStreakSeconds", studying == 0 ? null : streakSum / studying);
        m.put("metricName", "몰입 관찰 비율(AI 추정)");
        m.put("rule", "realtime_duration");
        return m;
    }

    private static List<Map<String, Object>> timeline(List<Frame> frames, Instant dayStart, Instant now) {
        Duration cell = Duration.ofMinutes(5);
        int count = (int) (Duration.between(dayStart, now).toMillis() / cell.toMillis()) + 1;
        List<Map<String, Object>> out = new ArrayList<>();
        for (FocusMetrics.Cell c : StudyMetrics.groupedCells(frames, dayStart, cell, count)) {
            if (c.state() == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("start", c.start().toString());
            m.put("state", c.state().name());
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> progress(List<BehaviorProgress> list) {
        return list.stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("behavior", p.behavior().name());
            m.put("durationSeconds", p.durationSeconds());
            m.put("suspectAfterSeconds", p.suspectAfterSeconds());
            m.put("nonFocusAfterSeconds", p.nonFocusAfterSeconds());
            m.put("level", p.level().name());
            m.put("inGrace", p.inGrace());
            return m;
        }).toList();
    }

    private static Map<String, Object> factors(StudyFactors f) {
        if (f == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("person_visible", SupervisionRepository.wire(f.personVisible()));
        m.put("phone_interaction", SupervisionRepository.wire(f.phoneInteraction()));
        m.put("head_down", SupervisionRepository.wire(f.headDown()));
        m.put("reading_or_writing", SupervisionRepository.wire(f.readingOrWriting()));
        m.put("desk_resting", SupervisionRepository.wire(f.deskResting()));
        return m;
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> alertView(Alert a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("alertId", a.alertId());
        m.put("studentId", a.studentId());
        m.put("kind", a.kind());
        m.put("behavior", a.behavior() == null ? null : a.behavior().name());
        m.put("startedAt", a.startedAt().toString());
        m.put("confirmedAt", a.confirmedAt().toString());
        m.put("endedAt", a.endedAt() == null ? null : a.endedAt().toString());
        m.put("acknowledged", a.acknowledgedAt() != null);
        m.put("acknowledgedAt", a.acknowledgedAt() == null ? null : a.acknowledgedAt().toString());
        m.put("evidence", SnapshotCodec.JSON.readValue(a.evidenceJson(), List.class));
        return m;
    }

    private Map<String, String> names(String facilityId, List<String> ids) {
        Map<String, String> names = new HashMap<>();
        for (StudentName s : repo.students(facilityId, ids)) names.put(s.studentId(), s.displayName());
        return names;
    }

    private static Map<String, Object> base(Instant now) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "available");
        body.put("serverTime", now.toString());
        return body;
    }

    static List<Frame> frames(List<Sample> samples) {
        return samples.stream().map(s -> new Frame(s.capturedAt(), s.frameState())).toList();
    }
}
