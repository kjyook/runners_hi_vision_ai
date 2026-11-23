package com.runnershigh.service.supervision.engine;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 다섯 관찰 → 추적 행동(ADR-0010 결정 13, 엄격하지 않은 규칙).
 * <pre>
 * personVisible=NO        → ABSENCE (다른 값 무시)
 * phoneInteraction=YES    → PHONE_USAGE
 * deskResting=YES         → LYING_DOWN (동시 감지 시 둘 다 추적)
 * 그 외                    → 추적 없음 = 몰입
 * </pre>
 * headDown·readingOrWriting 은 판정에 쓰지 않는다.
 * <p>
 * UNKNOWN 은 그 값으로 정해지는 행동을 "판단 보류"로 둔다. 보류된 행동은 진행 중인 구간을 늘리지도 끝내지도 않는다.
 * 프레임 상태로는 "의심(판단 불가)"이 된다.
 */
public final class FrameClassifier {

    private FrameClassifier() {
    }

    /** 감지된 행동과 판단 보류된 행동. 둘 다 아닌 행동은 미검출이다. */
    public record Classification(Set<Behavior> detected, Set<Behavior> undetermined) {
    }

    /** 감지된 행동만 */
    public static Set<Behavior> classify(StudyFactors f) {
        return classifyDetailed(f).detected();
    }

    public static Classification classifyDetailed(StudyFactors f) {
        if (f == null) {
            return new Classification(Collections.emptySet(), Collections.emptySet());
        }
        if (f.personVisible() == Observation.NO) {
            return new Classification(Collections.unmodifiableSet(EnumSet.of(Behavior.ABSENCE)), Collections.emptySet());
        }
        EnumSet<Behavior> detected = EnumSet.noneOf(Behavior.class);
        EnumSet<Behavior> undetermined = EnumSet.noneOf(Behavior.class);
        if (f.personVisible() == Observation.UNKNOWN) {
            undetermined.add(Behavior.ABSENCE);
        }
        mark(f.phoneInteraction(), Behavior.PHONE_USAGE, detected, undetermined);
        mark(f.deskResting(), Behavior.LYING_DOWN, detected, undetermined);
        return new Classification(Collections.unmodifiableSet(detected), Collections.unmodifiableSet(undetermined));
    }

    private static void mark(Observation o, Behavior b, Set<Behavior> detected, Set<Behavior> undetermined) {
        if (o == Observation.YES) {
            detected.add(b);
        } else if (o == Observation.UNKNOWN) {
            undetermined.add(b);
        }
    }
}
