package com.runnershigh.service.supervision;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.AccessService;
import com.runnershigh.service.supervision.SupervisionRepository.Alert;
import com.runnershigh.service.supervision.SupervisionRepository.LiveRow;
import com.runnershigh.service.supervision.SupervisionRepository.Sample;
import com.runnershigh.service.supervision.SupervisionRepository.StudySession;
import com.runnershigh.service.supervision.engine.Behavior;
import com.runnershigh.service.supervision.engine.EngineResult;
import com.runnershigh.service.supervision.engine.EpisodeState;
import com.runnershigh.service.supervision.engine.EvidencePick;
import com.runnershigh.service.supervision.engine.EvidenceSelector;
import com.runnershigh.service.supervision.engine.FrameClassifier;
import com.runnershigh.service.supervision.engine.FrameInput;
import com.runnershigh.service.supervision.engine.FrameRef;
import com.runnershigh.service.supervision.engine.FrameStatus;
import com.runnershigh.service.supervision.engine.MonitoringEngine;
import com.runnershigh.service.supervision.engine.MonitoringSnapshot;
import com.runnershigh.service.supervision.engine.MonitoringStatus;
import com.runnershigh.service.supervision.engine.Outcome;
import com.runnershigh.service.supervision.metrics.FocusMetrics;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 1분 최신 상태 보고 → 판정 엔진 → 최신 상태·보고 기록·알림 저장(SPEC-018-WI-03).
 * 학생 행(live_state)을 잠가 같은 학생의 보고·연결 끊김 처리를 직렬화한다.
 * 실시간 상태·알림 전용이며 하루 보고·통계 원본(팀 15분 구간)에는 쓰지 않는다.
 */
@Service
public class LiveStatusService {

