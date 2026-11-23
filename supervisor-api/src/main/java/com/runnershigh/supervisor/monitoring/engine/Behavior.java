package com.runnershigh.supervisor.monitoring.engine;

/**
 * 프레임에서 추적하는 행동. NORMAL 은 "추적할 행동 없음" 이므로 enum 에 두지 않는다.
 * AMBIGUOUS(고개 숙임/손 미검출)는 단독으로 비몰입을 확정하지 않는다.
 */
public enum Behavior {
    ABSENCE,
    LYING_DOWN,
    PHONE_USAGE,
    AMBIGUOUS
}
