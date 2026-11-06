package com.runnershigh.supervisor.monitoring;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface StudentMonitoringStateRepository extends JpaRepository<StudentMonitoringState, Long> {

    @Query("""
            select s.studentId from StudentMonitoringState s
            where s.status <> com.runnershigh.supervisor.monitoring.engine.MonitoringStatus.CHECK_REQUIRED
              and s.lastReceivedAt is not null and s.lastReceivedAt < :cutoff
            """)
    List<Long> findStaleCandidates(@Param("cutoff") Instant cutoff);
}
