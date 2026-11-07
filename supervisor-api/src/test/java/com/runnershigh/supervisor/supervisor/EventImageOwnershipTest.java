package com.runnershigh.supervisor.supervisor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.runnershigh.supervisor.alert.SupervisorAlertRepository;
import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.PrincipalType;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.image.ImageStore;
import com.runnershigh.supervisor.image.StoredImage;
import com.runnershigh.supervisor.monitoring.BehaviorEpisodeRepository;
import com.runnershigh.supervisor.monitoring.EventEvidenceImage;
import com.runnershigh.supervisor.monitoring.EventEvidenceImageRepository;
import com.runnershigh.supervisor.monitoring.NonFocusEvent;
import com.runnershigh.supervisor.monitoring.NonFocusEventRepository;
import com.runnershigh.supervisor.monitoring.StudentMonitoringStateRepository;
import com.runnershigh.supervisor.monitoring.engine.EngineConfig;
import com.runnershigh.supervisor.monitoring.engine.EvidenceType;
import com.runnershigh.supervisor.monitoring.engine.MonitoringEngine;
import com.runnershigh.supervisor.score.NonFocusScoreProvider;
import com.runnershigh.supervisor.student.InstitutionRepository;
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import com.runnershigh.supervisor.student.SupervisorRepository;
import com.runnershigh.supervisor.vision.MonitoringSessionRepository;
import com.runnershigh.supervisor.vision.VisionImage;
import com.runnershigh.supervisor.vision.VisionImageRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * 근거 이미지 원본 조회: 이벤트의 기관뿐 아니라 참조된 이미지의 소유 학생·기관까지 확인한다.
 */
class EventImageOwnershipTest {

    static final Instant T = Instant.parse("2026-11-07T01:00:00Z");
    static final byte[] BYTES = {1, 2, 3};

    StudentRepository students = mock(StudentRepository.class);
    NonFocusEventRepository events = mock(NonFocusEventRepository.class);
    EventEvidenceImageRepository evidence = mock(EventEvidenceImageRepository.class);
    VisionImageRepository visionImages = mock(VisionImageRepository.class);
    ImageStore imageStore = mock(ImageStore.class);
    SupervisorQueryService query;

    final AuthPrincipal supervisorA = new AuthPrincipal(PrincipalType.SUPERVISOR, 1, null, 1L);

    @BeforeEach
    void setUp() {
        query = new SupervisorQueryService(students, mock(StudentMonitoringStateRepository.class), mock(MonitoringSessionRepository.class),
                mock(BehaviorEpisodeRepository.class), events, evidence, mock(SupervisorAlertRepository.class),
                mock(SupervisorRepository.class), mock(InstitutionRepository.class), mock(NonFocusScoreProvider.class),
                imageStore, new MonitoringEngine(EngineConfig.defaults()), visionImages, Clock.systemUTC());
        when(events.findByIdAndInstitutionId(anyLong(), anyLong())).thenReturn(Optional.empty());
        when(visionImages.findByImageRefAndStudentId(anyString(), anyLong())).thenReturn(Optional.empty());
        when(students.findByIdAndInstitutionId(anyLong(), anyLong())).thenReturn(Optional.empty());
        when(evidence.findByEventIdAndSelectionType(anyLong(), any())).thenReturn(Optional.empty());
        when(imageStore.load(anyString())).thenReturn(Optional.of(new StoredImage(BYTES, "image/jpeg")));
    }

    private void event(long eventId, long studentId, long institutionId) {
        NonFocusEvent e = mock(NonFocusEvent.class);
        when(e.getId()).thenReturn(eventId);
        when(e.getStudentId()).thenReturn(studentId);
        when(e.getInstitutionId()).thenReturn(institutionId);
        when(events.findByIdAndInstitutionId(eventId, institutionId)).thenReturn(Optional.of(e));
    }

    private void evidenceRow(long eventId, String ref) {
        when(evidence.findByEventIdAndSelectionType(eventId, EvidenceType.START))
                .thenReturn(Optional.of(new EventEvidenceImage(eventId, ref, "f", T, EvidenceType.START)));
    }

    private void image(String ref, long ownerStudentId) {
        when(visionImages.findByImageRefAndStudentId(ref, ownerStudentId))
                .thenReturn(Optional.of(new VisionImage(ref, ownerStudentId, "s", "f", "image/jpeg", 3, "x", T, T)));
    }

    private void studentIn(long studentId, long institutionId) {
        Student s = mock(Student.class);
        when(s.getId()).thenReturn(studentId);
        when(s.getInstitutionId()).thenReturn(institutionId);
        when(students.findByIdAndInstitutionId(studentId, institutionId)).thenReturn(Optional.of(s));
    }

    private void assertNotFound(long eventId) {
        ApiException e = assertThrows(ApiException.class, () -> query.eventImage(supervisorA, eventId, EvidenceType.START));
        assertEquals(HttpStatus.NOT_FOUND, e.status());
    }

    @Test
    void 정상_이미지는_원본을_돌려준다() {
        event(10, 102, 1);
        evidenceRow(10, "img_ok");
        image("img_ok", 102);
        studentIn(102, 1);
        StoredImage img = query.eventImage(supervisorA, 10, EvidenceType.START);
        assertArrayEquals(BYTES, img.bytes());
    }

    @Test
    void 근거가_다른_학생_이미지를_가리키면_404_이고_원본을_읽지_않는다() {
        event(11, 102, 1);
        evidenceRow(11, "img_of_103");
        image("img_of_103", 103); // 같은 기관 다른 학생 소유
        studentIn(102, 1);
        studentIn(103, 1);
        assertNotFound(11);
        verify(imageStore, never()).load(anyString());
    }

    @Test
    void 근거가_다른_기관_학생_이미지를_가리키면_404() {
        event(12, 102, 1);
        evidenceRow(12, "img_of_201");
        image("img_of_201", 201); // B 기관 학생
        studentIn(102, 1);
        assertNotFound(12);
        verify(imageStore, never()).load(anyString());
    }

    @Test
    void 이벤트와_이미지_소유_학생의_기관이_다르면_404() {
        // 이벤트 행은 기관 1 로 기록됐지만 이벤트 학생(201)·이미지 소유자는 기관 2 소속인 비정상 데이터
        event(13, 201, 1);
        evidenceRow(13, "img_of_201");
        image("img_of_201", 201);
        assertNotFound(13);
        verify(imageStore, never()).load(anyString());
    }

    @Test
    void 다른_기관_이벤트는_404() {
        assertNotFound(99);
    }

    @Test
    void 근거_이미지_참조가_없으면_404() {
        event(14, 102, 1);
        studentIn(102, 1);
        assertNotFound(14);
        verify(imageStore, never()).load(anyString());
    }
}
