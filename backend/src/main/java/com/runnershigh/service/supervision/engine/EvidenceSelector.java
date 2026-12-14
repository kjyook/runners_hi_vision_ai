package com.runnershigh.service.supervision.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 비몰입 이벤트의 대표 근거 사진 최대 3장을 고른다.
 * <ol>
 *   <li>START: 행동 최초 감지 프레임</li>
 *   <li>MIDDLE: 시작~확정 사이에서 해당 행동이 감지된 프레임 중 중간 시각에 가장 가까운 프레임</li>
 *   <li>CONFIRMATION: 비몰입 확정 시점 프레임</li>
 * </ol>
 * 사진 참조가 없는 프레임은 건너뛰고, 없는 참조를 만들지 않는다. 같은 참조는 한 번만 쓴다.
 */
public final class EvidenceSelector {

    private EvidenceSelector() {
    }

    public static List<EvidencePick> select(EpisodeState episode, List<FrameRef> framesWithBehavior) {
        List<EvidencePick> picks = new ArrayList<>();
        Set<String> usedRefs = new HashSet<>();

        if (hasEvidence(episode.startEvidenceRef())) {
            picks.add(new EvidencePick(EvidenceType.START, episode.startFrameId(), episode.startedAt(), episode.startEvidenceRef()));
            usedRefs.add(episode.startEvidenceRef());
        }

        Instant end = episode.confirmedAt() != null ? episode.confirmedAt() : episode.lastSeenAt();
        Instant mid = episode.startedAt().plus(Duration.between(episode.startedAt(), end).dividedBy(2));
        Optional<FrameRef> middle = framesWithBehavior == null ? Optional.empty() : framesWithBehavior.stream()
                .filter(f -> hasEvidence(f.evidenceRef()))
                .filter(f -> f.capturedAt().isAfter(episode.startedAt()) && f.capturedAt().isBefore(end))
                .filter(f -> !f.frameId().equals(episode.startFrameId()) && !f.frameId().equals(episode.confirmFrameId()))
                .filter(f -> !usedRefs.contains(f.evidenceRef()) && !f.evidenceRef().equals(episode.confirmEvidenceRef()))
                .min(Comparator.<FrameRef>comparingLong(f -> Math.abs(Duration.between(mid, f.capturedAt()).toMillis()))
                        .thenComparing(FrameRef::capturedAt));
        middle.ifPresent(f -> {
            picks.add(new EvidencePick(EvidenceType.MIDDLE, f.frameId(), f.capturedAt(), f.evidenceRef()));
            usedRefs.add(f.evidenceRef());
        });

        if (episode.confirmedAt() != null && hasEvidence(episode.confirmEvidenceRef()) && !usedRefs.contains(episode.confirmEvidenceRef())) {
            picks.add(new EvidencePick(EvidenceType.CONFIRMATION, episode.confirmFrameId(), episode.confirmedAt(), episode.confirmEvidenceRef()));
        }
        return List.copyOf(picks);
    }

    private static boolean hasEvidence(String ref) {
        return ref != null && !ref.isBlank();
    }
}
