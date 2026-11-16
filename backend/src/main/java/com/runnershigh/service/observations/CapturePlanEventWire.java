package com.runnershigh.service.observations;

import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Exact capture-plan-event.ts shapes. Public input cannot establish authority or time verification. */
public final class CapturePlanEventWire {
    private static final String[] IDS = {
        "planId", "facilityId", "studentId", "deviceId", "sessionId", "clientInstanceId", "captureStreamId", "bindingRevision"
    };
    private static final String[] VERSIONS = {"settingsVersion", "samplingPolicyVersion", "analysisScheduleVersion"};
    private static final String[] START = Stream.of(IDS, VERSIONS, new String[]{
        "schemaVersion", "kind", "sessionRevision", "policyReceiptId", "policyHash", "cadenceMs", "reading"
    }).flatMap(Stream::of).toArray(String[]::new);
    private static final String[] STOP = Stream.concat(Stream.of(START), Stream.of("reason", "captureEnabled")).toArray(String[]::new);

    private CapturePlanEventWire() {}

    private static void require(boolean condition) {
        if (!condition) throw new ObservationFailure("invalid_shape", "capturePlanEvent");
    }

    public static Map<String, Object> submission(Object input) {
        boolean isStop = keys(input, STOP) && "stop".equals(object(input).get("kind"));
        require(isStop || keys(input, START) && "start".equals(object(input).get("kind")));
        var event = copy(input);
        require(Long.valueOf(1).equals(event.get("schemaVersion"))
                && Stream.of(IDS).allMatch(field -> id(event.get(field)))
                && Stream.of(VERSIONS).allMatch(field -> version(event.get(field)))
                && count(event.get("sessionRevision"), 1) && count(event.get("cadenceMs"), 1));
        require(event.get("policyReceiptId") == null ? event.get("policyHash") == null
                : id(event.get("policyReceiptId")) && hash(event.get("policyHash")));
        if (!isStop || event.get("reading") != null) reading(event.get("reading"));
        require(!isStop || id(event.get("reason")) && event.get("captureEnabled") instanceof Boolean);
        return event;
    }

    private static void reading(Object input) {
        require(keys(input, "capturedAt", "generation", "observedMonotonicMs", "clockSyncId", "clockUncertaintyMs"));
        var value = object(input);
        require(instant(value.get("capturedAt")) && id(value.get("generation")) && number(value.get("observedMonotonicMs"), 0, MAX));
        require(value.get("clockSyncId") == null ? value.get("clockUncertaintyMs") == null
                : id(value.get("clockSyncId")) && number(value.get("clockUncertaintyMs"), 0, MAX));
    }

    public static Map<String, Object> receipt(Object input) {
        require(keys(input, "schemaVersion", "receiptId", "planId", "kind", "receivedAt", "verification", "occurredAt"));
        var value = copy(input);
        require(Long.valueOf(1).equals(value.get("schemaVersion")) && id(value.get("receiptId")) && id(value.get("planId"))
                && member(value.get("kind"), "start", "stop") && instant(value.get("receivedAt")));
        require("verified".equals(value.get("verification"))
                ? instant(value.get("occurredAt")) && compare(value.get("occurredAt"), value.get("receivedAt")) <= 0
                : "unverified".equals(value.get("verification")) && value.get("occurredAt") == null);
        return value;
    }

    public static Map<String, Object> result(Object input) {
        if (keys(input, "status", "receipt")) {
            var value = object(input);
            require(member(value.get("status"), "accepted", "duplicate"));
            return map("status", value.get("status"), "receipt", receipt(value.get("receipt")));
        }
        require(keys(input, "status", "reason"));
        var value = copy(input);
        Object status = value.get("status"), reason = value.get("reason");
        require("conflict".equals(status) && member(reason, "idempotency_conflict", "identity_conflict")
                || "rejected".equals(status) && member(reason, "invalid_payload", "unauthorized", "device_denied")
                || "retryable_error".equals(status) && member(reason, "dependency_failure", "capacity_exceeded"));
        return value;
    }

    /** Compares complete original plan identity, including policy; occurrence/STOP outcome may differ. */
    static boolean samePlan(Map<String, Object> left, Map<String, Object> right) {
        return Stream.of(START).filter(field -> !"kind".equals(field) && !"reading".equals(field))
                .allMatch(field -> Objects.equals(left.get(field), right.get(field)));
    }
}
