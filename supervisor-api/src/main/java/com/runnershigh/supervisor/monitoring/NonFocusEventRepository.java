package com.runnershigh.supervisor.monitoring;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface NonFocusEventRepository extends JpaRepository<NonFocusEvent, Long> {

    List<NonFocusEvent> findByStudentIdOrderByConfirmedAtDesc(Long studentId, Pageable pageable);

    Optional<NonFocusEvent> findByIdAndInstitutionId(Long id, Long institutionId);

    // ---- 감독관 알림(이벤트 1건 = 알림 1건, SPEC-003 v3) ----

    List<NonFocusEvent> findByInstitutionIdOrderByConfirmedAtDesc(Long institutionId, Pageable pageable);

    List<NonFocusEvent> findByInstitutionIdAndAcknowledgedAtIsNullOrderByConfirmedAtDesc(Long institutionId, Pageable pageable);

    List<NonFocusEvent> findByInstitutionIdAndAcknowledgedAtIsNotNullOrderByConfirmedAtDesc(Long institutionId, Pageable pageable);

    List<NonFocusEvent> findByInstitutionIdAndAcknowledgedAtIsNull(Long institutionId);
}
