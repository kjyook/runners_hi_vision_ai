package com.runnershigh.supervisor.monitoring.engine;

public enum Outcome {
    APPLIED,
    /** 이미 반영한 프레임보다 캡처 시각이 같거나 이른 프레임(역순 도착). 저장만 하고 판정에 쓰지 않는다. */
    IGNORED_OUT_OF_ORDER,
    MARKED_STALE,
    RESET,
    UNCHANGED
}
