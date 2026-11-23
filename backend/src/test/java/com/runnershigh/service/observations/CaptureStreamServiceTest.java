package com.runnershigh.service.observations;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Pure service decisions only. Does not stand in for current auth, JDBC commit or HTTP tests. */
class CaptureStreamServiceTest {
    static final String ISSUED="2026-11-04T03:05:00.000Z",HASH="a".repeat(64);
    static final CaptureStreamPolicy POLICY=new CaptureStreamPolicy("fixture-v1",Duration.ofMinutes(20),100,8192,4,Duration.ofSeconds(5));
    static Map<String,Object> request() {
        return ObservationCaptureStreamWire.request(map("schemaVersion",1L,"requestId","request","facilityId","facility","studentId","student",
                "deviceId","device","sessionId","session","sessionRevision",3L,"clientInstanceId","tab"));
    }
    static Map<String,Object> facts() {
        return map("studyState",map("schemaVersion",1L,"facilityId","facility","studentId","student","revision",3L,
                "session",map("sessionId","session","deviceId","device","writerInstanceId","tab","state","active","lastSequence",3L,
                        "startedAt","2026-11-04T03:00:00.000Z","updatedAt","2026-11-04T03:04:00.000Z","endedAt",null)),
                "membership",map("membershipId","membership","validFrom","2026-11-01T00:00:00.000Z","validUntil",null),
                "registration",map("revision",1L,"registeredAt","2026-11-03T00:00:00.000Z","expiresAt","2026-11-04T04:00:00.000Z"),
                "connection",map("connectionId","connection","revision",2L,"authVersion","9223372036854775807",
                        "connectedAt","2026-11-04T03:00:00.000Z","expiresAt","2026-11-04T03:20:00.000Z"),
                "opening",map("commandId","resume","eventId","event","eventRevision",1L,"sequence",3L));
    }
    static Map<String,Object> change(Map<String,Object> base,String key,Object value) {
        var changed=new LinkedHashMap<>(base);changed.put(key,value);return copy(changed);
    }
    static Map<String,Object> fact(Map<String,Object> facts,String key,String field,Object value) {
        return change(facts,key,change(object(facts.get(key)),field,value));
    }
    static Map<String,Object> prepare(Map<String,Object> facts,CaptureStreamPolicy policy,String authEnd) {
        return CaptureStreamService.prepare(request(),facts,"account",ISSUED,authEnd,"directory-v1",HASH,policy,"stream","binding-v1");
    }
    static Map<String,Object> original() {return prepare(facts(),POLICY,"2026-11-04T03:45:00.000Z");}
    static Map<String,Object> paused() {
        var state=object(facts().get("studyState"));var session=change(object(state.get("session")),"state","paused");
        return change(change(facts(),"studyState",change(state,"session",session)),"opening",null);
    }
    @Test void expiryIsBoundByLiveAuthorityAndExplicitTtl() {
        assertEquals("2026-11-04T03:20:00.000Z",object(original().get("binding")).get("validUntil"));
        var shortPolicy=new CaptureStreamPolicy("fixture-v2",Duration.ofMinutes(5),100,8192,4,Duration.ofSeconds(5));
        assertEquals("2026-11-04T03:10:00.000Z",object(prepare(facts(),shortPolicy,"2026-11-04T03:45:00.000Z").get("binding")).get("validUntil"));
        assertEquals("2026-11-04T03:08:00.000Z",object(prepare(facts(),POLICY,"2026-11-04T03:08:00.000Z").get("binding")).get("validUntil"));
        var membership=fact(facts(),"membership","validUntil","2026-11-04T03:07:00.000Z");
        assertEquals("2026-11-04T03:07:00.000Z",object(prepare(membership,POLICY,"2026-11-04T03:45:00.000Z").get("binding")).get("validUntil"));
        var registration=fact(fact(facts(),"registration","expiresAt","2026-11-04T03:09:00.000Z"),"connection","expiresAt","2026-11-04T03:09:00.000Z");
        assertEquals("2026-11-04T03:09:00.000Z",object(prepare(registration,POLICY,"2026-11-04T03:45:00.000Z").get("binding")).get("validUntil"));
    }
    @Test void preciseRevisionSessionStateAndWriterConflictsAreDistinct() {
        assertNull(CaptureStreamService.conflictReason(request(),facts()));
        assertEquals("revision_conflict",CaptureStreamService.conflictReason(change(request(),"sessionRevision",4L),facts()));
        assertEquals("session_conflict",CaptureStreamService.conflictReason(change(request(),"sessionId","different"),facts()));
        assertEquals("session_inactive",CaptureStreamService.conflictReason(request(),paused()));
        assertEquals("writer_conflict",CaptureStreamService.conflictReason(change(request(),"clientInstanceId","different"),facts()));
        assertEquals("writer_conflict",CaptureStreamService.conflictReason(change(request(),"deviceId","different"),facts()));
    }
    @Test void duplicateReceiptDoesNotBecomeUsableAfterRenewalOrAtExclusiveExpiry() {
        var original=original();var binding=object(original.get("binding"));String end=(String)binding.get("validUntil");
        assertTrue(CaptureStreamService.usable(original,request(),facts(),end,ISSUED,HASH));
        assertFalse(CaptureStreamService.usable(original,request(),facts(),end,end,HASH));
        assertFalse(CaptureStreamService.usable(original,request(),paused(),end,ISSUED,HASH));
        assertFalse(CaptureStreamService.usable(original,request(),fact(facts(),"connection","revision",3L),end,ISSUED,HASH));
        assertFalse(CaptureStreamService.usable(original,request(),fact(facts(),"connection","connectionId","renewed"),end,ISSUED,HASH));
        assertFalse(CaptureStreamService.usable(original,request(),fact(facts(),"connection","authVersion","1"),end,ISSUED,HASH));
        assertFalse(CaptureStreamService.usable(original,request(),fact(facts(),"registration","revision",2L),end,ISSUED,HASH));
        assertFalse(CaptureStreamService.usable(original,request(),facts(),end,ISSUED,"b".repeat(64)));
        assertEquals("2026-11-04T03:20:00.000Z",binding.get("validUntil"));assertEquals("fixture-v1",original.get("policyVersion"));
    }
    @Test void historicalClosureBeforePublicExpiryPreventsCurrentUseWithoutRewritingReceipt() {
        var original=original();String cut="2026-11-04T03:06:00.000Z";
        assertTrue(CaptureStreamService.usable(original,request(),facts(),cut,ISSUED,HASH));
        assertFalse(CaptureStreamService.usable(original,request(),facts(),cut,cut,HASH));
        assertEquals("2026-11-04T03:20:00.000Z",object(original.get("binding")).get("validUntil"));
    }
    @Test void authoritySnapshotIsDetachedImmutableAndPreservesSignedLongVersion() {
        var source=new LinkedHashMap<>(facts());var stored=prepare(source,POLICY,"2026-11-04T03:45:00.000Z");
        source.put("connection",map("unrelated",true));
        assertEquals("9223372036854775807",stored.get("connectionAuthVersion"));
        assertThrows(UnsupportedOperationException.class,()->stored.put("accountId","other"));
        assertThrows(UnsupportedOperationException.class,()->object(stored.get("binding")).put("validUntil","later"));
    }
    @Test void brokenInternalFactsAndEmptyPeriodsFailAsDependency() {
        for(var bad:java.util.List.of(change(facts(),"opening",null),fact(facts(),"opening","sequence",2L),fact(facts(),"connection","authVersion","9223372036854775808"),
                fact(facts(),"membership","validFrom","2026-11-04T03:06:00.000Z"))) {
            var failure=assertThrows(IllegalStateException.class,()->prepare(bad,POLICY,"2026-11-04T03:45:00.000Z"));assertEquals("dependency_failure",failure.getMessage());
        }
        assertThrows(IllegalStateException.class,()->prepare(facts(),POLICY,ISSUED));
        assertThrows(IllegalStateException.class,()->CaptureStreamService.usable(original(),request(),facts(),"2026-11-04T03:21:00.000Z",ISSUED,HASH));
        assertThrows(IllegalStateException.class,()->CaptureStreamService.usable(original(),request(),facts(),"2026-11-04T03:20:00.000Z","2026-11-04T03:04:59.999Z",HASH));
        assertThrows(IllegalStateException.class,()->CaptureStreamService.usable(original(),request(),fact(facts(),"connection","authVersion","0"),"2026-11-04T03:20:00.000Z",ISSUED,HASH));
        var generatedId=assertThrows(IllegalStateException.class,()->CaptureStreamService.prepare(request(),facts(),"account",ISSUED,
                "2026-11-04T03:45:00.000Z","directory-v1",HASH,POLICY,"invalid/server-id","binding-v1"));
        assertEquals("dependency_failure",generatedId.getMessage());
    }
    @Test void policyHasNoMissingOrFractionalTimeDefault() {
        assertThrows(IllegalArgumentException.class,()->new CaptureStreamPolicy("bad\n",Duration.ofMinutes(1),1,1,1,Duration.ofSeconds(1)));
        for(var ttl:new Duration[]{Duration.ZERO,Duration.ofMillis(-1),Duration.ofNanos(1),Duration.ofSeconds(Long.MAX_VALUE)})
            assertThrows(IllegalArgumentException.class,()->new CaptureStreamPolicy("fixture",ttl,1,1,1,Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class,()->new CaptureStreamPolicy("fixture",Duration.ofMinutes(1),0,1,1,Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class,()->new CaptureStreamPolicy("fixture",Duration.ofMinutes(1),1,65537,1,Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class,()->new CaptureStreamPolicy("fixture",Duration.ofMinutes(1),1,1,10001,Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class,()->new CaptureStreamPolicy("fixture",Duration.ofMinutes(1),1,1,1,Duration.ofMinutes(6)));
    }
}
