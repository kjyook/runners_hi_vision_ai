package com.runnershigh.supervisor.monitoring;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BehaviorEpisodeRepository extends JpaRepository<BehaviorEpisodeEntity, Long> {

    List<BehaviorEpisodeEntity> findByStudentIdAndSessionIdAndEndedAtIsNull(Long studentId, String sessionId);

    List<BehaviorEpisodeEntity> findByStudentIdInAndEndedAtIsNull(Collection<Long> studentIds);
}
