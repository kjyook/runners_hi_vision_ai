package com.runnershigh.service.observations;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

class ObservationCoreTest {
    private static final String AT="2026-11-03T03:00:00.000Z";
    @Test void originalTypescriptGoldenWireAndSelections() throws Exception {
        try(var stream=getClass().getResourceAsStream("/observation-golden.json")){
            assertNotNull(stream,"Parent-provided preserved TypeScript oracle must exist");
            var fixture=object(json(new String(stream.readAllBytes(),StandardCharsets.UTF_8)));
            for(Object raw:(List<?>)fixture.get("wireCases")){
                var c=object(raw);String name=(String)c.get("name");
                if(Boolean.TRUE.equals(c.get("expectedParseFailure"))){assertThrows(ObservationFailure.class,()->json((String)c.get("rawJson")),name);continue;}
                assertEquals(freeze(c.get("expected")),ObservationWire.validate((String)c.get("kind"),json((String)c.get("rawJson"))),name);
            }
            for(Object raw:(List<?>)fixture.get("selectionCases")){
                var c=object(raw);assertEquals(freeze(c.get("expected")),ObservationSelector.select(c.get("records"),c.get("options")),(String)c.get("name"));
            }
        }
    }
    private Map<String,Object> capture(){
        return new LinkedHashMap<>(map("schemaVersion",1,"captureId","capture-a","deviceId","device-a","captureSequence",0,"facilityId","facility-a","studentId","student-a","sessionId",null,"capturedAt",AT,"captureStreamId","stream-a","capturePurpose","manual","samplingPolicyVersion","sample:v1","analysisScheduleVersion",null,"analysisSlotId",null,"analysisEligibility","unknown","clockSyncId","sync-a","clockUncertaintyMs",0.125,"targetScope","unresolved","imageRef",map("evidenceId","evidence-a","contentHash","a".repeat(64))));
    }
    @Test void fractionalCaptureClockAndIntegralEventClockStayDifferent(){
        assertEquals(0.125,ObservationWire.capture(capture()).get("clockUncertaintyMs"));
        var event=map("schemaVersion",1,"eventId","event-a","sessionId","session-a","facilityId","facility-a","studentId","student-a","deviceId","device-a","sequence",1,"eventRevision",1,"kind","start","occurredAt",AT,"reason",map("origin","automatic","code",null),"clockSyncId","sync-a","clockUncertaintyMs",0.125);
        var error=assertThrows(ObservationFailure.class,()->ObservationWire.eventSubmission(event));
        assertEquals(List.of(map("code","invalid_shape","path","sessionEvent.clock")),error.issues());
    }
    @Test void recordsAreDetachedDeeplyImmutableAndNumbersCanonical(){
        var raw=capture();var image=new LinkedHashMap<>(object(raw.get("imageRef")));raw.put("imageRef",image);
        var accepted=ObservationWire.capture(raw);image.put("evidenceId","changed");raw.put("captureId","changed");
        assertEquals("capture-a",accepted.get("captureId"));assertEquals("evidence-a",object(accepted.get("imageRef")).get("evidenceId"));
        assertThrows(UnsupportedOperationException.class,()->accepted.put("captureId","mutated"));assertThrows(UnsupportedOperationException.class,()->object(accepted.get("imageRef")).put("evidenceId","mutated"));
        var original=capture();var decimal=new LinkedHashMap<>(original);decimal.put("schemaVersion",1.0);decimal.put("captureSequence",-0.0);
        assertEquals(ObservationWire.capture(original),ObservationWire.capture(decimal));
    }
    @Test void jsonBoundaryRejectsDuplicateTrailingAndMalformedUtf8(){
        assertThrows(ObservationFailure.class,()->json("{\"a\":1,\"a\":2}"));
        assertThrows(ObservationFailure.class,()->json("{} {}"));
        assertThrows(ObservationFailure.class,()->json(new byte[]{(byte)0xc3,0x28}));
        assertEquals(map("a",1),freeze(json("{\"a\":1e0}")));
    }
    @Test void internalEnumsAreNotCoercedFromArrays(){
        var record=map("scope",map("facilityId","f","studentId","s","deviceId","d"),"revision",map(),"captureLink",List.of("pending_capture"),"captureReceivedAt",null);
        assertEquals(map("status","unresolved","reason","invalid_input"),ObservationSelector.select(List.of(record),map("captureId","c","dataCutoff",AT,"compatibility","all")));
    }
}
