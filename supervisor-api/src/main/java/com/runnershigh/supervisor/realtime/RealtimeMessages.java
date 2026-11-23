package com.runnershigh.supervisor.realtime;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.runnershigh.supervisor.alert.AlertView;
import com.runnershigh.supervisor.supervisor.SupervisorViews.StudentStatusView;
import java.time.Instant;

/** WebSocket 메시지. 본문은 HTTP 응답과 같은 필드를 평탄하게 펼친다(CLAUDE.md §6.2·§6.3). */
public final class RealtimeMessages {

    private RealtimeMessages() {
    }

    public record StudentStatusMessage(
            String type,
            String eventId,
            Instant occurredAt,
            @JsonUnwrapped StudentStatusView student) {
    }

    public record AlertMessage(
            String type,
            String messageId,
            @JsonUnwrapped AlertView alert) {
    }
}
