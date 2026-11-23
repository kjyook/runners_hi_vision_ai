package com.runnershigh.supervisor.classroom;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ClassroomStudentRepository extends JpaRepository<ClassroomStudent, Long> {

    List<ClassroomStudent> findByClassroomIdIn(Collection<Long> classroomIds);
}
