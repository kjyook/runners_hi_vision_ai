package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import java.util.Map;
import java.util.UUID;
import static com.runnershigh.service.observations.ObservationValues.*;

/** No acknowledgement escapes before the current authority transaction commits. */
final class CapturePlanEventService {
    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final MysqlCaptureStreamRepository streams;
    private final MysqlCapturePlanPolicyRepository policies;
    private final MysqlCaptureClockRepository clocks;
    private final MysqlCapturePlanEventRepository events;
    private final ObservationIntakePolicy limits;

    CapturePlanEventService(SessionBoundTransactions transactions, DeviceService devices, MysqlCaptureStreamRepository streams,
            MysqlCapturePlanPolicyRepository policies, MysqlCaptureClockRepository clocks, MysqlCapturePlanEventRepository events,
            ObservationIntakePolicy limits) {
        this.transactions = transactions; this.devices = devices; this.streams = streams; this.policies = policies;
        this.clocks = clocks; this.events = events; this.limits = limits;
    }

    Map<String, Object> receive(AccountPrincipal principal, HttpSession session, String proof, Object input) {
        var event = CapturePlanEventWire.submission(input);
        String facility = (String) event.get("facilityId"), student = (String) event.get("studentId"), device = (String) event.get("deviceId");
        String streamId = (String) event.get("captureStreamId");
        try {
            return transactions.execute(principal, session, "observation.write", facility, student, context -> {
                devices.authorizeObservation(context, facility, student, device, proof);
                var account = context.authorization().accountId();
                for (var prior : events.byPlan(context, event)) {
                    if (event.get("kind").equals(prior.submission().get("kind"))) {
                        if (!event.equals(prior.submission())) return map("status", "conflict", "reason", "idempotency_conflict");
                        return map("status", "duplicate", "receipt", prior.receipt());
                    }
                    if (!CapturePlanEventWire.samePlan(event, prior.submission())) throw new CapturePlanEventAssessment.Conflict();
                }
                return streams.access(context, access -> {
                    var stream = access.byId(streamId);
                    CapturePlanEventAssessment.requireBinding(event, account, stream);
                    String effectiveEnd = access.effectiveEnd(stream);
                    var policy = event.get("policyReceiptId") == null ? null : policies.access(context, tx -> tx.getPolicy(streamId));
                    var syncId = event.get("reading") == null ? null : (String) object(event.get("reading")).get("clockSyncId");
                    var clock = syncId == null ? null : clocks.access(context, clockAccess -> clockAccess.bySyncId(syncId));
                    String received = ServiceTime.format(context.now());
                    String occurrence = CapturePlanEventAssessment.occurrence(event, stream, effectiveEnd, policy, clock, received, limits);
                    var receipt = CapturePlanEventWire.receipt(map("schemaVersion", 1, "receiptId", UUID.randomUUID().toString(),
                            "planId", event.get("planId"), "kind", event.get("kind"), "receivedAt", received,
                            "verification", occurrence == null ? "unverified" : "verified", "occurredAt", occurrence));
                    var fact = new CapturePlanEventCutoff.Committed(account, event, receipt);
                    events.insert(context, fact);
                    context.beforeCommit(() -> {
                        if (!events.byPlan(context, event).contains(fact)) throw new IllegalStateException("capture_plan_event_dependency");
                    });
                    return map("status", "accepted", "receipt", receipt);
                });
            });
        } catch (CapturePlanEventAssessment.Conflict conflict) {
            return map("status", "conflict", "reason", "identity_conflict");
        } catch (MysqlCapturePlanEventRepository.CapacityExceeded capacity) {
            return map("status", "retryable_error", "reason", "capacity_exceeded");
        }
    }
}
