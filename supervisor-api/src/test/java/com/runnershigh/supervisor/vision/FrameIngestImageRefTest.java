package com.runnershigh.supervisor.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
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
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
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

/**
 * imageRef 소유권 검증(수신 단계). 학생 기기는 imageRef 를 직접 지정할 수 없고,
 * 수집 서비스도 이 서버에 저장된 같은 학생의 이미지만 참조할 수 있다.
 */
class FrameIngestImageRefTest {

    static final Instant NOW = Instant.parse("2026-11-07T01:00:00Z");
    static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1};

    StudentRepository students = mock(StudentRepository.class);
    MonitoringSessionRepository sessions = mock(MonitoringSessionRepository.class);
    VisionFrameRepository frames = mock(VisionFrameRepository.class);
    VisionImageRepository images = mock(VisionImageRepository.class);
    StudentMonitoringStateRepository states = mock(StudentMonitoringStateRepository.class);
    ImageStore imageStore = mock(ImageStore.class);
    ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    FrameIngestService service;

    final AuthPrincipal student101 = new AuthPrincipal(PrincipalType.STUDENT, 1, 101L, null);
    final AuthPrincipal ingestA = new AuthPrincipal(PrincipalType.INGEST_SERVICE, 1, null, null);

    @BeforeEach
    void setUp() {
        MonitoringProperties props = new MonitoringProperties(null, null, null, null, null, null, null, null, null);
        service = new FrameIngestService(students, sessions, frames, images, states, imageStore, props, publisher,
                Clock.fixed(NOW, ZoneOffset.UTC), 2_097_152);
        stubStudent(101L, 1L);
        stubStudent(102L, 1L);
        when(sessions.findById(anyString())).thenReturn(Optional.empty());
        when(frames.findByFrameId(anyString())).thenReturn(Optional.empty());
        when(images.findByImageRefAndStudentId(anyString(), anyLong())).thenReturn(Optional.empty());
        when(imageStore.writable()).thenReturn(true);
    }

    private void stubStudent(long id, long institutionId) {
        Student s = mock(Student.class);
        when(s.getId()).thenReturn(id);
        when(s.getInstitutionId()).thenReturn(institutionId);
        when(students.findById(id)).thenReturn(Optional.of(s));
    }

    private static VisionResultRequest request(long studentId, String imageRef) {
        return new VisionResultRequest(studentId, "s-" + studentId, "f-" + studentId, OffsetDateTime.ofInstant(NOW.minusSeconds(5), ZoneOffset.ofHours(9)),
                imageRef, null, new VisionResultRequest.CategoriesPayload(true, false, true, false, true));
    }

    private static VisionImage ownedImage(String ref, long studentId) {
        return new VisionImage(ref, studentId, "s-" + studentId, "f-old", "image/jpeg", 16, "x", NOW.minusSeconds(60), NOW.minusSeconds(60));
    }

    @Test
    void 학생이_다른_학생의_imageRef_를_보내면_403_이고_저장하지_않는다() {
        when(images.findByImageRefAndStudentId("img_of_102", 102L)).thenReturn(Optional.of(ownedImage("img_of_102", 102L)));
        ApiException e = assertThrows(ApiException.class, () -> service.accept(student101, request(101, "img_of_102"), null));
        assertEquals(HttpStatus.FORBIDDEN, e.status());
        assertEquals("IMAGE_REF_NOT_ALLOWED", e.code());
        verify(frames, never()).saveAndFlush(any());
    }

    @Test
    void 학생은_자기_imageRef_도_직접_지정할_수_없다() {
        when(images.findByImageRefAndStudentId("img_mine", 101L)).thenReturn(Optional.of(ownedImage("img_mine", 101L)));
        ApiException e = assertThrows(ApiException.class, () -> service.accept(student101, request(101, "img_mine"), null));
        assertEquals("IMAGE_REF_NOT_ALLOWED", e.code());
        verify(frames, never()).saveAndFlush(any());
    }

    @Test
    void 수집_서비스가_다른_기관_학생의_imageRef_를_보내면_403_이고_저장하지_않는다() {
        // img_of_201 은 B 기관 학생(201) 소유 → 학생 101 소유로 조회되지 않음
        ApiException e = assertThrows(ApiException.class, () -> service.accept(ingestA, request(101, "img_of_201"), null));
        assertEquals(HttpStatus.FORBIDDEN, e.status());
        assertEquals("IMAGE_REF_NOT_OWNED", e.code());
        verify(frames, never()).saveAndFlush(any());
    }

    @Test
    void 수집_서비스가_같은_기관_다른_학생의_imageRef_를_보내도_403() {
        when(images.findByImageRefAndStudentId("img_of_102", 102L)).thenReturn(Optional.of(ownedImage("img_of_102", 102L)));
        ApiException e = assertThrows(ApiException.class, () -> service.accept(ingestA, request(101, "img_of_102"), null));
        assertEquals("IMAGE_REF_NOT_OWNED", e.code());
    }

    @Test
    void 수집_서비스가_같은_학생의_서버_저장_이미지를_참조하면_접수된다() {
        when(images.findByImageRefAndStudentId("img_mine", 101L)).thenReturn(Optional.of(ownedImage("img_mine", 101L)));
        IngestResponse r = service.accept(ingestA, request(101, "img_mine"), null);
        assertEquals(IngestResponse.Result.ACCEPTED, r.result());
        assertEquals("img_mine", r.imageRef());
        ArgumentCaptor<VisionFrame> saved = ArgumentCaptor.forClass(VisionFrame.class);
        verify(frames).saveAndFlush(saved.capture());
        assertEquals("img_mine", saved.getValue().getImageRef());
    }

    @Test
    void imageRef_가_없으면_이미지_없이_접수된다() {
        IngestResponse r = service.accept(student101, request(101, null), null);
        assertEquals(IngestResponse.Result.ACCEPTED, r.result());
        assertNull(r.imageRef());
        assertFalse(r.imageStored());
        ArgumentCaptor<VisionFrame> saved = ArgumentCaptor.forClass(VisionFrame.class);
        verify(frames).saveAndFlush(saved.capture());
        assertNull(saved.getValue().getImageRef());
        // 빈 문자열도 "없음"으로 본다
        assertNull(service.accept(student101, new VisionResultRequest(101L, "s-101", "f-blank", OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC),
                " ", null, new VisionResultRequest.CategoriesPayload(true, false, false, false, true)), null).imageRef());
    }

    @Test
    void 업로드한_이미지는_서버가_만든_참조값으로_그_학생_소유로_저장된다() {
        IngestResponse r = service.accept(student101, request(101, null), JPEG);
        assertTrue(r.imageRef().startsWith("img_"));
        assertTrue(r.imageStored());
        ArgumentCaptor<VisionImage> image = ArgumentCaptor.forClass(VisionImage.class);
        verify(images).save(image.capture());
        assertEquals(101L, image.getValue().getStudentId());
        assertEquals(r.imageRef(), image.getValue().getImageRef());
        verify(imageStore).save(r.imageRef(), JPEG, "image/jpeg");
    }

    @Test
    void 다른_학생의_frameId_로_중복_요청하면_그_이미지_참조를_알려주지_않는다() {
        VisionFrame other = new VisionFrame("f-101", 102L, "s-102", NOW, NOW, com.runnershigh.supervisor.monitoring.engine.FrameStatus.OK,
                null, "img_of_102", FrameOutcome.APPLIED);
        when(frames.findByFrameId("f-101")).thenReturn(Optional.of(other));
        ApiException e = assertThrows(ApiException.class, () -> service.accept(student101, request(101, null), null));
        assertEquals(HttpStatus.CONFLICT, e.status());
        assertFalse(e.getMessage().contains("img_of_102"));
    }
}
