package com.runnershigh.service.retention;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Each phase owns a small independent transaction so unfinished work can continue on the next poll. */
public final class StudyRetentionJob {
    private static final Logger LOG = LoggerFactory.getLogger(StudyRetentionJob.class);

    public record Result(Map<String, Integer> updated, Set<String> failedPhases) {
        public Result {
            updated = Map.copyOf(updated);
            failedPhases = Set.copyOf(failedPhases);
        }
    }

    private final StudyRetentionCleanup cleanup;
    private final StudyRetentionPolicy policy;
    private final Clock clock;

    StudyRetentionJob(StudyRetentionCleanup cleanup, StudyRetentionPolicy policy, Clock clock) {
        this.cleanup = Objects.requireNonNull(cleanup);
        this.policy = Objects.requireNonNull(policy);
        this.clock = Objects.requireNonNull(clock);
    }

    @Scheduled(fixedDelayString = "${rhv.study-retention.poll-delay:PT15S}",
            initialDelayString = "${rhv.study-retention.poll-delay:PT15S}")
    public void runScheduled() {
        var result = runOnce();
        if (!result.updated().isEmpty()) LOG.info("study_retention_completed counts={}", result.updated());
    }

    public Result runOnce() {
        if (!policy.enabled()) return new Result(Map.of(), Set.of());
        var now = clock.instant();
        var detailCutoff = policy.detailCutoff(now);
        var reportCutoff = policy.reportCutoff(now);
        var eventLimit = policy.detailEventLimit(now);
        var updated = new LinkedHashMap<String, Integer>();
        var failed = new LinkedHashSet<String>();
        phase("reports", () -> cleanup.expireReports(reportCutoff), updated, failed);
        phase("split_bounded", cleanup::splitBoundedReports, updated, failed);
        phase("split_legacy", cleanup::splitLegacyReports, updated, failed);
        phase("report_details", () -> cleanup.expireReportDetails(detailCutoff), updated, failed);
        phase("interval_stats", () -> cleanup.expireIntervalStats(now, policy), updated, failed);
        phase("student_focus_hours", () -> cleanup.expireStudentFocusHours(now, policy), updated, failed);
        phase("connection_renewals", () -> cleanup.expireConnectionRenewals(eventLimit), updated, failed);
        phase("legacy_raw_storage", () -> {
            if (cleanup.legacyObservationStoragePresent()) {
                phase("raw_capture", () -> cleanup.expireRawCaptures(eventLimit), updated, failed);
                phase("raw_orphan", () -> cleanup.expireOrphanObservations(eventLimit), updated, failed);
            }
            return 0;
        }, updated, failed);
        return new Result(updated, failed);
    }

    private static void phase(String name, IntSupplier action, Map<String, Integer> updated, Set<String> failed) {
        try {
            int count = action.getAsInt();
            if (count > 0) updated.put(name, count);
        } catch (RuntimeException failure) {
            failed.add(name);
            LOG.warn("study_retention_phase_unavailable phase={} failure={}", name, failure.getClass().getSimpleName());
        }
    }
}
