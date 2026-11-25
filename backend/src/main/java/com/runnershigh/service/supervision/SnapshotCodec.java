package com.runnershigh.service.supervision;

import com.runnershigh.service.supervision.engine.Behavior;
import com.runnershigh.service.supervision.engine.EpisodeState;
import com.runnershigh.service.supervision.engine.MonitoringSnapshot;
import com.runnershigh.service.supervision.engine.MonitoringStatus;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** 판정 엔진 상태 ↔ live_state.snapshot_json. 저장 형식은 이 클래스만 안다. */
final class SnapshotCodec {

    static final JsonMapper JSON = JsonMapper.builder().build();

    private SnapshotCodec() {
    }

    static String encode(MonitoringSnapshot s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("v", 1);
        m.put("status", s.status().name());
        m.put("reason", s.reason() == null ? null : s.reason().name());
        m.put("statusChangedAt", time(s.statusChangedAt()));
        m.put("lastCapturedAt", time(s.lastCapturedAt()));
        m.put("lastValidCapturedAt", time(s.lastValidCapturedAt()));
        m.put("lastReceivedAt", time(s.lastReceivedAt()));
        List<Map<String, Object>> eps = s.episodes().values().stream().map(SnapshotCodec::episode).toList();
        m.put("episodes", eps);
        return JSON.writeValueAsString(m);
    }

    @SuppressWarnings("unchecked")
    static MonitoringSnapshot decode(String raw) {
        Map<String, Object> m = JSON.readValue(raw, Map.class);
        if (!Integer.valueOf(1).equals(m.get("v"))) throw new IllegalStateException("unknown snapshot version");
        Map<Behavior, EpisodeState> eps = new EnumMap<>(Behavior.class);
        for (Object o : (List<Object>) m.get("episodes")) {
            Map<String, Object> e = (Map<String, Object>) o;
            EpisodeState ep = new EpisodeState(Behavior.valueOf((String) e.get("behavior")), instant(e.get("startedAt")),
                    (String) e.get("startFrameId"), (String) e.get("startEvidenceRef"), instant(e.get("lastSeenAt")),
                    ((Number) e.get("missStreak")).intValue(), instant(e.get("confirmedAt")),
                    (String) e.get("confirmFrameId"), (String) e.get("confirmEvidenceRef"), instant(e.get("lastObservedAt")));
            eps.put(ep.behavior(), ep);
        }
        Object reason = m.get("reason");
        return new MonitoringSnapshot(MonitoringStatus.valueOf((String) m.get("status")),
                reason == null ? null : Behavior.valueOf((String) reason), instant(m.get("statusChangedAt")),
                instant(m.get("lastCapturedAt")), instant(m.get("lastValidCapturedAt")), instant(m.get("lastReceivedAt")), eps);
    }

    private static Map<String, Object> episode(EpisodeState e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("behavior", e.behavior().name());
        m.put("startedAt", time(e.startedAt()));
        m.put("startFrameId", e.startFrameId());
        m.put("startEvidenceRef", e.startEvidenceRef());
        m.put("lastSeenAt", time(e.lastSeenAt()));
        m.put("missStreak", e.missStreak());
        m.put("confirmedAt", time(e.confirmedAt()));
        m.put("confirmFrameId", e.confirmFrameId());
        m.put("confirmEvidenceRef", e.confirmEvidenceRef());
        m.put("lastObservedAt", time(e.lastObservedAt()));
        return m;
    }

    private static String time(Instant t) {
        return t == null ? null : t.toString();
    }

    private static Instant instant(Object v) {
        return v == null ? null : Instant.parse((String) v);
    }
}
