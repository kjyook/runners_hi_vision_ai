package com.runnershigh.service.supervision.metrics;

import com.runnershigh.service.supervision.engine.Behavior;
import com.runnershigh.service.supervision.engine.StudyFactors;
import com.runnershigh.service.supervision.engine.FrameClassifier;
import com.runnershigh.service.supervision.engine.FrameStatus;
import com.runnershigh.service.supervision.engine.Observation;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 감독관·학생 화면 공통 집계(SPEC-004, SPEC-005 에서 공통 패키지로 이동). Spring·DB 의존 없는 순수 계산이며, 판정(엔진)은 바꾸지 않고 저장된 프레임만 읽는다.
 * <ul>
 *   <li>결측(프레임 없음·휴식)과 판단 불가 프레임은 몰입률 분모에서 빼고, 데이터가 부족하면 null 을 돌려준다(0% 로 만들지 않음).</li>
 *   <li>시간 계산은 캡처 시각 기준이며 maxGap(60초)을 넘는 간격은 끊긴 것으로 본다.</li>
 * </ul>
 */
public final class FocusMetrics {

    private FocusMetrics() {
    }

    /** 프레임 한 장의 상태 */
    public enum FrameState {
        FOCUSED, LYING_DOWN, PHONE_USAGE, ABSENCE,
        /** 보관 시 판단 보류. 재석이 확인된 경우만 조회 집계에서 몰입으로 전환한다. */
        UNDETERMINED;

        public boolean nonFocused() {
            return this == LYING_DOWN || this == PHONE_USAGE || this == ABSENCE;
        }

        public boolean determinate() {
            return this != UNDETERMINED;
        }
    }

    public record Frame(Instant at, FrameState state) {
    }

    /** 판정 엔진의 프레임 해석과 같은 규칙으로 상태를 정한다(동시 감지 시 이탈 → 폰 → 엎드림 순). */
    public static FrameState stateOf(FrameStatus status, StudyFactors factors) {
        if (status != FrameStatus.OK || factors == null) {
            return FrameState.UNDETERMINED;
        }
        FrameClassifier.Classification c = FrameClassifier.classifyDetailed(factors);
        if (c.detected().contains(Behavior.ABSENCE)) {
            return FrameState.ABSENCE;
        }
        if (c.detected().contains(Behavior.PHONE_USAGE)) {
            return FrameState.PHONE_USAGE;
        }
        if (c.detected().contains(Behavior.LYING_DOWN)) {
            return FrameState.LYING_DOWN;
        }
        return c.detected().isEmpty() && c.undetermined().isEmpty() ? FrameState.FOCUSED : FrameState.UNDETERMINED;
    }

    public static boolean presentOnly(FrameState state, StudyFactors factors) {
        return state == FrameState.UNDETERMINED && factors != null && factors.personVisible() == Observation.YES;
    }

    /** 재석이 확인되고 감지된 이탈·폰 사용·엎드림이 없으면 몰입 관찰로 집계한다. */
    public static FrameState scoringState(FrameState state, StudyFactors factors) {
        return presentOnly(state, factors) ? FrameState.FOCUSED : state;
    }

    /**
     * [from, to] 구간 몰입률(0~1). 판정 가능한 프레임이 예상 프레임 수(구간 ÷ interval)의 절반 미만이면 null.
     */
    public static Double focusRate(List<Frame> frames, Instant from, Instant to, Duration expectedInterval) {
        long needed = Math.max(1, Duration.between(from, to).toMillis() / expectedInterval.toMillis() / 2);
        return rate(frames.stream().filter(f -> !f.at().isBefore(from) && !f.at().isAfter(to)).toList(), needed);
    }

    /** 여러 학생 평균(데이터가 있는 학생만). 모두 없으면 null */
    public static Double average(Collection<Double> values) {
        return values.stream().filter(v -> v != null).mapToDouble(Double::doubleValue).average().stream().boxed()
                .findFirst().orElse(null);
    }

    /**
     * 현재 연속 몰입시간(초). 가장 최근 프레임에서 거슬러 올라가며 이어진 몰입 프레임의 첫~마지막 캡처 시각 차이.
     * 비몰입 프레임이나 maxGap 초과 간격에서 끊기고, 판단 불가 프레임은 끊지도 늘리지도 않는다.
     * 마지막 프레임이 now 기준 maxGap 보다 오래되면 0.
     */
    public static long currentStreakSeconds(List<Frame> frames, Instant now, Duration maxGap) {
        if (frames.isEmpty() || Duration.between(frames.get(frames.size() - 1).at(), now).compareTo(maxGap) > 0) {
            return 0;
        }
        Instant end = null;
        Instant start = null;
        Instant prev = null;
        for (int i = frames.size() - 1; i >= 0; i--) {
            Frame f = frames.get(i);
            if (prev != null && Duration.between(f.at(), prev).compareTo(maxGap) > 0) {
                break;
            }
            prev = f.at();
            if (f.state().nonFocused()) {
                break;
            }
            if (f.state() == FrameState.FOCUSED) {
                if (end == null) {
                    end = f.at();
                }
                start = f.at();
            }
        }
        return end == null ? 0 : Duration.between(start, end).toSeconds();
    }

