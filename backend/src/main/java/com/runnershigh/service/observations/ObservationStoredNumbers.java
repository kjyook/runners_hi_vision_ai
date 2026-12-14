package com.runnershigh.service.observations;

import java.util.LinkedHashMap;
import java.util.Map;
import static com.runnershigh.service.observations.ObservationValues.object;

/** Exact fractional numbers in private MySQL JSON. Legacy numeric fields remain readable. */
final class ObservationStoredNumbers {
    private ObservationStoredNumbers() {}

    static Map<String,Object> encode(Map<String,Object> record, String container, String... fields) {
        return transform(record, container, true, fields);
    }

    static Map<String,Object> decode(Map<String,Object> record, String container, String... fields) {
        return transform(record, container, false, fields);
    }

    static Map<String,Object> focusRevision(Map<String,Object> record, boolean writing) {
        var revision = object(record.get("revision"));
        var submission = object(revision.get("submission"));
        var fields = new String[]{"rawScore", "calibratedScore", "knownProbability"};
        var transformed = writing ? encode(submission, "focus", fields)
                : decode(submission, "focus", fields);
        if (transformed == submission) return record;
        var storedRevision = new LinkedHashMap<>(revision);
        storedRevision.put("submission", transformed);
        var storedRecord = new LinkedHashMap<>(record);
        storedRecord.put("revision", storedRevision);
        return storedRecord;
    }
    private static Map<String,Object> transform(Map<String,Object> record, String container, boolean writing, String[] fields) {
        if (record.get(container) == null) return record;
        var nested = new LinkedHashMap<>(object(record.get(container)));
        for (String field : fields) {
            Object value = nested.get(field);
            if (writing && value instanceof Double number) {
                nested.put(field, Double.toHexString(number));
            } else if (!writing && value instanceof String encoded) {
                double number = Double.parseDouble(encoded);
                if (!Double.isFinite(number) || !Double.toHexString(number).equals(encoded))
                    throw new IllegalStateException("invalid_stored_number");
                nested.put(field, number);
            }
        }
        var result = new LinkedHashMap<>(record);
        result.put(container, nested);
        return result;
    }
}
