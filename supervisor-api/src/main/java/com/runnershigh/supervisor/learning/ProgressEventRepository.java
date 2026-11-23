package com.runnershigh.supervisor.learning;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProgressEventRepository extends JpaRepository<ProgressEvent, Long> {

    Optional<ProgressEvent> findFirstByPlanIdOrderByRecordedAtDescIdDesc(Long planId);

    Optional<ProgressEvent> findByRequestId(String requestId);

    List<ProgressEvent> findByPlanIdOrderByRecordedAtAscIdAsc(Long planId);

    List<ProgressEvent> findByStudentIdAndRecordedAtGreaterThanEqualOrderByRecordedAtAscIdAsc(Long studentId,
                                                                                            java.time.Instant from);
}
