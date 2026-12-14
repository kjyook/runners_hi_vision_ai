package com.runnershigh.service.observations;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationClockCalibration.*;

class ObservationClockCalibrationTest {
    static final String BASE="2026-11-04T03:00:00.";
    static final Policy POLICY=new Policy("causal-v1",10_000,10_000,2,60_000,5_000,1,100);
    static Exchange exchange() {return new Exchange(BASE+"100Z",BASE+"100Z",BASE+"300Z",BASE+"900Z",
            "2026-11-04T03:01:00.000Z","2020-01-01T00:00:00.000Z","2020-01-01T00:00:00.250Z",10,260);}
    static Exchange changed(String received,String sent,String committed,String expires,String binding,
            String c0,String c3,double m0,double m3) {return new Exchange(received,sent,committed,expires,binding,c0,c3,m0,m3);}
    static void invalid(String reason,Policy policy,Exchange e) {
        var failure=assertThrows(InvalidMeasurement.class,()->calibrate(policy,e));assertEquals(reason,failure.reason());
        assertEquals(reason,failure.getMessage());
    }
    @Test void serverCausalIntervalCoversReceiptDespiteWrongClientWallEpoch() {
        var result=calibrate(POLICY,exchange());
        assertEquals(BASE+"200Z",result.estimatedServerAtClientReceive());
        assertEquals(102,result.uncertaintyMs());
        assertEquals(BASE+"300Z",result.validFrom());
        assertEquals("2026-11-04T03:01:00.000Z",result.validUntil());
        assertEquals(260,result.clientReceivedMonoMs());assertEquals(100,result.maxDriftPpm());assertEquals("causal-v1",result.policyVersion());
    }
    @Test void reportingTinyClientRttCannotShrinkServerUncertainty() {
        var e=exchange();var shorter=changed(e.serverReceivedAt(),e.serverSentAt(),e.serverAssessedAt(),e.challengeExpiresAt(),e.bindingValidUntil(),
                "2020-01-01T00:00:00.000Z","2020-01-01T00:00:00.001Z",10,11);
        var a=calibrate(POLICY,e);var b=calibrate(POLICY,shorter);
        assertEquals(a.estimatedServerAtClientReceive(),b.estimatedServerAtClientReceive());assertEquals(a.uncertaintyMs(),b.uncertaintyMs());
    }
    @Test void equalityAtAnyExpiryIsNotAcceptedAndOldProfileAgeDoesNotRestart() {
        var e=exchange();
        invalid("expired",POLICY,changed(e.serverReceivedAt(),e.serverSentAt(),e.serverAssessedAt(),e.serverAssessedAt(),e.bindingValidUntil(),e.clientSentWallAt(),e.clientReceivedWallAt(),10,260));
        invalid("expired",POLICY,changed(e.serverReceivedAt(),e.serverSentAt(),e.serverAssessedAt(),e.challengeExpiresAt(),e.serverAssessedAt(),e.clientSentWallAt(),e.clientReceivedWallAt(),10,260));
        invalid("expired",new Policy("short",10_000,10_000,2,200,5_000,1,100),e);
    }
    @Test void serverReversalWallJumpAndMonotonicResetCannotCreateCalibration() {
        var e=exchange();
        invalid("clock_discontinuity",POLICY,changed(BASE+"101Z",e.serverSentAt(),e.serverAssessedAt(),e.challengeExpiresAt(),e.bindingValidUntil(),e.clientSentWallAt(),e.clientReceivedWallAt(),10,260));
        invalid("clock_discontinuity",POLICY,changed(e.serverReceivedAt(),e.serverSentAt(),BASE+"099Z",e.challengeExpiresAt(),e.bindingValidUntil(),e.clientSentWallAt(),e.clientReceivedWallAt(),10,260));
        invalid("clock_discontinuity",POLICY,changed(e.serverReceivedAt(),e.serverSentAt(),e.serverAssessedAt(),e.challengeExpiresAt(),e.bindingValidUntil(),e.clientSentWallAt(),"2020-01-01T00:00:01.000Z",10,260));
        for(double end:new double[]{9,Double.NaN,Double.POSITIVE_INFINITY})
            invalid("clock_discontinuity",POLICY,changed(e.serverReceivedAt(),e.serverSentAt(),e.serverAssessedAt(),e.challengeExpiresAt(),e.bindingValidUntil(),e.clientSentWallAt(),e.clientReceivedWallAt(),10,end));
    }
    @Test void delayOrUncertaintyBeyondExplicitPolicyIsRejected() {
        var e=exchange();
        invalid("invalid_round_trip",new Policy("rtt",249,10_000,2,60_000,5_000,1,100),e);
        invalid("invalid_round_trip",new Policy("commit",10_000,199,2,60_000,5_000,1,100),e);
        invalid("excess_uncertainty",new Policy("uncertain",10_000,10_000,2,60_000,101,1,100),e);
        assertThrows(IllegalArgumentException.class,()->new Policy("bad",10_000,10_000,2,60_000,5_000,0,100));
        assertThrows(IllegalArgumentException.class,()->new Policy("bad",10_000,10_000,2,60_000,5_000,1,1_000_000));
    }
}
