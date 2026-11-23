package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.monitoring.BehaviorEpisodeEntity;
import com.runnershigh.supervisor.vision.VisionFrame;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/**
 * 학생 지표용 읽기 전용 조회(SPEC-016 WI-04). 감독관 저장소를 고치지 않으려고 따로 둔다.
 * 항상 학생 ID 로 거르므로 다른 학생이 같은 카메라 세션 ID 를 써도 섞이지 않는다.
 */
public interface LearningFrameRepository extends Repository<VisionFrame, Long> {

    /** 판정에 반영된(APPLIED) 프레임만, 캡처 순서. 휴식(PAUSED)·종료·순서 어긋남·실패 프레임은 제외된다 */
    @Query("""
            select f from VisionFrame f
            where f.studentId = :studentId and f.sessionId = :sessionId
              and f.capturedAt >= :from and f.capturedAt < :to
              and f.outcome = com.runnershigh.supervisor.vision.FrameOutcome.APPLIED
            order by f.capturedAt asc, f.id asc
            """)
    List<VisionFrame> findApplied(@Param("studentId") Long studentId, @Param("sessionId") String sessionId,
                                  @Param("from") Instant from, @Param("to") Instant to);

    /** 여러 카메라 세션의 판정 반영 프레임(학생 ID 로 거름), 세션·캡처 순서 */
    @Query("""
            select f from VisionFrame f
            where f.studentId = :studentId and f.sessionId in :sessionIds
              and f.capturedAt >= :from and f.capturedAt < :to
              and f.outcome = com.runnershigh.supervisor.vision.FrameOutcome.APPLIED
            order by f.sessionId asc, f.capturedAt asc, f.id asc
            """)
    List<VisionFrame> findAppliedIn(@Param("studentId") Long studentId,
                                    @Param("sessionIds") java.util.Collection<String> sessionIds,
                                    @Param("from") Instant from, @Param("to") Instant to);

    /** 여러 카메라 세션의 자리 비움 구간 */
    @Query("""
            select e from BehaviorEpisodeEntity e
            where e.studentId = :studentId and e.sessionId in :sessionIds
              and e.behaviorType = com.runnershigh.supervisor.monitoring.engine.Behavior.ABSENCE
              and e.startedAt >= :from and e.startedAt < :to
            """)
    List<BehaviorEpisodeEntity> findAbsencesIn(@Param("studentId") Long studentId,
                                               @Param("sessionIds") java.util.Collection<String> sessionIds,
                                               @Param("from") Instant from, @Param("to") Instant to);

    /** 같은 카메라 세션의 자리 비움 구간(이탈 횟수) */
    @Query("""
            select e from BehaviorEpisodeEntity e
            where e.studentId = :studentId and e.sessionId = :sessionId
              and e.behaviorType = com.runnershigh.supervisor.monitoring.engine.Behavior.ABSENCE
              and e.startedAt >= :from and e.startedAt < :to
            """)
    List<BehaviorEpisodeEntity> findAbsences(@Param("studentId") Long studentId, @Param("sessionId") String sessionId,
                                             @Param("from") Instant from, @Param("to") Instant to);
}
