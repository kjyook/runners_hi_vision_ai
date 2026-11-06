package com.runnershigh.service.observations;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** JSON oracle originates in the actual TypeScript validator, not this Java implementation. */
class ObservationIntakeWireTest {
    static Map<String,Object> originalRecord(boolean capture) throws Exception {
        var fixture=ObservationIntakeKernelTest.fixture();
        for(Object trace:(List<?>)fixture.get("intakeCases"))for(Object step:(List<?>)object(trace).get("steps")) {
            var result=object(object(step).get("expected"));Object raw=result.get("record");
            if(raw instanceof Map<?,?>&&("accepted".equals(result.get("status"))||"duplicate".equals(result.get("status")))) {
                var record=object(raw);
                if(capture&&record.containsKey("submission"))return object(json(encode(ObservationWire.storedCapture(record))));
                if(!capture&&record.containsKey("revision"))return object(json(encode(ObservationWire.scopedObservation(record))));
            }
        }
        throw new AssertionError("missing original fixture");
    }
    @Test void everyOriginalTypescriptGoldenResultMatches() throws Exception {
        List<?> cases;
        try(var input=getClass().getResourceAsStream("/observation-intake-golden.json")) {
            assertNotNull(input);cases=(List<?>)json(new String(input.readAllBytes(),StandardCharsets.UTF_8));
        }
        assertFalse(cases.isEmpty());int index=0;
        for(Object item:cases) {
            var row=object(item);assertEquals(freeze(row.get("expected")),ObservationIntakeWire.validate((String)row.get("kind"),row.get("input")),"case "+index++);
        }
    }
    @Test void stagesRemainDistinctAndLegacyStoredCaptureDoesNotGetPromoted() throws Exception {
        var capture=originalRecord(true);var observation=originalRecord(false);
        assertEquals(map("status","accepted","record",freeze(capture)),ObservationIntakeWire.captureResult(map("status","accepted","record",capture)));
        assertEquals(map("status","duplicate","record",freeze(observation)),ObservationIntakeWire.observationResult(map("status","duplicate","record",observation)));
        assertThrows(ObservationFailure.class,()->ObservationIntakeWire.captureResult(map("status","accepted","record",observation)));
        assertThrows(ObservationFailure.class,()->ObservationIntakeWire.observationResult(map("status","accepted","record",capture)));
        assertEquals("unverified",object(ObservationIntakeWire.captureResult(map("status","duplicate","record",capture)).get("record")).get("timeTrust"));
    }
    @Test void successfulReceiptsAndIssueArraysAreDetachedAndDeeplyImmutable() throws Exception {
        var input=object(json(encode(map("status","accepted","record",originalRecord(false)))));
        var original=object(input.get("record"));
        var checked=ObservationIntakeWire.observationResult(input);
        object(object(object(original.get("revision")).get("submission")).get("model")).put("modelId","changed");
        assertNotEquals(original,checked.get("record"));
        assertThrows(UnsupportedOperationException.class,()->object(object(checked.get("record")).get("scope")).put("studentId","changed"));
        var issue=new LinkedHashMap<>(map("code","invalid_id","path","capture.studentId"));var issues=new ArrayList<>(List.of(issue));
        var failureInput=new LinkedHashMap<String,Object>();failureInput.put("status","rejected");failureInput.put("reason","invalid_payload");failureInput.put("issues",issues);
        var failure=ObservationIntakeWire.captureResult(failureInput);
        issue.put("path","changed");issues.clear();assertEquals("capture.studentId",object(((List<?>)failure.get("issues")).getFirst()).get("path"));
        assertThrows(UnsupportedOperationException.class,()->object(((List<?>)failure.get("issues")).getFirst()).put("path","changed"));
    }
    @Test void issuesAndPrivateExtrasCannotMasqueradeAsAnAcknowledgement() throws Exception {
        for(Object reason:List.of(List.of("invalid_payload"),"SQL-secret",0))
            assertThrows(ObservationFailure.class,()->ObservationIntakeWire.captureResult(map("status","rejected","reason",reason)));
        for(String path:List.of("","x".repeat(257),"capture\nsecret","capture\u0085secret","capture\u2028secret")) {
            var checked=ObservationIntakeWire.validate("captureResult",map("status","rejected","reason","invalid_payload","issues",List.of(map("code","invalid_id","path",path))));
            assertEquals(map("ok",false,"issues",List.of(map("code","invalid_shape","path","intakeWire"))),checked);
        }
        assertThrows(ObservationFailure.class,()->ObservationIntakeWire.captureResult(map("status","rejected","reason","device_denied","issues",List.of(map("code","invalid_id","path","capture")))));
        var source=map("status","duplicate","record",originalRecord(true));
        for(String extra:List.of("nonce","imageBytes","localPath","authSessionKeyHash")) {
            var changed=new LinkedHashMap<>(source);changed.put(extra,"private");
            assertThrows(ObservationFailure.class,()->ObservationIntakeWire.captureResult(changed));
        }
    }
    @Test void httpResourcePolicyRequiresExplicitFiniteWholeMillisecondBounds() {
        assertNotNull(new ObservationIntakeHttpPolicy(1,1,Duration.ofMillis(1)));
        assertNotNull(new ObservationIntakeHttpPolicy(65536,10000,Duration.ofMinutes(5)));
        for(Duration duration:List.of(Duration.ZERO,Duration.ofMillis(-1),Duration.ofNanos(1),Duration.ofMinutes(5).plusNanos(1)))
            assertThrows(IllegalArgumentException.class,()->new ObservationIntakeHttpPolicy(16384,8,duration));
        assertThrows(IllegalArgumentException.class,()->new ObservationIntakeHttpPolicy(65537,8,Duration.ofSeconds(5)));
        assertThrows(IllegalArgumentException.class,()->new ObservationIntakeHttpPolicy(16384,0,Duration.ofSeconds(5)));
    }
}
