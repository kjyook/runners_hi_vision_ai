package com.runnershigh.supervisor.learning;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface NavSubjectRepository extends JpaRepository<NavSubject, Long> {

    /** 기관 전용 과목 + 공통 과목 */
    @Query("""
            select s from NavSubject s where s.institutionId is null or s.institutionId = :institutionId
            order by s.displayOrder asc, s.id asc
            """)
    List<NavSubject> findVisible(@Param("institutionId") long institutionId);
}
