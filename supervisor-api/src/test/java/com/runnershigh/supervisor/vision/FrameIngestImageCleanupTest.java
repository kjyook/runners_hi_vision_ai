package com.runnershigh.supervisor.vision;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.PrincipalType;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 수신 트랜잭션이 커밋되지 않으면 방금 저장한 원본을 지운다(DB 에 없는 이미지가 남지 않음). */
class FrameIngestImageCleanupTest {

    static final Instant NOW = Instant.parse("2026-11-09T01:00:00Z");
    static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1};

    ImageStore imageStore = mock(ImageStore.class);
    FrameIngestService service;

    @BeforeEach
    void setUp() {
        StudentRepository students = mock(StudentRepository.class);
        Student s = mock(Student.class);
        when(s.getId()).thenReturn(101L);
        when(s.getInstitutionId()).thenReturn(1L);
        when(students.findById(101L)).thenReturn(Optional.of(s));
        MonitoringSessionRepository sessions = mock(MonitoringSessionRepository.class);
        when(sessions.findById(anyString())).thenReturn(Optional.empty());
        VisionFrameRepository frames = mock(VisionFrameRepository.class);
        when(frames.findByFrameId(anyString())).thenReturn(Optional.empty());
        when(imageStore.writable()).thenReturn(true);
        service = new FrameIngestService(students, sessions, frames, mock(VisionImageRepository.class),
                mock(StudentMonitoringStateRepository.class), imageStore,
                new MonitoringProperties(null, null, null, null, null, null, null, null, null),
                mock(ApplicationEventPublisher.class), Clock.fixed(NOW, ZoneOffset.UTC), 2_097_152);
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    private String acceptWithImage() {
        return service.accept(new AuthPrincipal(PrincipalType.STUDENT, 1, 101L, null),
                new VisionResultRequest(101L, "s-101", "f-1", OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC), null, null,
                        new VisionResultRequest.CategoriesPayload(true, false, false, false, true)), JPEG).imageRef();
    }

    private static void complete(int status) {
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCompletion(status);
        }
    }

    @Test
    void 롤백되면_저장한_원본을_지운다() {
        String ref = acceptWithImage();
        complete(TransactionSynchronization.STATUS_ROLLED_BACK);
        verify(imageStore).delete(ref);
    }

    @Test
    void 커밋되면_원본을_유지한다() {
        acceptWithImage();
        complete(TransactionSynchronization.STATUS_COMMITTED);
        verify(imageStore, never()).delete(any());
    }
}
