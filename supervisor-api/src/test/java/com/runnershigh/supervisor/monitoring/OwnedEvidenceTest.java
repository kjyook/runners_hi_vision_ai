package com.runnershigh.supervisor.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.runnershigh.supervisor.alert.AlertService;
import com.runnershigh.supervisor.monitoring.engine.EngineConfig;
import com.runnershigh.supervisor.monitoring.engine.EvidencePick;
import com.runnershigh.supervisor.monitoring.engine.EvidenceType;
import com.runnershigh.supervisor.monitoring.engine.MonitoringEngine;
import com.runnershigh.supervisor.student.StudentRepository;
import com.runnershigh.supervisor.vision.MonitoringSessionRepository;
import com.runnershigh.supervisor.vision.VisionFrameRepository;
import com.runnershigh.supervisor.vision.VisionImage;
import com.runnershigh.supervisor.vision.VisionImageRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

/** openEvent 가 근거로 저장할 이미지: 서버가 저장했고 그 학생 소유로 확인된 참조만 남는다. */
class OwnedEvidenceTest {

    static final Instant T = Instant.parse("2026-11-07T01:00:00Z");

    @Test
    void 검증되지_않은_참조는_근거에서_제외된다() {
        VisionImageRepository images = mock(VisionImageRepository.class);
        when(images.findByImageRefAndStudentId(anyString(), anyLong())).thenReturn(Optional.empty());
        when(images.findByImageRefAndStudentId("img_own", 102L))
                .thenReturn(Optional.of(new VisionImage("img_own", 102L, "s", "f", "image/jpeg", 1, "x", T, T)));
        MonitoringService service = new MonitoringService(mock(StudentRepository.class), mock(MonitoringSessionRepository.class),
                mock(VisionFrameRepository.class), mock(StudentMonitoringStateRepository.class), mock(BehaviorEpisodeRepository.class),
                mock(NonFocusEventRepository.class), mock(EventEvidenceImageRepository.class), images, mock(AlertService.class),
                new MonitoringEngine(EngineConfig.defaults()),
                new MonitoringProperties(null, null, null, null, null, null, null, null, null),
                mock(ApplicationEventPublisher.class), Clock.systemUTC());

        List<EvidencePick> picks = List.of(
                new EvidencePick(EvidenceType.START, "f1", T, "img_own"),
                new EvidencePick(EvidenceType.MIDDLE, "f2", T, "img_of_other_student"),
                new EvidencePick(EvidenceType.CONFIRMATION, "f3", T, "external-ref-from-client"));

        List<EvidencePick> owned = service.ownedEvidence(102L, picks);
        assertEquals(1, owned.size());
        assertEquals("img_own", owned.get(0).imageRef());
        assertEquals(0, service.ownedEvidence(103L, picks).size());
    }
}
