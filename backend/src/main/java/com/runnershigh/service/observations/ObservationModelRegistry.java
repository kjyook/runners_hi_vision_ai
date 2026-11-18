package com.runnershigh.service.observations;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static com.runnershigh.service.observations.ObservationValues.*;

/**
 * Explicit server-owned behavior-model receipt compatibility, independent of focus quality.
 * Loading/configuration and durable decision audit belong to the authoritative service adapter.
 */
public final class ObservationModelRegistry {
    public record Decision(String registryVersion, String compatibility) {
        public Decision {
            if (!version(registryVersion) || !member(compatibility, "compatible", "incompatible", "unverified"))
                throw new IllegalArgumentException("invalid_model_decision");
        }
    }

    private final Map<String,Object> document;
    private final Map<Map<String,Object>,String> decisions;
    private final String registryVersion;

    /** A missing or malformed registry is a configuration failure, never an empty fallback. */
    public ObservationModelRegistry(Object input) {
        try {
            var snapshot = copy(input);
            require(keys(snapshot, "schemaVersion", "registryVersion", "entries"));
            require(count(snapshot.get("schemaVersion"), 1) && countValue(snapshot.get("schemaVersion")) == 1
                    && version(snapshot.get("registryVersion")) && snapshot.get("entries") instanceof List<?>);
            var accepted = new LinkedHashMap<Map<String,Object>,String>();
            for (Object raw : (List<?>) snapshot.get("entries")) {
                require(keys(raw, "model", "compatibility"));
                var entry = object(raw);
                var model = ObservationWire.model(entry.get("model"));
                require(member(entry.get("compatibility"), "compatible", "incompatible"));
                require(accepted.putIfAbsent(model, (String) entry.get("compatibility")) == null);
            }
            this.document = snapshot;
            this.registryVersion = (String) snapshot.get("registryVersion");
            this.decisions = Map.copyOf(accepted);
        } catch (RuntimeException invalid) {
            throw invalidRegistry();
        }
    }

    /** Uses the service's strict duplicate-key/trailing-content JSON parser. No file or network I/O. */
    public static ObservationModelRegistry fromJson(String raw) {
        try { return new ObservationModelRegistry(json(raw)); }
        catch (RuntimeException invalid) { throw invalidRegistry(); }
    }

    public Map<String,Object> document() { return document; }

    /**
     * Validates the whole submission but matches only its A-model provenance tuple.
     * A compatible receipt does not approve a B model, calibration, score or actual student accuracy.
     */
    public Decision assess(Object input) {
        var submission = ObservationWire.observation(input);
        return assessModel(submission.get("model"));
    }

    /** Same provenance lookup for compact batches, without constructing a raw observation. */
    public Decision assessModel(Object input) {
        var model = ObservationWire.model(input);
        return new Decision(registryVersion, decisions.getOrDefault(model, "unverified"));
    }

    private static void require(boolean value) { if (!value) throw invalidRegistry(); }
    private static IllegalArgumentException invalidRegistry() {
        return new IllegalArgumentException("invalid_model_registry");
    }
}
