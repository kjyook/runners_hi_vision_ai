package com.runnershigh.supervisor.vision;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface VisionFrameRepository extends JpaRepository<VisionFrame, Long> {

    /** 비동기 판정 대기 프레임(캡처 순서)과 재시도 가능 시각 */
    @Query("""
            select new com.runnershigh.supervisor.vision.PendingFrameRef(f.id, f.nextAttemptAt) from VisionFrame f
            where f.studentId = :studentId and f.outcome = com.runnershigh.supervisor.vision.FrameOutcome.PENDING
            order by f.capturedAt asc, f.id asc
            """)
    List<PendingFrameRef> findPendingQueue(@Param("studentId") Long studentId,
                                           org.springframework.data.domain.Pageable page);

    @Query("select distinct f.studentId from VisionFrame f where f.outcome = com.runnershigh.supervisor.vision.FrameOutcome.PENDING")
    List<Long> findStudentsWithPending();

    Optional<VisionFrame> findByFrameId(String frameId);

    /** 감독관 화면 집계용(SPEC-016): 판정에 반영된 프레임만, 학생·캡처 순서 */
    @Query("""
            select f from VisionFrame f
            where f.studentId in :studentIds and f.capturedAt >= :from
              and f.outcome = com.runnershigh.supervisor.vision.FrameOutcome.APPLIED
            order by f.studentId asc, f.capturedAt asc
            """)
    List<VisionFrame> findAppliedSince(@Param("studentIds") java.util.Collection<Long> studentIds,
                                       @Param("from") Instant from);

    /** 현재 세션의 가장 최근 프레임(감독관 상세의 AI 분석값 표시용) */
    Optional<VisionFrame> findFirstByStudentIdAndSessionIdOrderByCapturedAtDesc(Long studentId, String sessionId);

    /** 근거 이미지 중간 프레임 후보: 판정에 반영된 프레임만 */
    @Query("""
            select f from VisionFrame f
            where f.studentId = :studentId and f.sessionId = :sessionId
              and f.capturedAt >= :from and f.capturedAt <= :to
              and f.outcome = com.runnershigh.supervisor.vision.FrameOutcome.APPLIED
            order by f.capturedAt asc
            """)
    List<VisionFrame> findAppliedInRange(@Param("studentId") Long studentId,
                                        @Param("sessionId") String sessionId,
                                        @Param("from") Instant from,
                                        @Param("to") Instant to);
}
