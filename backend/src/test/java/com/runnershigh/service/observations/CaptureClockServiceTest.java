package com.runnershigh.service.observations;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

/** Pure decision/policy tests. They do not execute public authority or prove durable consumption. */
class CaptureClockServiceTest {
    static final String NONCE="A".repeat(43),BASE="2026-11-04T03:00:00.",END="2026-11-04T03:05:00.000Z";
    static CaptureClockPolicy policy() {
        return new CaptureClockPolicy("clock-fixture-v1",Duration.ofSeconds(30),Duration.ofMinutes(5),100,100,8192,2,Duration.ofSeconds(5),
                10_000,10_000,2,5_000,1,100);
    }
    static Map<String,Object> probe() {
        return map("schemaVersion",1L,"requestId","probe","facilityId","facility","studentId","student","deviceId","device", "captureStreamId","stream",
                "clientClockGeneration","generation","clientSentWallAt","2020-01-01T00:00:00.000Z","clientSentMonoMs",10L);
    }
    static Map<String,Object> commit() {
        return map("schemaVersion",1L,"requestId","commit","facilityId","facility","studentId","student","deviceId","device","captureStreamId","stream",
                "challengeId","challenge","nonce",NONCE,"clientClockGeneration","generation","clientReceivedWallAt","2020-01-01T00:00:00.020Z","clientReceivedMonoMs",30L);
    }
    static Map<String,Object> challenge() {
        return CaptureClockService.prepareChallenge(probe(),"account","a".repeat(64),"binding-v1",BASE+"100Z",BASE+"110Z",END,END,policy(),"challenge",NONCE);
    }
    private void dependency(Runnable action) {
        var failure=assertThrows(IllegalStateException.class,action::run);assertEquals("dependency_failure",failure.getMessage());
    }
    @Test void challengeExpiryUsesExplicitPolicyAndAuthorityBoundsWithoutExposingPrivateRecord() {
        var byPolicy=challenge();assertEquals("2026-11-04T03:00:30.110Z",object(byPolicy.get("challenge")).get("expiresAt"));
        var byBinding=CaptureClockService.prepareChallenge(probe(),"account","a".repeat(64),"binding-v1",BASE+"100Z",BASE+"110Z",BASE+"500Z",END,policy(),"challenge",NONCE);
        assertEquals(BASE+"500Z",object(byBinding.get("challenge")).get("expiresAt"));
        var bySession=CaptureClockService.prepareChallenge(probe(),"account","a".repeat(64),"binding-v1",BASE+"100Z",BASE+"110Z",END,BASE+"400Z",policy(),"challenge",NONCE);
        assertEquals(BASE+"400Z",object(bySession.get("challenge")).get("expiresAt"));
        var result=CaptureClockService.probeResult("issued",bySession,BASE+"110Z",true);
        assertEquals(java.util.Set.of("status","challenge","observedAt","usable"),result.keySet());
        assertFalse(result.containsKey("accountId"));assertFalse(result.containsKey("authSessionKeyHash"));assertFalse(result.containsKey("policy"));
    }
    @Test void ownershipGenerationAndNonceMismatchCannotMatchAChallenge() {
        assertTrue(CaptureClockService.matchesChallenge(challenge(),commit(),"account"));
        assertFalse(CaptureClockService.matchesChallenge(challenge(),commit(),"other"));
        for(String key:new String[]{"facilityId","studentId","deviceId","captureStreamId","clientClockGeneration","challengeId"}) {
            var changed=new LinkedHashMap<>(commit());changed.put(key,"other");assertFalse(CaptureClockService.matchesChallenge(challenge(),changed,"account"),key);
        }
        var changed=new LinkedHashMap<>(commit());changed.put("nonce","B".repeat(42)+"A");
        assertFalse(CaptureClockService.matchesChallenge(challenge(),changed,"account"));
        assertTrue(CaptureClockService.ownsStream(CaptureStreamRecordsTest.fixture(),probe(),"account"));
        assertFalse(CaptureClockService.ownsStream(CaptureStreamRecordsTest.fixture(),probe(),"other"));
    }
    @Test void recordedReceiptPreservesFirstAssessmentAndOriginalPolicyDuringReplay() {
        var original=CaptureClockService.prepareReceipt(challenge(),commit(),"a".repeat(64),BASE+"200Z",END,true,"sync");
        assertEquals("recorded",original.get("outcome"));var measurement=object(original.get("measurement"));
        assertEquals(BASE+"155Z",measurement.get("estimatedServerAtClientReceive"));assertEquals(47L,measurement.get("uncertaintyMs"));
        assertEquals(BASE+"200Z",measurement.get("validFrom"));assertEquals("clock-fixture-v1",measurement.get("policyVersion"));
        var result=CaptureClockService.receiptResult("duplicate",original,"2026-11-04T03:06:00.000Z",false);
        assertEquals(measurement,result.get("measurement"));assertEquals(BASE+"200Z",original.get("serverAssessedAt"));
        assertEquals("duplicate",result.get("status"));assertEquals(false,result.get("usable"));
        assertThrows(UnsupportedOperationException.class,()->measurement.put("uncertaintyMs",0L));
    }
    @Test void invalidMeasurementIsAReplayableTerminalValueRatherThanAnException() {
        var bad=new LinkedHashMap<>(commit());bad.put("clientReceivedMonoMs",40L);
        var receipt=CaptureClockService.prepareReceipt(challenge(),bad,"a".repeat(64),BASE+"200Z",END,true,"unused");
        assertEquals("invalid_measurement",receipt.get("outcome"));assertNull(receipt.get("measurement"));
        var expected=map("status","rejected","reason","invalid_measurement");
        assertEquals(expected,CaptureClockService.receiptResult("recorded",receipt,BASE+"200Z",false));
        assertEquals(expected,CaptureClockService.receiptResult("duplicate",receipt,BASE+"400Z",false));
    }
    @Test void inactiveStreamIsAlsoTerminalEvenWhenClockArithmeticWouldSucceed() {
        var receipt=CaptureClockService.prepareReceipt(challenge(),commit(),"a".repeat(64),BASE+"200Z",END,false,"unused");
        assertEquals("stream_inactive",receipt.get("outcome"));assertNull(receipt.get("measurement"));
        assertEquals(map("status","conflict","reason","stream_inactive"),CaptureClockService.receiptResult("duplicate",receipt,BASE+"300Z",false));
    }
    @Test void trustedDamageAndServerReversalAreDependencyFailuresNotClientRejections() {
        dependency(()->CaptureClockService.prepareReceipt(challenge(),commit(),"a".repeat(64),BASE+"109Z",END,true,"sync"));
        dependency(()->CaptureClockService.prepareReceipt(challenge(),commit(),"a".repeat(64),BASE+"200Z",END,true,"invalid.id"));
        dependency(()->CaptureClockService.prepareChallenge(probe(),"account","a".repeat(64),"binding-v1",BASE+"100Z",BASE+"110Z",END,END,policy(),"challenge","short"));
        var changed=object(json(encode(challenge())));object(changed.get("policy")).put("maxUncertaintyMs",-1L);
        dependency(()->CaptureClockService.prepareReceipt(changed,commit(),"a".repeat(64),BASE+"200Z",END,true,"sync"));
    }
    @Test void publicReceiptPeriodsAreExclusiveAndUnusableDuplicatesKeepOriginalValues() {
        var challenge=challenge();String expiry=(String)object(challenge.get("challenge")).get("expiresAt");
        var result=CaptureClockService.probeResult("duplicate",challenge,expiry,false);
        assertEquals(challenge.get("challenge"),result.get("challenge"));
        dependency(()->CaptureClockService.probeResult("duplicate",challenge,expiry,true));
        var receipt=CaptureClockService.prepareReceipt(challenge,commit(),"a".repeat(64),BASE+"200Z",END,true,"sync");
        String until=(String)object(receipt.get("measurement")).get("validUntil");
        dependency(()->CaptureClockService.receiptResult("duplicate",receipt,until,true));
        dependency(()->CaptureClockService.receiptResult("duplicate",receipt,BASE+"199Z",false));
    }
    @Test void policyRequiresWholeDurationsAndExplicitFiniteCalibration() {
        assertEquals("clock-fixture-v1",policy().calibration().version());
        assertThrows(IllegalArgumentException.class,()->new CaptureClockPolicy("bad",Duration.ofNanos(1),Duration.ofMinutes(5),1,1,8192,1,Duration.ofSeconds(1),1,1,0,1,1,0));
        assertThrows(IllegalArgumentException.class,()->new CaptureClockPolicy("bad",Duration.ofSeconds(1),Duration.ZERO,1,1,8192,1,Duration.ofSeconds(1),1,1,0,1,1,0));
        assertThrows(IllegalArgumentException.class,()->new CaptureClockPolicy("bad",Duration.ofSeconds(1),Duration.ofMinutes(5),1,1,8192,1,Duration.ofSeconds(1),1,1,0,1,1,Double.NaN));
        assertThrows(IllegalArgumentException.class,()->new CaptureClockPolicy("bad",Duration.ofSeconds(1),Duration.ofMinutes(5),1,1,8192,1,Duration.ofSeconds(1),1,1,0,1,1,1_000_000));
        assertThrows(IllegalArgumentException.class,()->new CaptureClockPolicy("bad",Duration.ofSeconds(1),Duration.ofMinutes(5),1,1,8192,1,Duration.ofMinutes(6),1,1,0,1,1,0));
    }
}
