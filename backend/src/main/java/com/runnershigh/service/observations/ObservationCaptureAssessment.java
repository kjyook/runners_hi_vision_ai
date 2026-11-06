package com.runnershigh.service.observations;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Historical evidence only; current request authorization belongs to the enclosing service transaction. */
public final class ObservationCaptureAssessment {
    private ObservationCaptureAssessment() {}

    /** Explicit assessment limits, independent of the immutable clock calibration policy. */
    public record Policy(String version,double maxUncertaintyMs,double frameTimingBudgetMs) {
        public Policy {
            if(!ObservationValues.version(version)||!number(maxUncertaintyMs,0,MAX)||maxUncertaintyMs<=0
                    ||!number(frameTimingBudgetMs,0,MAX))throw new IllegalArgumentException("invalid_capture_assessment_policy");
        }
    }
    public record Decision(Map<String,Object> assessment,Map<String,Object> evidence,String captureStreamId,String clockSyncId) {
        public Decision {
            require(keys(assessment,"scope","captureId","capturedAt","sessionId","associationStatus","assignmentRevision","timeTrust")
                    &&keys(evidence,"associationReason","clockReason","bindingRevision","intervalStart","intervalEnd","minimumClockUncertaintyMs","clockPolicyVersion")
                    &&nullableId(captureStreamId)&&nullableId(clockSyncId));
            assessment=copy(assessment);evidence=copy(evidence);
        }
    }
    public static final class IdentityConflict extends RuntimeException {
        private IdentityConflict() {super("identity_conflict");}
    }
    private static IllegalStateException dependency() {return new IllegalStateException("dependency_failure");}
    private static void require(boolean condition) {if(!condition)throw dependency();}
    private static void identity(boolean condition) {if(!condition)throw new IdentityConflict();}
    private static String text(Map<String,Object> value,String field) {return (String)value.get(field);}
    private static long epoch(Object at) {return Instant.parse((String)at).toEpochMilli();}
    private static BigDecimal decimal(Object value) {return BigDecimal.valueOf(((Number)value).doubleValue());}
    private static BigDecimal at(Object value) {return BigDecimal.valueOf(epoch(value));}
    private static String maximum(String... values) {
        String result=values[0];for(String value:values)if(result.compareTo(value)<0)result=value;return result;
    }
    private static String minimum(String... values) {
        String result=values[0];for(String value:values)if(result.compareTo(value)>0)result=value;return result;
    }
    private static void scopeIdentity(Map<String,Object> evidence,Map<String,Object> capture) {
        for(String field:new String[]{"facilityId","studentId","deviceId","captureStreamId"})identity(Objects.equals(evidence.get(field),capture.get(field)));
    }

