package com.runnershigh.service.studentnav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.runnershigh.service.studentnav.LearningRules.Block;
import com.runnershigh.service.studentnav.LearningRules.BlockType;
import com.runnershigh.service.studentnav.LearningRules.BreakTrigger;
import com.runnershigh.service.studentnav.LearningRules.Eta;
import com.runnershigh.service.studentnav.LearningRules.EtaBasis;
import com.runnershigh.service.studentnav.LearningRules.Habit;
import com.runnershigh.service.studentnav.LearningRules.HourBlock;
import com.runnershigh.service.studentnav.LearningRules.PaceSample;
import com.runnershigh.service.studentnav.LearningRules.Task;
import com.runnershigh.service.studentnav.LearningRules.Window;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** SPEC-017 AC-06: ETA 데이터 단계·블록 길이·휴식 제안·루틴(같은 입력 같은 결과)·습관 카드. 예시는 데이터·알고리즘 설계 §6·§7. */
class LearningRulesTest {

    static final Instant NOW = Instant.parse("2026-11-22T05:00:00Z");
    static final ZoneId Z = StudyMetrics.ZONE;

    static PaceSample s(int plan, int dq, double minutesPerUnit) {
        return new PaceSample(String.valueOf(plan), "3", "PROBLEM", dq, Math.round(dq * minutesPerUnit * 60), NOW.minusSeconds(600));
    }

    @Test
    void 예상_완료는_데이터_단계를_따른다() {
        // 설계 예시: 구간 pace [3.2, 2.8, 3.6, 3.0] 분/문제, 남은 15문제 → 중앙값 3.0~3.2 사이 값 × 15
        List<PaceSample> h = List.of(s(1, 5, 3.2), s(1, 5, 2.8), s(1, 5, 3.6), s(1, 5, 3.0));
        Eta own = LearningRules.eta("1", "3", "PROBLEM", 30, 15, null, h, NOW);
        assertEquals(EtaBasis.PLAN, own.basis());
        assertEquals(Math.round(3.0 * 60 * 15), own.seconds(), "가중치가 같으면 아래쪽 중앙값(3.0)");
        assertTrue(own.lowSeconds() <= own.seconds() && own.seconds() <= own.highSeconds());

        Eta subject = LearningRules.eta("2", "3", "PROBLEM", 20, 0, 90, h, NOW);
        assertEquals(EtaBasis.SUBJECT, subject.basis(), "이 계획 기록이 없으면 같은 과목·단위");

        Eta initial = LearningRules.eta("2", "9", "PAGE", 20, 5, 60, h, NOW);
        assertEquals(EtaBasis.INITIAL, initial.basis());
        assertEquals(45 * 60L, initial.seconds(), "예상 60분 × 남은 15/20");

        assertEquals(EtaBasis.NONE, LearningRules.eta("2", "9", "PAGE", 20, 5, null, h, NOW).basis());
        assertEquals(0L, LearningRules.eta("1", "3", "PROBLEM", 30, 30, null, h, NOW).seconds(), "다 했으면 0");
        // 너무 짧거나(1분 미만) 긴(3시간 초과) 구간은 버린다 → 2개만 남아 부족
        List<PaceSample> noisy = List.of(s(1, 5, 3.0), s(1, 5, 3.0), new PaceSample("1", "3", "PROBLEM", 5, 30, NOW),
                new PaceSample("1", "3", "PROBLEM", 1, 4 * 3600, NOW));
        assertTrue(LearningRules.pace(noisy, NOW).isEmpty());
        assertEquals(10 * 60L, LearningRules.plannedBreakSeconds(110 * 60, 50, 5), "110분 → 50분 블록 2개 → 휴식 2번");
    }

    @Test
    void 블록_길이와_휴식_길이() {
        assertEquals(50, LearningRules.blockMinutes(List.of(1800L, 2400L)), "3일 미만은 기본 50분");
        assertEquals(45, LearningRules.blockMinutes(List.of(1800L, 2400L, 3000L)), "1.1 × 40분 = 44 → 45");
        assertEquals(25, LearningRules.blockMinutes(List.of(300L, 400L, 500L)));
        assertEquals(90, LearningRules.blockMinutes(List.of(9000L, 9000L, 9000L)));
        assertEquals(8, LearningRules.breakMinutes(50));
        assertEquals(5, LearningRules.breakMinutes(25));
        assertEquals(15, LearningRules.breakMinutes(90));
    }

