package com.runnershigh.service.observations;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

class ObservationModelRegistryTest {
    private Map<String,Object> model(String name) {
        return map("modelId", name, "modelArtifactSha256", "a".repeat(64), "preprocessVersion", "preprocess-v1", "decisionPolicyHash", "b".repeat(64));
    }
    private Map<String,Object> registry(String version, Object entries) {
        return map("schemaVersion",1,"registryVersion",version,"entries",entries);
    }
    private Map<String,Object> entry(Object model, Object compatibility) {
        return map("model",model,"compatibility",compatibility);
    }
    private Map<String,Object> observation(Object model, Object focus) {
        return map("schemaVersion",1,"observationId","observation-a","captureId","capture-a","analysisRevision",1,"analyzedAt","2026-11-03T03:00:00.000Z",
                "inferenceStatus","success","factors",map("person_visible","yes","phone_interaction","no","head_down","unknown","reading_or_writing","yes","desk_resting","no"),
                "failureReason",null,"model",model,"focus",focus);
    }
    private Map<String,Object> unavailableFocus(String status) {
        return map("schemaVersion",1,"captureId","capture-a","status",status,"model",model("unselected-focus"),"labelSchemaVersion","focus-v1","calibrationVersion",null,
                "studyVisualSupport",null,"rawScore",null,"calibratedScore",null,"knownProbability",null,"headDirection",null,"gazeDirection",null,"visibility",null,
                "reason",status.equals("incompatible")?"incompatible_model":status.equals("not_run")?"not_requested":"model_error");
    }
    @Test void fourPartProvenanceMustMatchAndExplicitDenialDiffersFromUnknown() {
        var accepted = model("behavior-a");
        var rejected = model("behavior-rejected");
        var selected = new ObservationModelRegistry(registry("registry-v1", List.of(entry(accepted,"compatible"),entry(rejected,"incompatible"))));
        assertEquals(new ObservationModelRegistry.Decision("registry-v1","compatible"), selected.assess(observation(accepted,null)));
        assertEquals("incompatible", selected.assess(observation(rejected,null)).compatibility());
        for (String field : List.of("modelId","modelArtifactSha256","preprocessVersion","decisionPolicyHash")) {
            var changed = new LinkedHashMap<>(accepted);
            changed.put(field,field.endsWith("Sha256")||field.endsWith("Hash")?"c".repeat(64):"unknown-v2");
            assertEquals("unverified", selected.assess(observation(changed,null)).compatibility(),field);
        }
        assertEquals("unverified",new ObservationModelRegistry(registry("empty-v1",List.of())).assess(observation(accepted,null)).compatibility());
    }
    @Test void compactIntakeUsesTheSameStrictModelTupleWithoutInventingAnObservation() {
        var accepted=model("behavior-a");
        var selected=new ObservationModelRegistry(registry("registry-v1",List.of(entry(accepted,"compatible"))));
        assertEquals(selected.assess(observation(accepted,null)),selected.assessModel(accepted));
        assertEquals("unverified",selected.assessModel(model("unknown-model")).compatibility());
        var forged=new LinkedHashMap<>(accepted);forged.put("qualityApproved",true);
        assertThrows(ObservationFailure.class,()->selected.assessModel(forged));
        assertThrows(ObservationFailure.class,()->selected.assessModel(null));
        assertThrows(ObservationFailure.class,()->selected.assess(Map.of("model",accepted)));
    }
    @Test void focusFailureOrNonRunNeverChangesBehaviorReceiptCompatibility() {
        var model = model("behavior-a");
        var selected = new ObservationModelRegistry(registry("registry-v1",List.of(entry(model,"compatible"))));
        for (String status : List.of("failed","not_run","incompatible")) {
            var original = observation(model,unavailableFocus(status));
            assertEquals("compatible",selected.assess(original).compatibility(),status);
            assertEquals(status,object(original.get("focus")).get("status"));
            assertEquals("yes",object(original.get("factors")).get("reading_or_writing"));
        }
    }
    @Test void missingMalformedOrAmbiguousRegistryFailsClosed() {
        var validModel = model("behavior-a");
        var validEntry = entry(validModel,"compatible");
        var invalid = new ArrayList<Object>();
        invalid.add(null);invalid.add(Map.of());invalid.add(List.of());
        invalid.add(registry("registry-v1",null));invalid.add(registry("registry-v1",Map.of()));
        invalid.add(registry("registry-v1",List.of(validEntry,validEntry)));
        invalid.add(registry("registry-v1",List.of(validEntry,entry(validModel,"incompatible"))));
        invalid.add(registry("registry-v1",List.of(entry(validModel,List.of("compatible")))));
        invalid.add(registry("registry-v1",List.of(entry(validModel,"unverified"))));
        invalid.add(registry("registry-v1",List.of(entry(Map.of(),"compatible"))));
        invalid.add(registry("registry-v1",List.of(map("model",validModel,"compatibility","compatible","qualityApproved",true))));
        invalid.add(map("schemaVersion",2,"registryVersion","registry-v1","entries",List.of()));
        invalid.add(map("schemaVersion",List.of(1),"registryVersion","registry-v1","entries",List.of()));
        invalid.add(map("schemaVersion",1,"registryVersion",List.of("registry-v1"),"entries",List.of()));
        invalid.add(map("schemaVersion",1,"registryVersion","registry-v1","entries",List.of(),"selectedFocus","invented"));
        for (Object raw : invalid) {
            var failure = assertThrows(IllegalArgumentException.class,()->new ObservationModelRegistry(raw));
            assertEquals("invalid_model_registry",failure.getMessage());
            assertNull(failure.getCause());
        }
    }
    @Test void strictJsonAndWholeObservationValidationHaveNoSilentFallback() {
        for (String raw : Arrays.asList(null,"","{} {}","{\"schemaVersion\":1,\"schemaVersion\":1}","{\"entries\":[]"))
            assertThrows(IllegalArgumentException.class,()->ObservationModelRegistry.fromJson(raw));
        var selected = ObservationModelRegistry.fromJson("{\"entries\":[],\"registryVersion\":\"registry-v1\",\"schemaVersion\":1e0}");
        assertEquals(1L,selected.document().get("schemaVersion"));
        var malformed = new LinkedHashMap<>(observation(model("behavior-a"),null));
        malformed.put("receivedAt","2026-11-03T03:00:00.000Z");
        assertThrows(ObservationFailure.class,()->selected.assess(malformed));
        assertThrows(ObservationFailure.class,()->selected.assess(Map.of("model",model("behavior-a"))));
    }
    @Test void detachedDocumentAndDecisionVersionPreserveEarlierAssessment() {
        var sourceModel = new LinkedHashMap<>(model("behavior-a"));
        var sourceEntry = new LinkedHashMap<String,Object>();sourceEntry.put("model",sourceModel);sourceEntry.put("compatibility","compatible");
        var sourceEntries = new ArrayList<Object>();sourceEntries.add(sourceEntry);
        var source = new LinkedHashMap<String,Object>();source.put("schemaVersion",1);source.put("registryVersion","registry-v1");source.put("entries",sourceEntries);
        var first = new ObservationModelRegistry(source);
        var before = first.assess(observation(model("behavior-a"),null));
        sourceModel.put("modelId","mutated");sourceEntry.put("compatibility","incompatible");sourceEntries.clear();source.put("registryVersion","mutated");
        assertEquals(before,first.assess(observation(model("behavior-a"),null)));
        assertEquals("registry-v1",first.document().get("registryVersion"));
        assertThrows(UnsupportedOperationException.class,()->first.document().put("registryVersion","changed"));
        var entries = (List<?>)first.document().get("entries");
        assertThrows(UnsupportedOperationException.class,entries::clear);
        var entry = object(entries.getFirst());
        assertThrows(UnsupportedOperationException.class,()->entry.put("compatibility","incompatible"));
        assertThrows(UnsupportedOperationException.class,()->object(entry.get("model")).put("modelId","changed"));
        var later = new ObservationModelRegistry(registry("registry-v2",List.of(entry(model("behavior-a"),"incompatible"))));
        assertEquals("incompatible",later.assess(observation(model("behavior-a"),null)).compatibility());
        assertEquals(new ObservationModelRegistry.Decision("registry-v1","compatible"),before);
    }
}