    public static Decision assess(Object input,String accountId,String receivedAt,Object streamInput,String effectiveEnd,
            Object clockReceiptInput,Policy policy) {
        // Preserve public input errors. Trusted evidence errors below are sanitized infrastructure failures.
        var capture=ObservationWire.capture(input);
        try {
            require(id(accountId)&&instant(receivedAt)&&policy!=null);
            Map<String,Object> stream=streamInput==null?null:CaptureStreamRecords.stored(streamInput);
            Map<String,Object> clock=clockReceiptInput==null?null:CaptureClockRecords.receipt(clockReceiptInput);
            Map<String,Object> binding=stream==null?null:object(stream.get("binding"));
            Map<String,Object> profile=clock==null?null:object(clock.get("measurement"));
            if(stream!=null) {
                identity(Objects.equals(accountId,stream.get("accountId")));scopeIdentity(binding,capture);
                identity(Objects.equals(binding.get("sessionId"),capture.get("sessionId")));
            }
            if(clock!=null) {
                require("recorded".equals(clock.get("outcome")));
                identity(Objects.equals(accountId,clock.get("accountId")));
                scopeIdentity(object(clock.get("request")),capture);
                identity(Objects.equals(profile.get("captureStreamId"),capture.get("captureStreamId"))
                        &&Objects.equals(profile.get("clockSyncId"),capture.get("clockSyncId")));
                if(stream!=null)identity(Objects.equals(clock.get("bindingRevision"),binding.get("bindingRevision")));
                require(stream!=null);
            }
            // All valid foreign identities are classified before trusted server chronology failures.
            // The directory lock serializes issuance and intake, whose first receipt time is fixed.
            if(stream!=null)require(compare(binding.get("issuedAt"),receivedAt)<=0);
            if(clock!=null)require(compare(clock.get("serverAssessedAt"),receivedAt)<=0);
            require(stream==null?effectiveEnd==null:instant(effectiveEnd)&&compare(effectiveEnd,binding.get("validUntil"))<=0);

            String timeTrust="unverified",clockReason=capture.get("clockSyncId")==null?"missing_clock":"unknown_clock";
            BigDecimal lower=null,upper=null,required=null;
            if(clock!=null) {
                long delta=Math.abs(epoch(capture.get("capturedAt"))-epoch(profile.get("estimatedServerAtClientReceive")));
                required=decimal(profile.get("uncertaintyMs"))
                        .add(BigDecimal.valueOf(delta).multiply(decimal(profile.get("maxDriftPpm"))).movePointLeft(6))
                        .add(BigDecimal.valueOf(policy.frameTimingBudgetMs())).add(new BigDecimal("0.5")).setScale(0,RoundingMode.CEILING);
                var uncertainty=decimal(capture.get("clockUncertaintyMs"));var center=at(capture.get("capturedAt"));
                lower=center.subtract(uncertainty);upper=center.add(uncertainty);
                boolean valid=compare(capture.get("capturedAt"),profile.get("validFrom"))>=0
                        &&compare(capture.get("capturedAt"),profile.get("validUntil"))<0
                        &&uncertainty.compareTo(required)>=0&&uncertainty.compareTo(BigDecimal.valueOf(policy.maxUncertaintyMs()))<=0
                        &&lower.compareTo(at(receivedAt))<=0;
                timeTrust=valid?"verified":"quarantined";clockReason=valid?"verified":"invalid_clock";
            }
            String start=null,end=null;
            if(stream!=null&&clock!=null) {
                start=maximum(text(binding,"issuedAt"),text(stream,"membershipValidFrom"),text(stream,"registrationRegisteredAt"),
                        text(stream,"connectionConnectedAt"),text(profile,"validFrom"));
                end=minimum(effectiveEnd,text(profile,"validUntil"),receivedAt);
            }
            String association="unresolved",reason,revision=null;
            if(stream==null) {
                association=capture.get("sessionId")==null?"outside_session":"unresolved";
                reason=capture.get("sessionId")==null?"outside_session":"stream_missing";
            }else if(!"verified".equals(timeTrust))reason="quarantined".equals(timeTrust)?"clock_quarantined":"clock_unverified";
            else if(lower.compareTo(at(start))>=0&&upper.compareTo(at(end))<0) {
                association="matched";reason="matched";revision=text(binding,"bindingRevision");
            }else reason="interval_boundary";
            return new Decision(map("scope",pick(capture,"facilityId","studentId","deviceId"),"captureId",capture.get("captureId"),
                    "capturedAt",capture.get("capturedAt"),"sessionId",capture.get("sessionId"),"associationStatus",association,
                    "assignmentRevision",revision,"timeTrust",timeTrust),
                    map("associationReason",reason,"clockReason",clockReason,"bindingRevision",binding==null?null:binding.get("bindingRevision"),
                            "intervalStart",start,"intervalEnd",end,"minimumClockUncertaintyMs",required==null?null:required.doubleValue(),
                            "clockPolicyVersion",clock==null?null:clock.get("policyVersion")),
                    binding==null?null:text(binding,"captureStreamId"),profile==null?null:text(profile,"clockSyncId"));
        }catch(IdentityConflict conflict){throw conflict;}
        catch(RuntimeException damaged){throw dependency();}
    }
}
