package com.runnershigh.service.supervision.engine;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 테스트용 프레임 생성기. 시각은 T0 기준 초 단위. */
final class Frames {

    static final Instant T0 = Instant.parse("2026-11-04T05:30:00Z");

    private Frames() {
    }

    // StudyFactors(personVisible, phoneInteraction, headDown, readingOrWriting, deskResting)
    static StudyFactors normal() {
        return new StudyFactors(true, false, false, true, false);
    }

    static StudyFactors phone() {
        return new StudyFactors(true, true, true, false, false);
    }

    static StudyFactors lying() {
        return new StudyFactors(true, false, true, false, true);
    }

    static StudyFactors phoneAndLying() {
        return new StudyFactors(true, true, true, false, true);
    }

    static StudyFactors absent() {
        // personVisible=false 이면 나머지 값은 무시되어야 한다.
        return new StudyFactors(false, true, true, false, true);
    }

    /** 고개 숙임만 있고 읽기·필기는 보이지 않음: 엄격하지 않은 규칙에서는 몰입 */
    static StudyFactors headDownOnly() {
        return new StudyFactors(true, false, true, false, false);
    }

    static FrameInput at(long seconds, StudyFactors c) {
        Instant t = T0.plusSeconds(seconds);
        return new FrameInput("f-" + seconds, t, t.plusMillis(500), FrameStatus.OK, c, "img-" + seconds);
    }

    static FrameInput unavailable(long seconds) {
        Instant t = T0.plusSeconds(seconds);
        return new FrameInput("f-" + seconds, t, t.plusMillis(500), FrameStatus.UNAVAILABLE, null, null);
    }

    /** from..to(포함) 를 step 초 간격으로 같은 카테고리 프레임 생성 */
    static List<FrameInput> every(long from, long to, long step, StudyFactors c) {
        List<FrameInput> list = new ArrayList<>();
        for (long s = from; s <= to; s += step) {
            list.add(at(s, c));
        }
        return list;
    }

    /** 프레임을 차례로 반영하고 모든 결과를 돌려준다 */
    static List<EngineResult> run(MonitoringEngine engine, MonitoringSnapshot start, List<FrameInput> frames) {
        List<EngineResult> results = new ArrayList<>();
        MonitoringSnapshot s = start;
        for (FrameInput f : frames) {
            EngineResult r = engine.apply(s, f);
            results.add(r);
            s = r.after();
        }
        return results;
    }

    static MonitoringSnapshot last(List<EngineResult> results) {
        return results.get(results.size() - 1).after();
    }
}
