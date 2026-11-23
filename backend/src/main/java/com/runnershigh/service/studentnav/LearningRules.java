package com.runnershigh.service.studentnav;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 학생 학습 내비게이션 규칙(SPEC-017, 데이터·알고리즘 설계 §6·§7). Spring·DB 의존 없는 결정적 계산이다.
 * 같은 입력이면 항상 같은 결과를 돌려준다.
 */
public final class LearningRules {

    private LearningRules() {
    }

    // ---- §6.2 학습 속도·예상 완료시간 ----

    /** 진도 구간: 수량 증가분과 그 사이 해당 계획의 순공시간 */
    public record PaceSample(String planId, String subjectId, String unit, int deltaAmount, long netSeconds, Instant at) {
    }

    /** 단위당 순공시간(초) 추정: 가중 중앙값과 25·75 백분위 */
    public record Pace(double median, double low, double high, int samples) {
    }

    public static final long MIN_INTERVAL_SECONDS = 60;
    public static final long MAX_INTERVAL_SECONDS = 3 * 3600;
    public static final double HALF_LIFE_DAYS = 7;
    public static final int MIN_SAMPLES = 3;

    /** 유효 구간(Δq>0, 1분 ≤ Δt ≤ 3시간)만, 최근일수록 큰 가중치(반감기 7일). 구간이 3개 미만이면 empty */
    public static Optional<Pace> pace(List<PaceSample> samples, Instant now) {
        List<double[]> vw = new ArrayList<>();
        for (PaceSample s : samples) {
            if (s.deltaAmount() <= 0 || s.netSeconds() < MIN_INTERVAL_SECONDS || s.netSeconds() > MAX_INTERVAL_SECONDS) {
                continue;
            }
            double ageDays = Math.max(0, Duration.between(s.at(), now).toMinutes() / 1440.0);
            vw.add(new double[] {(double) s.netSeconds() / s.deltaAmount(), Math.pow(0.5, ageDays / HALF_LIFE_DAYS)});
        }
        if (vw.size() < MIN_SAMPLES) {
            return Optional.empty();
        }
        return Optional.of(new Pace(weightedQuantile(vw, 0.5), weightedQuantile(vw, 0.25), weightedQuantile(vw, 0.75),
                vw.size()));
    }

    /** 가중 분위수: 값 순으로 누적 가중치가 q × 전체를 처음 넘는 값 */
    static double weightedQuantile(List<double[]> valueWeights, double q) {
        List<double[]> sorted = new ArrayList<>(valueWeights);
        sorted.sort(Comparator.comparingDouble(a -> a[0]));
        double total = sorted.stream().mapToDouble(a -> a[1]).sum();
        double acc = 0;
        for (double[] a : sorted) {
            acc += a[1];
            if (acc >= q * total - 1e-12) {
                return a[0];
            }
        }
        return sorted.get(sorted.size() - 1)[0];
    }

    /** 예상 완료 추정 근거 */
    public enum EtaBasis { PLAN, SUBJECT, INITIAL, NONE }

    /** 예상 순공시간(초) 범위 */
    public record Eta(EtaBasis basis, Long seconds, Long lowSeconds, Long highSeconds) {
        public static final Eta NONE = new Eta(EtaBasis.NONE, null, null, null);
    }

    /**
     * 데이터 단계(설계 §6.2 표): 이 계획 구간 3개 이상 → PLAN, 같은 과목·단위 3개 이상 → SUBJECT,
     * 학생이 적은 예상 소요시간 → INITIAL(남은 비율만큼), 그 밖 → NONE. 남은 수량이 0 이면 0초.
     */
    public static Eta eta(String planId, String subjectId, String unit, Integer target, int completed, Integer expectedMinutes,
                          List<PaceSample> history, Instant now) {
        if (target == null) {
            return expectedMinutes == null ? Eta.NONE
                    : new Eta(EtaBasis.INITIAL, expectedMinutes * 60L, expectedMinutes * 60L, expectedMinutes * 60L);
        }
        int remaining = Math.max(0, target - completed);
        if (remaining == 0) {
            return new Eta(EtaBasis.PLAN, 0L, 0L, 0L);
        }
        Optional<Pace> own = pace(history.stream().filter(s -> planId.equals(s.planId())).toList(), now);
        if (own.isPresent()) {
            return of(EtaBasis.PLAN, own.get(), remaining);
        }
        if (subjectId != null && unit != null) {
            Optional<Pace> same = pace(history.stream()
                    .filter(s -> subjectId.equals(s.subjectId()) && unit.equals(s.unit())).toList(), now);
            if (same.isPresent()) {
                return of(EtaBasis.SUBJECT, same.get(), remaining);
            }
        }
        if (expectedMinutes != null) {
            long sec = Math.round(expectedMinutes * 60.0 * remaining / target);
            return new Eta(EtaBasis.INITIAL, sec, sec, sec);
        }
        return Eta.NONE;
    }

