package com.runnershigh.service.observations;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Pure configuration checks; no DB, Spring context, browser or HTTP is started. */
class StudentCaptureSettingsRegistryTest {
    static Map<String,Object> facility(String id) {
        return map("facilityId",id,
                "capture",map("version","sampling-test-v1","analysisScheduleVersion","analysis-test-v1","cadenceMs",20000L,
                        "maxLatenessMs",500L,"frameTimeoutMs",5000L,"processingTimeoutMs",10000L,"mimeType","image/jpeg","targetScope","assigned_study_place"),
                "storage",map("version","retention-test-v1","retentionDays",7L,"maxLocalImageBytes",100000000L,"minFreeBytes",0L,"maxTransferGraceMs",5000L),
                "camera",map("width",640L,"height",480L,"jpegQuality",0.8),
                "delivery",map("maxRecords",5000L,"maxPayloadBytes",16777216L,"maxAttempts",10L,"retryDelayMs",5000L,
                        "entryTtlMs",86400000L,"ackRetentionMs",3600000L,"leaseMs",30000L,"pollMs",1000L),"maintenanceIntervalMs",3600000L);
    }
    static String document(Object... facilities) {return encode(map("schemaVersion",1L,"version","settings-test-v1","facilities",Arrays.asList(facilities)));}
    private void invalid(String raw) {
        var failure=assertThrows(IllegalArgumentException.class,()->new StudentCaptureSettingsRegistry(raw));
        assertEquals("invalid_capture_settings_registry",failure.getMessage());assertNull(failure.getCause());
    }
    @Test void exactFacilitySelectionHasNoImplicitFallback() {
        var registry=new StudentCaptureSettingsRegistry(document(facility("first"),facility("second")));
        assertEquals("settings-test-v1",registry.version());assertEquals(facility("first"),registry.select("first"));
        assertEquals(facility("second"),registry.select("second"));assertNull(registry.select("unknown"));
        assertNull(new StudentCaptureSettingsRegistry(document()).select("first"));
    }
    @Test void omittedCadenceDefaultsToTwentySecondsAndExplicitCadenceIsPreserved() {
        var implicit = object(json(encode(facility("implicit"))));
        object(implicit.get("capture")).remove("cadenceMs");
        var explicit = object(json(encode(facility("explicit"))));
        object(explicit.get("capture")).put("cadenceMs", 60_000L);
        var registry = new StudentCaptureSettingsRegistry(document(implicit, explicit));
        assertEquals(20_000L, object(registry.select("implicit").get("capture")).get("cadenceMs"));
        assertEquals(60_000L, object(registry.select("explicit").get("capture")).get("cadenceMs"));
        assertNull(registry.select("unconfigured"));
    }
    @Test void returnedConfigurationIsDeeplyImmutableAndNotMutableThroughTheOriginalDocument() {
        var source=object(json(document(facility("facility"))));var registry=new StudentCaptureSettingsRegistry(encode(source));
        object(object(((List<?>)source.get("facilities")).getFirst()).get("camera")).put("width",1L);
        assertEquals(640L,object(registry.select("facility").get("camera")).get("width"));
        assertThrows(UnsupportedOperationException.class,()->registry.select("facility").put("facilityId","changed"));
        assertThrows(UnsupportedOperationException.class,()->object(registry.select("facility").get("storage")).put("retentionDays",1L));
    }
    @Test void malformedJsonDuplicateFieldsAndTrailingDocumentsFailSanitized() {
        for(String raw:List.of("null","[]","{}","not-json",document()+"{}",document().replace("\"schemaVersion\":1","\"schemaVersion\":1,\"schemaVersion\":1")))invalid(raw);
        invalid(null);
    }
    @Test void registryHasExactVersionedShapeAndUniqueFacilityIds() {
        invalid(document(facility("facility"),facility("facility")));
        for(String key:List.of("schemaVersion","version","facilities")) {
            var source=object(json(document(facility("facility"))));source.remove(key);invalid(encode(source));
        }
        for(Object version:List.of("","bad version",List.of("settings-test-v1"),1L)) {
            var source=object(json(document()));source.put("version",version);invalid(encode(source));
        }
        var source=object(json(document()));source.put("schemaVersion",2L);invalid(encode(source));
        source=object(json(document()));source.put("facilities",map());invalid(encode(source));
    }
    @Test void neitherRegistryNorFacilityCanCarryClockOverridesOrPrivateFields() {
        for(String key:List.of("clock","studentId","accountId","nonce","localPath","imageBytes")) {
            var entry=object(json(encode(facility("facility"))));entry.put(key,"private-canary");invalid(document(entry));
            var source=object(json(document(facility("facility"))));source.put(key,"private-canary");invalid(encode(source));
        }
    }
    @Test void nestedSettingsRetainServiceBoundariesAndSevenDayRetention() {
        for(String nested:List.of("capture","storage","camera","delivery")) {
            var entry=object(json(encode(facility("facility"))));object(entry.get(nested)).put("extra","private-canary");invalid(document(entry));
        }
        var entry=object(json(encode(facility("facility"))));object(entry.get("storage")).put("retentionDays",1L);invalid(document(entry));
        entry=object(json(encode(facility("facility"))));object(entry.get("capture")).put("maxLatenessMs",20000L);invalid(document(entry));
        entry=object(json(encode(facility("facility"))));object(entry.get("camera")).put("width",0L);invalid(document(entry));
        entry=object(json(encode(facility("facility"))));object(entry.get("delivery")).put("entryTtlMs",0L);invalid(document(entry));
        entry=object(json(encode(facility("facility"))));entry.put("maintenanceIntervalMs",0L);invalid(document(entry));
    }
}
