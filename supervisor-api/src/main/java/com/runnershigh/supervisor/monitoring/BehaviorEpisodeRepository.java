package com.runnershigh.supervisor.monitoring;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BehaviorEpisodeRepository extends JpaRepository<BehaviorEpisodeEntity, Long> {

    List<BehaviorEpisodeEntity> findByStudentIdAndSessionIdAndEndedAtIsNull(Long studentId, String sessionId);

    List<BehaviorEpisodeEntity> findByStudentIdInAndEndedAtIsNull(Collection<Long> studentIds);

    /** 이탈 횟수 집계용(SPEC-016): 기간 안에 시작한 특정 행동 구간 */
    List<BehaviorEpisodeEntity> findByStudentIdInAndBehaviorTypeAndStartedAtGreaterThanEqual(
            Collection<Long> studentIds, com.runnershigh.supervisor.monitoring.engine.Behavior behaviorType,
            java.time.Instant from);
}
