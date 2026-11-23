package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.alert.AlertService;
import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.ClosedEpisode;
import com.runnershigh.supervisor.monitoring.engine.EngineResult;
import com.runnershigh.supervisor.monitoring.engine.EpisodeState;
import com.runnershigh.supervisor.monitoring.engine.EvidencePick;
import com.runnershigh.supervisor.monitoring.engine.EvidenceSelector;
import com.runnershigh.supervisor.monitoring.engine.FrameClassifier;
import com.runnershigh.supervisor.monitoring.engine.FrameInput;
import com.runnershigh.supervisor.monitoring.engine.FrameRef;
import com.runnershigh.supervisor.monitoring.engine.MonitoringEngine;
import com.runnershigh.supervisor.monitoring.engine.MonitoringSnapshot;
import com.runnershigh.supervisor.monitoring.engine.MonitoringStatus;
import com.runnershigh.supervisor.monitoring.engine.Outcome;
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import com.runnershigh.supervisor.vision.FrameOutcome;
import com.runnershigh.supervisor.vision.MonitoringSession;
import com.runnershigh.supervisor.vision.MonitoringSessionRepository;
import com.runnershigh.supervisor.vision.SessionState;
import com.runnershigh.supervisor.vision.SessionStatusResponse;
import com.runnershigh.supervisor.vision.StudentAccess;
import com.runnershigh.supervisor.vision.VisionFrame;
import com.runnershigh.supervisor.vision.VisionFrameRepository;
import com.runnershigh.supervisor.vision.VisionImageRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * PENDING 프레임 → 판정 엔진 → 상태·구간·이벤트·알림 저장을 조합한다(비동기 레인에서 실행).
 * 학생 행을 비관적 잠금으로 잡아 같은 학생의 처리를 직렬화한다(학생 간에는 병렬).
 */
@Service
public class MonitoringService {

    private static final Logger log = LoggerFactory.getLogger(MonitoringService.class);

    private final StudentRepository students;
    private final MonitoringSessionRepository sessions;
    private final VisionFrameRepository frames;
    private final StudentMonitoringStateRepository states;
    private final BehaviorEpisodeRepository episodes;
    private final NonFocusEventRepository nonFocusEvents;
    private final VisionImageRepository visionImages;
    private final AlertService alerts;
    private final MonitoringEngine engine;
    private final MonitoringProperties properties;
    private final ApplicationEventPublisher publisher;
    private final Clock clock;

