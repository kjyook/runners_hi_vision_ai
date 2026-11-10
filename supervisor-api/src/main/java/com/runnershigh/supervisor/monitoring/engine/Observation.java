package com.runnershigh.supervisor.monitoring.engine;

/**
 * 카테고리 하나의 관찰 결과(SPEC-003 v2).
 * UNKNOWN 은 AI 모델이 판단할 수 없다고 답한 값이다. "감지되지 않음(NO)"으로 세지 않고 그 행동의 판단을 보류한다.
 */
public enum Observation {
    YES,
    NO,
    UNKNOWN;

    public static Observation of(boolean value) {
        return value ? YES : NO;
    }
}
