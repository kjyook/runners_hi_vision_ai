package com.runnershigh.service.studentnav;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.runnershigh.service.observations.StudentNavIntervalReader.Batch;
import com.runnershigh.service.supervision.engine.Observation;
import com.runnershigh.service.supervision.engine.StudyFactors;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class NavFramesTest {

    /** 팀 계약 encodeStudyFactorState 와 같은 방식(첫 항목이 가장 낮은 자리, yes=0·no=1·unknown=2) */
    static int code(String... v) {
        int code = 0, m = 1;
        for (String x : v) {
            code += ("yes".equals(x) ? 0 : "no".equals(x) ? 1 : 2) * m;
            m *= 3;
        }
        return code;
    }

    @Test
    void 다섯_값_코드를_팀_계약대로_푼다() {
        StudyFactors f = NavFrames.decode(code("yes", "no", "unknown", "yes", "no"));
        assertEquals(new StudyFactors(Observation.YES, Observation.NO, Observation.UNKNOWN, Observation.YES, Observation.NO), f);
        assertEquals(new StudyFactors(true, true, true, true, true), NavFrames.decode(0));
        assertEquals(242, code("unknown", "unknown", "unknown", "unknown", "unknown"));
    }

    @Test
    void 관찰_상태는_엄격하지_않은_규칙을_따른다() {
        assertEquals(FrameState.FOCUSED, NavFrames.state("eligible", code("yes", "no", "yes", "no", "no")), "고개 숙임만은 몰입");
        assertEquals(FrameState.PHONE_USAGE, NavFrames.state("eligible", code("yes", "yes", "no", "no", "no")));
        assertEquals(FrameState.LYING_DOWN, NavFrames.state("eligible", code("yes", "no", "yes", "no", "yes")));
        assertEquals(FrameState.ABSENCE, NavFrames.state("eligible", code("no", "unknown", "unknown", "unknown", "unknown")));
        assertEquals(FrameState.FOCUSED, NavFrames.state("eligible", code("yes", "unknown", "yes", "unknown", "unknown")));
        assertEquals(FrameState.UNDETERMINED, NavFrames.state("unknown", code("unknown", "unknown", "no", "no", "no")));
        assertEquals(FrameState.UNDETERMINED, NavFrames.state("inconsistent", code("yes", "unknown", "yes", "unknown", "unknown")));
        assertEquals(FrameState.UNDETERMINED, NavFrames.state("failed", null), "분석 실패는 의심");
        assertEquals(null, NavFrames.state("missing", null), "누락은 관찰 없음");
        assertEquals(null, NavFrames.state("skipped", null));
    }

    @Test
    void 판독_코드가_남아도_제외와_실패는_몰입률_분모에_넣지_않는다() {
        int focused = code("yes", "no", "yes", "yes", "no");
        int present = code("yes", "unknown", "yes", "unknown", "unknown");
        for (int value : List.of(focused, present)) {
            for (String status : List.of("unknown", "failed", "inconsistent")) {
                assertEquals(FrameState.UNDETERMINED, NavFrames.state(status, value), status);
            }
            for (String status : List.of("excluded", "pending", "skipped")) {
                assertEquals(null, NavFrames.state(status, value), status);
            }
        }
    }

    @Test
    void runs_를_관찰별_프레임으로_펼친다() {
        Map<String, Object> run1 = new HashMap<>(Map.of("firstAt", "2026-11-23T01:00:00Z", "stepMs", 20000, "count", 3, "status", "eligible",
                "code", code("yes", "no", "no", "yes", "no")));
        Map<String, Object> run2 = new HashMap<>(Map.of("firstAt", "2026-11-23T01:01:00Z", "stepMs", 20000, "count", 2, "status", "missing"));
        run2.put("code", null);
        Map<String, Object> body = Map.of("policy", Map.of("cadenceMs", 20000), "runs", List.of(run1, run2));
        NavFrames.SessionFrames sf = NavFrames.frames(List.of(new Batch("session-1", body)));
        List<Frame> fs = sf.bySession().get("session-1");
        assertEquals(3, fs.size());
        assertEquals(Instant.parse("2026-11-23T01:00:40Z"), fs.get(2).at());
        assertEquals(Duration.ofSeconds(20), sf.cadence());
    }

    @Test
    void 이탈_구간을_이어진_관찰로_묶는다() {
        Instant t = Instant.parse("2026-11-23T01:00:00Z");
        List<Frame> fs = List.of(new Frame(t, FrameState.ABSENCE), new Frame(t.plusSeconds(60), FrameState.ABSENCE),
                new Frame(t.plusSeconds(150), FrameState.ABSENCE), new Frame(t.plusSeconds(170), FrameState.FOCUSED),
                new Frame(t.plusSeconds(600), FrameState.ABSENCE));
        List<Duration> eps = NavFrames.absenceEpisodes(fs, Duration.ofSeconds(60));
        assertEquals(List.of(Duration.ofSeconds(60), Duration.ZERO, Duration.ZERO), eps, "90초 간격은 끊김");
    }
}
