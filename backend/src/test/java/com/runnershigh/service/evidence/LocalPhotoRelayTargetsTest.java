package com.runnershigh.service.evidence;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.reports.SessionBoundedReportReadService;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.runnershigh.service.observations.ObservationValues.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LocalPhotoRelayTargetsTest {
    private static final String DIGEST = "a".repeat(64);

    @Test
    void reportUsesTheThreeDisplayedReferencesAndTheFrozenIntervalDevice() {
        var admin = new AccountPrincipal("admin", "admin.login", 1, Instant.parse("2026-11-27T00:00:00Z"));
        var session = mock(HttpSession.class);
        var sessions = mock(SessionBoundTransactions.class);
        var reports = mock(SessionBoundedReportReadService.class);
        var jdbc = mock(JdbcTemplate.class);
        when(sessions.executeConcurrent(eq(admin), same(session), eq("evidence.read"), eq("facility"), eq("student"), any()))
                .thenReturn(true);
        var source = map("sourceKind", "interval-v1", "rowId", 5L, "intervalId", "interval",
                "batchId", "batch", "revision", 2L, "contentHash", DIGEST, "candidates", List.of(
                        candidate("prior", "00", "absence_observed"),
                        candidate("phone", "15", "phone_interaction_observed"),
                        candidate("resting", "30", "desk_resting_observed")));
        var additional = map("sourceKind", "interval-v1", "rowId", 6L, "intervalId", "extra-interval",
                "batchId", "extra-batch", "revision", 1L, "contentHash", DIGEST, "candidates", List.of(
                        candidate("fourth", "45", "absence_observed")));
        when(reports.detail(admin, session, "facility", "2026-11-27", "student", "report", 2L))
                .thenReturn(map("status", "available", "header", map("period", map("start", "2026-11-27T00:00:00.000Z")),
                        "document", map("sourceKind", "interval-v1", "sourceManifest", map("selected", List.of(source, additional)))));
        when(jdbc.queryForList(contains("AND batch_id=? AND content_hash=?"), eq(String.class),
                eq(5L), eq("facility"), eq("student"), eq("interval"), eq(2L), eq("batch"), eq(DIGEST), eq("2026-11-27")))
                .thenReturn(List.of("capture-device"));
        var resolver = new LocalPhotoRelayTargets(sessions, reports, jdbc, mock(com.runnershigh.service.supervision.SupervisionRepository.class), java.time.Clock.systemUTC());

        var selected = resolver.resolve(admin, session, request("phone", "report", 2L));
        assertThat(selected).isEqualTo(new LocalPhotoRelayTargets.Photo(
                new LocalPhotoRelayTargets.Owner("facility", "student", "capture-device"),
                "capture-phone", "phone", "2026-11-27T00:15:00.000Z", DIGEST, 634));
        assertThat(resolver.resolve(admin, session, request("fourth", "report", 2L))).isNull();
        assertThat(resolver.resolve(admin, session, request("unrelated", "report", 2L))).isNull();

        when(reports.detail(admin, session, "facility", "2026-11-27", "student", "other-report", 2L))
                .thenReturn(Map.of("status", "not_found"));
        assertThat(resolver.resolve(admin, session, request("phone", "other-report", 2L))).isNull();
        verify(jdbc, times(1)).queryForList(contains("AND batch_id=? AND content_hash=?"), eq(String.class),
                eq(5L), eq("facility"), eq("student"), eq("interval"), eq(2L), eq("batch"), eq(DIGEST), eq("2026-11-27"));
        verifyNoMoreInteractions(jdbc);
    }

    private static LocalPhotoRelayTargets.Request request(String evidence, String report, long revision) {
        return new LocalPhotoRelayTargets.Request("facility", "student", "report", evidence, "2026-11-27", report, revision, null);
    }

    private static Map<String, Object> candidate(String id, String minute, String reason) {
        return map("evidenceId", id, "captureId", "capture-" + id, "capturedAt", "2026-11-27T00:" + minute + ":00.000Z",
                "contentHash", DIGEST, "mimeType", "image/jpeg", "byteSize", 634, "reason", reason, "episodeKey", "event-" + id);
    }
}
