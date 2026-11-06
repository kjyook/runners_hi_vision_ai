package com.runnershigh.service.observations;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Private first-decision records. No photo, local path, session secret or nonce is stored here. */
public final class ObservationAuditRecords {
    private ObservationAuditRecords() {}
    private static void require(boolean condition) {if(!condition)throw new IllegalStateException("dependency_failure");}
    private static void common(Map<String,Object> value) {
        require(count(value.get("schemaVersion"),1)&&countValue(value.get("schemaVersion"))==1&&id(value.get("accountId"))
                &&version(value.get("assessmentPolicyVersion"))&&instant(value.get("assessedAt")));
    }
    public static Map<String,Object> capture(Object input) {
        try {
            require(keys(input,"schemaVersion","accountId","assessmentPolicyVersion","assessedAt","capture","knownCaptureStreamId","knownClockSyncId","evidence","policy"));
            var value=copy(input);common(value);var capture=ObservationWire.storedCapture(value.get("capture"));var submission=object(capture.get("submission"));
            require(Objects.equals(value.get("assessedAt"),capture.get("receivedAt"))&&nullableId(value.get("knownCaptureStreamId"))&&nullableId(value.get("knownClockSyncId")));
            var policy=object(value.get("policy"));require(keys(policy,"version","maxUncertaintyMs","frameTimingBudgetMs"));
            require(policy.get("version") instanceof String&&number(policy.get("maxUncertaintyMs"),Double.MIN_VALUE,MAX)&&number(policy.get("frameTimingBudgetMs"),0,MAX));
            new ObservationCaptureAssessment.Policy((String)policy.get("version"),((Number)policy.get("maxUncertaintyMs")).doubleValue(),((Number)policy.get("frameTimingBudgetMs")).doubleValue());
            require(Objects.equals(policy.get("version"),value.get("assessmentPolicyVersion")));
            var evidence=object(value.get("evidence"));require(keys(evidence,"associationReason","clockReason","bindingRevision","intervalStart","intervalEnd","minimumClockUncertaintyMs","clockPolicyVersion"));
            require(member(evidence.get("associationReason"),"matched","outside_session","stream_missing","clock_unverified","clock_quarantined","interval_boundary")
                    &&member(evidence.get("clockReason"),"verified","missing_clock","unknown_clock","invalid_clock")&&nullableVersion(evidence.get("bindingRevision"))&&nullableVersion(evidence.get("clockPolicyVersion")));
            boolean stream=value.get("knownCaptureStreamId")!=null,clock=value.get("knownClockSyncId")!=null;
            require(stream==(evidence.get("bindingRevision")!=null)&&clock==(evidence.get("clockPolicyVersion")!=null)
                    &&clock==(evidence.get("minimumClockUncertaintyMs")!=null));
            require(!clock||stream);
            require(!stream||Objects.equals(value.get("knownCaptureStreamId"),submission.get("captureStreamId")));
            require(!clock||Objects.equals(value.get("knownClockSyncId"),submission.get("clockSyncId")));
            require((stream&&clock)==(evidence.get("intervalStart")!=null)&&(evidence.get("intervalStart")!=null)==(evidence.get("intervalEnd")!=null));
            if(stream&&clock)require(instant(evidence.get("intervalStart"))&&instant(evidence.get("intervalEnd")));
            if(clock)require(number(evidence.get("minimumClockUncertaintyMs"),0,Double.MAX_VALUE));
            String time=(String)capture.get("timeTrust"),clockReason=(String)evidence.get("clockReason"),reason=(String)evidence.get("associationReason"),association=(String)capture.get("associationStatus");
            require(switch(clockReason) {
                case "verified" -> time.equals("verified")&&clock;
                case "invalid_clock" -> time.equals("quarantined")&&clock;
                case "missing_clock" -> time.equals("unverified")&&!clock&&submission.get("clockSyncId")==null;
                case "unknown_clock" -> time.equals("unverified")&&!clock&&submission.get("clockSyncId")!=null;
                default -> false;
            });
            require(switch(reason) {
                case "matched" -> association.equals("matched")&&stream&&clock&&time.equals("verified")&&Objects.equals(capture.get("assignmentRevision"),evidence.get("bindingRevision"));
                case "outside_session" -> association.equals("outside_session")&&!stream&&submission.get("sessionId")==null&&capture.get("assignmentRevision")==null;
                case "stream_missing" -> association.equals("unresolved")&&!stream&&submission.get("sessionId")!=null;
                case "clock_unverified" -> association.equals("unresolved")&&stream&&time.equals("unverified");
                case "clock_quarantined" -> association.equals("unresolved")&&stream&&time.equals("quarantined");
                case "interval_boundary" -> association.equals("unresolved")&&stream&&clock&&time.equals("verified");
                default -> false;
            });
            if(time.equals("verified")) {
                double uncertainty=((Number)submission.get("clockUncertaintyMs")).doubleValue();
                require(uncertainty>=((Number)evidence.get("minimumClockUncertaintyMs")).doubleValue()&&uncertainty<=((Number)policy.get("maxUncertaintyMs")).doubleValue());
                if(association.equals("matched")) {
                    var at=BigDecimal.valueOf(Instant.parse((String)submission.get("capturedAt")).toEpochMilli());var radius=BigDecimal.valueOf(uncertainty);
                    require(at.subtract(radius).compareTo(BigDecimal.valueOf(Instant.parse((String)evidence.get("intervalStart")).toEpochMilli()))>=0
                            &&at.add(radius).compareTo(BigDecimal.valueOf(Instant.parse((String)evidence.get("intervalEnd")).toEpochMilli()))<0);
                }
            }
            return value;
        }catch(RuntimeException invalid){throw new IllegalStateException("dependency_failure");}
    }
    public static Map<String,Object> observation(Object input) {
        try {
            require(keys(input,"schemaVersion","accountId","assessmentPolicyVersion","modelRegistryVersion","assessedAt","scope","revision"));
            var value=copy(input);common(value);require(version(value.get("modelRegistryVersion")));ObservationWire.scope(value.get("scope"));
            var revision=ObservationWire.revision(value.get("revision"));require(Objects.equals(value.get("assessedAt"),revision.get("receivedAt")));return value;
        }catch(RuntimeException invalid){throw new IllegalStateException("dependency_failure");}
    }
}
