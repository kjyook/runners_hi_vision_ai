package com.runnershigh.supervisor.classroom;

import static com.runnershigh.supervisor.metrics.FocusMetrics.FrameState.ABSENCE;
import static com.runnershigh.supervisor.metrics.FocusMetrics.FrameState.FOCUSED;
import static com.runnershigh.supervisor.metrics.FocusMetrics.FrameState.LYING_DOWN;
import static com.runnershigh.supervisor.metrics.FocusMetrics.FrameState.PHONE_USAGE;
import static com.runnershigh.supervisor.metrics.FocusMetrics.FrameState.UNDETERMINED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.runnershigh.supervisor.metrics.FocusMetrics;
import com.runnershigh.supervisor.metrics.FocusMetrics.Cell;
import com.runnershigh.supervisor.metrics.FocusMetrics.Frame;
import com.runnershigh.supervisor.metrics.FocusMetrics.FrameState;
import com.runnershigh.supervisor.monitoring.engine.Categories;
import com.runnershigh.supervisor.monitoring.engine.FrameStatus;
import com.runnershigh.supervisor.monitoring.engine.Observation;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** SPEC-015 AC-01: 감독관 화면 집계 — 결측은 0% 가 아니라 null, 판단 불가는 분모에서 뺀다. */
class FocusMetricsTest {

    static final Instant T0 = Instant.parse("2026-11-22T05:00:00Z");
    static final Duration GAP = Duration.ofSeconds(60);
    static final Duration STEP = Duration.ofSeconds(20);

