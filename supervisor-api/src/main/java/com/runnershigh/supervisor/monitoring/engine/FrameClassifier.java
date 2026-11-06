package com.runnershigh.supervisor.monitoring.engine;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 프레임 해석(CLAUDE.md §3.1).
 * <pre>
 * presence=false                         → ABSENCE (다른 카테고리 무시)
 * lyingDown / phoneUsage                 → 각각 추적 (동시 감지 시 둘 다)
 * 위 행동 없음 && handVisible=false       → AMBIGUOUS (headDown 값과 무관)
 * 그 외                                  → 빈 집합 = NORMAL (실제 몰입의 확정 증거는 아님)
 * </pre>
 * headDown=true && handVisible=true 는 필기·독서일 수 있어 NORMAL 로 본다.
 */
public final class FrameClassifier {

    private FrameClassifier() {
    }

    public static Set<Behavior> classify(Categories c) {
        if (c == null) {
            return Collections.emptySet();
        }
        if (!c.presence()) {
            return Collections.unmodifiableSet(EnumSet.of(Behavior.ABSENCE));
        }
        EnumSet<Behavior> detected = EnumSet.noneOf(Behavior.class);
        if (c.lyingDown()) {
            detected.add(Behavior.LYING_DOWN);
        }
        if (c.phoneUsage()) {
            detected.add(Behavior.PHONE_USAGE);
        }
        if (detected.isEmpty() && !c.handVisible()) {
            detected.add(Behavior.AMBIGUOUS);
        }
        return Collections.unmodifiableSet(detected);
    }
}
