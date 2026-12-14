package com.runnershigh.service.observations;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

class CaptureClockRecordsTest {
    static final String NONCE="A".repeat(43),VERSION="causal-test-v1",HASH="a".repeat(64);
    static Map<String,Object> challengeFixture() {
        return map("accountId","account","request",map("schemaVersion",1L,"requestId","probe","facilityId","facility","studentId","student","deviceId","device",
                "captureStreamId","stream","clientClockGeneration","generation","clientSentWallAt","2020-01-01T00:00:00.000Z","clientSentMonoMs",10),
                "challenge",map("schemaVersion",1L,"requestId","probe","challengeId","challenge","captureStreamId","stream","clientClockGeneration","generation",
                        "serverReceivedAt","2026-11-04T03:00:00.100Z","serverSentAt","2026-11-04T03:00:00.100Z","expiresAt","2026-11-04T03:00:00.900Z","nonce",NONCE),
                "authSessionKeyHash",HASH,"bindingRevision","binding-v1","policy",CaptureClockRecords.policySnapshot(new ObservationClockCalibration.Policy(VERSION,10_000,10_000,2,60_000,5_000,1,100)));
    }
    static Map<String,Object> receiptFixture() {
        return map("accountId","account","request",map("schemaVersion",1L,"requestId","commit","facilityId","facility","studentId","student","deviceId","device",
                "captureStreamId","stream","challengeId","challenge","nonce",NONCE,"clientClockGeneration","generation","clientReceivedWallAt","2020-01-01T00:00:00.250Z","clientReceivedMonoMs",260),
                "outcome","recorded","measurement",map("schemaVersion",1L,"clockSyncId","clock-sync","captureStreamId","stream","clientClockGeneration","generation","clientReceivedMonoMs",260,
                        "estimatedServerAtClientReceive","2026-11-04T03:00:00.200Z","uncertaintyMs",102,"validFrom","2026-11-04T03:00:00.300Z","validUntil","2026-11-04T03:01:00.000Z","policyVersion",VERSION,"maxDriftPpm",100),
                "serverAssessedAt","2026-11-04T03:00:00.300Z","authSessionKeyHash",HASH,"bindingRevision","binding-v1","policyVersion",VERSION,"bindingEndAtAssessment","2026-11-04T03:01:00.000Z");
    }
    private static Map<String,Object> mutable(Object value) {return object(json(encode(value)));}
    private static void dependency(Runnable action) {
        var failure=assertThrows(IllegalStateException.class,action::run);assertEquals("dependency_failure",failure.getMessage());assertNull(failure.getCause());
    }
    @Test void firstPolicyAssessmentAndProfileAreDetachedAndImmutable() {
        var challenge=mutable(challengeFixture());var receipt=mutable(receiptFixture());
        var storedChallenge=CaptureClockRecords.challenge(challenge);var stored=CaptureClockRecords.linkedReceipt(receipt,storedChallenge);
        object(challenge.get("policy")).put("version","changed");object(receipt.get("measurement")).put("uncertaintyMs",999);
        assertEquals(VERSION,object(storedChallenge.get("policy")).get("version"));assertEquals(102L,object(stored.get("measurement")).get("uncertaintyMs"));
        assertEquals("2026-11-04T03:00:00.300Z",stored.get("serverAssessedAt"));
        assertThrows(UnsupportedOperationException.class,()->object(stored.get("request")).put("nonce","changed"));
    }
    @Test void ownershipNonceGenerationAndOriginalPolicyCannotBeMixed() {
        for(var change:new String[][]{{"accountId","other"},{"bindingRevision","other-v1"},{"policyVersion","other-v1"},{"authSessionKeyHash","b".repeat(64)}}) {
            var receipt=mutable(receiptFixture());receipt.put(change[0],change[1]);dependency(()->CaptureClockRecords.linkedReceipt(receipt,challengeFixture()));
        }
        for(var change:new String[][]{{"nonce","B"+"A".repeat(42)},{"clientClockGeneration","other"},{"deviceId","other"},{"challengeId","other"}}) {
            var receipt=mutable(receiptFixture());object(receipt.get("request")).put(change[0],change[1]);dependency(()->CaptureClockRecords.linkedReceipt(receipt,challengeFixture()));
        }
    }
    @Test void apparentlyWellFormedChangedProfileStillFailsOriginalCalibration() {
        for(var change:new Object[][]{{"estimatedServerAtClientReceive","2026-11-04T03:00:00.201Z"},{"uncertaintyMs",103L},{"maxDriftPpm",101L},{"validUntil","2026-11-04T03:00:59.999Z"}}) {
            var receipt=mutable(receiptFixture());object(receipt.get("measurement")).put((String)change[0],change[1]);dependency(()->CaptureClockRecords.linkedReceipt(receipt,challengeFixture()));
        }
    }
    @Test void matchingNonceMayRetainTerminalRejectionWithoutMintingAProfile() {
        var invalid=mutable(receiptFixture());invalid.put("outcome","invalid_measurement");invalid.put("measurement",null);
        object(invalid.get("request")).put("clientReceivedWallAt","2020-01-01T00:00:01.000Z");
        assertEquals("invalid_measurement",CaptureClockRecords.linkedReceipt(invalid,challengeFixture()).get("outcome"));
        var falseRejection=mutable(receiptFixture());falseRejection.put("outcome","invalid_measurement");falseRejection.put("measurement",null);
        dependency(()->CaptureClockRecords.linkedReceipt(falseRejection,challengeFixture()));
        var inactive=mutable(receiptFixture());inactive.put("outcome","stream_inactive");inactive.put("measurement",null);inactive.put("authSessionKeyHash","b".repeat(64));
        assertNull(CaptureClockRecords.linkedReceipt(inactive,challengeFixture()).get("measurement"));
        inactive.put("serverAssessedAt","2026-11-04T03:00:00.099Z");dependency(()->CaptureClockRecords.linkedReceipt(inactive,challengeFixture()));
    }
    @Test void nonceHelpersOnlyAcceptCanonicalFixedLengthAsciiAndPolicyHasNoFallback() {
        assertTrue(CaptureClockRecords.sameNonce(NONCE,NONCE));assertFalse(CaptureClockRecords.sameNonce(NONCE,"B"+"A".repeat(42)));
        assertFalse(CaptureClockRecords.sameNonce("é".repeat(43),"?".repeat(43)));
        dependency(()->CaptureClockRecords.nonceDigest(NONCE+"\n"));
        assertEquals(64,CaptureClockRecords.nonceDigest(NONCE).length());
        dependency(()->CaptureClockRecords.calibrationPolicy(null));
        var policy=mutable(challengeFixture().get("policy"));policy.put("profileValidityMs",0);dependency(()->CaptureClockRecords.calibrationPolicy(policy));
    }
}
