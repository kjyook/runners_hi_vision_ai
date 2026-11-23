package com.runnershigh.supervisor.learning;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface StudyPlanRepository extends JpaRepository<StudyPlan, Long> {

    List<StudyPlan> findByStudentIdAndPlanDateAndDeletedAtIsNullOrderByIdAsc(Long studentId, LocalDate planDate);

    List<StudyPlan> findByStudentIdAndPlanDateBetweenAndDeletedAtIsNullOrderByPlanDateAscIdAsc(Long studentId, LocalDate from,
                                                                                               LocalDate to);

    List<StudyPlan> findByIdIn(java.util.Collection<Long> ids);

    /** 본인 소유·삭제 안 된 계획만(아니면 404) */
    Optional<StudyPlan> findByIdAndStudentIdAndDeletedAtIsNull(Long id, Long studentId);
}
