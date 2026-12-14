package com.runnershigh.service.studentnav;

import com.runnershigh.service.observations.StudentNavIntervalReader.Batch;
import com.runnershigh.service.supervision.engine.FrameStatus;
import com.runnershigh.service.supervision.engine.Observation;
import com.runnershigh.service.supervision.engine.StudyFactors;
import com.runnershigh.service.supervision.metrics.FocusMetrics;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 팀 15분 구간(runs) → 관찰별 프레임 상태(ADR-0011 결정 5·13, SPEC-018 Q-01).
 * <ul>
 *   <li>code 는 다섯 값의 3진수(yes=0·no=1·unknown=2, studyFactorKeys 순서, 첫 항목이 가장 낮은 자리)다.</li>
 *   <li>판정 대상(eligible)만 상태로 해석한다. 재석이 확인되고 문제 행동이 감지되지 않으면 몰입 관찰로 집계한다.</li>
 *   <li>재석 미판정·분석 실패·불일치는 판단 보류, 건너뜀·대기·제외·누락은 관찰 없음으로 둔다.</li>
 * </ul>
 */
public final class NavFrames {

    private NavFrames() {
    }

    /** 세션 ID → 시간순 프레임, 그리고 관찰 간격(cadence) */
    public record SessionFrames(Map<String, List<Frame>> bySession, Duration cadence) {
    }

    @SuppressWarnings("unchecked")
    public static SessionFrames frames(List<Batch> batches) {
        Map<String, List<Frame>> out = new HashMap<>();
        Duration cadence = null;
        for (Batch b : batches) {
            Map<String, Object> policy = (Map<String, Object>) b.body().get("policy");
            if (policy != null && policy.get("cadenceMs") instanceof Number n && cadence == null) cadence = Duration.ofMillis(n.longValue());
            List<Frame> list = out.computeIfAbsent(b.sessionId(), k -> new ArrayList<>());
            for (Object o : (List<Object>) b.body().get("runs")) {
                Map<String, Object> run = (Map<String, Object>) o;
                FrameState state = state((String) run.get("status"), run.get("code"));
                if (state == null) continue;
                Instant first = Instant.parse((String) run.get("firstAt"));
                long step = ((Number) run.get("stepMs")).longValue();
                long count = ((Number) run.get("count")).longValue();
                for (long i = 0; i < count; i++) list.add(new Frame(first.plusMillis(step * i), state));
            }
        }
        out.values().forEach(l -> l.sort((x, y) -> x.at().compareTo(y.at())));
        return new SessionFrames(out, cadence == null ? Duration.ofSeconds(20) : cadence);
    }

    static FrameState state(String status, Object code) {
        // 제외된 관찰도 원래 판독 코드를 담을 수 있으므로 상태를 먼저 확인한다.
        if ("eligible".equals(status) && code instanceof Number n) {
            StudyFactors factors = decode(n.intValue());
            FrameState state = FocusMetrics.stateOf(FrameStatus.OK, factors);
            return FocusMetrics.scoringState(state, factors);
        }
        return switch (status) {
            case "unknown", "failed", "inconsistent" -> FrameState.UNDETERMINED;
            default -> null;
        };
    }

    /** studyFactorKeys 순서(person_visible, phone_interaction, head_down, reading_or_writing, desk_resting) */
    public static StudyFactors decode(int code) {
        if (code < 0 || code > 242) throw new IllegalArgumentException("code");
        Observation[] v = new Observation[5];
        for (int i = 0; i < 5; i++) {
            int d = code % 3;
            v[i] = d == 0 ? Observation.YES : d == 1 ? Observation.NO : Observation.UNKNOWN;
            code /= 3;
        }
        return new StudyFactors(v[0], v[1], v[2], v[3], v[4]);
    }

    /** 이탈 구간(연속 ABSENCE, 간격 maxGap 이하) 길이 목록 */
    public static List<Duration> absenceEpisodes(List<Frame> frames, Duration maxGap) {
        List<Duration> out = new ArrayList<>();
        Instant start = null, last = null;
        for (Frame f : frames) {
            boolean absent = f.state() == FrameState.ABSENCE;
            boolean gap = last != null && Duration.between(last, f.at()).compareTo(maxGap) > 0;
            if (start != null && (!absent || gap)) {
                out.add(Duration.between(start, last));
                start = null;
            }
            if (absent) {
                if (start == null) start = f.at();
                last = f.at();
            } else {
                last = f.at();
            }
        }
        if (start != null) out.add(Duration.between(start, last));
        return out;
    }
}
