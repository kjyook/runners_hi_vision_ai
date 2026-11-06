package com.runnershigh.supervisor.monitoring.engine;

import java.util.List;

public record EngineResult(
        MonitoringSnapshot before,
        MonitoringSnapshot after,
        Outcome outcome,
        List<ClosedEpisode> closedEpisodes,
        boolean dataGapReset) {

    public EngineResult {
        closedEpisodes = closedEpisodes == null ? List.of() : List.copyOf(closedEpisodes);
    }

    public boolean statusChanged() {
        return before.status() != after.status();
    }

    public boolean reasonChanged() {
        return before.reason() != after.reason();
    }

    /** 새로 NON_FOCUSED 에 들어옴 → 이벤트·알림 1회 */
    public boolean enteredNonFocus() {
        return before.status() != MonitoringStatus.NON_FOCUSED && after.status() == MonitoringStatus.NON_FOCUSED;
    }

    /** NON_FOCUSED 에서 벗어남 → 진행 중 이벤트 종료 */
    public boolean leftNonFocus() {
        return before.status() == MonitoringStatus.NON_FOCUSED && after.status() != MonitoringStatus.NON_FOCUSED;
    }
}
