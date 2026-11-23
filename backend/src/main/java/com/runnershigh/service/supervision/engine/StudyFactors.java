package com.runnershigh.service.supervision.engine;

import java.util.Objects;

/**
 * 팀 서비스의 다섯 관찰 값(packages/contracts observation.ts 의 studyFactorKeys, ADR-0010 결정 4).
 * 실시간 판정에는 personVisible·phoneInteraction·deskResting 만 쓰고,
 * headDown·readingOrWriting 은 저장·표시용이다(ADR-0010 결정 13).
 */
public record StudyFactors(
        Observation personVisible,
        Observation phoneInteraction,
        Observation headDown,
        Observation readingOrWriting,
        Observation deskResting) {

    public StudyFactors {
        Objects.requireNonNull(personVisible, "personVisible");
        Objects.requireNonNull(phoneInteraction, "phoneInteraction");
        Objects.requireNonNull(headDown, "headDown");
        Objects.requireNonNull(readingOrWriting, "readingOrWriting");
        Objects.requireNonNull(deskResting, "deskResting");
    }

    /** 모든 값이 확정된(yes/no) 관찰 */
    public StudyFactors(boolean personVisible, boolean phoneInteraction, boolean headDown,
            boolean readingOrWriting, boolean deskResting) {
        this(Observation.of(personVisible), Observation.of(phoneInteraction), Observation.of(headDown),
                Observation.of(readingOrWriting), Observation.of(deskResting));
    }
}
