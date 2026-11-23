package com.runnershigh.supervisor.monitoring.engine;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 프레임 해석(CLAUDE.md §3.1, SPEC-014 v2).
 * <pre>
 * presence=NO                                 → ABSENCE (다른 카테고리 무시)
 * lyingDown / phoneUsage = YES                → 각각 추적 (동시 감지 시 둘 다)
 * lyingDown·phoneUsage = NO && handVisible=NO → AMBIGUOUS (headDown 값과 무관)
 * 그 외                                        → 추적 없음 = NORMAL (실제 몰입의 확정 증거는 아님)
 * </pre>
 * headDown=true && handVisible=true 는 필기·독서일 수 있어 NORMAL 로 본다.
 * <p>
 * UNKNOWN 은 그 값으로 정해지는 행동을 "판단 보류"로 둔다. 보류된 행동은 감지도 미검출도 아니므로
 * 진행 중인 구간을 늘리지도 끝내지도 않는다. presence 가 UNKNOWN 이면 AMBIGUOUS 도 보류한다
 * (애매 판정은 학생이 자리에 있다는 전제가 필요하다).
 */
public final class FrameClassifier {

    private FrameClassifier() {
    }

    /** 감지된 행동과 판단 보류된 행동. 둘 다 아닌 행동은 미검출이다. */
    public record Classification(Set<Behavior> detected, Set<Behavior> undetermined) {
    }

    /** 감지된 행동만 */
    public static Set<Behavior> classify(Categories c) {
        return classifyDetailed(c).detected();
    }

    public static Classification classifyDetailed(Categories c) {
        if (c == null) {
            return new Classification(Collections.emptySet(), Collections.emptySet());
        }
        if (c.presence() == Observation.NO) {
            return new Classification(Collections.unmodifiableSet(EnumSet.of(Behavior.ABSENCE)), Collections.emptySet());
        }
        EnumSet<Behavior> detected = EnumSet.noneOf(Behavior.class);
        EnumSet<Behavior> undetermined = EnumSet.noneOf(Behavior.class);
        if (c.presence() == Observation.UNKNOWN) {
            undetermined.add(Behavior.ABSENCE);
        }
        mark(c.lyingDown(), Behavior.LYING_DOWN, detected, undetermined);
        mark(c.phoneUsage(), Behavior.PHONE_USAGE, detected, undetermined);

        boolean otherBehavior = c.lyingDown() == Observation.YES || c.phoneUsage() == Observation.YES;
        if (!otherBehavior && c.handVisible() != Observation.YES) {
            boolean allKnown = c.presence() == Observation.YES
                    && c.lyingDown() == Observation.NO && c.phoneUsage() == Observation.NO
                    && c.handVisible() == Observation.NO;
            (allKnown ? detected : undetermined).add(Behavior.AMBIGUOUS);
        }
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
