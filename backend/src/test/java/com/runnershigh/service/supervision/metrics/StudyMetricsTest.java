package com.runnershigh.service.supervision.metrics;

import static com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState.ABSENCE;
import static com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState.FOCUSED;
import static com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState.LYING_DOWN;
import static com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState.PHONE_USAGE;
import static com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState.UNDETERMINED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.runnershigh.service.supervision.metrics.FocusMetrics.Cell;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import com.runnershigh.service.supervision.metrics.StudyMetrics.Counts;
import com.runnershigh.service.supervision.metrics.StudyMetrics.SessionFrame;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** SPEC-005 AC-01: 학생 지표 확장(세션 경계·커버리지·상태별 시간·N분 칸·자정 경계). 정의는 데이터·알고리즘 설계 §3·§4. */
class StudyMetricsTest {

    static final Instant T0 = Instant.parse("2026-11-22T04:00:00Z"); // 13:00 KST
    static final Duration GAP = Duration.ofSeconds(60);
    static final Duration STEP = Duration.ofSeconds(20);

    static Frame f(long sec, FrameState s) {
        return new Frame(T0.plusSeconds(sec), s);
    }

    @Test
    void 상태별_시간은_앞_프레임_상태로_배분하고_긴_간격은_결측() {
        // 설계 §3.5 예시: 몰입·몰입·폰·몰입 후 240초 간격
        List<Frame> fs = List.of(f(0, FOCUSED), f(20, FOCUSED), f(40, PHONE_USAGE), f(60, FOCUSED), f(300, FOCUSED));
        Map<FrameState, Long> t = StudyMetrics.stateSeconds(fs, T0, T0.plusSeconds(3600), GAP);
        assertEquals(40, t.get(FOCUSED));
        assertEquals(20, t.get(PHONE_USAGE));
        assertEquals(0, t.get(ABSENCE));
        assertEquals(60, t.values().stream().mapToLong(Long::longValue).sum(), "관측 시간 = 배분 합");
    }

    @Test
    void 구간_밖은_잘라_자정에서_나눈다() {
        Instant midnight = Instant.parse("2026-11-22T15:00:00Z"); // 11-23 00:00 KST
        List<Frame> fs = List.of(new Frame(midnight.minusSeconds(10), FOCUSED), new Frame(midnight.plusSeconds(10), LYING_DOWN),
                new Frame(midnight.plusSeconds(30), FOCUSED));
        Instant[] d22 = StudyMetrics.dayRange(LocalDate.parse("2026-11-22"));
        Instant[] d23 = StudyMetrics.dayRange(LocalDate.parse("2026-11-23"));
        assertEquals(midnight, d22[1]);
        assertEquals(midnight, d23[0]);
        assertEquals(10, StudyMetrics.stateSeconds(fs, d22[0], d22[1], GAP).get(FOCUSED));
        Map<FrameState, Long> next = StudyMetrics.stateSeconds(fs, d23[0], d23[1], GAP);
        assertEquals(10, next.get(FOCUSED));
        assertEquals(20, next.get(LYING_DOWN));
    }

    @Test
    void 세션이_바뀌면_연속성이_끊긴다() {
        List<SessionFrame> mixed = List.of(
                new SessionFrame("s1", f(0, FOCUSED)), new SessionFrame("s1", f(20, FOCUSED)),
                new SessionFrame("s2", f(40, FOCUSED)), new SessionFrame("s2", f(60, FOCUSED)), new SessionFrame("s2", f(80, FOCUSED)));
        List<List<Frame>> sessions = StudyMetrics.splitBySession(mixed);
        assertEquals(2, sessions.size());
        assertEquals(40, StudyMetrics.longestStreakSeconds(sessions, GAP), "s1 의 20초와 s2 의 40초를 잇지 않는다");
        assertEquals(80, FocusMetrics.longestStreakSeconds(mixed.stream().map(SessionFrame::frame).toList(), GAP),
                "세션을 보지 않으면 80초가 된다(감독관 함수는 그대로)");
        Map<FrameState, Long> t = StudyMetrics.totalStateSeconds(sessions, T0, T0.plusSeconds(3600), GAP);
        assertEquals(60, t.get(FOCUSED), "세션 사이 20초(20→40)는 넣지 않는다");
    }

