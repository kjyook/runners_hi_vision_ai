package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.vision.FrameOutcome;
import java.time.Instant;

/** 실패 기록 결과: 다시 시도할 시각(retryAt) 또는 최종 실패 상태(outcome) 중 하나 */
public record FailureDecision(FrameOutcome outcome, Instant retryAt) {

    public static FailureDecision retryAt(Instant at) {
        return new FailureDecision(null, at);
    }

    public static FailureDecision closed(FrameOutcome outcome) {
        return new FailureDecision(outcome, null);
    }

    /** 이미 다른 경로에서 처리되어 기록할 것이 없을 때 */
    public static FailureDecision alreadyHandled() {
        return new FailureDecision(null, null);
    }

    public boolean retrying() {
        return retryAt != null;
    }
}