    /** 0초부터 20초 간격으로 주어진 상태의 프레임 */
    static List<Frame> seq(FrameState... states) {
        List<Frame> out = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            out.add(new Frame(T0.plusSeconds(20L * i), states[i]));
        }
        return out;
    }

    static FrameState[] repeat(FrameState s, int n) {
        FrameState[] a = new FrameState[n];
        Arrays.fill(a, s);
        return a;
    }

    @Test
    void 프레임_상태는_판정_엔진_해석을_따른다() {
        assertEquals(FOCUSED, FocusMetrics.stateOf(FrameStatus.OK, new Categories(true, false, false, true, true)));
        assertEquals(ABSENCE, FocusMetrics.stateOf(FrameStatus.OK, new Categories(false, true, true, false, false)));
        assertEquals(PHONE_USAGE, FocusMetrics.stateOf(FrameStatus.OK, new Categories(true, true, true, false, true)));
        assertEquals(LYING_DOWN, FocusMetrics.stateOf(FrameStatus.OK, new Categories(true, true, false, false, false)));
        assertEquals(UNDETERMINED, FocusMetrics.stateOf(FrameStatus.OK, new Categories(true, false, false, false, false)), "애매(손 미검출)");
        assertEquals(UNDETERMINED, FocusMetrics.stateOf(FrameStatus.OK, new Categories(Observation.YES, Observation.NO,
                Observation.UNKNOWN, Observation.NO, Observation.YES)), "unknown");
        assertEquals(UNDETERMINED, FocusMetrics.stateOf(FrameStatus.UNAVAILABLE, null));
    }

    @Test
    void 몰입률은_판단_불가를_빼고_데이터가_부족하면_null() {
        Instant to = T0.plus(Duration.ofMinutes(10));
        // 10분 = 예상 30장, 절반(15장) 이상 판정 가능해야 한다
        List<Frame> enough = new ArrayList<>(seq(repeat(FOCUSED, 12)));
        enough.addAll(seq(repeat(PHONE_USAGE, 4)).stream().map(f -> new Frame(f.at().plusSeconds(240), f.state())).toList());
        enough.addAll(seq(repeat(UNDETERMINED, 10)).stream().map(f -> new Frame(f.at().plusSeconds(320), f.state())).toList());
        assertEquals(12.0 / 16.0, FocusMetrics.focusRate(enough, T0, to, STEP), 1e-9);

        List<Frame> sparse = seq(repeat(FOCUSED, 10)); // 10장뿐 → 데이터 부족
        assertNull(FocusMetrics.focusRate(sparse, T0, to, STEP));
        assertNull(FocusMetrics.focusRate(List.of(), T0, to, STEP), "결측은 0% 가 아니다");
        assertNull(FocusMetrics.average(Arrays.asList(null, null)));
        assertEquals(0.5, FocusMetrics.average(Arrays.asList(0.4, null, 0.6)), 1e-9);
    }

    @Test
    void 연속_몰입은_비몰입이나_긴_간격에서_끊기고_판단_불가는_건너뛴다() {
        List<Frame> f = seq(FOCUSED, PHONE_USAGE, FOCUSED, FOCUSED, UNDETERMINED, FOCUSED); // 40~100초 몰입
        Instant now = T0.plusSeconds(110);
        assertEquals(60, FocusMetrics.currentStreakSeconds(f, now, GAP));
        assertEquals(0, FocusMetrics.currentStreakSeconds(f, T0.plusSeconds(200), GAP), "마지막 프레임이 60초보다 오래됨");
        assertEquals(0, FocusMetrics.currentStreakSeconds(seq(FOCUSED, ABSENCE), T0.plusSeconds(25), GAP));

        List<Frame> gap = new ArrayList<>(seq(FOCUSED, FOCUSED));
        gap.add(new Frame(T0.plusSeconds(200), FOCUSED)); // 180초 간격
        gap.add(new Frame(T0.plusSeconds(220), FOCUSED));
        assertEquals(20, FocusMetrics.currentStreakSeconds(gap, T0.plusSeconds(225), GAP));
        assertEquals(20, FocusMetrics.longestStreakSeconds(gap, GAP));
        assertEquals(60, FocusMetrics.longestStreakSeconds(f, GAP));
    }

    @Test
    void 공부시간과_몰입시간은_60초_이하_간격만_더한다() {
        List<Frame> f = new ArrayList<>(seq(FOCUSED, FOCUSED, PHONE_USAGE, FOCUSED)); // 간격 20초 ×3
        f.add(new Frame(T0.plusSeconds(600), FOCUSED)); // 540초 간격 → 제외
        assertEquals(60, FocusMetrics.studySeconds(f, GAP));
        assertEquals(40, FocusMetrics.focusedSeconds(f, GAP), "앞 프레임이 몰입인 간격만");
    }

    @Test
    void 이탈_횟수는_기준_이상_지속된_자리_비움만_센다() {
        assertEquals(2, FocusMetrics.absenceCount(List.of(Duration.ofSeconds(119), Duration.ofSeconds(120),
                Duration.ofSeconds(300)), Duration.ofSeconds(120)));
    }

    @Test
    void 타임라인은_1분_칸의_다수_상태이고_빈_칸은_결측() {
        List<Frame> f = List.of(
                new Frame(T0, FOCUSED), new Frame(T0.plusSeconds(20), PHONE_USAGE), new Frame(T0.plusSeconds(40), PHONE_USAGE),
                new Frame(T0.plusSeconds(60), FOCUSED), new Frame(T0.plusSeconds(80), ABSENCE)); // 2분째 동률 → 이탈 우선
        List<Cell> cells = FocusMetrics.timeline(f, T0.plusSeconds(150), 4);
        assertEquals(4, cells.size());
        assertNull(cells.get(0).state());
        assertEquals(PHONE_USAGE, cells.get(1).state());
        assertEquals(ABSENCE, cells.get(2).state());
        assertNull(cells.get(3).state());
        assertEquals(T0.minusSeconds(60), cells.get(0).start());
    }

    @Test
    void 시간대별_몰입률은_구간마다_계산하고_없으면_null() {
        Instant dayStart = Instant.parse("2026-11-21T15:00:00Z"); // 11-22 00:00 KST
        List<Frame> f = new ArrayList<>();
        for (int i = 0; i < 200; i++) { // 08~10시 구간에 200장(절반 기준 180장 이상), 75% 몰입
            f.add(new Frame(dayStart.plus(Duration.ofHours(8)).plusSeconds(20L * i), i % 4 == 0 ? LYING_DOWN : FOCUSED));
        }
        List<FocusMetrics.Bucket> b = FocusMetrics.buckets(f, dayStart, 8, 22, 2, STEP);
        assertEquals(7, b.size());
        assertEquals(8, b.get(0).hour());
        assertEquals(0.75, b.get(0).focusRate(), 1e-9);
        assertNull(b.get(1).focusRate());
    }

    @Test
    void 상태_라벨은_학습_중_여부와_판정과_최근_프레임으로_정한다() {
        assertEquals("INACTIVE", ClassroomStatsService.label(false, null, seq(FOCUSED)));
        assertEquals("CHECK_NEEDED", ClassroomStatsService.label(true,
                com.runnershigh.supervisor.monitoring.engine.MonitoringStatus.CHECK_REQUIRED, seq(FOCUSED)));
        assertEquals("LYING_DOWN", ClassroomStatsService.label(true,
                com.runnershigh.supervisor.monitoring.engine.MonitoringStatus.FOCUSED, seq(FOCUSED, LYING_DOWN)));
        assertEquals("CHECK_NEEDED", ClassroomStatsService.label(true,
                com.runnershigh.supervisor.monitoring.engine.MonitoringStatus.FOCUSED, seq(UNDETERMINED)));
        assertNull(ClassroomStatsService.label(true, com.runnershigh.supervisor.monitoring.engine.MonitoringStatus.FOCUSED, List.of()));
    }
}
