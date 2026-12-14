package com.runnershigh.service.observations;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

class CaptureStreamRecordsTest {
    static Map<String,Object> fixture() {
        var request=map("schemaVersion",1L,"requestId","request","facilityId","facility","studentId","student","deviceId","device","sessionId","session","sessionRevision",1L,"clientInstanceId","tab");
        var binding=map("schemaVersion",1L,"captureStreamId","stream","bindingRevision","binding-v1","facilityId","facility","studentId","student","deviceId","device","sessionId","session","sessionRevision",1L,"clientInstanceId","tab","issuedAt","2026-11-04T03:00:00.100Z","validUntil","2026-11-04T03:05:00.000Z");
        return map("binding",binding,"accountId","account","request",request,"directoryVersion","directory-v1","membershipId","membership","membershipValidFrom","2026-11-04T03:00:00.000Z","membershipValidUntil",null,
                "registrationRevision",1L,"registrationRegisteredAt","2026-11-04T03:00:00.000Z","registrationExpiresAt","2026-11-05T03:00:00.000Z",
                "connectionId","connection","connectionRevision",1L,"connectionAuthVersion",Long.toString(Long.MAX_VALUE),"connectionConnectedAt","2026-11-04T03:00:00.000Z","connectionExpiresAt","2026-11-04T03:10:00.000Z",
                "authSessionKeyHash","a".repeat(64),"openingCommandId","command","openingEventId","event","openingEventRevision",1L,"openingSequence",1L,"policyVersion","capture-test-v1");
    }
    private void invalid(Map<String,Object> value) {
        var failure=assertThrows(IllegalStateException.class,()->CaptureStreamRecords.stored(value));
        assertEquals("dependency_failure",failure.getMessage());assertNull(failure.getCause());
    }
    @Test void privateSnapshotIsDetachedWithoutLosingSignedLongAuthenticationVersion() {
        var raw=object(json(encode(fixture())));var stored=CaptureStreamRecords.stored(raw);
        assertEquals("9223372036854775807",stored.get("connectionAuthVersion"));
        object(raw.get("binding")).put("studentId","changed");raw.put("authSessionKeyHash","changed");
        assertEquals("student",object(stored.get("binding")).get("studentId"));assertEquals("a".repeat(64),stored.get("authSessionKeyHash"));
        assertThrows(UnsupportedOperationException.class,()->object(stored.get("request")).put("deviceId","changed"));
    }
    @Test void ownerRevisionAndPeriodContradictionsAreDependencyFailures() {
        for(var change:new Object[][]{{"openingEventRevision",2L},{"openingSequence",2L},{"registrationRevision",0L},{"connectionRevision",0L},
                {"directoryVersion","directory-v0"},{"membershipValidFrom","2026-11-04T03:00:00.101Z"},
                {"membershipValidUntil","2026-11-04T03:04:59.999Z"},{"registrationRegisteredAt","2026-11-04T03:00:00.001Z"},
                {"connectionExpiresAt","2026-11-04T03:04:59.999Z"},{"authSessionKeyHash","not-a-hash"},{"extra",true}}) {
            var raw=new LinkedHashMap<>(fixture());raw.put((String)change[0],change[1]);invalid(raw);
        }
        var raw=object(json(encode(fixture())));object(raw.get("request")).put("studentId","other");invalid(raw);
    }
    @Test void authenticationVersionMustHaveExactPositiveLongStringRepresentation() {
        for(Object version:new Object[]{1L,"0","01","+1","1\n","9223372036854775808"}) {
            var raw=new LinkedHashMap<>(fixture());raw.put("connectionAuthVersion",version);invalid(raw);
        }
    }
}
