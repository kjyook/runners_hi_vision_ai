package com.runnershigh.service.supervision;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.messaging.ObservationMessageBroker;
import com.runnershigh.service.messaging.ObservationMessageBroker.Lane;
import com.runnershigh.service.supervision.SupervisionRepository.DeliveryKey;
import jakarta.annotation.PreDestroy;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.slf4j.LoggerFactory;

/** Isolates time-sensitive monitor traffic from the durable interval backlog. */
@Component
@ConditionalOnProperty(prefix = "rhv.messaging", name = "enabled", havingValue = "true")
public final class LiveStatusQueue {
    private static final Set<String> FIELDS = Set.of("schemaVersion", "facilityId", "studentId", "reportId", "fingerprint");
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");

    private final ObservationMessageBroker broker;
    private final LiveStatusService service;
    private AutoCloseable subscription;

    public LiveStatusQueue(ObservationMessageBroker broker, LiveStatusService service) {
        this.broker = broker;
        this.service = service;
    }

    SupervisionResult submit(AccountPrincipal actor, Map<String, Object> body) {
        return service.reserve(actor, body, (key, fingerprint) -> {
            var envelope = Map.of("schemaVersion", 2, "facilityId", key.facilityId(), "studentId", key.studentId(),
                    "reportId", key.reportId(), "fingerprint", fingerprint);
            try {
                broker.publish(Lane.LIVE, SnapshotCodec.JSON.writeValueAsBytes(envelope));
            } catch (ObservationMessageBroker.Unavailable unavailable) {
                return SupervisionResult.error(503, "temporarily_unavailable");
            }
            return LiveStatusService.queued(key);
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        subscription = broker.consume(Lane.LIVE, this::process);
    }

    @Scheduled(scheduler = "observationQueueScheduler", fixedDelayString = "${rhv.messaging.telemetry.poll-delay:PT1M}",
            initialDelayString = "${rhv.messaging.telemetry.poll-delay:PT1M}")
    void observePending() {
        service.observePending(LoggerFactory.getLogger(LiveStatusQueue.class));
    }

    @PreDestroy
    public void close() throws Exception {
        if (subscription != null) subscription.close();
    }

    void process(byte[] body) {
        Delivery delivery;
        try {
            delivery = decode(body);
        } catch (RuntimeException invalid) {
            throw new ObservationMessageBroker.InvalidMessage("invalid_live_status", invalid);
        }
        service.consume(delivery.key(), delivery.fingerprint());
    }

    private static Delivery decode(byte[] body) {
        Map<?, ?> envelope = SnapshotCodec.JSON.readValue(body, Map.class);
        if (envelope == null || !envelope.keySet().equals(FIELDS) || !Integer.valueOf(2).equals(envelope.get("schemaVersion"))
                || !(envelope.get("fingerprint") instanceof String fingerprint) || !FINGERPRINT.matcher(fingerprint).matches()) {
            throw new IllegalArgumentException("invalid_live_status");
        }
        return new Delivery(new DeliveryKey(id(envelope, "facilityId"), id(envelope, "studentId"), id(envelope, "reportId")), fingerprint);
    }

    private static String id(Map<?, ?> envelope, String field) {
        if (!(envelope.get(field) instanceof String id) || !LiveReport.ID.matcher(id).matches()) {
            throw new IllegalArgumentException("invalid_live_status");
        }
        return id;
    }

    private record Delivery(DeliveryKey key, String fingerprint) {}
}
