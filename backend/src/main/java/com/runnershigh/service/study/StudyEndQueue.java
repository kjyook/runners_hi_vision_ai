package com.runnershigh.service.study;

import com.runnershigh.service.shared.StudyAdmissionMetrics;
import com.runnershigh.service.shared.StudyAdmissionMetrics.Reason;

import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.messaging.ObservationMessageBroker;
import com.runnershigh.service.shared.ServiceTime;
import com.runnershigh.service.study.StudyService.EndAdmission;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Component;

import static java.nio.charset.StandardCharsets.UTF_8;
import static com.runnershigh.service.messaging.ObservationMessageBroker.Lane.END;
import static com.runnershigh.service.study.StudyWire.*;

@Component
@ConditionalOnProperty(prefix="rhv.messaging", name="enabled", havingValue="true")
final class StudyEndQueue {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(StudyEndQueue.class);
    private final ObservationMessageBroker broker;
    private final StudyService service;
    private AutoCloseable subscription;

    StudyEndQueue(ObservationMessageBroker broker, StudyService service) {
        this.broker = broker;
        this.service = service;
    }

    void publish(EndAdmission item) {
        var envelope = map("schemaVersion", 1, "command", item.command(), "sessionPrimaryId", item.sessionPrimaryId(),
                "sessionKeyHash", item.sessionKeyHash(), "accountId", item.accountId(), "authVersion", item.authVersion(),
                "issuedAt", ServiceTime.format(item.issuedAt()), "admittedAt", ServiceTime.format(item.admittedAt()));
        try {
            broker.publish(END, encode(envelope).getBytes(UTF_8));
        } catch (ObservationMessageBroker.Unavailable unavailable) {
            StudyAdmissionMetrics.markCurrent(Reason.publish_failed);
            throw StudyFailure.dependency();
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        subscription = broker.consume(END, this::apply);
    }

    @PreDestroy
    void close() throws Exception {
        if (subscription != null) subscription.close();
    }

    private void apply(byte[] body) {
        EndAdmission item;
        try {
            var envelope = object(json(new String(body, UTF_8)));
            keys(envelope, "schemaVersion","command","sessionPrimaryId","sessionKeyHash","accountId","authVersion",
                    "issuedAt","admittedAt");
            if (count(envelope.get("schemaVersion"), 1) != 1
                    || !(envelope.get("sessionKeyHash") instanceof String hash) || !hash.matches("[0-9a-f]{64}")) {
                throw StudyFailure.invalid();
            }
            item = new EndAdmission(endCommand(envelope.get("command")), id(envelope.get("sessionPrimaryId")), hash,
                    id(envelope.get("accountId")), count(envelope.get("authVersion"), 1),
                    Instant.parse(instant(envelope.get("issuedAt"))), Instant.parse(instant(envelope.get("admittedAt"))));
        } catch (RuntimeException malformed) {
            throw new ObservationMessageBroker.InvalidMessage("Invalid study END message", malformed);
        }
        try {
            service.applyQueuedEnd(item);
        } catch (AuthenticationException | AccessDeniedException invalid) {
            LOG.info("Queued study END discarded after authority changed");
        } catch (DeviceFailure invalid) {
            if (invalid.status() != 403) throw invalid;
            LOG.info("Queued study END discarded after device authority changed");
        }
    }

    static Map<String,Object> endCommand(Object input) {
        var command = command(input);
        if (!"end".equals(command.get("kind"))) throw StudyFailure.invalid();
        return command;
    }
}