    /** 구간 안 가장 긴 연속 몰입시간(초). 규칙은 currentStreakSeconds 와 같다. */
    public static long longestStreakSeconds(List<Frame> frames, Duration maxGap) {
        long best = 0;
        Instant start = null;
        Instant end = null;
        Instant prev = null;
        for (Frame f : frames) {
            boolean gap = prev != null && Duration.between(prev, f.at()).compareTo(maxGap) > 0;
            prev = f.at();
            if (gap || f.state().nonFocused()) {
                start = null;
                end = null;
            }
            if (f.state() == FrameState.FOCUSED) {
                if (start == null) {
                    start = f.at();
                }
                end = f.at();
                best = Math.max(best, Duration.between(start, end).toSeconds());
            }
        }
        return best;
    }

    /** 공부시간(초): 이어지는 프레임 사이 간격의 합. maxGap 을 넘는 간격은 넣지 않는다. */
    public static long studySeconds(List<Frame> frames, Duration maxGap) {
        return sumGaps(frames, maxGap, false);
    }

    /** 몰입시간(초): 앞 프레임이 몰입인 간격만 더한다. maxGap 을 넘는 간격은 넣지 않는다. */
    public static long focusedSeconds(List<Frame> frames, Duration maxGap) {
        return sumGaps(frames, maxGap, true);
    }

    /** 이탈 횟수: 자리 비움 구간 중 지속 시간이 기준(자리 비움 '확인 필요', 120초) 이상인 수 */
    public static int absenceCount(List<Duration> absenceEpisodeDurations, Duration threshold) {
        return (int) absenceEpisodeDurations.stream().filter(d -> d.compareTo(threshold) >= 0).count();
    }

    /**
     * 1분 칸 타임라인. end 가 속한 분을 마지막 칸으로 minutes 칸을 만든다. 칸 안 프레임 중 가장 많은 상태로 채우고
     * (동률이면 이탈 → 폰 → 엎드림 → 판단 불가 → 몰입), 프레임이 없으면 null(결측).
     */
    public static List<Cell> timeline(List<Frame> frames, Instant end, int minutes) {
        Instant lastStart = end.truncatedTo(ChronoUnit.MINUTES);
        Instant first = lastStart.minus(Duration.ofMinutes(minutes - 1L));
        List<Map<FrameState, Integer>> counts = new ArrayList<>();
        for (int i = 0; i < minutes; i++) {
            counts.add(new EnumMap<>(FrameState.class));
        }
        for (Frame f : frames) {
            long idx = Duration.between(first, f.at()).toMinutes();
            if (f.at().isBefore(first) || idx >= minutes) {
                continue;
            }
            counts.get((int) idx).merge(f.state(), 1, Integer::sum);
        }
        List<Cell> cells = new ArrayList<>(minutes);
        for (int i = 0; i < minutes; i++) {
            cells.add(new Cell(first.plus(Duration.ofMinutes(i)), dominant(counts.get(i))));
        }
        return cells;
    }

    public record Cell(Instant start, FrameState state) {
    }

    /** 하루 중 [startHour, endHour) 를 bucketHours 시간 칸으로 나눈 몰입률(여러 학생 프레임을 합쳐 계산). */
    public static List<Bucket> buckets(List<Frame> frames, Instant dayStart, int startHour, int endHour, int bucketHours,
                                       Duration expectedInterval) {
        List<Bucket> out = new ArrayList<>();
        for (int h = startHour; h < endHour; h += bucketHours) {
            Instant from = dayStart.plus(Duration.ofHours(h));
            Instant to = from.plus(Duration.ofHours(bucketHours));
            long needed = Math.max(1, Duration.ofHours(bucketHours).toMillis() / expectedInterval.toMillis() / 2);
            out.add(new Bucket(h, rate(frames.stream().filter(f -> !f.at().isBefore(from) && f.at().isBefore(to)).toList(), needed)));
        }
        return out;
    }

    public record Bucket(int hour, Double focusRate) {
    }

    // ------------------------------------------------------------------

    private static Double rate(List<Frame> frames, long needed) {
        long determinate = frames.stream().filter(f -> f.state().determinate()).count();
        if (determinate < needed) {
            return null;
        }
        long focused = frames.stream().filter(f -> f.state() == FrameState.FOCUSED).count();
        return (double) focused / determinate;
    }

    private static long sumGaps(List<Frame> frames, Duration maxGap, boolean focusedOnly) {
        long total = 0;
        for (int i = 1; i < frames.size(); i++) {
            Frame prev = frames.get(i - 1);
            Duration gap = Duration.between(prev.at(), frames.get(i).at());
            if (gap.isNegative() || gap.compareTo(maxGap) > 0) {
                continue;
            }
            if (!focusedOnly || prev.state() == FrameState.FOCUSED) {
                total += gap.toSeconds();
            }
        }
        return total;
    }

    private static final List<FrameState> TIE_ORDER = List.of(
            FrameState.ABSENCE, FrameState.PHONE_USAGE, FrameState.LYING_DOWN, FrameState.UNDETERMINED, FrameState.FOCUSED);

    private static FrameState dominant(Map<FrameState, Integer> counts) {
        FrameState best = null;
        int max = 0;
        for (FrameState s : TIE_ORDER) {
            int c = counts.getOrDefault(s, 0);
            if (c > max) {
                max = c;
                best = s;
            }
        }
        return best;
    }
}
