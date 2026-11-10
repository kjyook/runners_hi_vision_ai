package com.runnershigh.supervisor.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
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
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

/** 같은 frameId 재수신: 내용이 같으면 DUPLICATE, 다르면 409. frameId 와 무관한 제약 위반은 DUPLICATE 로 감추지 않는다. */
class FrameIngestDuplicateTest {

    static final Instant NOW = Instant.parse("2026-11-09T01:00:00Z");
    static final Instant CAPTURED = NOW.minusSeconds(5);
    static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1};
    static final byte[] OTHER_JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 2};

    StudentRepository students = mock(StudentRepository.class);
    MonitoringSessionRepository sessions = mock(MonitoringSessionRepository.class);
    VisionFrameRepository frames = mock(VisionFrameRepository.class);
    VisionImageRepository images = mock(VisionImageRepository.class);
    ImageStore imageStore = mock(ImageStore.class);
    FrameIngestService service;
    final AuthPrincipal student101 = new AuthPrincipal(PrincipalType.STUDENT, 1, 101L, null);

    @BeforeEach
    void setUp() {
        service = new FrameIngestService(students, sessions, frames, images, mock(StudentMonitoringStateRepository.class),
                imageStore, new MonitoringProperties(null, null, null, null, null, null, null, null, null),
                mock(ApplicationEventPublisher.class), Clock.fixed(NOW, ZoneOffset.UTC), 2_097_152);
        Student s = mock(Student.class);
        when(s.getId()).thenReturn(101L);
        when(s.getInstitutionId()).thenReturn(1L);
        when(students.findById(101L)).thenReturn(Optional.of(s));
        when(sessions.findById(anyString())).thenReturn(Optional.empty());
        when(imageStore.writable()).thenReturn(true);
    }

    private static VisionResultRequest request(Instant capturedAt, boolean phone) {
        return new VisionResultRequest(101L, "s-101", "f-1", OffsetDateTime.ofInstant(capturedAt, ZoneOffset.ofHours(9)),
                null, null, new VisionResultRequest.CategoriesPayload(true, false, phone, false, true));
    }

    private void existing(String imageRef) {
        VisionFrame f = new VisionFrame("f-1", 101L, "s-101", CAPTURED, NOW, FrameStatus.OK,
                new Categories(true, false, true, false, true), imageRef, FrameOutcome.APPLIED);
        when(frames.findByFrameId("f-1")).thenReturn(Optional.of(f));
    }

    @Test
    void 같은_내용의_재전송은_DUPLICATE_이고_다시_저장하지_않는다() {
        existing(null);
        // 캡처 시각의 1ms 미만 차이(DB 밀리초 보관)는 같은 값
        IngestResponse r = service.accept(student101, request(CAPTURED.plusNanos(300_000), true), null);
        assertEquals(IngestResponse.Result.DUPLICATE, r.result());
        verify(frames, never()).saveAndFlush(any());
        verify(imageStore, never()).save(anyString(), any(), anyString());
    }

    @Test
    void 같은_frameId_에_카테고리나_시각이_다르면_409_이고_처음_내용을_유지한다() {
        existing(null);
        ApiException e = assertThrows(ApiException.class, () -> service.accept(student101, request(CAPTURED, false), null));
        assertEquals(HttpStatus.CONFLICT, e.status());
        assertEquals("FRAME_ID_CONTENT_MISMATCH", e.code());
        ApiException e2 = assertThrows(ApiException.class,
                () -> service.accept(student101, request(CAPTURED.plusSeconds(20), true), null));
        assertEquals("FRAME_ID_CONTENT_MISMATCH", e2.code());
        verify(frames, never()).saveAndFlush(any());
    }

    @Test
    void 이미지는_SHA256_으로_비교한다() {
        existing("img_a");
        when(images.findById("img_a")).thenReturn(Optional.of(new VisionImage("img_a", 101L, "s-101", "f-1",
                "image/jpeg", JPEG.length, FrameIngestService.sha256(JPEG), CAPTURED, NOW)));
        assertEquals(IngestResponse.Result.DUPLICATE, service.accept(student101, request(CAPTURED, true), JPEG).result());
        ApiException e = assertThrows(ApiException.class, () -> service.accept(student101, request(CAPTURED, true), OTHER_JPEG));
        assertEquals("FRAME_ID_CONTENT_MISMATCH", e.code());
        // 처음엔 이미지가 있었는데 재전송에 없으면 다른 내용
        assertThrows(ApiException.class, () -> service.accept(student101, request(CAPTURED, true), null));
    }

    @Test
    void 동시_수신으로_제약_위반이_나면_먼저_저장된_프레임과_비교한다() {
        DataIntegrityViolationException dup = new DataIntegrityViolationException("uk_vision_frames_frame_id");
        existing(null);
        IngestResponse r = service.resolveAfterConstraintViolation(student101, request(CAPTURED, true), null, dup);
        assertEquals(IngestResponse.Result.DUPLICATE, r.result());
        ApiException e = assertThrows(ApiException.class,
                () -> service.resolveAfterConstraintViolation(student101, request(CAPTURED, false), null, dup));
        assertEquals("FRAME_ID_CONTENT_MISMATCH", e.code());
    }

    @Test
    void frameId_와_무관한_제약_위반은_DUPLICATE_로_바꾸지_않는다() {
        when(frames.findByFrameId("f-1")).thenReturn(Optional.empty());
        DataIntegrityViolationException other = new DataIntegrityViolationException("other constraint");
        DataIntegrityViolationException thrown = assertThrows(DataIntegrityViolationException.class,
                () -> service.resolveAfterConstraintViolation(student101, request(CAPTURED, true), null, other));
        assertSame(other, thrown);
    }
}
