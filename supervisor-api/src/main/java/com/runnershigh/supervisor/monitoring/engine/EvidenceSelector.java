package com.runnershigh.supervisor.monitoring.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 비몰입 이벤트의 대표 이미지 최대 3장을 고른다.
 * <ol>
 *   <li>START: 행동 최초 감지 프레임</li>
 *   <li>MIDDLE: 시작~확정 사이에서 해당 행동이 감지된 프레임 중 중간 시각에 가장 가까운 프레임</li>
 *   <li>CONFIRMATION: 비몰입 확정 시점 프레임</li>
 * </ol>
 * 이미지 참조가 없는 프레임은 건너뛰고, 없는 이미지를 만들지 않는다. 같은 참조는 한 번만 쓴다.
 */
public final class EvidenceSelector {

    private EvidenceSelector() {
    }

    public static List<EvidencePick> select(EpisodeState episode, List<FrameRef> framesWithBehavior) {
        List<EvidencePick> picks = new ArrayList<>();
        Set<String> usedRefs = new HashSet<>();

        if (hasImage(episode.startImageRef())) {
            picks.add(new EvidencePick(EvidenceType.START, episode.startFrameId(), episode.startedAt(), episode.startImageRef()));
            usedRefs.add(episode.startImageRef());
        }

        Instant end = episode.confirmedAt() != null ? episode.confirmedAt() : episode.lastSeenAt();
        Instant mid = episode.startedAt().plus(Duration.between(episode.startedAt(), end).dividedBy(2));
        Optional<FrameRef> middle = framesWithBehavior == null ? Optional.empty() : framesWithBehavior.stream()
                .filter(f -> hasImage(f.imageRef()))
                .filter(f -> f.capturedAt().isAfter(episode.startedAt()) && f.capturedAt().isBefore(end))
                .filter(f -> !f.frameId().equals(episode.startFrameId()) && !f.frameId().equals(episode.confirmFrameId()))
                .filter(f -> !usedRefs.contains(f.imageRef()) && !f.imageRef().equals(episode.confirmImageRef()))
                .min(Comparator.<FrameRef>comparingLong(f -> Math.abs(Duration.between(mid, f.capturedAt()).toMillis()))
                        .thenComparing(FrameRef::capturedAt));
        middle.ifPresent(f -> {
            picks.add(new EvidencePick(EvidenceType.MIDDLE, f.frameId(), f.capturedAt(), f.imageRef()));
            usedRefs.add(f.imageRef());
        });

        if (episode.confirmedAt() != null && hasImage(episode.confirmImageRef()) && !usedRefs.contains(episode.confirmImageRef())) {
            picks.add(new EvidencePick(EvidenceType.CONFIRMATION, episode.confirmFrameId(), episode.confirmedAt(), episode.confirmImageRef()));
        }
        return List.copyOf(picks);
    }

    private static boolean hasImage(String ref) {
        return ref != null && !ref.isBlank();
    }
}
