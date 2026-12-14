package com.runnershigh.service.supervision.metrics;

import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 학생 학습 지표(SPEC-005). {@link FocusMetrics} 의 정의(판단 불가·결측은 몰입률 분모 제외, maxGap 초과 간격은 결측)를 그대로 쓰고,
 * 학생 화면에 필요한 세션 경계·관측 커버리지·상태별 시간 배분·N분 칸을 더한다. Spring·DB 의존 없는 순수 계산이다.
 */
public final class StudyMetrics {

    /** 서울 기준 학습일·주·월 경계 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private StudyMetrics() {
    }

    /** 어느 세션(카메라 세션 ID)의 프레임인지까지 담은 프레임 */
    public record SessionFrame(String sessionId, Frame frame) {
    }

    /** 상태별 프레임 수 */
    public record Counts(long focused, long lyingDown, long phoneUsage, long absence, long undetermined) {

        public static final Counts EMPTY = new Counts(0, 0, 0, 0, 0);

        public long determinate() {
            return focused + lyingDown + phoneUsage + absence;
        }

        public long total() {
            return determinate() + undetermined;
        }

        public Counts plus(Counts o) {
            return new Counts(focused + o.focused, lyingDown + o.lyingDown, phoneUsage + o.phoneUsage,
                    absence + o.absence, undetermined + o.undetermined);
        }
    }

    public static Counts count(List<Frame> frames) {
        long[] c = new long[FrameState.values().length];
        for (Frame f : frames) {
            c[f.state().ordinal()]++;
        }
        return new Counts(c[FrameState.FOCUSED.ordinal()], c[FrameState.LYING_DOWN.ordinal()],
                c[FrameState.PHONE_USAGE.ordinal()], c[FrameState.ABSENCE.ordinal()], c[FrameState.UNDETERMINED.ordinal()]);
    }

    /** 기대 프레임 수 = 관측 대상 시간 ÷ 기대 간격(내림) */
    public static long expectedFrames(long targetSeconds, Duration expectedInterval) {
        if (targetSeconds <= 0) {
            return 0;
        }
        return targetSeconds * 1000 / expectedInterval.toMillis();
    }

    /**
     * 몰입률(0~1) = 몰입 ÷ 판정 가능. 판정 가능 프레임이 기대 프레임 수의 절반 미만이면 null(관측 부족).
     * 기대 프레임 수가 0 이면(관측 대상 시간이 없음) null.
     */
    public static Double focusRate(Counts counts, long expectedFrames) {
        if (expectedFrames <= 0 || counts.determinate() == 0 || counts.determinate() * 2 < expectedFrames) {
            return null;
        }
        return (double) counts.focused() / counts.determinate();
    }

    /** 관측 커버리지(0~1) = 판정 가능 프레임 ÷ 기대 프레임. 1 을 넘지 않는다. 기대 0 이면 null */
    public static Double coverage(Counts counts, long expectedFrames) {
        if (expectedFrames <= 0) {
            return null;
        }
        return Math.min(1.0, (double) counts.determinate() / expectedFrames);
    }

    /** 카메라 세션별로 나눈다(세션 순서·세션 안 시각 순서 유지). 세션이 바뀌면 연속성이 끊긴다. */
    public static List<List<Frame>> splitBySession(List<SessionFrame> frames) {
        Map<String, List<Frame>> bySession = new LinkedHashMap<>();
        for (SessionFrame f : frames) {
            bySession.computeIfAbsent(f.sessionId(), k -> new ArrayList<>()).add(f.frame());
        }
        List<List<Frame>> out = new ArrayList<>();
        for (List<Frame> fs : bySession.values()) {
            List<Frame> sorted = new ArrayList<>(fs);
            sorted.sort((a, b) -> a.at().compareTo(b.at()));
            out.add(sorted);
        }
        return out;
    }

    /**
     * 상태별 관측 시간(초). 앞 프레임의 상태가 다음 프레임까지 이어진다고 보고, maxGap 을 넘는 간격은 결측으로 넣지 않는다.
     * [from, to) 밖으로 나가는 부분은 잘라 낸다(자정·주 경계 배분). 마지막 프레임 뒤는 넣지 않는다.
     */
    public static Map<FrameState, Long> stateSeconds(List<Frame> sessionFrames, Instant from, Instant to, Duration maxGap) {
        Map<FrameState, Long> out = new EnumMap<>(FrameState.class);
        for (FrameState s : FrameState.values()) {
            out.put(s, 0L);
        }
        for (int i = 1; i < sessionFrames.size(); i++) {
            Frame prev = sessionFrames.get(i - 1);
            Instant a = prev.at();
            Instant b = sessionFrames.get(i).at();
            Duration gap = Duration.between(a, b);
            if (gap.isNegative() || gap.compareTo(maxGap) > 0) {
                continue;
            }
            Instant s = a.isBefore(from) ? from : a;
            Instant e = b.isAfter(to) ? to : b;
            if (e.isAfter(s)) {
                out.merge(prev.state(), Duration.between(s, e).toSeconds(), Long::sum);
            }
        }
        return out;
    }

