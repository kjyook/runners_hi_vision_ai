package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.learning.LearningEnums.BreakSource;
import com.runnershigh.supervisor.learning.LearningEnums.PlanStatus;
import com.runnershigh.supervisor.learning.LearningEnums.SessionEndReason;
import com.runnershigh.supervisor.learning.LearningViews.SessionStartRequest;
import com.runnershigh.supervisor.learning.LearningViews.StudyBreakView;
import com.runnershigh.supervisor.learning.LearningViews.StudySessionView;
import com.runnershigh.supervisor.vision.MonitoringSessionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 학습 세션·휴식(SPEC-005 WI-03·04). 한 학생에게 진행 중 세션은 하나만 두고, 새로 시작하면 이전 세션을 REPLACED 로 닫는다.
 * 카메라 세션 ID 는 다른 학생의 카메라 세션이거나 이미 다른 학습 세션에 연결된 경우 409.
 */
@Service
@Transactional
public class StudySessionService {

    private final StudySessionRepository sessions;
    private final StudyBreakRepository breaks;
    private final StudyPlanService plans;
    private final MonitoringSessionRepository monitoringSessions;
    private final StudentFrameService frames;
    private final Clock clock;

    public StudySessionService(StudySessionRepository sessions, StudyBreakRepository breaks, StudyPlanService plans,
                               MonitoringSessionRepository monitoringSessions, StudentFrameService frames, Clock clock) {
        this.sessions = sessions;
        this.breaks = breaks;
        this.plans = plans;
        this.monitoringSessions = monitoringSessions;
        this.frames = frames;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Optional<StudySessionView> current(AuthPrincipal p) {
        long me = LearningAccess.studentId(p);
        return sessions.findFirstByStudentIdAndEndedAtIsNullOrderByStartedAtDesc(me).map(s -> view(p, s));
    }

    @Transactional(readOnly = true)
    public StudySessionView get(AuthPrincipal p, long sessionId) {
        return view(p, owned(p, sessionId));
    }

    public StudySessionView start(AuthPrincipal p, SessionStartRequest req, String requestId) {
        long me = LearningAccess.studentId(p);
        if (requestId != null) {
            Optional<StudySession> prior = sessions.findByRequestId(requestId);
            if (prior.isPresent()) {
                if (!prior.get().getStudentId().equals(me)) {
                    throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED", "이미 다른 요청에 쓴 요청 키입니다.");
                }
                return view(p, prior.get());
            }
        }
        Long subjectId = req.subjectId();
        StudyPlan plan = null;
        if (req.planId() != null) {
            plan = plans.owned(p, req.planId());
            if (subjectId == null) {
                subjectId = plan.getSubjectId();
            }
        }
        plans.checkSubject(p, subjectId);
        String msid = req.monitoringSessionId() == null || req.monitoringSessionId().isBlank() ? null
                : req.monitoringSessionId().strip();
        if (msid != null) {
            boolean otherStudent = monitoringSessions.findById(msid).map(m -> !m.getStudentId().equals(me)).orElse(false);
            if (otherStudent || sessions.findByMonitoringSessionId(msid).isPresent()) {
                throw ApiException.conflict("MONITORING_SESSION_IN_USE", "이미 사용 중인 카메라 세션입니다.");
            }
        }
        Instant now = clock.instant();
        sessions.findFirstByStudentIdAndEndedAtIsNullOrderByStartedAtDesc(me).ifPresent(open -> close(open, now,
                SessionEndReason.REPLACED));
        if (plan != null && plan.getStatus() == PlanStatus.PLANNED) {
            plan.changeStatus(PlanStatus.IN_PROGRESS, now);
        }
        StudySession saved = sessions.save(new StudySession(me, plan == null ? null : plan.getId(), subjectId,
                req.sessionType(), msid, now, requestId));
        return view(p, saved);
    }

    public StudySessionView finish(AuthPrincipal p, long sessionId) {
        StudySession s = owned(p, sessionId);
        close(s, clock.instant(), SessionEndReason.USER);
        return view(p, s);
    }

    public StudyBreakView startBreak(AuthPrincipal p, long sessionId, BreakSource source) {
        StudySession s = owned(p, sessionId);
        if (!s.isOpen()) {
            throw ApiException.conflict("SESSION_ENDED", "이미 끝난 학습 세션입니다.");
        }
        StudyBreak b = breaks.findFirstBySessionIdAndEndedAtIsNull(s.getId())
                .orElseGet(() -> breaks.save(new StudyBreak(s.getId(), clock.instant(),
                        source == null ? BreakSource.MANUAL : source)));
        return view(b);
    }

    public StudyBreakView endBreak(AuthPrincipal p, long breakId) {
        StudyBreak b = breaks.findById(breakId).orElseThrow(() -> ApiException.notFound("휴식"));
        owned(p, b.getSessionId()); // 다른 학생의 휴식이면 404
        b.end(clock.instant());
        return view(b);
    }

    // ------------------------------------------------------------------

    private void close(StudySession s, Instant at, SessionEndReason reason) {
        breaks.findFirstBySessionIdAndEndedAtIsNull(s.getId()).ifPresent(b -> b.end(at));
        s.finish(at, reason);
    }

    private StudySession owned(AuthPrincipal p, long sessionId) {
        long me = LearningAccess.studentId(p);
        return sessions.findByIdAndStudentId(sessionId, me).orElseThrow(() -> ApiException.notFound("학습 세션"));
    }

    private StudySessionView view(AuthPrincipal p, StudySession s) {
        List<StudyBreak> bs = breaks.findBySessionIdOrderByStartedAtAsc(s.getId());
        Map<Long, String> names = plans.subjectNames(p);
        StudyBreakView open = bs.stream().filter(StudyBreak::isOpen).findFirst().map(StudySessionService::view).orElse(null);
        return new StudySessionView(s.getId(), s.getPlanId(), s.getSubjectId(),
                s.getSubjectId() == null ? null : names.get(s.getSubjectId()), s.getSessionType(),
                s.getMonitoringSessionId(), s.getStartedAt(), s.getEndedAt(), s.getEndReason(),
                bs.stream().map(StudySessionService::view).toList(), open, frames.summarize(s, bs, clock.instant()));
    }

    private static StudyBreakView view(StudyBreak b) {
        return new StudyBreakView(b.getId(), b.getStartedAt(), b.getEndedAt(), b.getSource());
    }
}