    @Test
    void 휴식_제안_조건과_재표시_간격() {
        assertEquals(Optional.of(BreakTrigger.TIME),
                LearningRules.breakSuggestion(false, 50 * 60, 50, 0.9, 0.9, 0.9, 50 * 60, null, NOW));
        assertEquals(Optional.of(BreakTrigger.DROP),
                LearningRules.breakSuggestion(false, 20 * 60, 50, 0.58, 0.8, 0.86, 40 * 60, null, NOW));
        assertTrue(LearningRules.breakSuggestion(false, 20 * 60, 50, 0.58, 0.5, 0.86, 40 * 60, null, NOW).isEmpty(),
                "커버리지 0.6 미만이면 저하로 보지 않음");
        assertTrue(LearningRules.breakSuggestion(false, 20 * 60, 50, 0.58, 0.8, 0.86, 20 * 60, null, NOW).isEmpty(),
                "세션 30분 전에는 저하 제안 없음");
        assertTrue(LearningRules.breakSuggestion(false, 60 * 60, 50, null, null, null, 60 * 60, NOW.minusSeconds(600), NOW)
                .isEmpty(), "응답 뒤 20분 안에는 다시 제안하지 않음");
        assertTrue(LearningRules.breakSuggestion(true, 60 * 60, 50, null, null, null, 60 * 60, null, NOW).isEmpty(), "휴식 중");
    }

    @Test
    void 루틴은_어려운_계획을_경향이_높은_시간에_두고_같은_입력이면_같다() {
        LocalDate day = LocalDate.parse("2026-11-23");
        List<Window> windows = List.of(new Window(LocalTime.of(9, 0), LocalTime.of(12, 0)),
                new Window(LocalTime.of(19, 0), LocalTime.of(21, 0)));
        List<Task> tasks = List.of(new Task("10", "1", "영어 단어", 1, 40), new Task("11", "3", "수학", 3, 90));
        Map<Integer, Double> tend = Map.of(9, 0.6, 10, 0.55, 19, 0.9, 20, 0.85);
        List<Block> a = LearningRules.routine(day, Z, windows, tasks, tend, 0.7, 50, 8);
        List<Block> b = LearningRules.routine(day, Z, windows, tasks, tend, 0.7, 50, 8);
        assertEquals(a, b);
        List<Block> study = a.stream().filter(x -> x.type() == BlockType.STUDY).toList();
        assertEquals(3, study.size(), "수학 90분 → 2블록, 영어 40분 → 1블록");
        List<Block> math = study.stream().filter(x -> "11".equals(x.planId())).toList();
        assertEquals(2, math.size());
        assertTrue(math.stream().allMatch(x -> x.startsAt().atZone(Z).getHour() >= 19), "가장 높은 19·20시에 수학");
        assertEquals(LearningRules.LABEL_GOLDEN, math.get(0).label());
        assertTrue(a.stream().anyMatch(x -> x.type() == BlockType.BREAK), "공부 블록 뒤 휴식");
        assertTrue(LearningRules.routine(day, Z, List.of(), tasks, tend, 0.7, 50, 8).isEmpty(), "가능 시간 없음");
        // 경향 데이터가 없으면 골든타임 라벨을 붙이지 않는다
        List<Block> plain = LearningRules.routine(day, Z, windows, tasks, Map.of(), 0.7, 50, 8);
        assertTrue(plain.stream().filter(x -> x.type() == BlockType.STUDY).allMatch(x -> LearningRules.LABEL_DEFAULT.equals(x.label())));
    }

    @Test
    void 습관_카드() {
        List<Habit> few = LearningRules.habits(2, List.of(), null, null);
        assertEquals("NOT_ENOUGH_DATA", few.get(0).rule());
        List<HourBlock> blocks = List.of(new HourBlock(8, 300, 500, 4), new HourBlock(14, 350, 500, 4),
                new HourBlock(20, 450, 500, 4), new HourBlock(22, 150, 400, 3));
        List<Habit> h = LearningRules.habits(5, blocks, 35 * 60L, 30 * 60L);
        assertEquals("GOLDEN_TIME", h.get(0).rule());
        assertTrue(h.get(0).message().startsWith("20~22시"));
        assertTrue(h.stream().anyMatch(x -> x.rule().equals("STREAK") && x.message().contains("35분")));
        assertTrue(h.stream().noneMatch(x -> x.rule().equals("EVENING_DROP")), "20시 이후 66% vs 그 전 65% → 저하 아님");
    }
}