    public MonitoringService(StudentRepository students, MonitoringSessionRepository sessions,
                             VisionFrameRepository frames, StudentMonitoringStateRepository states,
                             BehaviorEpisodeRepository episodes, NonFocusEventRepository nonFocusEvents,
                             VisionImageRepository visionImages,
                             AlertService alerts,
                             MonitoringEngine engine, MonitoringProperties properties,
                             ApplicationEventPublisher publisher, Clock clock) {
        this.students = students;
        this.sessions = sessions;
        this.frames = frames;
        this.states = states;
        this.episodes = episodes;
        this.nonFocusEvents = nonFocusEvents;
        this.visionImages = visionImages;
        this.alerts = alerts;
        this.engine = engine;
        this.properties = properties;
        this.publisher = publisher;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ 프레임 판정(비동기 레인에서 호출)

    /**
     * PENDING 프레임 1장을 판정한다. {@link FrameDispatcher} 가 학생별 레인에서 캡처 순서대로 부른다.
     * 학생 행을 잠가 같은 학생의 세션 변경·수신 끊김 처리와도 직렬화한다.
     */
    @Transactional
    public void applyPending(long frameRowId) {
        VisionFrame f = frames.findById(frameRowId).orElse(null);
        if (f == null || f.getOutcome() != FrameOutcome.PENDING) {
            return;
        }
        Instant now = clock.instant();
        Student student = students.findForUpdate(f.getStudentId()).orElse(null);
        if (student == null) {
            f.markFailed(FrameOutcome.FAILED_INVALID_DATA, FrameFailureKind.INVALID_DATA.name() + ":STUDENT_NOT_FOUND", now);
            return;
        }

        MonitoringSession session = sessions.findById(f.getSessionId()).orElse(null);
        if (session != null && !session.getStudentId().equals(student.getId())) {
            f.markProcessed(FrameOutcome.REJECTED_SESSION_MISMATCH, now);
            return;
        }
        if (session == null) {
            session = startSession(student, f.getSessionId(), now);
        }
        if (session.getState() != SessionState.ACTIVE) {
            f.markProcessed(session.getState() == SessionState.PAUSED
                    ? FrameOutcome.IGNORED_SESSION_PAUSED : FrameOutcome.IGNORED_SESSION_ENDED, now);
            return;
        }

        final String sessionId = session.getSessionId();
        StudentMonitoringState state = states.findById(student.getId())
                .orElseGet(() -> new StudentMonitoringState(student.getId(), sessionId, now));
        List<BehaviorEpisodeEntity> open = episodes.findByStudentIdAndSessionIdAndEndedAtIsNull(student.getId(), sessionId);
        MonitoringSnapshot before = toSnapshot(state, open);

        FrameInput input = new FrameInput(f.getFrameId(), f.getCapturedAt(), f.getReceivedAt(), f.getFrameStatus(),
                f.categories(), f.getImageRef());
        EngineResult result = engine.apply(before, input);
        FrameOutcome outcome = result.outcome() == Outcome.APPLIED ? FrameOutcome.APPLIED : FrameOutcome.IGNORED_OUT_OF_ORDER;
        f.markProcessed(outcome, now);
        session.touchFrame(f.getCapturedAt());
        if (outcome == FrameOutcome.APPLIED) {
            persist(student, sessionId, state, open, result, f.getFrameId(), now);
        }
    }

    /**
     * 판정 중 오류가 난 프레임을 별도 트랜잭션으로 기록한다(판정 트랜잭션은 이미 롤백됨).
     * <ul>
     *   <li>INVALID_DATA → FAILED_INVALID_DATA, UNEXPECTED → FAILED (재시도 없음)</li>
     *   <li>TRANSIENT → 시도 횟수가 남았으면 PENDING 유지 + 다음 시도 시각 기록, 넘었거나 {@code noMoreRetry} 면
     *       FAILED_RETRY_EXHAUSTED</li>
     * </ul>
     *
     * @param noMoreRetry 세션 변경 직전처럼 더 기다릴 수 없을 때 true(남은 재시도를 소진한 것으로 본다)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public FailureDecision recordFailure(long frameRowId, FrameFailureKind kind, Throwable error,
                                         FrameRetryPolicy policy, boolean noMoreRetry) {
        VisionFrame f = frames.findById(frameRowId).orElse(null);
        if (f == null || f.getOutcome() != FrameOutcome.PENDING) {
            return FailureDecision.alreadyHandled();
        }
        Instant now = clock.instant();
        String summary = FrameFailureClassifier.describe(kind, error);
        if (kind == FrameFailureKind.TRANSIENT && !noMoreRetry) {
            var delay = policy.delayAfter(f.getAttemptCount() + 1);
            if (delay.isPresent()) {
                Instant retryAt = now.plus(delay.get());
                f.scheduleRetry(summary, retryAt);
                return FailureDecision.retryAt(retryAt);
            }
        }
        FrameOutcome outcome = switch (kind) {
            case INVALID_DATA -> FrameOutcome.FAILED_INVALID_DATA;
            case TRANSIENT -> FrameOutcome.FAILED_RETRY_EXHAUSTED;
            case UNEXPECTED -> FrameOutcome.FAILED;
        };
        f.markFailed(outcome, summary, now);
        return FailureDecision.closed(outcome);
    }

    // ------------------------------------------------------------------ 세션 제어

    /** 세션의 학생 ID(레인 선택용). 없으면 404 */
    @Transactional(readOnly = true)
    public long studentIdOfSession(String sessionId) {
        return sessions.findById(sessionId).map(MonitoringSession::getStudentId)
                .orElseThrow(() -> ApiException.notFound("세션"));
    }

    /** 세션 상태 조회(변경 요청이 대기 시간을 넘겼을 때 결과 확인용). 권한이 없으면 존재 여부를 드러내지 않고 404 */
    @Transactional(readOnly = true)
    public SessionStatusResponse sessionStatus(AuthPrincipal principal, String sessionId) {
        MonitoringSession session = sessions.findById(sessionId).orElseThrow(() -> ApiException.notFound("세션"));
        Student student = students.findById(session.getStudentId()).orElseThrow(() -> ApiException.notFound("세션"));
        try {
            StudentAccess.check(principal, student);
        } catch (ApiException e) {
            throw ApiException.notFound("세션");
        }
        return SessionStatusResponse.of(session, null);
    }

    /**
     * 세션을 목표 상태로 바꾼다. 목표 상태 지정 방식이라 같은 요청을 여러 번 보내도 결과가 같다(멱등):
     * 이미 그 상태면 아무것도 바꾸지 않고 UNCHANGED 를 돌려준다. ENDED 에서 다른 상태로는 바꿀 수 없다(409).
     */
    @Transactional
    public SessionStatusResponse changeSessionState(AuthPrincipal principal, String sessionId, SessionState next) {
        MonitoringSession session = sessions.findById(sessionId).orElseThrow(() -> ApiException.notFound("세션"));
        Student student = students.findForUpdate(session.getStudentId()).orElseThrow(() -> ApiException.notFound("학생"));
        StudentAccess.check(principal, student);
        if (session.getState() == next) {
            return SessionStatusResponse.of(session, SessionStatusResponse.Change.UNCHANGED);
        }
        if (session.getState() == SessionState.ENDED) {
            throw ApiException.conflict("SESSION_ENDED", "종료된 세션은 다시 시작할 수 없습니다. 새 sessionId 를 사용하세요.");
        }
        Instant now = clock.instant();
        if (next == SessionState.PAUSED || next == SessionState.ENDED) {
            // 휴식·종료 중에는 비몰입 판정을 멈춘다.
            states.findById(student.getId())
                    .filter(s -> sessionId.equals(s.getSessionId()))
                    .ifPresent(s -> resetMonitoring(student, s, sessionId, now));
        }
        session.changeState(next, now);
        publisher.publishEvent(new MonitoringEvents.StudentStatusChanged(student.getInstitutionId(), student.getId()));
        return SessionStatusResponse.of(session, SessionStatusResponse.Change.APPLIED);
    }

    // ------------------------------------------------------------------ 연결 끊김

    /** 한 학생의 수신 끊김 여부를 확인한다. 스케줄러가 학생마다 별도 트랜잭션으로 호출한다. */
    @Transactional
    public boolean markStaleIfNeeded(long studentId) {
        Instant now = clock.instant();
        Student student = students.findForUpdate(studentId).orElse(null);
        if (student == null) {
            return false;
        }
        StudentMonitoringState state = states.findById(studentId).orElse(null);
        if (state == null) {
            return false;
        }
        boolean active = sessions.findById(state.getSessionId())
                .map(s -> s.getState() == SessionState.ACTIVE).orElse(false);
        if (!active) {
            return false;
        }
        List<BehaviorEpisodeEntity> open = episodes.findByStudentIdAndSessionIdAndEndedAtIsNull(studentId, state.getSessionId());
        EngineResult result = engine.markStaleIfNeeded(toSnapshot(state, open), now);
        if (result.outcome() != Outcome.MARKED_STALE) {
            return false;
        }
        if (result.leftNonFocus()) {
            endOpenEvent(state, now, MonitoringStatus.CHECK_REQUIRED.name());
        }
        state.applySnapshot(result.after(), null, now);
        states.save(state);
        trackCheckNeeded(student, state.getSessionId(), result.before().status(), result.after().status(), now);
        publisher.publishEvent(new MonitoringEvents.StudentStatusChanged(student.getInstitutionId(), studentId));
        log.info("수신 끊김으로 확인 필요 처리: studentId={}", studentId);
        return true;
    }

    public List<Long> staleCandidates() {
        return states.findStaleCandidates(clock.instant().minus(engine.config().staleAfter()));
    }

    // ------------------------------------------------------------------ 내부

    /** 처음 보는 sessionId: 같은 학생의 이전 세션을 종료·초기화하고 새 세션을 시작한다. */
    private MonitoringSession startSession(Student student, String sessionId, Instant now) {
        for (MonitoringSession other : sessions.findByStudentIdAndStateIn(student.getId(),
                List.of(SessionState.ACTIVE, SessionState.PAUSED))) {
            other.changeState(SessionState.ENDED, now);
        }
        states.findById(student.getId()).ifPresent(s -> resetMonitoring(student, s, sessionId, now));
        return sessions.save(new MonitoringSession(sessionId, student.getId(), now));
    }

    private void resetMonitoring(Student student, StudentMonitoringState state, String nextSessionId, Instant now) {
        List<BehaviorEpisodeEntity> open = episodes.findByStudentIdAndSessionIdAndEndedAtIsNull(
                student.getId(), state.getSessionId());
        EngineResult result = engine.reset(toSnapshot(state, open), now);
        closeEpisodes(open, result.closedEpisodes());
        endOpenEvent(state, now, "SESSION_RESET");
        endCheckEvent(student.getId(), now, "SESSION_RESET");
        state.applySnapshot(result.after(), null, now);
        state.switchSession(nextSessionId);
        states.save(state);
        publisher.publishEvent(new MonitoringEvents.StudentStatusChanged(student.getInstitutionId(), student.getId()));
    }

    private void persist(Student student, String sessionId, StudentMonitoringState state,
                         List<BehaviorEpisodeEntity> open, EngineResult result, String frameId, Instant now) {
        Map<Behavior, BehaviorEpisodeEntity> byBehavior = closeEpisodes(open, result.closedEpisodes());
        for (EpisodeState ep : result.after().episodes().values()) {
            BehaviorEpisodeEntity entity = byBehavior.get(ep.behavior());
            if (entity == null || !entity.getStartedAt().equals(ep.startedAt())) {
                episodes.save(new BehaviorEpisodeEntity(student.getId(), sessionId, ep));
            } else {
                entity.update(ep);
            }
        }

        MonitoringSnapshot after = result.after();
        if (result.leftNonFocus()) {
            endOpenEvent(state, after.lastCapturedAt(), after.status().name());
        }
        state.applySnapshot(after, frameId, now);
        if (result.enteredNonFocus()) {
            openEvent(student, sessionId, state, after);
        }
        states.save(state);
        trackCheckNeeded(student, sessionId, result.before().status(), after.status(),
                after.lastCapturedAt() == null ? now : after.lastCapturedAt());

        if (result.statusChanged() || result.reasonChanged()) {
            publisher.publishEvent(new MonitoringEvents.StudentStatusChanged(student.getInstitutionId(), student.getId()));
        }
    }

    private Map<Behavior, BehaviorEpisodeEntity> closeEpisodes(List<BehaviorEpisodeEntity> open, List<ClosedEpisode> closed) {
        Map<Behavior, BehaviorEpisodeEntity> byBehavior = new EnumMap<>(Behavior.class);
        for (BehaviorEpisodeEntity e : open) {
            byBehavior.put(e.getBehaviorType(), e);
        }
        for (ClosedEpisode c : closed) {
            BehaviorEpisodeEntity e = byBehavior.remove(c.episode().behavior());
            if (e != null) {
                e.close(c.episode(), c.endedAt(), c.reason());
            }
        }
        return byBehavior;
    }

    /** 비몰입 신규 진입: 이벤트(= 알림 1건) + 근거 이미지 참조(최대 3장, 이벤트 컬럼) */
    private void openEvent(Student student, String sessionId, StudentMonitoringState state, MonitoringSnapshot after) {
        Behavior reason = after.reason();
        EpisodeState ep = after.episode(reason);
        NonFocusEvent event = nonFocusEvents.save(new NonFocusEvent(student.getId(), student.getInstitutionId(),
                sessionId, reason, ep.startedAt(), after.lastCapturedAt()));

        Instant until = ep.confirmedAt() != null ? ep.confirmedAt() : ep.lastSeenAt();
        List<FrameRef> candidates = frames.findAppliedInRange(student.getId(), sessionId, ep.startedAt(), until).stream()
                .filter(f -> FrameClassifier.classify(f.categories()).contains(reason))
                .map(f -> new FrameRef(f.getFrameId(), f.getCapturedAt(), f.getImageRef()))
                .toList();
        for (EvidencePick pick : ownedEvidence(student.getId(), EvidenceSelector.select(ep, candidates))) {
            event.setEvidence(pick.type(), pick.imageRef());
        }
        state.setOpenEventId(event.getId());
        alerts.raise(event);
    }

    /**
     * 근거 이미지 후보 중 서버가 저장했고(vision_images) 이 학생 소유로 확인된 것만 남긴다.
     * 검증되지 않은 참조값(다른 학생·기관의 이미지, 외부 문자열)은 이벤트 근거로 저장하지 않는다.
     */
    List<EvidencePick> ownedEvidence(long studentId, List<EvidencePick> picks) {
        List<EvidencePick> owned = new java.util.ArrayList<>();
        for (EvidencePick pick : picks) {
            if (pick.imageRef() != null && visionImages.findByImageRefAndStudentId(pick.imageRef(), studentId).isPresent()) {
                owned.add(pick);
            } else {
                log.warn("소유가 확인되지 않은 이미지 참조를 근거에서 제외: studentId={}, type={}", studentId, pick.type());
            }
        }
        return owned;
    }

    /**
     * 카메라·연결 문제(CHECK_REQUIRED) 진입 시 "상태 확인 필요" 이벤트(= 알림)를 만들고, 벗어나면 닫는다(SPEC-015).
     * 같은 학생에게 10분 안에 다시 생기면 알림으로 띄우지 않는다(AlertService 쿨다운).
     */
    private void trackCheckNeeded(Student student, String sessionId, MonitoringStatus before, MonitoringStatus after, Instant at) {
        if (after == MonitoringStatus.CHECK_REQUIRED && before != MonitoringStatus.CHECK_REQUIRED) {
            endCheckEvent(student.getId(), at, MonitoringStatus.CHECK_REQUIRED.name()); // 혹시 남은 이전 이벤트 정리
            NonFocusEvent event = nonFocusEvents.save(
                    NonFocusEvent.checkNeeded(student.getId(), student.getInstitutionId(), sessionId, at));
            alerts.raise(event);
        } else if (before == MonitoringStatus.CHECK_REQUIRED && after != MonitoringStatus.CHECK_REQUIRED) {
            endCheckEvent(student.getId(), at, after.name());
        }
    }

    private void endCheckEvent(long studentId, Instant at, String endStatus) {
        nonFocusEvents.findFirstByStudentIdAndKindAndEndedAtIsNullOrderByConfirmedAtDesc(studentId, EventKind.CHECK_NEEDED)
                .ifPresent(e -> e.end(at == null ? clock.instant() : at, endStatus));
    }

    private void endOpenEvent(StudentMonitoringState state, Instant at, String endStatus) {
        if (state.getOpenEventId() == null) {
            return;
        }
        nonFocusEvents.findById(state.getOpenEventId()).ifPresent(e -> e.end(at == null ? clock.instant() : at, endStatus));
        state.setOpenEventId(null);
    }

    static MonitoringSnapshot toSnapshot(StudentMonitoringState state, List<BehaviorEpisodeEntity> open) {
        if (state == null) {
            return MonitoringSnapshot.initial();
        }
        Map<Behavior, EpisodeState> map = new EnumMap<>(Behavior.class);
        for (BehaviorEpisodeEntity e : open) {
            map.put(e.getBehaviorType(), e.toState());
        }
        return new MonitoringSnapshot(state.getStatus(), state.getReason(), state.getStateChangedAt(),
                state.getLastFrameAt(), state.getLastValidFrameAt(), state.getLastReceivedAt(), map);
    }
}
