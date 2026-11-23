package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.learning.LearningViews.FocusSummary;
import com.runnershigh.supervisor.learning.LearningViews.SessionSummary;
import com.runnershigh.supervisor.metrics.FocusMetrics;
import com.runnershigh.supervisor.metrics.FocusMetrics.Frame;
import com.runnershigh.supervisor.metrics.FocusMetrics.FrameState;
import com.runnershigh.supervisor.metrics.StudyMetrics;
import com.runnershigh.supervisor.metrics.StudyMetrics.Counts;
import com.runnershigh.supervisor.monitoring.BehaviorEpisodeEntity;
import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.MonitoringEngine;
import com.runnershigh.supervisor.vision.InvalidFrameDataException;
import com.runnershigh.supervisor.vision.VisionFrame;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 학습 세션 ↔ 카메라 프레임 연결과 전처리(SPEC-017 WI-04, 데이터·알고리즘 설계 §3).
 * <ul>
 *   <li>카메라 세션 ID 로만 연결하고 학생 ID 로 항상 거른다(시간 겹침 연결 없음).</li>
 *   <li>판정에 반영된(APPLIED) 프레임만, 학습 세션 [시작, 종료) 안, 휴식 구간 밖의 프레임만 쓴다.</li>
 *   <li>몰입률·커버리지의 기대 프레임 수는 순공시간 ÷ 기대 간격이다.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class StudentFrameService {

    private final LearningFrameRepository frames;
    private final MonitoringEngine engine;
    private Duration expectedInterval = Duration.ofSeconds(20);

    public StudentFrameService(LearningFrameRepository frames, MonitoringEngine engine) {
        this.frames = frames;
        this.engine = engine;
    }

    @Value("${monitoring.metrics.expected-frame-interval:PT20S}")
    void setExpectedInterval(Duration expectedInterval) {
        this.expectedInterval = expectedInterval;
    }

    /** 휴식 구간 [시작, 종료) — 종료가 없으면 end 까지 */
    record Span(Instant from, Instant to) {
        boolean contains(Instant t) {
            return !t.isBefore(from) && t.isBefore(to);
        }
    }

    public SessionSummary summarize(StudySession session, List<StudyBreak> breaks, Instant now) {
        Instant start = session.getStartedAt();
        Instant end = session.getEndedAt() != null ? session.getEndedAt() : (now.isBefore(start) ? start : now);
        long study = Duration.between(start, end).toSeconds();
        List<Span> spans = new ArrayList<>();
        long breakSeconds = 0;
        for (StudyBreak b : breaks) {
            Instant bEnd = b.getEndedAt() != null ? b.getEndedAt() : end;
            spans.add(new Span(b.getStartedAt(), bEnd));
            breakSeconds += StudyMetrics.overlapSeconds(b.getStartedAt(), bEnd, start, end);
        }
        breakSeconds = Math.min(breakSeconds, study);
        long net = study - breakSeconds;
        FocusSummary focus = session.getMonitoringSessionId() == null ? null
                : focus(session.getStudentId(), session.getMonitoringSessionId(), start, end, spans, net);
        return new SessionSummary(study, breakSeconds, net, focus);
    }

    FocusSummary focus(Long studentId, String monitoringSessionId, Instant start, Instant end, List<Span> breaks,
                       long netSeconds) {
        List<Frame> fs = loadFrames(studentId, monitoringSessionId, start, end, breaks);
        Duration maxGap = engine.config().maxFrameGap();
        Counts counts = StudyMetrics.count(fs);
        long expected = StudyMetrics.expectedFrames(netSeconds, expectedInterval);
        Map<FrameState, Long> seconds = StudyMetrics.stateSeconds(fs, start, end, maxGap);
        Map<String, Long> named = new LinkedHashMap<>();
        seconds.forEach((k, v) -> named.put(k.name(), v));
        Duration threshold = engine.config().threshold(Behavior.ABSENCE).suspectAfter();
        if (threshold == null) {
            threshold = Duration.ofSeconds(120);
        }
        List<Duration> absences = new ArrayList<>();
        for (BehaviorEpisodeEntity e : frames.findAbsences(studentId, monitoringSessionId, start, end)) {
            absences.add(Duration.between(e.getStartedAt(), e.getLastSeenAt()));
        }
        return new FocusSummary(StudyMetrics.focusRate(counts, expected), StudyMetrics.coverage(counts, expected),
                counts.determinate(), expected, counts.undetermined(), seconds.get(FrameState.FOCUSED),
                FocusMetrics.longestStreakSeconds(fs, maxGap), FocusMetrics.absenceCount(absences, threshold), named);
    }

    /** 전처리: APPLIED·학생·카메라 세션·[start, end)·휴식 밖, 캡처 순서 */
    List<Frame> loadFrames(Long studentId, String monitoringSessionId, Instant start, Instant end, List<Span> breaks) {
        List<Frame> out = new ArrayList<>();
        for (VisionFrame f : frames.findApplied(studentId, monitoringSessionId, start, end)) {
            Instant at = f.getCapturedAt();
            if (breaks.stream().anyMatch(b -> b.contains(at))) {
                continue;
            }
            out.add(new Frame(at, stateOf(f)));
        }
        return out;
    }

    static FrameState stateOf(VisionFrame f) {
        try {
            return FocusMetrics.stateOf(f.getFrameStatus(), f.categories());
        } catch (InvalidFrameDataException e) {
            return FrameState.UNDETERMINED;
        }
    }
}