    private static Eta of(EtaBasis basis, Pace p, int remaining) {
        return new Eta(basis, Math.round(p.median() * remaining), Math.round(p.low() * remaining),
                Math.round(p.high() * remaining));
    }

    /** 예정 휴식 = floor(예상 순공 / L) × B */
    public static long plannedBreakSeconds(long studySeconds, int blockMinutes, int breakMinutes) {
        if (blockMinutes <= 0) {
            return 0;
        }
        return (studySeconds / (blockMinutes * 60L)) * breakMinutes * 60L;
    }

    // ---- §7.1 개인 블록 길이 ----

    public static final int DEFAULT_BLOCK_MINUTES = 50;

    /** L = clamp(1.1 × 중앙값(세션별 최장 연속 몰입), 25, 90) 분, 5분 단위. 세션 3개 미만이면 50분 */
    public static int blockMinutes(List<Long> sessionLongestStreakSeconds) {
        List<Long> v = sessionLongestStreakSeconds.stream().filter(x -> x > 0).sorted().toList();
        if (v.size() < 3) {
            return DEFAULT_BLOCK_MINUTES;
        }
        double median = v.size() % 2 == 1 ? v.get(v.size() / 2) : (v.get(v.size() / 2 - 1) + v.get(v.size() / 2)) / 2.0;
        long rounded = Math.round(1.1 * median / 60.0 / 5.0) * 5;
        return (int) Math.max(25, Math.min(90, rounded));
    }

    /** B = clamp(round(L / 6), 5, 15) 분 */
    public static int breakMinutes(int blockMinutes) {
        return (int) Math.max(5, Math.min(15, Math.round(blockMinutes / 6.0)));
    }

    // ---- §6.1 과거 경향 ----

    public static final double TENDENCY_ALPHA = 90;
    public static final int TENDENCY_MIN_DAYS = 3;
    public static final long TENDENCY_MIN_FRAMES = 90;

    /** 축소 추정 p̂ = (k + α·p̄)/(n + α) */
    public static double shrink(long focused, long determinate, double overall, double alpha) {
        return (focused + alpha * overall) / (determinate + alpha);
    }

    /** 표시 조건: 서로 다른 날 3일 이상, 판정 가능 프레임 90 이상 */
    public static boolean tendencyVisible(int observedDays, long determinate) {
        return observedDays >= TENDENCY_MIN_DAYS && determinate >= TENDENCY_MIN_FRAMES;
    }

    // ---- §7.3 휴식 제안 ----

    public enum BreakTrigger { TIME, DROP }

    public static final Duration SUGGEST_COOLDOWN = Duration.ofMinutes(20);

    /**
     * 조건 A: 마지막 휴식 뒤 순공 ≥ L. 조건 B: 최근 20분 몰입률 ≤ 기준 − 0.20, 최근 20분 커버리지 ≥ 0.6, 세션 경과 ≥ 30분.
     * 휴식 중이거나 마지막 제안 응답 뒤 20분 안이면 제안하지 않는다.
     */
    public static Optional<BreakTrigger> breakSuggestion(boolean onBreak, long netSinceBreakSeconds, int blockMinutes,
                                                         Double recentRate, Double recentCoverage, Double baseRate,
                                                         long sessionElapsedSeconds, Instant lastDecisionAt, Instant now) {
        if (onBreak) {
            return Optional.empty();
        }
        if (lastDecisionAt != null && Duration.between(lastDecisionAt, now).compareTo(SUGGEST_COOLDOWN) < 0) {
            return Optional.empty();
        }
        if (netSinceBreakSeconds >= blockMinutes * 60L) {
            return Optional.of(BreakTrigger.TIME);
        }
        if (recentRate != null && baseRate != null && recentCoverage != null && recentCoverage >= 0.6
                && sessionElapsedSeconds >= 30 * 60 && recentRate <= baseRate - 0.20) {
            return Optional.of(BreakTrigger.DROP);
        }
        return Optional.empty();
    }

