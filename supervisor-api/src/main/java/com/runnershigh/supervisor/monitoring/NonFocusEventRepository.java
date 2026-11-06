package com.runnershigh.supervisor.monitoring;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface NonFocusEventRepository extends JpaRepository<NonFocusEvent, Long> {

    List<NonFocusEvent> findByStudentIdOrderByConfirmedAtDesc(Long studentId, Pageable pageable);

    Optional<NonFocusEvent> findByIdAndInstitutionId(Long id, Long institutionId);
}
