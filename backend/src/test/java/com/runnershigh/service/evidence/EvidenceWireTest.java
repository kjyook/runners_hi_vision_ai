package com.runnershigh.service.evidence;

import com.runnershigh.service.observations.ObservationFailure;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Exact actual-TS JSON oracle and separate direct Java safety/immutability checks; no runtime authority claim. */
class EvidenceWireTest {
    static List<?> cases() throws Exception {
        try(var stream=EvidenceWireTest.class.getResourceAsStream("/evidence-golden.json")) {
            assertNotNull(stream);return (List<?>)json(new String(stream.readAllBytes(),StandardCharsets.UTF_8));
        }
    }
    static Map<String,Object> fixture(String kind) throws Exception {
        for(Object raw:cases()){var row=object(raw);if(("valid-"+kind).equals(row.get("name")))return object(json(encode(row.get("input"))));}
        throw new AssertionError("missing fixture");
    }
    @Test void allActualTypescriptJsonValidatorsAgree() throws Exception {
        var rows=cases();assertTrue(rows.size()>=2200);
        for(Object raw:rows){var row=object(raw);assertEquals(freeze(row.get("expected")),EvidenceWire.validate((String)row.get("kind"),row.get("input")),(String)row.get("name"));}
    }
    @Test void everyKindIsDetachedAndItsNestedValuesAreImmutable() throws Exception {
        for(String kind:List.of("binding","target","requester","usage","selection","ack","local","request","asset","cleanup")) {
            var input=fixture(kind);var result=EvidenceWire.validate(kind,input);assertEquals(true,result.get("ok"));var value=object(result.get("value"));
            String original=encode(value);input.put("private","changed");assertEquals(original,encode(value));assertThrows(UnsupportedOperationException.class,()->value.put("private","changed"));
        }
        var input=fixture("asset");var checked=EvidenceWire.asset(input);var mutable=(List<Object>)input.get("usageRefs");
        object(mutable.getFirst()).put("purpose","teacher_evidence");assertEquals("report_evidence",object(((List<?>)checked.get("usageRefs")).getFirst()).get("purpose"));
        assertThrows(UnsupportedOperationException.class,()->((List<Object>)checked.get("usageRefs")).clear());
        assertThrows(UnsupportedOperationException.class,()->object(object(((List<?>)checked.get("usageRefs")).getFirst()).get("targetRef")).put("revision",2L));
    }
    @Test void nonJsonCyclesUnsupportedNumbersAndPrivateFieldsFailWithoutEcho() throws Exception {
        for(String kind:List.of("binding","target","requester","usage","selection","ack","local","request","asset","cleanup")) {
            var input=fixture(kind);input.put("localPath","private-path-canary");var invalid=EvidenceWire.validate(kind,input);
            assertEquals(false,invalid.get("ok"));assertFalse(encode(invalid).contains("private-path-canary"));
        }
        for(Object number:List.of(Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,new AtomicInteger(1),new Date(),new int[]{1},new Object())) {
            var input=fixture("local");input.put("byteSize",number);assertEquals(map("ok",false,"issues",List.of(map("code","invalid_shape","path","localEvidence"))),EvidenceWire.validate("local",input));
        }
        var cyclic=fixture("local");cyclic.put("retentionAnchor",cyclic);
        assertEquals(map("ok",false,"issues",List.of(map("code","invalid_shape","path","localEvidence"))),EvidenceWire.validate("local",cyclic));
        var deep=fixture("binding");var cursor=deep;for(int i=0;i<80;i++){var next=new LinkedHashMap<String,Object>();cursor.put("private",next);cursor=next;}
        assertEquals(false,EvidenceWire.validate("binding",deep).get("ok"));
        var nonstring=new LinkedHashMap<Object,Object>();nonstring.putAll(fixture("binding"));nonstring.put(1,"private-canary");
        assertEquals(false,EvidenceWire.validate("binding",nonstring).get("ok"));
        assertThrows(ObservationFailure.class,()->EvidenceWire.binding(cyclic));
        assertEquals(false,EvidenceWire.validate("unknown",fixture("binding")).get("ok"));
        assertEquals(false,EvidenceWire.validate(null,fixture("binding")).get("ok"));
    }
    @Test void genericWireDoesNotInventSevenDayPolicyOrSelectionAuthority() throws Exception {
        var ack=fixture("ack");ack.put("serverExpiresAt","2026-11-04T03:00:00.001Z");assertEquals(freeze(ack),EvidenceWire.ack(ack));
        var local=fixture("local");local.put("localExpiresAt","2026-11-04T03:00:00.001Z");assertEquals(freeze(local),EvidenceWire.local(local));
        var command=fixture("selection");assertEquals(freeze(command),EvidenceWire.selection(command));
        assertFalse(EvidenceWire.selection(command).containsKey("authorized"));
    }
}
