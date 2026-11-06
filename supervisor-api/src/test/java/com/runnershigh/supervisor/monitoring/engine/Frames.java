package com.runnershigh.supervisor.monitoring.engine;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 테스트용 프레임 생성기. 시각은 T0 기준 초 단위. */
final class Frames {

    static final Instant T0 = Instant.parse("2026-11-04T05:30:00Z");

    private Frames() {
    }

    static Categories normal() {
        return new Categories(true, false, false, false, true);
    }

    static Categories phone() {
        return new Categories(true, false, true, true, true);
    }

    static Categories lying() {
        return new Categories(true, true, false, true, false);
    }

    static Categories phoneAndLying() {
        return new Categories(true, true, true, true, true);
    }

    static Categories absent() {
        // presence=false 이면 나머지 값은 무시되어야 한다.
        return new Categories(false, true, true, true, false);
    }

    static Categories headDownNoHand() {
        return new Categories(true, false, false, true, false);
    }

    static Categories headUpNoHand() {
        return new Categories(true, false, false, false, false);
    }

    static Categories headDownWithHand() {
        return new Categories(true, false, false, true, true);
    }

    static FrameInput at(long seconds, Categories c) {
        Instant t = T0.plusSeconds(seconds);
        return new FrameInput("f-" + seconds, t, t.plusMillis(500), FrameStatus.OK, c, "img-" + seconds);
    }

    static FrameInput unavailable(long seconds) {
        Instant t = T0.plusSeconds(seconds);
        return new FrameInput("f-" + seconds, t, t.plusMillis(500), FrameStatus.UNAVAILABLE, null, null);
    }

    /** from..to(포함) 를 step 초 간격으로 같은 카테고리 프레임 생성 */
    static List<FrameInput> every(long from, long to, long step, Categories c) {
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