    // ---- §7.2 오늘의 루틴 ----

    public record Window(LocalTime start, LocalTime end) {
    }

    public record Task(String planId, String subjectId, String title, int difficulty, long minutes) {
    }

    public enum BlockType { STUDY, BREAK, REVIEW }

    public record Block(String planId, String subjectId, Instant startsAt, Instant endsAt, BlockType type, String label) {
    }

    public static final String LABEL_GOLDEN = "집중이 가장 잘 되는 시간대에 배치했어요";
    public static final String LABEL_DEFAULT = "기본 순서로 배치했어요";
    public static final String LABEL_REVIEW = "복습·암기 권장";
    public static final String LABEL_BREAK = "짧은 휴식";
    public static final String LABEL_LONG_BREAK = "긴 휴식";

    private record Slot(int index, Instant start, Instant end, Instant breakEnd, double score, boolean hasData) {
    }

    /**
     * 결정적 탐욕 배치: 가능 시간을 (L + 휴식) 슬롯으로 자르고(창마다 2블록째 뒤 긴 휴식 2B), 슬롯 점수 = 시작 시각의 과거 경향
     * (없으면 개인 평균). 어려운 계획부터 점수 높은 슬롯에 배치(예상 시간이 L 보다 길면 여러 슬롯), 남는 슬롯 중 점수가
     * 중앙값 이하인 슬롯은 복습 블록, 나머지는 비운다.
     */
    public static List<Block> routine(LocalDate date, ZoneId zone, List<Window> windows, List<Task> tasks,
                                      Map<Integer, Double> hourTendency, double overall, int blockMinutes, int breakMinutes) {
        List<Slot> slots = new ArrayList<>();
        int idx = 0;
        List<Window> sortedWindows = new ArrayList<>(windows);
        sortedWindows.sort(Comparator.comparing(Window::start));
        for (Window w : sortedWindows) {
            Instant t = date.atTime(w.start()).atZone(zone).toInstant();
            Instant end = date.atTime(w.end()).atZone(zone).toInstant();
            int inWindow = 0;
            while (!t.plus(Duration.ofMinutes(blockMinutes)).isAfter(end)) {
                Instant studyEnd = t.plus(Duration.ofMinutes(blockMinutes));
                inWindow++;
                int b = inWindow % 2 == 0 ? breakMinutes * 2 : breakMinutes;
                Instant breakEnd = studyEnd.plus(Duration.ofMinutes(b));
                if (breakEnd.isAfter(end)) {
                    breakEnd = end;
                }
                Double tend = hourTendency.get(t.atZone(zone).getHour());
                slots.add(new Slot(idx++, t, studyEnd, breakEnd, tend == null ? overall : tend, tend != null));
                t = breakEnd;
            }
        }
        if (slots.isEmpty()) {
            return List.of();
        }
        List<Slot> ranked = new ArrayList<>(slots);
        ranked.sort(Comparator.comparingDouble((Slot s) -> -s.score()).thenComparing(Slot::index));
        int goldenCount = Math.max(1, slots.size() / 3);
        Set<Integer> golden = new HashSet<>();
        for (int i = 0; i < goldenCount && i < ranked.size(); i++) {
            if (ranked.get(i).hasData()) {
                golden.add(ranked.get(i).index());
            }
        }
        List<Task> ordered = new ArrayList<>(tasks);
        ordered.sort(Comparator.comparingInt((Task x) -> -x.difficulty()).thenComparingLong(x -> -x.minutes())
                .thenComparing(Task::planId));
        Task[] assigned = new Task[slots.size()];
        int cursor = 0;
        for (Task task : ordered) {
            long need = Math.max(1, (task.minutes() + blockMinutes - 1) / blockMinutes);
            for (int n = 0; n < need && cursor < ranked.size(); n++) {
                assigned[ranked.get(cursor++).index()] = task;
            }
        }
        double[] scores = slots.stream().mapToDouble(Slot::score).sorted().toArray();
        double median = scores[(scores.length - 1) / 2];
        List<Block> out = new ArrayList<>();
        for (Slot s : slots) {
            Task task = assigned[s.index()];
            if (task != null) {
                out.add(new Block(task.planId(), task.subjectId(), s.start(), s.end(), BlockType.STUDY,
                        golden.contains(s.index()) ? LABEL_GOLDEN : LABEL_DEFAULT));
            } else if (s.score() <= median) {
                out.add(new Block(null, null, s.start(), s.end(), BlockType.REVIEW, LABEL_REVIEW));
            } else {
                continue;
            }
            if (s.breakEnd().isAfter(s.end())) {
                boolean longBreak = Duration.between(s.end(), s.breakEnd()).toMinutes() > breakMinutes;
                out.add(new Block(null, null, s.end(), s.breakEnd(), BlockType.BREAK,
                        longBreak ? LABEL_LONG_BREAK : LABEL_BREAK));
            }
        }
        return out;
    }

