package com.runnershigh.service.observations.load;

import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;

/** Actual processing duration is separate from the fixture's virtual22/02 cutoff. */
public final class LoadReportTiming {
    private LoadReportTiming() {}

    public static Map<String, Object> run(
            String phase,
            Supplier<List<Map<String, Object>>> job,
            JdbcTemplate jdbc,
            LoadDataSourceMetrics metrics) {
        metrics.phase(phase);
        long began = System.nanoTime();
        var turns = new ArrayList<Map<String, Object>>();
        boolean pending;
        do {
            if (turns.size() >= 1000) throw new IllegalStateException("load_report_turn_budget");
            long at = System.nanoTime();
            var results = job.get();
            turns.add(Map.of("elapsedNanos", System.nanoTime() - at, "results", results));
            pending = results.stream().anyMatch(r -> "pending".equals(r.get("status")));
            if (results.stream()
                    .anyMatch(
                            r ->
                                    Set.of("retryable_error", "failed", "roster_unavailable")
                                            .contains(String.valueOf(r.get("status")))))
                throw new IllegalStateException("load_report_failed:" + results);
        } while (pending);
        Object outcome = turns.getLast().get("results");
        String expected = phase.endsWith("unchanged") ? "unchanged" : "published";
        if (!(outcome instanceof List<?> list)
                || list.stream()
                        .noneMatch(
                                r ->
                                        r instanceof Map<?, ?> fields
                                                && expected.equals(fields.get("status"))))
            throw new IllegalStateException("load_report_unexpected_terminal:" + outcome);
        long elapsed = System.nanoTime() - began;
        var sql = metrics.snapshot();
        metrics.phase(phase + "-diagnostics");
        return Map.of(
                "phase",
                phase,
                "actualElapsedNanos",
                elapsed,
                "turns",
                turns,
                "jobs",
                jdbc.queryForList(
                        "SELECT slot,status,COUNT(*) AS n FROM rhv_report_publication_job GROUP BY"
                            + " slot,status"),
                "members",
                jdbc.queryForList(
                        "SELECT member_state,COUNT(*) AS n FROM rhv_report_publication_member GROUP"
                            + " BY member_state"),
                "sql",
                sql);
    }
}
