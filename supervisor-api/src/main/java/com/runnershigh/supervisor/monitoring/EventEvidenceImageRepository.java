package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.monitoring.engine.EvidenceType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EventEvidenceImageRepository extends JpaRepository<EventEvidenceImage, Long> {

    List<EventEvidenceImage> findByEventIdOrderBySelectionTypeAsc(Long eventId);

    List<EventEvidenceImage> findByEventIdIn(Collection<Long> eventIds);

    Optional<EventEvidenceImage> findByEventIdAndSelectionType(Long eventId, EvidenceType type);
}