    // ---- §7.4 습관 카드 ----

    public record Habit(String rule, String message, String evidence) {
    }

    /** 2시간 블록 몰입 집계(주간 합계). hour = 블록 시작 시각, days = 관측한 날 수 */
    public record HourBlock(int hour, long focused, long determinate, int days) {
    }

    /**
     * 주간 습관 카드. 관측 3일 미만이면 "데이터 부족" 한 장. 골든타임(평균 +10%p, 3일 이상), 저녁 저하(20시 블록부터 −15%p),
     * 연속 몰입(지난주 대비 중앙값).
     */
    public static List<Habit> habits(int observedDays, List<HourBlock> blocks, Long streakMedianThisWeek,
                                     Long streakMedianLastWeek) {
        if (observedDays < 3) {
            return List.of(new Habit("NOT_ENOUGH_DATA", "기록이 쌓이면 제안을 보여 드려요", "이번 주 관측 " + observedDays + "일"));
        }
        List<Habit> out = new ArrayList<>();
        long f = blocks.stream().mapToLong(HourBlock::focused).sum();
        long d = blocks.stream().mapToLong(HourBlock::determinate).sum();
        if (d > 0) {
            double mean = (double) f / d;
            blocks.stream()
                    .filter(b -> b.days() >= 3 && b.determinate() >= 15 && (double) b.focused() / b.determinate() >= mean + 0.10)
                    .max(Comparator.comparingDouble((HourBlock b) -> (double) b.focused() / b.determinate())
                            .thenComparing(HourBlock::hour, Comparator.reverseOrder()))
                    .ifPresent(b -> out.add(new Habit("GOLDEN_TIME",
                            String.format("%d~%d시 집중도가 가장 높아요", b.hour(), b.hour() + 2),
                            String.format("몰입률 %d%% (주간 평균 %d%%)", pct((double) b.focused() / b.determinate()), pct(mean)))));
            long ef = 0;
            long ed = 0;
            long bf = 0;
            long bd = 0;
            for (HourBlock b : blocks) {
                if (b.hour() >= 20) {
                    ef += b.focused();
                    ed += b.determinate();
                } else {
                    bf += b.focused();
                    bd += b.determinate();
                }
            }
            if (ed >= 15 && bd >= 15 && (double) ef / ed <= (double) bf / bd - 0.15) {
                out.add(new Habit("EVENING_DROP", "저녁 8시 이후 집중이 떨어져요. 가벼운 복습이나 휴식으로 리듬을 조절해 보세요",
                        String.format("저녁 %d%% · 그 전 %d%%", pct((double) ef / ed), pct((double) bf / bd))));
            }
        }
        if (streakMedianThisWeek != null && streakMedianThisWeek > 0) {
            long m = Math.round(streakMedianThisWeek / 60.0);
            String trend = streakMedianLastWeek == null ? ""
                    : streakMedianThisWeek >= streakMedianLastWeek ? " (지난주보다 늘었어요)" : " (지난주보다 줄었어요)";
            long target = Math.min(90, Math.max(m + 10, 25));
            out.add(new Habit("STREAK", String.format("지금은 %d분 집중이 가장 좋아요. 최대 %d분까지 시도해 보세요", m, target),
                    "연속 몰입 중앙값 " + m + "분" + trend));
        }
        return out;
    }

    private static int pct(double r) {
        return (int) Math.round(r * 100);
    }
}
