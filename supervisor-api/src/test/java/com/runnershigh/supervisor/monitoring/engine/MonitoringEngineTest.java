package com.runnershigh.supervisor.monitoring.engine;

import static com.runnershigh.supervisor.monitoring.engine.Frames.T0;
import static com.runnershigh.supervisor.monitoring.engine.Frames.absent;
import static com.runnershigh.supervisor.monitoring.engine.Frames.at;
import static com.runnershigh.supervisor.monitoring.engine.Frames.every;
import static com.runnershigh.supervisor.monitoring.engine.Frames.headDownNoHand;
import static com.runnershigh.supervisor.monitoring.engine.Frames.headDownWithHand;
import static com.runnershigh.supervisor.monitoring.engine.Frames.headUpNoHand;
import static com.runnershigh.supervisor.monitoring.engine.Frames.last;
import static com.runnershigh.supervisor.monitoring.engine.Frames.lying;
import static com.runnershigh.supervisor.monitoring.engine.Frames.normal;
import static com.runnershigh.supervisor.monitoring.engine.Frames.phone;
import static com.runnershigh.supervisor.monitoring.engine.Frames.phoneAndLying;
import static com.runnershigh.supervisor.monitoring.engine.Frames.run;
import static com.runnershigh.supervisor.monitoring.engine.Frames.unavailable;
import static com.runnershigh.supervisor.monitoring.engine.MonitoringStatus.CHECK_REQUIRED;
import static com.runnershigh.supervisor.monitoring.engine.MonitoringStatus.FOCUSED;
import static com.runnershigh.supervisor.monitoring.engine.MonitoringStatus.NON_FOCUSED;
import static com.runnershigh.supervisor.monitoring.engine.MonitoringStatus.SUSPECTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MonitoringEngineTest {

    private final MonitoringEngine engine = new MonitoringEngine(EngineConfig.defaults());

    // ---------- §3.1 프레임 해석 ----------

    @Test
    void 프레임_해석_우선순위() {
        assertEquals(Set.of(Behavior.ABSENCE), FrameClassifier.classify(absent()));
        assertEquals(Set.of(Behavior.PHONE_USAGE), FrameClassifier.classify(phone()));
        assertEquals(Set.of(Behavior.LYING_DOWN), FrameClassifier.classify(lying()));
        assertEquals(Set.of(Behavior.LYING_DOWN, Behavior.PHONE_USAGE), FrameClassifier.classify(phoneAndLying()));
        assertEquals(Set.of(Behavior.AMBIGUOUS), FrameClassifier.classify(headDownNoHand()));
        assertEquals(Set.of(Behavior.AMBIGUOUS), FrameClassifier.classify(headUpNoHand()));
        assertEquals(Set.of(), FrameClassifier.classify(headDownWithHand()));
        assertEquals(Set.of(), FrameClassifier.classify(normal()));
    }

    // ---------- §9-1 임계값 직전·경계·직후 ----------

    @Test
    void 휴대폰_임계값_경계() {
        assertThresholdBoundaries(phone(), Behavior.PHONE_USAGE, 60, 180);
    }

    @Test
    void 엎드림_임계값_경계() {
        assertThresholdBoundaries(lying(), Behavior.LYING_DOWN, 60, 180);
    }

    @Test
    void 자리이탈_임계값_경계() {
        assertThresholdBoundaries(absent(), Behavior.ABSENCE, 120, 300);
    }

    private void assertThresholdBoundaries(Categories c, Behavior behavior, long suspect, long nonFocus) {
        List<FrameInput> frames = new ArrayList<>();
        // 20초 간격이 기본이지만 경계를 확인하기 위해 직전/정확히/직후 시각을 끼워 넣는다.
        for (long s = 0; s < suspect - 1; s += 20) {
            frames.add(at(s, c));
        }
        frames.add(at(suspect - 1, c));
        MonitoringSnapshot s1 = last(run(engine, MonitoringSnapshot.initial(), frames));
        assertEquals(FOCUSED, s1.status(), "의심 직전");

        EngineResult atSuspect = engine.apply(s1, at(suspect, c));
        assertEquals(SUSPECTED, atSuspect.after().status(), "의심 경계(포함)");
        assertEquals(behavior, atSuspect.after().reason());
        assertTrue(atSuspect.statusChanged());

        List<FrameInput> mid = new ArrayList<>();
        for (long s = suspect + 20; s < nonFocus - 1; s += 20) {
            mid.add(at(s, c));
        }
        mid.add(at(nonFocus - 1, c));
        MonitoringSnapshot s2 = last(run(engine, atSuspect.after(), mid));
        assertEquals(SUSPECTED, s2.status(), "비몰입 직전");

        EngineResult atNonFocus = engine.apply(s2, at(nonFocus, c));
        assertEquals(NON_FOCUSED, atNonFocus.after().status(), "비몰입 경계(포함)");
        assertTrue(atNonFocus.enteredNonFocus());
        assertEquals(T0.plusSeconds(nonFocus), atNonFocus.after().statusChangedAt());

        EngineResult after = engine.apply(atNonFocus.after(), at(nonFocus + 20, c));
        assertEquals(NON_FOCUSED, after.after().status(), "비몰입 직후 유지");
        assertFalse(after.enteredNonFocus(), "같은 상태에서 다시 진입 신호를 내지 않음");
        assertEquals(T0.plusSeconds(nonFocus), after.after().statusChangedAt());
    }

    @Test
    void 지속시간은_프레임수가_아니라_캡처시각으로_계산() {
        // 프레임 3장뿐이지만 캡처 간격이 길어 60초에 도달
        List<EngineResult> r = run(engine, MonitoringSnapshot.initial(),
                List.of(at(0, phone()), at(30, phone()), at(60, phone())));
        assertEquals(SUSPECTED, last(r).status());
        // 프레임이 많아도 시간이 짧으면 전환하지 않음
        List<EngineResult> r2 = run(engine, MonitoringSnapshot.initial(), every(0, 50, 5, phone()));
        assertEquals(FOCUSED, last(r2).status());
    }

    // ---------- §9-2 정상 프레임 1장 / 2장 ----------

    @Test
    void 정상_프레임_1장은_구간을_유지하고_시작시각부터_이어서_계산() {
        List<FrameInput> frames = new ArrayList<>(every(0, 100, 20, phone()));
        frames.add(at(120, normal()));
        frames.addAll(every(140, 180, 20, phone()));
        List<EngineResult> r = run(engine, MonitoringSnapshot.initial(), frames);

        MonitoringSnapshot afterNormal = r.get(6).after();
        assertEquals(SUSPECTED, afterNormal.status(), "정상 1장 동안 기존 상태 유지");
        assertTrue(afterNormal.episode(Behavior.PHONE_USAGE).inGrace());

        MonitoringSnapshot end = last(r);
        assertEquals(NON_FOCUSED, end.status());
        assertEquals(T0, end.episode(Behavior.PHONE_USAGE).startedAt(), "구간 시작은 최초 감지 시각");
        assertEquals(Duration.ofSeconds(180), end.episode(Behavior.PHONE_USAGE).duration());
    }

    @Test
    void 정상_프레임_2장_연속이면_구간_종료() {
        List<FrameInput> frames = new ArrayList<>(every(0, 180, 20, phone()));
        frames.add(at(200, normal()));
        frames.add(at(220, normal()));
        List<EngineResult> r = run(engine, MonitoringSnapshot.initial(), frames);

        EngineResult firstNormal = r.get(r.size() - 2);
        assertEquals(NON_FOCUSED, firstNormal.after().status());
        EngineResult secondNormal = r.get(r.size() - 1);
        assertEquals(FOCUSED, secondNormal.after().status());
        assertTrue(secondNormal.leftNonFocus());
        assertEquals(1, secondNormal.closedEpisodes().size());
        assertEquals(EpisodeEndReason.NORMAL_RETURN, secondNormal.closedEpisodes().get(0).reason());
        assertTrue(secondNormal.after().episodes().isEmpty());
    }

    // ---------- §9-3 복합 / 번갈아 감지 ----------

    @Test
    void 휴대폰과_엎드림_동시_감지는_각각_독립_타이머() {
        List<FrameInput> frames = new ArrayList<>(every(0, 40, 20, lying()));
        frames.addAll(every(60, 240, 20, phoneAndLying()));
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), frames));

        assertEquals(Duration.ofSeconds(240), s.episode(Behavior.LYING_DOWN).duration());
        assertEquals(Duration.ofSeconds(180), s.episode(Behavior.PHONE_USAGE).duration());
        assertEquals(NON_FOCUSED, s.status());
        assertEquals(Behavior.LYING_DOWN, s.reason(), "기본 정책: 가장 오래 지속된 행동");
    }

    @Test
    void 한_행동이_끝나도_다른_행동이_비몰입이면_유지() {
        List<FrameInput> frames = new ArrayList<>(every(0, 180, 20, phoneAndLying()));
        frames.add(at(200, lying()));
        frames.add(at(220, lying()));
        List<EngineResult> r = run(engine, MonitoringSnapshot.initial(), frames);
        EngineResult end = r.get(r.size() - 1);
        assertEquals(NON_FOCUSED, end.after().status());
        assertFalse(end.leftNonFocus());
        assertNull(end.after().episode(Behavior.PHONE_USAGE), "휴대폰 구간 종료");
        assertEquals(Behavior.LYING_DOWN, end.after().reason());
    }

    @Test
    void 서로_다른_행동이_번갈아_감지되면_각_구간은_1장_미검출로_유지() {
        List<FrameInput> frames = new ArrayList<>();
        for (long s = 0; s <= 200; s += 20) {
            frames.add(at(s, (s / 20) % 2 == 0 ? phone() : lying()));
        }
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), frames));
        assertEquals(Duration.ofSeconds(200), s.episode(Behavior.PHONE_USAGE).duration());
        assertEquals(Duration.ofSeconds(160), s.episode(Behavior.LYING_DOWN).duration());
        assertEquals(NON_FOCUSED, s.status());
        assertEquals(Behavior.PHONE_USAGE, s.reason());
    }

    @Test
    void 대표사유_우선순위_정책() {
        EngineConfig base = EngineConfig.defaults();
        EngineConfig priority = new EngineConfig(base.thresholds(), 2, base.maxFrameGap(), base.staleAfter(),
                ReasonPolicy.PRIORITY_ORDER, List.of(Behavior.PHONE_USAGE, Behavior.LYING_DOWN));
        MonitoringEngine e = new MonitoringEngine(priority);
        List<FrameInput> frames = new ArrayList<>(every(0, 40, 20, lying()));
        frames.addAll(every(60, 240, 20, phoneAndLying()));
        assertEquals(Behavior.PHONE_USAGE, last(run(e, MonitoringSnapshot.initial(), frames)).reason());
    }

    // ---------- §9-4 고개 숙임 / 손 안 보임 ----------

    @Test
    void 고개숙임_손미검출만으로는_비몰입이_되지_않음() {
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 1800, 20, headDownNoHand())));
        assertEquals(FOCUSED, s.status(), "기본 설정: 애매 행동의 의심 기준은 미확정이라 꺼져 있음");
        assertEquals(Duration.ofSeconds(1800), s.episode(Behavior.AMBIGUOUS).duration());

        MonitoringSnapshot s2 = last(run(engine, MonitoringSnapshot.initial(), every(0, 1800, 20, headDownWithHand())));
        assertTrue(s2.episodes().isEmpty(), "고개 숙임+손 보임은 필기·독서일 수 있어 추적하지 않음");
    }

    @Test
    void 애매_행동은_설정해도_의심까지만() {
        EngineConfig base = EngineConfig.defaults();
        java.util.EnumMap<Behavior, BehaviorThreshold> t = new java.util.EnumMap<>(base.thresholds());
        t.put(Behavior.AMBIGUOUS, new BehaviorThreshold(Duration.ofSeconds(300), null));
        MonitoringEngine e = new MonitoringEngine(new EngineConfig(t, 2, base.maxFrameGap(), base.staleAfter(),
                base.reasonPolicy(), base.reasonPriority()));
        MonitoringSnapshot s = last(run(e, MonitoringSnapshot.initial(), every(0, 1800, 20, headUpNoHand())));
        assertEquals(SUSPECTED, s.status());
        assertEquals(Behavior.AMBIGUOUS, s.reason());

        t.put(Behavior.AMBIGUOUS, new BehaviorThreshold(Duration.ofSeconds(60), Duration.ofSeconds(120)));
        assertThrows(IllegalArgumentException.class, () -> new EngineConfig(t, 2, base.maxFrameGap(),
                base.staleAfter(), base.reasonPolicy(), base.reasonPriority()));
    }

    // ---------- §9-5 역순·중복·지연·누락·세션·네트워크 ----------

    @Test
    void 역순_또는_같은_시각_프레임은_판정에_쓰지_않음() {
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 100, 20, phone())));
        EngineResult older = engine.apply(s, at(40, normal()));
        assertEquals(Outcome.IGNORED_OUT_OF_ORDER, older.outcome());
        assertEquals(s, older.after());

        EngineResult same = engine.apply(s, at(100, normal()));
        assertEquals(Outcome.IGNORED_OUT_OF_ORDER, same.outcome());
    }

    @Test
    void 지연_도착은_캡처시각으로_판정() {
        // 수신은 늦었지만(receivedAt +50초) 캡처 간격은 20초 → 구간 유지
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 160, 20, phone())));
        FrameInput late = new FrameInput("late", T0.plusSeconds(180), T0.plusSeconds(230), FrameStatus.OK, phone(), "img-late");
        EngineResult r = engine.apply(s, late);
        assertEquals(NON_FOCUSED, r.after().status());
    }

    @Test
    void 프레임_누락으로_간격이_길면_구간을_끊고_무한히_누적하지_않음() {
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 160, 20, phone())));
        assertEquals(SUSPECTED, s.status());
        // 160초 → 600초: 간격 440초 > maxFrameGap(60초)
        EngineResult r = engine.apply(s, at(600, phone()));
        assertTrue(r.dataGapReset());
        assertEquals(EpisodeEndReason.DATA_GAP, r.closedEpisodes().get(0).reason());
        assertEquals(T0.plusSeconds(600), r.after().episode(Behavior.PHONE_USAGE).startedAt());
        assertEquals(FOCUSED, r.after().status());
    }

    @Test
    void 간격이_기준_이내인_누락은_구간_유지() {
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 120, 20, phone())));
        EngineResult r = engine.apply(s, at(180, phone())); // 간격 60초 = 기준(초과 아님)
        assertFalse(r.dataGapReset());
        assertEquals(NON_FOCUSED, r.after().status());
    }

    @Test
    void 카메라_분석불가_프레임은_확인필요이며_비몰입이_아님() {
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 180, 20, phone())));
        assertEquals(NON_FOCUSED, s.status());
        EngineResult r = engine.apply(s, unavailable(200));
        assertEquals(CHECK_REQUIRED, r.after().status());
        assertNull(r.after().reason());
        assertTrue(r.leftNonFocus(), "확인 필요는 비몰입으로 취급하지 않음 → 진행 중 이벤트 종료");
        assertEquals(Duration.ofSeconds(180), r.after().episode(Behavior.PHONE_USAGE).duration(), "구간은 늘지 않음");

        // 곧바로 복구되면 기존 구간으로 다시 판정 → 재진입
        EngineResult back = engine.apply(r.after(), at(220, phone()));
        assertEquals(NON_FOCUSED, back.after().status());
        assertTrue(back.enteredNonFocus());
    }

    @Test
    void 수신이_끊기면_확인필요() {
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 100, 20, phone())));
        EngineResult notYet = engine.markStaleIfNeeded(s, s.lastReceivedAt().plusSeconds(60));
        assertEquals(Outcome.UNCHANGED, notYet.outcome());
        EngineResult stale = engine.markStaleIfNeeded(s, s.lastReceivedAt().plusSeconds(61));
        assertEquals(Outcome.MARKED_STALE, stale.outcome());
        assertEquals(CHECK_REQUIRED, stale.after().status());
        assertEquals(Outcome.UNCHANGED, engine.markStaleIfNeeded(stale.after(), s.lastReceivedAt().plusSeconds(600)).outcome());
    }

    @Test
    void 세션_초기화() {
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 200, 20, phone())));
        EngineResult r = engine.reset(s, T0.plusSeconds(210));
        assertEquals(FOCUSED, r.after().status());
        assertTrue(r.leftNonFocus());
        assertTrue(r.after().episodes().isEmpty());
        assertEquals(EpisodeEndReason.SESSION_RESET, r.closedEpisodes().get(0).reason());
        // 초기화 후에는 이전 캡처 시각과 무관하게 새로 받는다
        assertEquals(Outcome.APPLIED, engine.apply(r.after(), at(5, phone())).outcome());
    }

    // ---------- §9-6 알림 정확히 1회 / 재진입 ----------

    @Test
    void 비몰입_진입신호는_정확히_1회_해제후_재진입시_다시() {
        List<FrameInput> frames = new ArrayList<>(every(0, 400, 20, phone()));
        frames.add(at(420, normal()));
        frames.add(at(440, normal()));
        frames.addAll(every(460, 700, 20, lying()));
        List<EngineResult> r = run(engine, MonitoringSnapshot.initial(), frames);
        long entered = r.stream().filter(EngineResult::enteredNonFocus).count();
        long left = r.stream().filter(EngineResult::leftNonFocus).count();
        assertEquals(2, entered);
        assertEquals(1, left);
    }

    // ---------- §9-10 학생별 상태 분리 ----------

    @Test
    void 학생별_스냅샷은_서로_섞이지_않음() {
        MonitoringSnapshot a = MonitoringSnapshot.initial();
        MonitoringSnapshot b = MonitoringSnapshot.initial();
        for (long s = 0; s <= 200; s += 20) {
            a = engine.apply(a, at(s, phone())).after();
            b = engine.apply(b, at(s, normal())).after();
        }
        assertEquals(NON_FOCUSED, a.status());
        assertEquals(FOCUSED, b.status());
        assertTrue(b.episodes().isEmpty());
    }

    @Test
    void 비몰입_확정_시점_프레임을_기록() {
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 240, 20, phone())));
        EpisodeState ep = s.episode(Behavior.PHONE_USAGE);
        assertEquals(T0.plusSeconds(180), ep.confirmedAt());
        assertEquals("f-180", ep.confirmFrameId());
        assertEquals("img-180", ep.confirmImageRef());
        assertEquals("f-0", ep.startFrameId());
    }

    @Test
    void 진행상황_설명() {
        MonitoringSnapshot s = last(run(engine, MonitoringSnapshot.initial(), every(0, 80, 20, phone())));
        List<BehaviorProgress> p = engine.progress(s);
        assertEquals(1, p.size());
        assertEquals(80, p.get(0).durationSeconds());
        assertEquals(Long.valueOf(60), p.get(0).suspectAfterSeconds());
        assertEquals(Long.valueOf(180), p.get(0).nonFocusAfterSeconds());
        assertEquals(SUSPECTED, p.get(0).level());
        assertEquals(Map.of(), MonitoringSnapshot.initial().episodes());
    }
}
