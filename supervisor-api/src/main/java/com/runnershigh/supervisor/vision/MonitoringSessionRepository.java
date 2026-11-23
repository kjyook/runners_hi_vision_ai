package com.runnershigh.supervisor.vision;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MonitoringSessionRepository extends JpaRepository<MonitoringSession, String> {

    List<MonitoringSession> findByStudentIdAndStateIn(Long studentId, Collection<SessionState> states);
}
