package com.runnershigh.supervisor.classroom;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ClassroomRepository extends JpaRepository<Classroom, Long> {

    List<Classroom> findByInstitutionIdOrderByDisplayOrderAscIdAsc(Long institutionId);

    Optional<Classroom> findByIdAndInstitutionId(Long id, Long institutionId);
}
