package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.NavFrameSource.Frames;
import com.runnershigh.service.studentnav.NavModels.Link;
import com.runnershigh.service.studentnav.NavModels.Plan;
import com.runnershigh.service.studentnav.NavModels.SessionSpan;
import com.runnershigh.service.studentnav.NavModels.Span;
import com.runnershigh.service.studentnav.NavViews.BreakView;
import com.runnershigh.service.studentnav.NavViews.FocusSummary;
import com.runnershigh.service.studentnav.NavViews.SessionSummary;
import com.runnershigh.service.studentnav.NavViews.StudySessionView;
import com.runnershigh.service.studentnav.StudentNavAccess.Me;
import com.runnershigh.service.supervision.metrics.FocusMetrics;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 학습 세션(ADR-0011 결정 11). 세션 시작·휴식·종료는 팀 학습 세션 명령(/api/study/session/commands)으로 하고,
 * 이 서비스는 계획·과목·자습/수업 연결과 세션 요약만 다룬다.
 */
@Service
@Transactional
public class SessionService {

    static final Duration ABSENCE_COUNT_AFTER = Duration.ofSeconds(120);
    static final Set<String> TYPES = Set.of("SELF_STUDY", "CLASS");

    private final NavRepository repo;
    private final PlanService plans;
    private final NavFrameSource frames;
    private final Clock clock;

    public SessionService(NavRepository repo, PlanService plans, NavFrameSource frames, Clock clock) {
        this.repo = repo;
        this.plans = plans;
        this.frames = frames;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Optional<StudySessionView> current(Me me) {
        Instant now = clock.instant();
        Optional<String[]> cur = repo.currentSession(me.facilityId(), me.studentId()).filter(c -> !"ended".equals(c[1]));
        if (cur.isEmpty()) return Optional.empty();
        return find(me, cur.get()[0], now).map(s -> view(me, s, now));
    }

    @Transactional(readOnly = true)
    public StudySessionView get(Me me, String sessionId) {
        Instant now = clock.instant();
        return find(me, sessionId, now).map(s -> view(me, s, now)).orElseThrow(() -> NavException.notFound("학습 세션"));
    }

    /** 팀 학습 세션에 계획·과목·종류를 붙인다(다시 보내면 바꾼다). 계획이 PLANNED 면 IN_PROGRESS 로 */
    public StudySessionView link(Me me, String sessionId, Map<String, Object> raw) {
        Map<String, Object> b = NavInput.body(raw, Set.of("planId", "subjectId", "sessionType"));
        if (sessionId == null || !NavInput.ID.matcher(sessionId).matches() || !repo.ownsSession(me.facilityId(), me.studentId(), sessionId))
            throw NavException.notFound("학습 세션");
        String type = NavInput.member(b, "sessionType", TYPES);
        if (type == null) throw NavException.bad("invalid_request", "sessionType 은 SELF_STUDY·CLASS 입니다.");
        String planId = NavInput.id(b, "planId");
        String subjectId = NavInput.id(b, "subjectId");
        Instant now = clock.instant();
        if (planId != null) {
            Plan plan = plans.owned(me, planId, true);
            if (subjectId == null) subjectId = plan.subjectId();
            if ("PLANNED".equals(plan.status())) repo.updatePlan(plan.withStatus("IN_PROGRESS", now));
        }
        plans.checkSubject(me, subjectId);
        repo.upsertLink(sessionId, me.facilityId(), me.studentId(), new Link(planId, subjectId, type), now);
        return get(me, sessionId);
    }

    // ------------------------------------------------------------------

    Optional<SessionSpan> find(Me me, String sessionId, Instant now) {
        if (sessionId == null || !NavInput.ID.matcher(sessionId).matches()) return Optional.empty();
        return repo.sessions(me.facilityId(), me.studentId(), now.minus(Duration.ofDays(31)), now.plusSeconds(1), now).stream()
                .filter(s -> s.sessionId().equals(sessionId)).findFirst();
    }

    StudySessionView view(Me me, SessionSpan s, Instant now) {
        Map<String, String> names = repo.subjectNames(me.facilityId());
        LocalDate from = LocalDate.ofInstant(s.startedAt(), StudyMetrics.ZONE);
        LocalDate to = LocalDate.ofInstant(s.end(now), StudyMetrics.ZONE);
        Frames fr = frames.frames(me.facilityId(), me.studentId(), from, to);
        List<BreakView> breaks = s.pauses().stream().map(p -> new BreakView(p.from(),
                s.endedAt() == null && "paused".equals(s.state()) && p == s.pauses().get(s.pauses().size() - 1) ? null : p.to())).toList();
        BreakView open = "paused".equals(s.state()) && !breaks.isEmpty() ? breaks.get(breaks.size() - 1) : null;
        return new StudySessionView(s.sessionId(), s.planId(), s.subjectId(), s.subjectId() == null ? null : names.get(s.subjectId()),
                s.sessionType(), s.state(), s.startedAt(), s.endedAt(), breaks, open, summarize(s, fr, now));
    }

    static SessionSummary summarize(SessionSpan s, Frames fr, Instant now) {
        Instant start = s.startedAt();
        Instant end = s.end(now);
        long study = Duration.between(start, end).toSeconds();
        long breakSeconds = 0;
        for (Span p : s.pauses()) breakSeconds += StudyMetrics.overlapSeconds(p.from(), p.to(), start, end);
        breakSeconds = Math.min(breakSeconds, study);
        long net = study - breakSeconds;
        List<Frame> fs = sessionFrames(s, fr.of(s.sessionId()), start, end);
        return new SessionSummary(study, breakSeconds, net, fs.isEmpty() ? null : focus(fs, start, end, net, fr.cadence()));
    }

    /** 세션 [시작, 종료) 안, 휴식 밖 프레임 */
    static List<Frame> sessionFrames(SessionSpan s, List<Frame> all, Instant start, Instant end) {
        return all.stream().filter(f -> !f.at().isBefore(start) && f.at().isBefore(end) && !s.paused(f.at())).toList();
    }

    static FocusSummary focus(List<Frame> fs, Instant start, Instant end, long netSeconds, Duration cadence) {
        Duration maxGap = NavFrameSource.maxGap(cadence);
        StudyMetrics.Counts counts = StudyMetrics.count(fs);
        long expected = StudyMetrics.expectedFrames(netSeconds, cadence);
        Map<FrameState, Long> seconds = StudyMetrics.stateSeconds(fs, start, end, maxGap);
        Map<String, Long> named = new LinkedHashMap<>();
        seconds.forEach((k, v) -> named.put(k.name(), v));
        return new FocusSummary(StudyMetrics.focusRate(counts, expected), StudyMetrics.coverage(counts, expected), counts.determinate(),
                expected, counts.undetermined(), seconds.get(FrameState.FOCUSED), FocusMetrics.longestStreakSeconds(fs, maxGap),
                FocusMetrics.absenceCount(NavFrames.absenceEpisodes(fs, maxGap), ABSENCE_COUNT_AFTER), named);
    }
}
