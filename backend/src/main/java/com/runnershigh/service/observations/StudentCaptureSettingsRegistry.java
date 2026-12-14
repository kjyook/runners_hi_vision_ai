package com.runnershigh.service.observations;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Explicit facility configuration. An unconfigured facility has no capture policy. */
@Component
public final class StudentCaptureSettingsRegistry {
    static final long DEFAULT_CADENCE_MS = 20_000;

    private final String version;
    private final Map<String,Map<String,Object>> facilities;

    public StudentCaptureSettingsRegistry(@Value("${rhv.capture-settings.registry-json}") String raw) {
        try {
            var document=copy(json(raw));
            require(keys(document,"schemaVersion","version","facilities"));
            require(count(document.get("schemaVersion"),1)&&countValue(document.get("schemaVersion"))==1
                    &&ObservationValues.version(document.get("version"))&&document.get("facilities") instanceof List<?>);
            var entries=new LinkedHashMap<String,Map<String,Object>>();
            for(Object candidate:(List<?>)document.get("facilities")) {
                var facility=StudentCaptureSettingsWire.facility(withDefaultCadence(candidate));
                require(entries.putIfAbsent((String)facility.get("facilityId"),facility)==null);
            }
            version=(String)document.get("version");facilities=Map.copyOf(entries);
        } catch(RuntimeException invalid) {
            throw invalidRegistry();
        }
    }

    private static Object withDefaultCadence(Object candidate) {
        var facility = new LinkedHashMap<>(object(candidate));
        var capture = new LinkedHashMap<>(object(facility.get("capture")));
        if (!capture.containsKey("cadenceMs")) capture.put("cadenceMs", DEFAULT_CADENCE_MS);
        facility.put("capture", capture);
        return facility;
    }

    public String version() {return version;}
    /** Facilities without a registry entry remain unavailable. Values are detached and deeply immutable. */
    public Map<String,Object> select(String facilityId) {return facilities.get(facilityId);}

    private static void require(boolean condition) {if(!condition)throw invalidRegistry();}
    private static IllegalArgumentException invalidRegistry() {
        return new IllegalArgumentException("invalid_capture_settings_registry");
    }
}
