package com.runnershigh.supervisor.alert;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SupervisorAlertRepository extends JpaRepository<SupervisorAlert, Long> {

    List<SupervisorAlert> findByInstitutionIdOrderByCreatedAtDesc(Long institutionId, Pageable pageable);

    List<SupervisorAlert> findByInstitutionIdAndAcknowledgedAtIsNullOrderByCreatedAtDesc(Long institutionId, Pageable pageable);

    List<SupervisorAlert> findByInstitutionIdAndAcknowledgedAtIsNotNullOrderByCreatedAtDesc(Long institutionId, Pageable pageable);

    List<SupervisorAlert> findByInstitutionIdAndAcknowledgedAtIsNull(Long institutionId);

    Optional<SupervisorAlert> findByIdAndInstitutionId(Long id, Long institutionId);

    Optional<SupervisorAlert> findByEventId(Long eventId);
}
