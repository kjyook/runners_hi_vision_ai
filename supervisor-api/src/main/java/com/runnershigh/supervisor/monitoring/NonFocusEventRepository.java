package com.runnershigh.supervisor.monitoring;

import org.springframework.data.repository.query.Param;

import org.springframework.data.jpa.repository.Query;

import com.runnershigh.supervisor.monitoring.engine.Behavior;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface NonFocusEventRepository extends JpaRepository<NonFocusEvent, Long> {

    List<NonFocusEvent> findByStudentIdOrderByConfirmedAtDesc(Long studentId, Pageable pageable);

    Optional<NonFocusEvent> findByIdAndInstitutionId(Long id, Long institutionId);

    // ---- 감독관 알림(이벤트 1건 = 알림 1건, SPEC-015 v3). 쿨다운으로 띄우지 않은 이벤트(notified=false)는 빼고 본다(SPEC-016) ----

    List<NonFocusEvent> findByInstitutionIdAndNotifiedTrueOrderByConfirmedAtDesc(Long institutionId, Pageable pageable);

    List<NonFocusEvent> findByInstitutionIdAndNotifiedTrueAndAcknowledgedAtIsNullOrderByConfirmedAtDesc(Long institutionId, Pageable pageable);

    List<NonFocusEvent> findByInstitutionIdAndNotifiedTrueAndAcknowledgedAtIsNotNullOrderByConfirmedAtDesc(Long institutionId, Pageable pageable);

    List<NonFocusEvent> findByInstitutionIdAndNotifiedTrueAndAcknowledgedAtIsNull(Long institutionId);

    /** 학생 상세의 비몰입 이력(상태 확인 필요 이벤트 제외) */
    List<NonFocusEvent> findByStudentIdAndKindOrderByConfirmedAtDesc(Long studentId, EventKind kind, Pageable pageable);

    /** 진행 중인 상태 확인 필요 이벤트 */
    Optional<NonFocusEvent> findFirstByStudentIdAndKindAndEndedAtIsNullOrderByConfirmedAtDesc(Long studentId, EventKind kind);

    /** 쿨다운 판단: 같은 학생·종류·사유로 마지막으로 띄운 알림 */
    @Query("""
            select e from NonFocusEvent e
            where e.studentId = :studentId and e.kind = :kind and e.notified = true and e.id <> :excludeId
              and ((:reason is null and e.reason is null) or e.reason = :reason)
            order by e.confirmedAt desc
            """)
    List<NonFocusEvent> findLastNotified(@Param("studentId") Long studentId, @Param("kind") EventKind kind,
                                         @Param("reason") Behavior reason, @Param("excludeId") Long excludeId,
                                         Pageable pageable);
}
