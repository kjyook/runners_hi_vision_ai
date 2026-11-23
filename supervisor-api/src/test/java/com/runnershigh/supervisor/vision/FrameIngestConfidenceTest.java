package com.runnershigh.supervisor.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.PrincipalType;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.image.ImageStore;
import com.runnershigh.supervisor.monitoring.MonitoringProperties;
import com.runnershigh.supervisor.monitoring.StudentMonitoringStateRepository;
import com.runnershigh.supervisor.monitoring.engine.Categories;
import com.runnershigh.supervisor.monitoring.engine.FrameStatus;
import com.runnershigh.supervisor.monitoring.engine.Observation;
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import com.runnershigh.supervisor.supervisor.SupervisorQueryService;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;

/** SPEC-014 v2: 신뢰값·unknown 은 저장·표시만 하고, 같은 frameId 재전송 비교에도 포함한다. */
class FrameIngestConfidenceTest {

    static final Instant NOW = Instant.parse("2026-11-10T05:00:00Z");
    static final Instant CAPTURED = NOW.minusSeconds(5);

    StudentRepository students = mock(StudentRepository.class);
    MonitoringSessionRepository sessions = mock(MonitoringSessionRepository.class);
    VisionFrameRepository frames = mock(VisionFrameRepository.class);
    FrameIngestService service;
    final AuthPrincipal student101 = new AuthPrincipal(PrincipalType.STUDENT, 1, 101L, null);

    @BeforeEach
    void setUp() {
        ImageStore imageStore = mock(ImageStore.class);
        when(imageStore.writable()).thenReturn(true);
        service = new FrameIngestService(students, sessions, frames, mock(VisionImageRepository.class),
                mock(StudentMonitoringStateRepository.class), imageStore,
                new MonitoringProperties(null, null, null, null, null, null, null, null, null),
                mock(ApplicationEventPublisher.class), Clock.fixed(NOW, ZoneOffset.UTC), 2_097_152);
        Student s = mock(Student.class);
        when(s.getId()).thenReturn(101L);
        when(s.getInstitutionId()).thenReturn(1L);
        when(students.findById(101L)).thenReturn(Optional.of(s));
        when(sessions.findById(anyString())).thenReturn(Optional.empty());
        when(frames.findByFrameId(anyString())).thenReturn(Optional.empty());
    }

    private static VisionResultRequest request(Double phoneConfidence) {
        VisionResultRequest.CategoriesPayload c = new VisionResultRequest.CategoriesPayload(
                new CategoryValue(Observation.YES, 0.97),
                CategoryValue.of(false),
                new CategoryValue(Observation.UNKNOWN, phoneConfidence),
                new CategoryValue(Observation.UNKNOWN, null),
                new CategoryValue(Observation.YES, 0.8));
        return new VisionResultRequest(101L, "s-101", "f-1", OffsetDateTime.ofInstant(CAPTURED, ZoneOffset.ofHours(9)),
                null, null, c);
    }

    @Test
    void 카테고리_값과_신뢰값을_그대로_저장한다() {
        service.accept(student101, request(0.41), null);
        ArgumentCaptor<VisionFrame> saved = ArgumentCaptor.forClass(VisionFrame.class);
        verify(frames).saveAndFlush(saved.capture());
        VisionFrame f = saved.getValue();
        assertEquals(new Categories(Observation.YES, Observation.NO, Observation.UNKNOWN, Observation.UNKNOWN,
                Observation.YES), f.categories());
        assertEquals(new CategoryConfidences(0.97, null, 0.41, null, 0.8), f.confidences());
    }

    @Test
    void 신뢰값만_다른_재전송은_내용_불일치_409() {
        VisionFrame first = new VisionFrame("f-1", 101L, "s-101", CAPTURED, NOW, FrameStatus.OK,
                request(0.41).categories().toCategories(), request(0.41).categories().toConfidences(), null,
                FrameOutcome.APPLIED);
        when(frames.findByFrameId("f-1")).thenReturn(Optional.of(first));

        assertEquals(IngestResponse.Result.DUPLICATE, service.accept(student101, request(0.41), null).result());
        ApiException e = assertThrows(ApiException.class, () -> service.accept(student101, request(0.55), null));
        assertEquals(HttpStatus.CONFLICT, e.status());
        assertEquals("FRAME_ID_CONTENT_MISMATCH", e.code());
        verify(frames, never()).saveAndFlush(any());
    }

    @Test
    void 감독관_상세의_AI_분석값은_값과_신뢰값을_그대로_보여준다() {
        VisionFrame f = new VisionFrame("f-1", 101L, "s-101", CAPTURED, NOW, FrameStatus.OK,
                request(0.41).categories().toCategories(), request(0.41).categories().toConfidences(), null,
                FrameOutcome.APPLIED);
        var view = SupervisorQueryService.observationView(f);
        assertEquals("f-1", view.frameId());
        assertEquals(Observation.UNKNOWN, view.categories().phoneUsage().value());
        assertEquals(0.41, view.categories().phoneUsage().confidence());
        assertNull(view.categories().lyingDown().confidence());

        VisionFrame unavailable = new VisionFrame("f-2", 101L, "s-101", CAPTURED, NOW, FrameStatus.UNAVAILABLE,
                null, null, FrameOutcome.APPLIED);
        assertNull(SupervisorQueryService.observationView(unavailable).categories());
    }
}
