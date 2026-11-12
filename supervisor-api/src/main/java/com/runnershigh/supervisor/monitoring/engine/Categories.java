package com.runnershigh.supervisor.monitoring.engine;

import java.util.Objects;

/**
 * Vision AI 의 5개 카테고리 관찰값(YES / NO / UNKNOWN). 신뢰값은 판정에 쓰지 않으므로 엔진에는 넣지 않는다
 * (저장·표시는 vision 패키지의 CategoryConfidences, SPEC-003 v2).
 */
public record Categories(
        Observation presence,
        Observation lyingDown,
        Observation phoneUsage,
        Observation headDown,
        Observation handVisible) {

    public Categories {
        Objects.requireNonNull(presence, "presence");
        Objects.requireNonNull(lyingDown, "lyingDown");
        Objects.requireNonNull(phoneUsage, "phoneUsage");
        Objects.requireNonNull(headDown, "headDown");
        Objects.requireNonNull(handVisible, "handVisible");
    }

    /** 모든 값이 확정된(true/false) 프레임 */
    public Categories(boolean presence, boolean lyingDown, boolean phoneUsage, boolean headDown, boolean handVisible) {
        this(Observation.of(presence), Observation.of(lyingDown), Observation.of(phoneUsage),
                Observation.of(headDown), Observation.of(handVisible));
    }
}
