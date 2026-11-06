package com.runnershigh.service.observations;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Private immutable protocol records. Their validation is not current authorization. */
public final class CaptureClockRecords {
    private CaptureClockRecords() {}
    private static IllegalStateException failure() {return new IllegalStateException("dependency_failure");}
    private static void require(boolean value) {if(!value)throw failure();}
    private static String text(Map<String,Object> value,String field) {Object raw=value.get(field);require(raw instanceof String);return (String)raw;}
    public static ObservationClockCalibration.Policy calibrationPolicy(Object input) {
        try {
            require(keys(input,"version","maxRoundTripMs","maxCommitDelayMs","maxWallJumpMs","profileValidityMs","maxUncertaintyMs","timestampResolutionMs","maxDriftPpm"));
            var policy=copy(input);
            for(String field:new String[]{"maxRoundTripMs","maxCommitDelayMs","profileValidityMs","maxUncertaintyMs","timestampResolutionMs"})require(count(policy.get(field),1));
            require(count(policy.get("maxWallJumpMs"),0)&&number(policy.get("maxDriftPpm"),0,1_000_000));
            return new ObservationClockCalibration.Policy(text(policy,"version"),countValue(policy.get("maxRoundTripMs")),countValue(policy.get("maxCommitDelayMs")),
                    countValue(policy.get("maxWallJumpMs")),countValue(policy.get("profileValidityMs")),countValue(policy.get("maxUncertaintyMs")),
                    countValue(policy.get("timestampResolutionMs")),((Number)policy.get("maxDriftPpm")).doubleValue());
        }catch(RuntimeException invalid){throw failure();}
    }
    public static Map<String,Object> policySnapshot(ObservationClockCalibration.Policy policy) {
        Objects.requireNonNull(policy);
        return map("version",policy.version(),"maxRoundTripMs",policy.maxRoundTripMs(),"maxCommitDelayMs",policy.maxCommitDelayMs(),"maxWallJumpMs",policy.maxWallJumpMs(),
                "profileValidityMs",policy.profileValidityMs(),"maxUncertaintyMs",policy.maxUncertaintyMs(),"timestampResolutionMs",policy.timestampResolutionMs(),"maxDriftPpm",policy.maxDriftPpm());
    }
    public static String nonceDigest(String nonce) {
        require(canonicalNonce(nonce));
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(nonce.getBytes(StandardCharsets.US_ASCII)));}
        catch(NoSuchAlgorithmException impossible){throw failure();}
    }
    public static boolean sameNonce(String a,String b) {
        return canonicalNonce(a)&&canonicalNonce(b)&&MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII),b.getBytes(StandardCharsets.US_ASCII));
    }
    private static boolean canonicalNonce(String value) {return value!=null&&value.length()==43&&value.matches("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]");}
    public static Map<String,Object> challenge(Object input) {
        try {
            require(keys(input,"accountId","request","challenge","authSessionKeyHash","bindingRevision","policy"));
            var stored=copy(input);var request=ObservationCaptureClockWire.probeRequest(stored.get("request"));var challenge=ObservationCaptureClockWire.challenge(stored.get("challenge"));
            require(id(stored.get("accountId"))&&hash(stored.get("authSessionKeyHash"))&&version(stored.get("bindingRevision")));
            for(String field:new String[]{"requestId","captureStreamId","clientClockGeneration"})require(Objects.equals(request.get(field),challenge.get(field)));
            calibrationPolicy(stored.get("policy"));return stored;
        }catch(RuntimeException invalid){throw failure();}
    }
    public static Map<String,Object> receipt(Object input) {
        try {
            require(keys(input,"accountId","request","outcome","measurement","serverAssessedAt","authSessionKeyHash","bindingRevision","policyVersion","bindingEndAtAssessment"));
            var stored=copy(input);var request=ObservationCaptureClockWire.commitRequest(stored.get("request"));
            require(id(stored.get("accountId"))&&hash(stored.get("authSessionKeyHash"))&&version(stored.get("bindingRevision"))&&version(stored.get("policyVersion"))
                    &&instant(stored.get("serverAssessedAt"))&&instant(stored.get("bindingEndAtAssessment"))&&member(stored.get("outcome"),"recorded","invalid_measurement","stream_inactive"));
            if("recorded".equals(stored.get("outcome"))) {
                var measurement=ObservationCaptureClockWire.measurement(stored.get("measurement"));
                for(String field:new String[]{"captureStreamId","clientClockGeneration","clientReceivedMonoMs"})require(Objects.equals(request.get(field),measurement.get(field)));
                require(Objects.equals(measurement.get("validFrom"),stored.get("serverAssessedAt"))&&Objects.equals(measurement.get("policyVersion"),stored.get("policyVersion"))
                        &&compare(measurement.get("validUntil"),stored.get("bindingEndAtAssessment"))<=0);
            }else require(stored.get("measurement")==null);
            return stored;
        }catch(RuntimeException invalid){throw failure();}
    }
    public static Map<String,Object> linkedReceipt(Object receiptInput,Object challengeInput) {
        try {
            var receipt=receipt(receiptInput);var storedChallenge=challenge(challengeInput);
            var request=object(receipt.get("request"));var probe=object(storedChallenge.get("request"));var challenge=object(storedChallenge.get("challenge"));
            require(Objects.equals(receipt.get("accountId"),storedChallenge.get("accountId"))&&Objects.equals(receipt.get("bindingRevision"),storedChallenge.get("bindingRevision")));
            require(Objects.equals(request.get("challengeId"),challenge.get("challengeId"))&&sameNonce(text(request,"nonce"),text(challenge,"nonce")));
            for(String field:new String[]{"facilityId","studentId","deviceId","captureStreamId","clientClockGeneration"})require(Objects.equals(request.get(field),probe.get(field)));
            var policy=calibrationPolicy(storedChallenge.get("policy"));require(policy.version().equals(receipt.get("policyVersion")));
            require(compare(receipt.get("serverAssessedAt"),challenge.get("serverSentAt"))>=0);
            if(!"stream_inactive".equals(receipt.get("outcome"))) {
                ObservationClockCalibration.Measurement computed=null;
                try {computed=ObservationClockCalibration.calibrate(policy,new ObservationClockCalibration.Exchange(
                        text(challenge,"serverReceivedAt"),text(challenge,"serverSentAt"),text(receipt,"serverAssessedAt"),text(challenge,"expiresAt"),text(receipt,"bindingEndAtAssessment"),
                        text(probe,"clientSentWallAt"),text(request,"clientReceivedWallAt"),((Number)probe.get("clientSentMonoMs")).doubleValue(),((Number)request.get("clientReceivedMonoMs")).doubleValue()));}
                catch(ObservationClockCalibration.InvalidMeasurement expectedRejection){require("invalid_measurement".equals(receipt.get("outcome")));}
                if("recorded".equals(receipt.get("outcome"))) {
                    require(Objects.equals(receipt.get("authSessionKeyHash"),storedChallenge.get("authSessionKeyHash")));
                    require(computed!=null);var measured=object(receipt.get("measurement"));
                    var expected=map("estimatedServerAtClientReceive",computed.estimatedServerAtClientReceive(),"uncertaintyMs",computed.uncertaintyMs(),"validFrom",computed.validFrom(),
                            "validUntil",computed.validUntil(),"clientReceivedMonoMs",computed.clientReceivedMonoMs(),"maxDriftPpm",computed.maxDriftPpm(),"policyVersion",computed.policyVersion());
                    require(pick(measured,expected.keySet().toArray(String[]::new)).equals(expected));
                }else require(computed==null);
            }
            return receipt;
        }catch(RuntimeException invalid){throw failure();}
    }
}
