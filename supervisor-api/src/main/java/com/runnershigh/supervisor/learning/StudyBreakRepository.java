package com.runnershigh.supervisor.learning;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface StudyBreakRepository extends JpaRepository<StudyBreak, Long> {

    List<StudyBreak> findBySessionIdOrderByStartedAtAsc(Long sessionId);

    List<StudyBreak> findBySessionIdInOrderByStartedAtAsc(java.util.Collection<Long> sessionIds);

    Optional<StudyBreak> findFirstBySessionIdAndEndedAtIsNull(Long sessionId);
}
