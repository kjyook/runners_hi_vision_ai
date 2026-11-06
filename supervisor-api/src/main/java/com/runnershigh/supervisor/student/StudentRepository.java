package com.runnershigh.supervisor.student;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface StudentRepository extends JpaRepository<Student, Long> {

    List<Student> findByInstitutionIdOrderByIdAsc(Long institutionId);

    Optional<Student> findByIdAndInstitutionId(Long id, Long institutionId);

    /** 학생 단위 직렬화: 같은 학생의 프레임은 한 번에 하나씩 판정한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Student s where s.id = :id")
    Optional<Student> findForUpdate(@Param("id") Long id);
}
