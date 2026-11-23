package com.runnershigh.service.supervision;

import com.runnershigh.service.supervision.engine.Observation;
import com.runnershigh.service.supervision.engine.StudyFactors;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 학생 기기의 1분 최신 상태 보고(ADR-0011 결정 14). 사진은 보내지 않고 단말 사진 참조 ID 만 보낼 수 있다.
 * <pre>
 * { "schemaVersion":1, "facilityId", "studentId", "sessionId", "deviceId", "reportId", "capturedAt",
 *   "analysis":"ok"|"unavailable", "factors":{person_visible,phone_interaction,head_down,reading_or_writing,desk_resting}|null,
 *   "evidenceRef": string|null }
 * </pre>
 */
public record LiveReport(String facilityId, String studentId, String sessionId, String deviceId, String reportId,
                         Instant capturedAt, boolean analysisOk, StudyFactors factors, String evidenceRef) {

    static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");
    private static final Set<String> KEYS = Set.of("schemaVersion", "facilityId", "studentId", "sessionId", "deviceId",
            "reportId", "capturedAt", "analysis", "factors", "evidenceRef");
    private static final Set<String> FACTOR_KEYS = Set.of("person_visible", "phone_interaction", "head_down",
            "reading_or_writing", "desk_resting");

    /** 형식이 틀리면 IllegalArgumentException */
    @SuppressWarnings("unchecked")
    public static LiveReport parse(Map<String, Object> body) {
        if (body == null || !KEYS.containsAll(body.keySet())) throw new IllegalArgumentException("keys");
        if (!Integer.valueOf(1).equals(body.get("schemaVersion")) && !Long.valueOf(1).equals(body.get("schemaVersion")))
            throw new IllegalArgumentException("schemaVersion");
        String analysis = text(body, "analysis");
        boolean ok = switch (analysis) {
            case "ok" -> true;
            case "unavailable" -> false;
            default -> throw new IllegalArgumentException("analysis");
        };
        Object rawFactors = body.get("factors");
        StudyFactors factors = null;
        if (ok) {
            if (!(rawFactors instanceof Map<?, ?> m) || !m.keySet().equals(FACTOR_KEYS)) throw new IllegalArgumentException("factors");
            Map<String, Object> f = (Map<String, Object>) m;
            factors = new StudyFactors(obs(f, "person_visible"), obs(f, "phone_interaction"), obs(f, "head_down"),
                    obs(f, "reading_or_writing"), obs(f, "desk_resting"));
        } else if (rawFactors != null) {
            throw new IllegalArgumentException("factors");
        }
        Object ev = body.get("evidenceRef");
        if (ev != null && !(ev instanceof String s && ID.matcher(s).matches())) throw new IllegalArgumentException("evidenceRef");
        Instant captured;
        try {
            captured = Instant.parse(text(body, "capturedAt"));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("capturedAt");
        }
        return new LiveReport(id(body, "facilityId"), id(body, "studentId"), id(body, "sessionId"), id(body, "deviceId"),
                id(body, "reportId"), captured, ok, factors, (String) ev);
    }

    private static Observation obs(Map<String, Object> f, String key) {
        if (!(f.get(key) instanceof String s)) throw new IllegalArgumentException(key);
        return Observation.fromWire(s);
    }

    private static String text(Map<String, Object> body, String key) {
        if (!(body.get(key) instanceof String s)) throw new IllegalArgumentException(key);
        return s;
    }

    private static String id(Map<String, Object> body, String key) {
        String s = text(body, key);
        if (!ID.matcher(s).matches()) throw new IllegalArgumentException(key);
        return s;
    }
}
