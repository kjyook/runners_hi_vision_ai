package com.runnershigh.supervisor.vision;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VisionImageRepository extends JpaRepository<VisionImage, String> {

    Optional<VisionImage> findFirstByStudentIdAndSessionIdOrderByCapturedAtDesc(Long studentId, String sessionId);

    Optional<VisionImage> findByImageRefAndStudentId(String imageRef, Long studentId);
}
