package com.runnershigh.service.observations;

import com.runnershigh.service.shared.StudyAdmissionMetrics;
import com.runnershigh.service.shared.StudyAdmissionMetrics.Reason;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;

import static com.runnershigh.service.aggregation.AggregationSupport.canonical;
import static com.runnershigh.service.aggregation.AggregationSupport.ms;
import static com.runnershigh.service.aggregation.AggregationSupport.sha256;
import static com.runnershigh.service.messaging.ObservationMessageBroker.Lane.INTERVAL;
import static com.runnershigh.service.observations.ObservationValues.*;

final class StudyIntervalQueue {
    private static final Logger LOG = LoggerFactory.getLogger(StudyIntervalQueue.class);
    private final ObservationMessageBroker broker;
    private final StudyIntervalDeliveryRepository delivery;
    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final StudyIntervalService service;
    private final StudyRetentionPolicy retention;
    private final Clock clock;
    private AutoCloseable listener;
    private record Admission(StudyIntervalDeliveryRepository.Delivery delivery, String rejection, boolean overflow) {}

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
        String json = canonical(submission);
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        String hash = sha256(json);
        String deliveryId = deliveryId(submission);
        var admission = transactions.executeConcurrent(actor, session, "observation.write",
                str(scope, "facilityId"), str(scope, "studentId"), ctx -> {
                    service.authorizeDevice(ctx, scope, proof);
                    String date = str(object(batch.get("period")), "serviceDate");
                    if (retention.detailExpired(date, ctx.now())) {
                        return new Admission(null, "unsupported_policy", false);
                    }
                    if (ms(object(batch.get("window")).get("end")) > ctx.now().toEpochMilli()) {
                        return new Admission(null, "outside_session", false);
                    }
                    var record = delivery.reserve(ctx, actor, batch, deliveryId, hash, payload);
                    return new Admission(record, null, record == null);
                });
        if (admission.rejection() != null) return outcome(submission, failure("rejected", admission.rejection()), null);
        if (admission.overflow()) return outcome(submission, failure("retryable_error", "capacity_exceeded"), null);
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
                broker.publish(INTERVAL, payload);
            } catch (ObservationMessageBroker.Unavailable failure) {
                StudyAdmissionMetrics.markCurrent(Reason.publish_failed);
                return outcome(submission, failure("retryable_error", "dependency_failure"), null);
            }
            delivery.confirmed(record, clock.millis());
        }
        return StudyIntervalSyncWire.queued(map("schemaVersion", 1, "status", "queued",
                "batchId", batch.get("batchId"), "submissionHash", hash));
    }

    Map<String,Object> receipt(AccountPrincipal actor, HttpSession session, String proof, String id) {
        var record = delivery.find(id);
        if (record == null || actor == null || !record.actor().accountId().equals(actor.accountId())) return null;
        return transactions.executeConcurrent(actor, session, "observation.write", record.facilityId(), record.studentId(), ctx -> {
            service.authorizeDevice(ctx, map("facilityId", record.facilityId(), "studentId", record.studentId(),
                    "deviceId", record.deviceId()), proof);
            if (record.terminal()) return record.result();
            boolean needsDevice = record.canRefreshAuthority(ctx.now().toEpochMilli())
                    && !record.authorityHash().equals(ctx.sessionKeyHash());
            return map("schemaVersion", 1, "status",
                    needsDevice || record.requiresGrant() || !record.staged() ? "retry_submission" : "pending");
        });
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

        boolean grantMissing = false;
        Map<String, Object> base;
        try {
            base = accepted(record, ctx -> service.receiveAuthorized(ctx, batch, true));
        } catch (AccessDeniedException revoked) {
            base = failure("rejected", "outside_session");
        } catch (BadCredentialsException stale) {
            grantMissing = true;
            base = missingGrant(record);
        } catch (DeviceFailure revoked) {
            if (revoked.status() >= 500) throw revoked;
            grantMissing = true;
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
                grantMissing = true;
                recent = recentMissingGrant(record);
            } catch (DeviceFailure revoked) {
                if (revoked.status() >= 500) throw revoked;
                grantMissing = true;
                recent = recentMissingGrant(record);
            }
        }
        var result = outcome(submission, base, recent);
        boolean retryable = Objects.equals(base.get("status"), "retryable_error")
                || "deferred".equals(object(result.get("recentState")).get("status"));
        delivery.settle(record, result, retryable, grantMissing && record.staged(), clock.millis());
    }

    @Scheduled(scheduler = "observationQueueScheduler", fixedDelayString = "${rhv.messaging.interval-recovery.poll-delay:PT15S}")
    void recover() {
        long now = clock.millis();
        int republished = 0;
        boolean brokerUnavailable = false;
        for (var next : delivery.due(now)) {
            if (brokerUnavailable || !delivery.claim(next, now)) continue;
            byte[] payload = delivery.recoveryPayload(next);
            if (payload == null) continue;
            try {
                broker.publish(INTERVAL, payload);
            } catch (ObservationMessageBroker.Unavailable unavailable) {
                brokerUnavailable = true;
                continue;
            }
            delivery.recovered(next, clock.millis());
            republished++;
        }
        if (brokerUnavailable) {
            LOG.warn("interval_recovery republished={} broker_unavailable=true", republished);
        } else if (republished > 0) {
            LOG.info("interval_recovery republished={}", republished);
        }
    }

    @Scheduled(scheduler = "observationQueueScheduler", fixedDelayString = "${rhv.messaging.telemetry.poll-delay:PT1M}")
    void observePending() {
        var pending = delivery.pending();
        Long age = pending.oldestReceivedAt() == null ? null : Math.max(0, clock.millis() - pending.oldestReceivedAt());
        LOG.info("interval_recovery_backlog pending={} oldest_age_ms={}", pending.count(), age);
    }

    private Map<String,Object> missingGrant(StudyIntervalDeliveryRepository.Delivery record) {
        // Receipt of a broker delivery can race a lost confirmation and the student's new login.
        return record.staged() || record.canRefreshAuthority(clock.millis())
                ? failure("retryable_error", "dependency_failure") : failure("rejected", "outside_session");
    }

    private Map<String,Object> recentMissingGrant(StudyIntervalDeliveryRepository.Delivery record) {
        return record.staged() || record.canRefreshAuthority(clock.millis()) ? map("status", "deferred", "reason", "dependency_failure")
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

    static String deliveryId(Map<String,Object> submission) {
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
