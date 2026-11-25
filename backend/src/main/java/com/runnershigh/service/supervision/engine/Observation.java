package com.runnershigh.service.supervision.engine;

/**
 * 관찰 값 하나(팀 계약 "yes" | "no" | "unknown").
 * UNKNOWN 은 모델이 판단하지 못한 값이다. "감지되지 않음(NO)"으로 세지 않고 그 행동의 판단을 보류한다.
 */
public enum Observation {
    YES,
    NO,
    UNKNOWN;

    public static Observation of(boolean value) {
        return value ? YES : NO;
    }

    /** 계약 문자열("yes"/"no"/"unknown") → 값 */
    public static Observation fromWire(String value) {
        return switch (value) {
            case "yes" -> YES;
            case "no" -> NO;
            case "unknown" -> UNKNOWN;
            default -> throw new IllegalArgumentException("알 수 없는 관찰 값: " + value);
        };
    }
}
