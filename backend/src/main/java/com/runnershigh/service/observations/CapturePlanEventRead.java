package com.runnershigh.service.observations;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import com.runnershigh.service.reports.ReportInputConfiguration;
import com.runnershigh.service.reports.ReportJobTransactions;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Internal report input. The caller owns report read authorization and the publication snapshot. */
public interface CapturePlanEventRead {
    Snapshot read(ReportJobTransactions.Context context, ReportInputConfiguration configuration, String studentId, String cutoff);

    /** Closed plans include verified STOPs outside the displayed day after the corresponding START. */
    record Snapshot(List<VerifiedEvent> events, List<ScheduledRange> scheduledRanges, Set<String> closedPlanIds) {
        public Snapshot {
            events = List.copyOf(events);
            scheduledRanges = List.copyOf(scheduledRanges);
            closedPlanIds = Set.copyOf(closedPlanIds);
        }
    }

    /** A verified enabled pair, clipped to the requested operating day; never a claim of received frames. */
    record ScheduledRange(VerifiedEvent start, VerifiedEvent stop, String fromInclusive, String untilExclusive) {}

    /** Occurrence range is [from, until); the original server receipt cutoff is inclusive. */
    record Query(String facilityId, String studentId, String occurredFrom, String occurredUntil, String receivedThrough) {
        public Query {
            if (!id(facilityId) || !id(studentId) || !instant(occurredFrom) || !instant(occurredUntil)
                    || occurredFrom.compareTo(occurredUntil) >= 0 || !instant(receivedThrough))
                throw new IllegalArgumentException("invalid_capture_plan_read");
        }
    }

    enum Kind { START, STOP }

    /**
     * Verified endpoint, not a claim that frames were produced. STOP false means cancellation before
     * the scheduler allowed frames; null is reserved for START. A missing STOP leaves the end unknown.
     */
    record VerifiedEvent(String receiptId, String planId, Kind kind, String sessionId, long sessionRevision,
            String deviceId, String captureStreamId, String bindingRevision, String policyReceiptId,
            String samplingPolicyVersion, String analysisScheduleVersion, long cadenceMs,
            String occurredAt, String receivedAt, Boolean captureEnabled) {}
}

/** Shared cutoff selection for already committed rows, including a possible START before the range. */
final class CapturePlanEventCutoff {
    private CapturePlanEventCutoff() {}

    record Committed(String accountId, Map<String, Object> submission, Map<String, Object> receipt) {
        Committed {
            submission = CapturePlanEventWire.submission(submission);
            receipt = CapturePlanEventWire.receipt(receipt);
            if (!id(accountId) || !Objects.equals(receipt.get("planId"), submission.get("planId"))
                    || !Objects.equals(receipt.get("kind"), submission.get("kind")))
                throw new IllegalStateException("capture_plan_receipt_mismatch");
            if ("verified".equals(receipt.get("verification")) && (submission.get("reading") == null
                    || submission.get("policyReceiptId") == null || object(submission.get("reading")).get("clockSyncId") == null
                    || !Objects.equals(receipt.get("occurredAt"), object(submission.get("reading")).get("capturedAt"))))
                throw new IllegalStateException("capture_plan_receipt_mismatch");
        }

        boolean verifiedThrough(String cutoff) {
            return "verified".equals(receipt.get("verification")) && compare(receipt.get("receivedAt"), cutoff) <= 0;
        }

        boolean start() { return "start".equals(submission.get("kind")); }
        String planId() { return text(submission, "planId"); }
        String occurredAt() { return text(receipt, "occurredAt"); }
    }

    static CapturePlanEventRead.Snapshot snapshot(CapturePlanEventRead.Query query, List<Committed> rows) {
        var relevant = rows.stream().filter(row -> query.facilityId().equals(row.submission().get("facilityId"))
                && query.studentId().equals(row.submission().get("studentId")) && row.verifiedThrough(query.receivedThrough())).toList();
        var starts = new HashMap<String, Committed>();
        var stops = new HashMap<String, Committed>();
        for (var row : relevant) if ((row.start() ? starts : stops).putIfAbsent(row.planId(), row) != null)
            throw new IllegalStateException("capture_plan_receipt_mismatch");
        var visible = new ArrayList<CapturePlanEventRead.VerifiedEvent>();
        var scheduled = new ArrayList<CapturePlanEventRead.ScheduledRange>();
        var closed = new HashSet<String>();
        for (var start : starts.values()) {
            if (start.occurredAt().compareTo(query.occurredUntil()) >= 0) continue;
            var stop = stops.get(start.planId());
            boolean paired = canUseStop(start, stop);
            if (paired && start.occurredAt().compareTo(query.occurredFrom()) < 0
                    && stop.occurredAt().compareTo(query.occurredFrom()) <= 0) continue;
            var projectedStart = project(start);
            visible.add(projectedStart);
            if (paired) {
                closed.add(start.planId());
                if (stop.occurredAt().compareTo(query.occurredUntil()) < 0) visible.add(project(stop));
            }
            if (paired && Boolean.TRUE.equals(stop.submission().get("captureEnabled"))) {
                String from = start.occurredAt().compareTo(query.occurredFrom()) < 0 ? query.occurredFrom() : start.occurredAt();
                String until = stop.occurredAt().compareTo(query.occurredUntil()) > 0 ? query.occurredUntil() : stop.occurredAt();
                if (from.compareTo(until) < 0) scheduled.add(new CapturePlanEventRead.ScheduledRange(projectedStart, project(stop), from, until));
            }
        }
        visible.sort(Comparator.comparing(CapturePlanEventRead.VerifiedEvent::occurredAt)
                .thenComparing(CapturePlanEventRead.VerifiedEvent::planId).thenComparing(CapturePlanEventRead.VerifiedEvent::kind));
        scheduled.sort(Comparator.comparing(CapturePlanEventRead.ScheduledRange::fromInclusive)
                .thenComparing(range -> range.start().planId()));
        return new CapturePlanEventRead.Snapshot(visible, scheduled, closed);
    }

    private static boolean canUseStop(Committed start, Committed stop) {
        return start != null && stop != null && start.accountId().equals(stop.accountId())
                && CapturePlanEventWire.samePlan(start.submission(), stop.submission())
                && start.occurredAt().compareTo(stop.occurredAt()) <= 0;
    }

    private static String text(Map<String, Object> row, String key) { return (String) row.get(key); }

    private static CapturePlanEventRead.VerifiedEvent project(Committed row) {
        var event = row.submission();
        return new CapturePlanEventRead.VerifiedEvent(text(row.receipt(), "receiptId"), row.planId(),
                row.start() ? CapturePlanEventRead.Kind.START : CapturePlanEventRead.Kind.STOP,
                text(event, "sessionId"), countValue(event.get("sessionRevision")), text(event, "deviceId"),
                text(event, "captureStreamId"), text(event, "bindingRevision"), text(event, "policyReceiptId"),
                text(event, "samplingPolicyVersion"), text(event, "analysisScheduleVersion"), countValue(event.get("cadenceMs")),
                row.occurredAt(), text(row.receipt(), "receivedAt"), (Boolean) event.get("captureEnabled"));
    }
}
