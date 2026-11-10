package com.runnershigh.supervisor.monitoring.engine;

/**
 * 같은 강도의 행동이 여러 개일 때 대표 사유를 고르는 방식(미확정 → 설정값).
 */
public enum ReasonPolicy {
    /** 가장 오래 지속된 행동. 같으면 reasonPriority 순서. */
    LONGEST_DURATION,
    /** reasonPriority 순서만 사용. */
    PRIORITY_ORDER
}
