package com.runnershigh.service.observations;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Historical proof only. The caller separately verifies the current request and device. */
final class CapturePlanEventAssessment {
    private static final List<String> SCOPE = List.of("facilityId", "studentId", "deviceId", "captureStreamId");
    private static final List<String> BINDING = List.of("sessionId", "sessionRevision", "clientInstanceId", "bindingRevision");
    static final class Conflict extends RuntimeException {
        Conflict() { super("identity_conflict"); }
    }

    private CapturePlanEventAssessment() {}

    static void requireBinding(Map<String, Object> event, String account, Map<String, Object> stream) {
        if (stream == null || !account.equals(stream.get("accountId"))) throw new Conflict();
        var binding = object(stream.get("binding"));
        if (!matches(event, binding, SCOPE) || !matches(event, binding, BINDING)) throw new Conflict();
    }

    static String occurrence(Map<String, Object> event, Map<String, Object> stream, String streamEnd,
            Map<String, Object> storedPolicy, Map<String, Object> clock, String receivedAt, ObservationIntakePolicy limits) {
        var binding = object(stream.get("binding"));
        Map<String, Object> policy = null;
        if (event.get("policyReceiptId") != null) {
            if (storedPolicy == null) throw new Conflict();
            CapturePlanPolicyRecords.source(storedPolicy, stream);
            policy = object(storedPolicy.get("policy"));
            var sampling = object(policy.get("capture"));
            if (!matches(event, policy, List.of("policyReceiptId", "policyHash", "settingsVersion"))
                    || !Objects.equals(event.get("samplingPolicyVersion"), sampling.get("version"))
                    || !matches(event, sampling, List.of("analysisScheduleVersion", "cadenceMs"))) throw new Conflict();
        }
        if (event.get("reading") == null || clock == null) return null;
        var reading = object(event.get("reading"));
        var profile = object(clock.get("measurement"));
        if (!Objects.equals(clock.get("accountId"), stream.get("accountId"))
                || !Objects.equals(clock.get("authSessionKeyHash"), stream.get("authSessionKeyHash"))
                || !Objects.equals(clock.get("bindingRevision"), binding.get("bindingRevision"))
                || !matches(event, object(clock.get("request")), SCOPE)
                || !Objects.equals(profile.get("clockSyncId"), reading.get("clockSyncId"))
                || !Objects.equals(profile.get("clientClockGeneration"), reading.get("generation"))) throw new Conflict();
        if (policy == null) return null;
        long base = epoch(profile.get("estimatedServerAtClientReceive"));
        double elapsed = numeric(reading.get("observedMonotonicMs")) - numeric(profile.get("clientReceivedMonoMs"));
        long center = epoch(reading.get("capturedAt"));
        if (elapsed < 0 || Math.round(base + elapsed) != center) return null;
        var uncertainty = decimal(reading.get("clockUncertaintyMs"));
        var minimum = decimal(profile.get("uncertaintyMs"))
                .add(BigDecimal.valueOf(Math.abs(center - base)).multiply(decimal(profile.get("maxDriftPpm"))).movePointLeft(6))
                .add(BigDecimal.valueOf(limits.frameTimingBudgetMs())).add(new BigDecimal("0.5"))
                .setScale(0, RoundingMode.CEILING);
        if (uncertainty.compareTo(minimum) < 0 || uncertainty.compareTo(BigDecimal.valueOf(limits.maxUncertaintyMs())) > 0) return null;

        // The uncertainty interval must prove that the sample belongs to the original binding and policy.
        // Receipt time is an independent causal bound, not a replacement occurrence time.
        long from = Math.max(Math.max(epoch(binding.get("issuedAt")), epoch(policy.get("issuedAt"))), epoch(profile.get("validFrom")));
        long until = Math.min(Math.min(epoch(streamEnd), epoch(policy.get("validUntil"))), epoch(profile.get("validUntil")));
        var time = BigDecimal.valueOf(center);
        return center <= epoch(receivedAt) && time.subtract(uncertainty).compareTo(BigDecimal.valueOf(from)) >= 0
                && time.add(uncertainty).compareTo(BigDecimal.valueOf(until)) < 0 ? (String) reading.get("capturedAt") : null;
    }

    private static boolean matches(Map<String, Object> left, Map<String, Object> right, List<String> keys) {
        return keys.stream().allMatch(key -> Objects.equals(left.get(key), right.get(key)));
    }
    private static double numeric(Object value) { return ((Number) value).doubleValue(); }
    private static BigDecimal decimal(Object value) { return BigDecimal.valueOf(numeric(value)); }
    static long epoch(Object value) { return Instant.parse((String) value).toEpochMilli(); }
}