    @Test
    void 몰입률과_커버리지는_판단_불가를_빼고_관측이_부족하면_null() {
        // 설계 §4 예시: 1시간, 몰입 120·폰 15·엎드림 5·판단 불가 20
        Counts c = new Counts(120, 5, 15, 0, 20);
        long expected = StudyMetrics.expectedFrames(3600, STEP);
        assertEquals(180, expected);
        assertEquals(120.0 / 140.0, StudyMetrics.focusRate(c, expected), 1e-9);
        assertEquals(140.0 / 180.0, StudyMetrics.coverage(c, expected), 1e-9);
        assertNull(StudyMetrics.focusRate(new Counts(80, 0, 0, 0, 60), expected), "판정 가능 80 < 90");
        assertNull(StudyMetrics.focusRate(c, 0), "관측 대상 시간이 없으면 null");
        assertNull(StudyMetrics.coverage(c, 0));
        assertEquals(1.0, StudyMetrics.coverage(new Counts(300, 0, 0, 0, 0), expected), "1 을 넘지 않는다");
        assertEquals(c, StudyMetrics.count(List.of()).plus(c));
        assertEquals(new Counts(2, 0, 1, 0, 1), StudyMetrics.count(List.of(f(0, FOCUSED), f(1, PHONE_USAGE), f(2, UNDETERMINED), f(3, FOCUSED))));
    }

    @Test
    void N분_칸은_다수_상태와_결측() {
        List<Frame> fs = List.of(f(0, FOCUSED), f(60, PHONE_USAGE), f(120, PHONE_USAGE), f(320, ABSENCE), f(340, FOCUSED));
        List<Cell> cells = StudyMetrics.cells(fs, T0, Duration.ofMinutes(5), 3);
        assertEquals(PHONE_USAGE, cells.get(0).state());
        assertEquals(ABSENCE, cells.get(1).state(), "동률이면 이탈 우선");
        assertNull(cells.get(2).state());
        assertEquals(T0.plusSeconds(600), cells.get(2).start());
    }

    @Test
    void 세_분류_칸은_묶음_다수로_정한다() {
        // 몰입 2 · 폰 1 · 엎드림 1 · 이탈 1 → 비몰입 묶음 3 이 다수, 대표는 동률 순서(이탈)
        List<Frame> fs = List.of(f(0, FOCUSED), f(20, FOCUSED), f(40, PHONE_USAGE), f(60, LYING_DOWN), f(80, ABSENCE),
                f(300, UNDETERMINED), f(320, FOCUSED), f(600, FOCUSED));
        List<Cell> cells = StudyMetrics.groupedCells(fs, T0, Duration.ofMinutes(5), 4);
        assertEquals(ABSENCE, cells.get(0).state());
        assertEquals(UNDETERMINED, cells.get(1).state(), "의심 1 · 몰입 1 동률 → 의심");
        assertEquals(FOCUSED, cells.get(2).state());
        assertNull(cells.get(3).state());
        assertEquals(FOCUSED, StudyMetrics.cells(fs, T0, Duration.ofMinutes(5), 1).get(0).state(),
                "상태별 다수(감독관 방식)였다면 몰입");
    }

    @Test
    void 겹치는_시간() {
        assertEquals(30, StudyMetrics.overlapSeconds(T0, T0.plusSeconds(60), T0.plusSeconds(30), T0.plusSeconds(90)));
        assertEquals(0, StudyMetrics.overlapSeconds(T0, T0.plusSeconds(60), T0.plusSeconds(60), T0.plusSeconds(90)));
    }
}