    /** 여러 세션의 상태별 시간 합 */
    public static Map<FrameState, Long> totalStateSeconds(List<List<Frame>> sessions, Instant from, Instant to,
                                                          Duration maxGap) {
        Map<FrameState, Long> out = new EnumMap<>(FrameState.class);
        for (FrameState s : FrameState.values()) {
            out.put(s, 0L);
        }
        for (List<Frame> fs : sessions) {
            stateSeconds(fs, from, to, maxGap).forEach((k, v) -> out.merge(k, v, Long::sum));
        }
        return out;
    }

    /** 최장 연속 몰입(초): 세션마다 계산한 값의 최댓값(세션 사이는 이어 붙이지 않음) */
    public static long longestStreakSeconds(List<List<Frame>> sessions, Duration maxGap) {
        long best = 0;
        for (List<Frame> fs : sessions) {
            best = Math.max(best, FocusMetrics.longestStreakSeconds(fs, maxGap));
        }
        return best;
    }

    /**
     * start 부터 cellSize 칸 count 개. 칸 안 프레임의 다수 상태(동률: 이탈 → 폰 → 엎드림 → 판단 불가 → 몰입), 없으면 null.
     * {@link FocusMetrics#timeline} 을 칸 길이와 시작 시각을 정할 수 있게 일반화한 것이다.
     */
    public static List<FocusMetrics.Cell> cells(List<Frame> frames, Instant start, Duration cellSize, int count) {
        List<Map<FrameState, Integer>> counts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            counts.add(new EnumMap<>(FrameState.class));
        }
        long size = cellSize.toMillis();
        for (Frame f : frames) {
            if (f.at().isBefore(start)) {
                continue;
            }
            long idx = Duration.between(start, f.at()).toMillis() / size;
            if (idx >= count) {
                continue;
            }
            counts.get((int) idx).merge(f.state(), 1, Integer::sum);
        }
        List<FocusMetrics.Cell> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(new FocusMetrics.Cell(start.plus(cellSize.multipliedBy(i)), dominant(counts.get(i))));
        }
        return out;
    }

    /**
     * 3분류 칸(학생 시간대별 몰입도): 칸 안 프레임을 몰입·의심(판단 불가)·비몰입(엎드림·폰·이탈)으로 세어 가장 많은 묶음을 고른다
     * (동률이면 비몰입 → 의심 → 몰입). 대표 상태는 몰입이면 FOCUSED, 의심이면 UNDETERMINED, 비몰입이면 그 안에서 가장 많은 상태.
     * 프레임이 없으면 null(결측).
     */
    public static List<FocusMetrics.Cell> groupedCells(List<Frame> frames, Instant start, Duration cellSize, int count) {
        List<Map<FrameState, Integer>> counts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            counts.add(new EnumMap<>(FrameState.class));
        }
        long size = cellSize.toMillis();
        for (Frame f : frames) {
            if (f.at().isBefore(start)) {
                continue;
            }
            long idx = Duration.between(start, f.at()).toMillis() / size;
            if (idx < count) {
                counts.get((int) idx).merge(f.state(), 1, Integer::sum);
            }
        }
        List<FocusMetrics.Cell> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Map<FrameState, Integer> c = counts.get(i);
            int focus = c.getOrDefault(FrameState.FOCUSED, 0);
            int suspect = c.getOrDefault(FrameState.UNDETERMINED, 0);
            int non = c.getOrDefault(FrameState.ABSENCE, 0) + c.getOrDefault(FrameState.PHONE_USAGE, 0)
                    + c.getOrDefault(FrameState.LYING_DOWN, 0);
            FrameState state;
            if (focus + suspect + non == 0) {
                state = null;
            } else if (non >= suspect && non >= focus) {
                Map<FrameState, Integer> only = new EnumMap<>(FrameState.class);
                for (FrameState s : List.of(FrameState.ABSENCE, FrameState.PHONE_USAGE, FrameState.LYING_DOWN)) {
                    only.put(s, c.getOrDefault(s, 0));
                }
                state = dominant(only);
            } else if (suspect >= focus) {
                state = FrameState.UNDETERMINED;
            } else {
                state = FrameState.FOCUSED;
            }
            out.add(new FocusMetrics.Cell(start.plus(cellSize.multipliedBy(i)), state));
        }
        return out;
    }

    /** 서울 기준 학습일 [00:00, 다음날 00:00) */
    public static Instant[] dayRange(LocalDate date) {
        return new Instant[] {date.atStartOfDay(ZONE).toInstant(), date.plusDays(1).atStartOfDay(ZONE).toInstant()};
    }

    /** 구간 [a1, a2) 와 [b1, b2) 가 겹치는 초 */
    public static long overlapSeconds(Instant a1, Instant a2, Instant b1, Instant b2) {
        Instant s = a1.isAfter(b1) ? a1 : b1;
        Instant e = a2.isBefore(b2) ? a2 : b2;
        return e.isAfter(s) ? Duration.between(s, e).toSeconds() : 0;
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
