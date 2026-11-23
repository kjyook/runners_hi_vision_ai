package com.runnershigh.supervisor.learning;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface StudySessionRepository extends JpaRepository<StudySession, Long> {

    Optional<StudySession> findFirstByStudentIdAndEndedAtIsNullOrderByStartedAtDesc(Long studentId);

    Optional<StudySession> findByIdAndStudentId(Long id, Long studentId);

    Optional<StudySession> findByRequestId(String requestId);

    Optional<StudySession> findByMonitoringSessionId(String monitoringSessionId);

    /** [from, to) 와 겹치는 학생 세션(진행 중 포함), 시작 순서 */
    @Query("""
            select s from StudySession s
            where s.studentId = :studentId and s.startedAt < :to and (s.endedAt is null or s.endedAt > :from)
            order by s.startedAt asc, s.id asc
            """)
    List<StudySession> findOverlapping(@Param("studentId") Long studentId, @Param("from") Instant from,
                                       @Param("to") Instant to);
}