    private final AccessService access;
    private final SupervisionRepository repo;
    private final MonitoringEngine engine;
    private final SupervisionProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    public LiveStatusService(AccessService access, SupervisionRepository repo, MonitoringEngine engine,
                             SupervisionProperties props, PlatformTransactionManager transactions, Clock clock) {
        this.access = access;
        this.repo = repo;
        this.engine = engine;
        this.props = props;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    public SupervisionResult report(String accountId, Map<String, Object> body) {
        LiveReport report;
        try {
            report = LiveReport.parse(body);
        } catch (IllegalArgumentException e) {
            return SupervisionResult.invalid();
        }
        Instant now = clock.instant();
        if (report.capturedAt().isAfter(now.plus(props.maxFutureSkew()))) return SupervisionResult.error(400, "invalid_time");
        AccessDecision decision = access.authorize(accountId, "observation.write", report.facilityId(), report.studentId(), now);
        if (!decision.allowed()) return SupervisionResult.forbidden();
        return tx.execute(status -> apply(report, now));
    }

    private SupervisionResult apply(LiveReport report, Instant now) {
        String f = report.facilityId();
        String s = report.studentId();
        StudySession session = repo.studySession(f, s).orElse(null);
        if (session == null || !session.sessionId().equals(report.sessionId()) || !session.deviceId().equals(report.deviceId())
                || "ended".equals(session.state())) {
            return SupervisionResult.error(409, "session_mismatch");
        }
        LiveRow live = repo.lockLive(f, s, session.sessionId(), now);
        if (repo.sampleExists(f, s, report.reportId())) return accepted("duplicate", live.snapshot());

        if (!live.sessionId().equals(session.sessionId())) {
            live = resetFor(live, session.sessionId(), now, "SESSION_RESET");
        }
        FrameState frameState = FocusMetrics.stateOf(report.analysisOk() ? FrameStatus.OK : FrameStatus.UNAVAILABLE, report.factors());

        if ("paused".equals(session.state())) {
            // 휴식(팀 일시정지) 중에는 판정을 멈추고 구간을 초기화한다(ADR-0011 결정 11).
            if (!live.snapshot().episodes().isEmpty() || live.snapshot().status() != MonitoringStatus.FOCUSED) {
                live = resetFor(live, session.sessionId(), now, "PAUSED");
            }
            repo.insertSample(f, s, sample(report, now, frameState, "ignored_paused"));
            LiveRow kept = withReport(live, live.snapshot(), report, now, frameState);
            repo.saveLive(kept, now);
            return accepted("ignored_paused", kept.snapshot());
        }

        FrameInput input = new FrameInput(report.reportId(), report.capturedAt(), now,
                report.analysisOk() ? FrameStatus.OK : FrameStatus.UNAVAILABLE, report.factors(), report.evidenceRef());
        EngineResult result = engine.apply(live.snapshot(), input);
        if (result.outcome() != Outcome.APPLIED) {
            repo.insertSample(f, s, sample(report, now, frameState, "ignored_out_of_order"));
            return accepted("ignored_out_of_order", live.snapshot());
        }
        repo.insertSample(f, s, sample(report, now, frameState, "applied"));

        String openAlert = live.openAlertId();
        MonitoringSnapshot after = result.after();
        if (result.leftNonFocus() && openAlert != null) {
            repo.endAlert(openAlert, after.lastCapturedAt(), after.status().name());
            openAlert = null;
        }
        if (result.enteredNonFocus()) {
            openAlert = openNonFocusAlert(f, s, session.sessionId(), after, now);
        }
        trackCheckNeeded(f, s, session.sessionId(), result.before().status(), after.status(), report.capturedAt(), now);

        LiveRow saved = withReport(new LiveRow(f, s, session.sessionId(), after, live.lastReportId(), live.lastCapturedAt(),
                live.lastReceivedAt(), live.factors(), live.frameState(), openAlert, live.revision(), live.updatedAt()),
                after, report, now, frameState);
        repo.saveLive(saved, now);
        return accepted("applied", after);
    }

    /** 연결 끊김 처리(스케줄러가 학생마다 부른다). 학습 중(active)인 학생만 확인 필요로 바꾼다. */
    public boolean markStaleIfNeeded(String facilityId, String studentId) {
        Boolean changed = tx.execute(status -> {
            Instant now = clock.instant();
            LiveRow live = repo.lockLiveIfPresent(facilityId, studentId).orElse(null);
            if (live == null) return false;
            StudySession session = repo.studySession(facilityId, studentId).orElse(null);
            if (session == null || !session.sessionId().equals(live.sessionId()) || !"active".equals(session.state())) return false;
            EngineResult result = engine.markStaleIfNeeded(live.snapshot(), now);
            if (result.outcome() != Outcome.MARKED_STALE) return false;
            String openAlert = live.openAlertId();
            if (result.leftNonFocus() && openAlert != null) {
                repo.endAlert(openAlert, now, MonitoringStatus.CHECK_REQUIRED.name());
                openAlert = null;
            }
            trackCheckNeeded(facilityId, studentId, live.sessionId(), result.before().status(), result.after().status(), now, now);
            repo.saveLive(new LiveRow(facilityId, studentId, live.sessionId(), result.after(), live.lastReportId(),
                    live.lastCapturedAt(), live.lastReceivedAt(), live.factors(), live.frameState(), openAlert,
                    live.revision(), live.updatedAt()), now);
            return true;
        });
        return Boolean.TRUE.equals(changed);
    }

    // ------------------------------------------------------------------ 내부

    private LiveRow resetFor(LiveRow live, String sessionId, Instant now, String endStatus) {
        EngineResult reset = engine.reset(live.snapshot(), now);
        if (live.openAlertId() != null) repo.endAlert(live.openAlertId(), now, endStatus);
        repo.openCheckAlert(live.facilityId(), live.studentId()).ifPresent(id -> repo.endAlert(id, now, endStatus));
        return new LiveRow(live.facilityId(), live.studentId(), sessionId, reset.after(), live.lastReportId(),
                live.lastCapturedAt(), live.lastReceivedAt(), live.factors(), live.frameState(), null, live.revision(),
                live.updatedAt());
    }

    private static LiveRow withReport(LiveRow live, MonitoringSnapshot snapshot, LiveReport r, Instant now, FrameState frameState) {
        return new LiveRow(live.facilityId(), live.studentId(), live.sessionId(), snapshot, r.reportId(), r.capturedAt(), now,
                r.factors(), frameState, live.openAlertId(), live.revision(), live.updatedAt());
    }

    private static Sample sample(LiveReport r, Instant now, FrameState frameState, String outcome) {
        return new Sample(r.reportId(), r.sessionId(), r.capturedAt(), now, r.analysisOk(), r.factors(), frameState,
                r.evidenceRef(), outcome);
    }

    /** 비몰입 신규 진입: 알림 1건 + 근거 사진 참조 최대 3개(단말 사진 ID, ADR-0009) */
    private String openNonFocusAlert(String f, String s, String sessionId, MonitoringSnapshot after, Instant now) {
        Behavior reason = after.reason();
        EpisodeState ep = after.episode(reason);
        Instant until = ep.confirmedAt() != null ? ep.confirmedAt() : ep.lastSeenAt();
        List<FrameRef> candidates = repo.appliedSamples(f, s, ep.startedAt(), until).stream()
                .filter(x -> x.sessionId().equals(sessionId) && x.factors() != null
                        && FrameClassifier.classify(x.factors()).contains(reason))
                .map(x -> new FrameRef(x.reportId(), x.capturedAt(), x.evidenceRef()))
                .toList();
        List<Map<String, Object>> evidence = EvidenceSelector.select(ep, candidates).stream().map(LiveStatusService::evidence).toList();
        String id = UUID.randomUUID().toString();
        Instant confirmedAt = after.lastCapturedAt();
        repo.insertAlert(new Alert(id, f, s, sessionId, "NON_FOCUS", reason, ep.startedAt(), confirmedAt, null, null,
                shouldNotify(f, s, "NON_FOCUS", reason, confirmedAt), SnapshotCodec.JSON.writeValueAsString(evidence), null, null), now);
        return id;
    }

    /** 확인 필요(카메라·연결 문제) 진입 시 알림, 벗어나면 종료 */
    private void trackCheckNeeded(String f, String s, String sessionId, MonitoringStatus before, MonitoringStatus after,
                                  Instant at, Instant now) {
        if (after == MonitoringStatus.CHECK_REQUIRED && before != MonitoringStatus.CHECK_REQUIRED) {
            repo.openCheckAlert(f, s).ifPresent(id -> repo.endAlert(id, at, MonitoringStatus.CHECK_REQUIRED.name()));
            repo.insertAlert(new Alert(UUID.randomUUID().toString(), f, s, sessionId, "CHECK_NEEDED", null, at, at, null, null,
                    shouldNotify(f, s, "CHECK_NEEDED", null, at), "[]", null, null), now);
        } else if (before == MonitoringStatus.CHECK_REQUIRED && after != MonitoringStatus.CHECK_REQUIRED) {
            repo.openCheckAlert(f, s).ifPresent(id -> repo.endAlert(id, at, after.name()));
        }
    }

    /** 같은 학생·종류(·행동) 알림을 쿨다운 안에 다시 띄우지 않는다(기록은 남김). */
    private boolean shouldNotify(String f, String s, String kind, Behavior behavior, Instant at) {
        return repo.lastNotified(f, s, kind, behavior)
                .map(last -> Duration.between(last, at).compareTo(props.alertCooldown()) >= 0)
                .orElse(true);
    }

    private static Map<String, Object> evidence(EvidencePick p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", p.type().name());
        m.put("reportId", p.frameId());
        m.put("evidenceRef", p.evidenceRef());
        m.put("capturedAt", p.capturedAt().toString());
        return m;
    }

    private static SupervisionResult accepted(String outcome, MonitoringSnapshot snapshot) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", outcome);
        body.put("liveStatus", snapshot.status().name());
        body.put("reason", snapshot.reason() == null ? null : snapshot.reason().name());
        return SupervisionResult.ok(body);
    }
}
