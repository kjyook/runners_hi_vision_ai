package com.runnershigh.service.observations;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Actual TS-generated JSON expectations; direct Java unsupported values are separate boundaries. */
class CapturePlanPolicyWireTest {
    @Test void readyChronologyKeepsIssuedInclusiveAndUsableExpiryExclusive()throws Exception{
        var input=fixture("result");input.put("observedAt","2026-11-03T23:59:59.999Z");for(boolean usable:new boolean[]{true,false}){input.put("usable",usable);assertThrows(ObservationFailure.class,()->CapturePlanPolicyWire.result(input));}
        input.put("observedAt",object(input.get("policy")).get("issuedAt"));input.put("usable",true);CapturePlanPolicyWire.result(input);
        input.put("observedAt",object(input.get("policy")).get("validUntil"));assertThrows(ObservationFailure.class,()->CapturePlanPolicyWire.result(input));input.put("usable",false);CapturePlanPolicyWire.result(input);
    }
    static List<?> cases()throws Exception{try(var input=CapturePlanPolicyWireTest.class.getResourceAsStream("/capture-plan-policy-golden.json")){assertNotNull(input);return (List<?>)json(new String(input.readAllBytes(),StandardCharsets.UTF_8));}}
    static Map<String,Object> fixture(String kind)throws Exception{for(Object item:cases()){var row=object(item);if(("valid-"+kind).equals(row.get("name")))return object(json(encode(row.get("input"))));}throw new AssertionError("missing_fixture");}
    @Test void everyTypescriptJsonCaseAgrees()throws Exception{var cases=cases();assertTrue(cases.size()>=1200);for(Object raw:cases){var row=object(raw);assertEquals(freeze(row.get("expected")),CapturePlanPolicyWire.validate((String)row.get("kind"),row.get("input")),(String)row.get("name"));}}
    @Test void successfulPoliciesAreDetachedAndDeeplyImmutable()throws Exception{var input=fixture("result");var accepted=CapturePlanPolicyWire.result(input);object(object(input.get("policy")).get("capture")).put("cadenceMs",1L);assertEquals(20000L,object(object(accepted.get("policy")).get("capture")).get("cadenceMs"));assertThrows(UnsupportedOperationException.class,()->object(accepted.get("policy")).put("accountId","private"));assertThrows(UnsupportedOperationException.class,()->object(object(accepted.get("policy")).get("capture")).put("version","changed"));}
    @Test void unsupportedAndPrivateValuesCyclesAndDeepObjectsAreSanitized()throws Exception{
        var bad=map("ok",false,"issues",List.of(map("code","invalid_shape","path","capturePlanPolicy")));
        for(String key:List.of("accountId","authSessionKeyHash","folderId","localPath","imageBytes")){var input=fixture("policy");object(input.get("capture")).put(key,"private");assertEquals(bad,CapturePlanPolicyWire.validate("policy",input));}
        for(Object value:List.of(Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,new Object(),new Date(),new int[]{1})){var input=fixture("policy");object(input.get("capture")).put("cadenceMs",value);assertEquals(bad,CapturePlanPolicyWire.validate("policy",input));}
        var cycle=fixture("policy");cycle.put("capture",cycle);assertEquals(bad,CapturePlanPolicyWire.validate("policy",cycle));
        var deep=fixture("request");var at=deep;for(int n=0;n<80;n++){var next=new LinkedHashMap<String,Object>();at.put("private",next);at=next;}assertEquals(bad,CapturePlanPolicyWire.validate("request",deep));
        var nonstring=new LinkedHashMap<Object,Object>();nonstring.putAll(fixture("request"));nonstring.put(1,"private");assertEquals(bad,CapturePlanPolicyWire.validate("request",nonstring));assertEquals(bad,CapturePlanPolicyWire.validate("unknown",fixture("request")));assertFalse(encode(CapturePlanPolicyWire.validate("policy",cycle)).contains("private"));
    }
    @Test void wireDoesNotReinterpretCanonicalHashOrExtendReceiptOnExpiredView()throws Exception{var input=fixture("policy");input.put("policyHash","b".repeat(64));assertEquals("b".repeat(64),CapturePlanPolicyWire.policy(input).get("policyHash"));var expired=fixture("result");expired.put("usable",false);expired.put("observedAt","2026-11-05T00:00:00.000Z");assertFalse((Boolean)CapturePlanPolicyWire.result(expired).get("usable"));}
}
