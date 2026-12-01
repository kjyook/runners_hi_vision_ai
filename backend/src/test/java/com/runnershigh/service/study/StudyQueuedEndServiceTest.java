package com.runnershigh.service.study;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.devices.DeviceService;
import java.time.Instant;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static com.runnershigh.service.study.StudyWire.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StudyQueuedEndServiceTest {
    private static final String ACCOUNT = "student-account";
    private static final String PRIMARY_ID = "00000000-0000-4000-8000-000000000001";
    private static final String SESSION_HASH = "a".repeat(64);
    private static final Instant ISSUED = Instant.parse("2026-12-01T11:00:00.000Z");
    private static final Instant ADMITTED = Instant.parse("2026-12-01T11:10:00.000Z");
    private static final Instant WORKER_TIME = Instant.parse("2026-12-01T11:10:03.000Z");
    private static final Map<String, Object> END = command("end", "end-command", 1, "session-one");
    private static final Map<String, Object> STUDY_SCOPE = scope(END);
    private static final StudyService.EndAdmission ADMISSION =
            new StudyService.EndAdmission(END, PRIMARY_ID, SESSION_HASH, ACCOUNT, 1, ISSUED, ADMITTED);

    private final SessionBoundTransactions transactions = mock(SessionBoundTransactions.class);
    private final SessionBoundTransactions.Context context = mock(SessionBoundTransactions.Context.class);
    private final DeviceService devices = mock(DeviceService.class);
    private final MysqlStudyRepository repository = mock(MysqlStudyRepository.class);
    private final StudyService service = new StudyService(transactions, devices, repository, () -> "event-id");
    private final Map<String, Object> initialStart = command("start", "start-one", 0, null);
    private final Map<String, Object> active = StudyTransition.apply(initial(initialStart), initialStart,
            "2026-12-01T11:05:00.000Z", "session-one", "start-event").state();

    @BeforeEach
    void authorizedWorker() {
        when(transactions.executeQueuedStudyEnd(eq(ACCOUNT), eq(1L), eq(ISSUED), eq(PRIMARY_ID), eq(SESSION_HASH),
                eq("facility"), eq("student"), any())).thenAnswer(invocation -> {
                    Function<SessionBoundTransactions.Context, Map<String, Object>> callback = invocation.getArgument(7);
                    return callback.apply(context);
                });
        when(context.now()).thenReturn(WORKER_TIME);
    }

    @Test
    void recordsEndAtAdmissionAndObservesResultAtProcessingTime() {
        when(repository.readState(STUDY_SCOPE)).thenReturn(active);
        when(repository.readCommand("end-command")).thenReturn(null);

        var result = service.applyQueuedEnd(ADMISSION);
        assertEquals("applied", result.get("status"));
        var resultSnapshot = object(result.get("snapshot"));
        assertEquals("2026-12-01T11:10:03.000Z", resultSnapshot.get("observedAt"));
        assertEquals("2026-12-01T11:10:00.000Z", object(resultSnapshot.get("session")).get("endedAt"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> event = ArgumentCaptor.forClass(Map.class);
        verify(repository).append(anyMap(), event.capture(), anyMap());
        assertEquals("2026-12-01T11:10:00.000Z", event.getValue().get("occurredAt"));
        verify(devices).recheckQueuedStudyEnd(context, "facility", "student", "device", 1);
    }

    @Test
    void redeliveryReturnsExistingReceiptEvenAfterANewerStudyStarted() {
        var original = StudyTransition.apply(active, END, "2026-12-01T11:10:00.000Z", null, "end-event");
        var anotherStart = command("start", "start-two", 2, null);
        var later = StudyTransition.apply(original.state(), anotherStart,
                "2026-12-01T11:10:01.000Z", "session-two", "start-two-event").state();
        when(repository.readState(STUDY_SCOPE)).thenReturn(later);
        when(repository.readCommand("end-command")).thenReturn(stored(map("accountId", ACCOUNT, "command", END,
                "receipt", original.receipt())));

        var result = service.applyQueuedEnd(ADMISSION);
        assertEquals("duplicate", result.get("status"));
        assertEquals("end-event", result.get("eventId"));
        assertEquals("session-two", object(object(result.get("snapshot")).get("session")).get("sessionId"));
        verify(repository, never()).append(anyMap(), anyMap(), anyMap());
    }

    @Test
    void aCompetingPauseLeavesTheQueuedEndInConflict() {
        var pause = command("pause", "pause-command", 1, "session-one");
        var paused = StudyTransition.apply(active, pause, "2026-12-01T11:10:01.000Z", null, "pause-event").state();
        when(repository.readState(STUDY_SCOPE)).thenReturn(paused);
        when(repository.readCommand("end-command")).thenReturn(null);

        var result = service.applyQueuedEnd(ADMISSION);
        assertEquals("conflict", result.get("status"));
        assertEquals("revision_conflict", result.get("reason"));
        assertEquals("paused", object(object(result.get("snapshot")).get("session")).get("state"));
        verify(repository, never()).append(anyMap(), anyMap(), anyMap());
    }

    private static Map<String, Object> command(String kind, String key, long expectedRevision, String sessionId) {
        return StudyWire.command(map("facilityId", "facility", "studentId", "student", "deviceId", "device",
                "clientInstanceId", "client", "schemaVersion", 1, "commandId", key, "kind", kind,
                "expectedRevision", expectedRevision, "sessionId", sessionId));
    }
}
