package com.runnershigh.service.supervision.engine;

import static com.runnershigh.service.supervision.engine.Frames.at;
import static com.runnershigh.service.supervision.engine.Frames.every;
import static com.runnershigh.service.supervision.engine.Frames.last;
import static com.runnershigh.service.supervision.engine.Frames.phone;
import static com.runnershigh.service.supervision.engine.Frames.run;
import static com.runnershigh.service.supervision.engine.MonitoringStatus.FOCUSED;
import static com.runnershigh.service.supervision.engine.MonitoringStatus.NON_FOCUSED;
import static com.runnershigh.service.supervision.engine.MonitoringStatus.SUSPECTED;
import static com.runnershigh.service.supervision.engine.Observation.NO;
import static com.runnershigh.service.supervision.engine.Observation.UNKNOWN;
import static com.runnershigh.service.supervision.engine.Observation.YES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * SPEC-003 v2: AI 모델이 판단할 수 없다고 답한 값(UNKNOWN)은 "감지되지 않음"으로 세지 않고 그 행동의 판단을 보류한다.
 */
class UnknownObservationTest {

    private final MonitoringEngine engine = new MonitoringEngine(EngineConfig.defaults());

    private static StudyFactors phoneUnknown() {
        return new StudyFactors(YES, UNKNOWN, NO, YES, NO);
    }

    private static StudyFactors presenceUnknown() {
        return new StudyFactors(UNKNOWN, NO, NO, NO, NO);
    }

    private static MonitoringSnapshot after(List<FrameInput> frames) {
        return last(run(new MonitoringEngine(EngineConfig.defaults()), MonitoringSnapshot.initial(), frames));
    }

    @Test
    void unknown_해석은_행동별_판단_보류다() {
        FrameClassifier.Classification c = FrameClassifier.classifyDetailed(phoneUnknown());
        assertEquals(Set.of(), c.detected());
        assertEquals(Set.of(Behavior.PHONE_USAGE), c.undetermined());

        FrameClassifier.Classification p = FrameClassifier.classifyDetailed(presenceUnknown());
        assertEquals(Set.of(), p.detected(), "person_visible 을 모르면 자리 비움으로 감지하지 않는다");
        assertEquals(Set.of(Behavior.ABSENCE), p.undetermined());

        // person_visible=NO 이면 지금처럼 다른 값(UNKNOWN 포함)은 무시한다
        FrameClassifier.Classification a = FrameClassifier.classifyDetailed(new StudyFactors(NO, UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN));
        assertEquals(Set.of(Behavior.ABSENCE), a.detected());
        assertEquals(Set.of(), a.undetermined());

        // 한 행동이 감지되고 다른 값이 unknown 이면 그 행동만 보류
        FrameClassifier.Classification l = FrameClassifier.classifyDetailed(new StudyFactors(YES, UNKNOWN, UNKNOWN, NO, YES));
        assertEquals(Set.of(Behavior.LYING_DOWN), l.detected());
        assertEquals(Set.of(Behavior.PHONE_USAGE), l.undetermined());

        // 판정에 쓰지 않는 head_down·reading_or_writing 의 unknown 은 보류를 만들지 않는다
        FrameClassifier.Classification h = FrameClassifier.classifyDetailed(new StudyFactors(YES, NO, UNKNOWN, UNKNOWN, NO));
        assertEquals(Set.of(), h.detected());
        assertEquals(Set.of(), h.undetermined());
    }

    @Test
    void 판단_보류는_진행_중인_구간을_끝내지_않는다() {
        // 미검출(NO)은 연속 2장이면 구간이 끝나지만, 판단 보류는 몇 장이 와도 유지한다.
        List<FrameInput> frames = new ArrayList<>(every(0, 20, 20, phone()));
        frames.addAll(every(40, 60, 20, phoneUnknown()));
        MonitoringSnapshot s = after(frames);
        EpisodeState ep = s.episode(Behavior.PHONE_USAGE);
        assertEquals(Duration.ofSeconds(20), ep.duration(), "보류 프레임은 지속 시간을 늘리지 않는다");
        assertEquals(0, ep.missStreak());
    }

    @Test
    void 짧은_보류_뒤_다시_감지되면_같은_구간으로_이어진다() {
        List<FrameInput> frames = new ArrayList<>(every(0, 60, 20, phone()));   // 60초: 의심
        frames.add(at(80, phoneUnknown()));
        frames.add(at(100, phone()));                                         // 마지막 판단(60) 후 40초
        MonitoringSnapshot s = after(frames);
        assertEquals(Duration.ofSeconds(100), s.episode(Behavior.PHONE_USAGE).duration());
        assertEquals(SUSPECTED, s.status());
    }

    @Test
    void 긴_보류는_구간을_끊어_비몰입이_쌓이지_않는다() {
        // 0~60초 휴대폰, 80~200초 판단 보류, 220초 휴대폰. 보류 기간을 포함하면 220초(비몰입)가 되지만
        // 마지막 판단(60초) 후 maxFrameGap(60초)을 넘었으므로 이전 구간은 DATA_GAP 으로 끝나고 새로 시작한다.
        List<FrameInput> frames = new ArrayList<>(every(0, 60, 20, phone()));
        frames.addAll(every(80, 200, 20, phoneUnknown()));
        frames.add(at(220, phone()));
        List<EngineResult> results = run(engine, MonitoringSnapshot.initial(), frames);
        EngineResult end = results.get(results.size() - 1);
        assertEquals(FOCUSED, end.after().status());
        assertEquals(Duration.ZERO, end.after().episode(Behavior.PHONE_USAGE).duration());
        assertTrue(end.closedEpisodes().stream().anyMatch(c -> c.reason() == EpisodeEndReason.DATA_GAP
                && c.episode().behavior() == Behavior.PHONE_USAGE));
        assertTrue(results.stream().noneMatch(r -> r.after().status() == NON_FOCUSED));
    }

    @Test
    void 자리_여부를_모르면_자리_비움을_세지_않는다() {
        MonitoringSnapshot s = after(every(0, 400, 20, presenceUnknown()));
        assertEquals(FOCUSED, s.status());
        assertTrue(s.episodes().isEmpty());
    }
}
