package com.runnershigh.service.supervision;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.runnershigh.service.supervision.engine.Behavior;
import com.runnershigh.service.supervision.engine.EpisodeState;
import com.runnershigh.service.supervision.engine.MonitoringSnapshot;
import com.runnershigh.service.supervision.engine.MonitoringStatus;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SnapshotCodecTest {

    @Test
    void 엔진_상태를_그대로_저장하고_읽는다() {
        Instant t = Instant.parse("2026-11-23T01:00:00.123Z");
        EpisodeState ep = new EpisodeState(Behavior.PHONE_USAGE, t, "r-1", "photo-1", t.plusSeconds(180), 1,
                t.plusSeconds(180), "r-4", "photo-4", t.plusSeconds(240));
        MonitoringSnapshot s = new MonitoringSnapshot(MonitoringStatus.NON_FOCUSED, Behavior.PHONE_USAGE, t.plusSeconds(180),
                t.plusSeconds(240), t.plusSeconds(240), t.plusSeconds(241), Map.of(Behavior.PHONE_USAGE, ep));
        assertEquals(s, SnapshotCodec.decode(SnapshotCodec.encode(s)));
        assertEquals(MonitoringSnapshot.initial(), SnapshotCodec.decode(SnapshotCodec.encode(MonitoringSnapshot.initial())));
    }
}
