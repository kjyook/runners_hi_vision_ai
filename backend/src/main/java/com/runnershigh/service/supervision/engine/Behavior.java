package com.runnershigh.service.supervision.engine;

/**
 * 실시간 판정에서 추적하는 행동(ADR-0010 결정 13). 추적할 행동이 없으면 몰입으로 본다.
 */
public enum Behavior {
    ABSENCE,
    LYING_DOWN,
    PHONE_USAGE
}
