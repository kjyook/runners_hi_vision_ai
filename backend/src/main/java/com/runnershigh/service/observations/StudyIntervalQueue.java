package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.messaging.ObservationMessageBroker;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;

import static com.runnershigh.service.aggregation.AggregationSupport.canonical;
import static com.runnershigh.service.aggregation.AggregationSupport.ms;
import static com.runnershigh.service.aggregation.AggregationSupport.sha256;
import static com.runnershigh.service.messaging.ObservationMessageBroker.Lane.INTERVAL;
import static com.runnershigh.service.observations.ObservationValues.*;

final class StudyIntervalQueue {
    private final ObservationMessageBroker broker;
    private final StudyIntervalDeliveryRepository delivery;
    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final StudyIntervalService service;
    private final StudyRetentionPolicy retention;
    private final Clock clock;
    private AutoCloseable listener;
    private record Admission(StudyIntervalDeliveryRepository.Delivery delivery, String rejection) {}

    StudyIntervalQueue(ObservationMessageBroker broker, StudyIntervalDeliveryRepository delivery,
            SessionBoundTransactions transactions, DeviceService devices, StudyIntervalService service,
            StudyRetentionPolicy retention, Clock clock) {
        this.broker = broker;
        this.delivery = delivery;
        this.transactions = transactions;
        this.devices = devices;
        this.service = service;
        this.retention = retention;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    synchronized void start() {
        if (listener == null) listener = broker.consume(INTERVAL, this::apply);
    }

    @PreDestroy
    synchronized void stop() throws Exception {
        if (listener == null) return;
        listener.close();
        listener = null;
    }

    Map<String,Object> submit(AccountPrincipal actor, HttpSession session, String proof, Map<String,Object> submission) {
        var batch = object(submission.get("batch"));
        var scope = object(batch.get("scope"));
        String payload = canonical(submission);
        String hash = sha256(payload);
        String deliveryId = deliveryId(submission);
        var admission = transactions.executeConcurrent(actor, session, "observation.write",
                str(scope, "facilityId"), str(scope, "studentId"), ctx -> {
                    service.authorizeDevice(ctx, scope, proof);
                    if (retention.detailExpired(str(object(batch.get("period")), "serviceDate"), ctx.now())) {
                        return new Admission(null, "unsupported_policy");
                    }
                    if (ms(object(batch.get("window")).get("end")) > ctx.now().toEpochMilli()) {
                        return new Admission(null, "outside_session");
                    }
                    return new Admission(delivery.reserve(ctx, actor, batch, deliveryId, hash), null);
                });
        if (admission.rejection() != null) return outcome(submission, failure("rejected", admission.rejection()), null);
        var record = admission.delivery();
        if (!record.ownedBy(actor, scope)) {
            return outcome(submission, failure("conflict", "identity_conflict"), null);
        }
        if (!record.hash().equals(hash)) {
            return outcome(submission, failure("conflict", "content_conflict"), null);
        }
        if (record.terminal()) return record.result();
        if (record.needsPublish(clock.millis())) {
            try {
                broker.publish(INTERVAL, payload.getBytes(StandardCharsets.UTF_8));
            } catch (ObservationMessageBroker.Unavailable failure) {
                return outcome(submission, failure("retryable_error", "dependency_failure"), null);
            }
            delivery.confirmed(record, clock.millis());
        }
        return StudyIntervalSyncWire.queued(map("schemaVersion", 1, "status", "queued",
                "batchId", batch.get("batchId"), "submissionHash", hash));
    }

    void apply(byte[] body) {
        Map<String, Object> submission;
        try {
            submission = StudyIntervalSyncWire.submission(json(body));
        } catch (RuntimeException invalid) {
            throw new ObservationMessageBroker.InvalidMessage("Invalid interval delivery");
        }
        var batch = object(submission.get("batch"));
        var scope = object(batch.get("scope"));
        var record = delivery.find(deliveryId(submission));
        if (record == null || !record.hash().equals(sha256(canonical(submission))) || !record.ownedBy(record.actor(), scope)) {
            throw new ObservationMessageBroker.InvalidMessage("Unadmitted interval delivery");
        }
        if (record.terminal()) return;

        Map<String, Object> base;
        try {
            base = accepted(record, ctx -> service.receiveAuthorized(ctx, batch, true));
        } catch (AccessDeniedException revoked) {
            base = failure("rejected", "outside_session");
        } catch (BadCredentialsException stale) {
            base = missingGrant(record);
        } catch (DeviceFailure revoked) {
            if (revoked.status() >= 500) throw revoked;
            base = missingGrant(record);
        }
        Map<String, Object> recent = null;
        if (batchAccepted(base) && submission.get("recentState") != null) {
            try {
                recent = accepted(record, ctx -> service.recentAuthorized(ctx, object(submission.get("recentState")),
                        object(batch.get("policy")).get("model")));
            } catch (AccessDeniedException revoked) {
                recent = map("status", "rejected", "reason", "scope_mismatch");
            } catch (BadCredentialsException stale) {
                recent = recentMissingGrant(record);
            } catch (DeviceFailure revoked) {
                if (revoked.status() >= 500) throw revoked;
                recent = recentMissingGrant(record);
            }
        }
        var result = outcome(submission, base, recent);
        boolean retryable = Objects.equals(base.get("status"), "retryable_error")
                || "deferred".equals(object(result.get("recentState")).get("status"));
        delivery.settle(record, result, retryable);
    }

    private Map<String,Object> missingGrant(StudyIntervalDeliveryRepository.Delivery record) {
        // Receipt of a broker delivery can race a lost confirmation and the student's new login.
        return record.canRefreshAuthority(clock.millis())
                ? failure("retryable_error", "dependency_failure") : failure("rejected", "outside_session");
    }

    private Map<String,Object> recentMissingGrant(StudyIntervalDeliveryRepository.Delivery record) {
        return record.canRefreshAuthority(clock.millis()) ? map("status", "deferred", "reason", "dependency_failure")
                : map("status", "rejected", "reason", "scope_mismatch");
    }

    private <T> T accepted(StudyIntervalDeliveryRepository.Delivery delivery, Function<SessionBoundTransactions.Context,T> action) {
        return transactions.executeAcceptedObservation(delivery.actor(), delivery.authorityHash(),
                delivery.facilityId(), delivery.studentId(), ctx -> {
                    devices.recheckAcceptedObservation(ctx, delivery.facilityId(), delivery.studentId(), delivery.deviceId(),
                            delivery.actor().authVersion());
                    return action.apply(ctx);
                });
    }

    private static Map<String,Object> outcome(Map<String,Object> submission, Map<String,Object> base, Map<String,Object> recent) {
        if (submission.get("recentState") == null) recent = map("status", "not_provided");
        else if (!batchAccepted(base)) recent = map("status", "not_processed", "reason", "batch_not_accepted");
        return StudyIntervalSyncWire.result(map("schemaVersion", 1, "batch", base, "recentState", recent));
    }

    private static String deliveryId(Map<String,Object> submission) {
        var batch = object(submission.get("batch"));
        var recent = submission.get("recentState");
        return sha256(canonical(map("batchId", batch.get("batchId"),
                "snapshotId", recent == null ? null : object(recent).get("snapshotId"))));
    }

    private static String str(Map<String,Object> value, String key) { return (String) value.get(key); }

    private static boolean batchAccepted(Map<String,Object> batch) { return member(batch.get("status"), "accepted", "duplicate"); }

    private static Map<String,Object> failure(String status, String reason) {
        return StudyIntervalWire.result(map("status", status, "reason", reason));
    }
}
