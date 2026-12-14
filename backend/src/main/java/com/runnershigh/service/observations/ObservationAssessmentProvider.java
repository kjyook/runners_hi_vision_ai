package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.shared.ServiceTime;
import java.util.Map;
import java.util.Objects;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Request-local decisions. Instantiated within real authority; never registered as a permissive bean. */
final class ObservationAssessmentProvider implements ObservationAssessments {
    private final SessionBoundTransactions.Context context;
    private final MysqlCaptureStreamRepository streams;
    private final MysqlCaptureClockRepository clocks;
    private final ObservationIntakePolicy policy;
    private final ObservationModelRegistry registry;
    private ObservationCaptureAssessment.Decision captureDecision;
    private Map<String,Object> captureSubmission,observationSubmission;
    private ObservationModelRegistry.Decision modelDecision;
    ObservationAssessmentProvider(SessionBoundTransactions.Context context,MysqlCaptureStreamRepository streams,
            MysqlCaptureClockRepository clocks,ObservationIntakePolicy policy) {
        this.context=Objects.requireNonNull(context);this.streams=Objects.requireNonNull(streams);
        this.clocks=Objects.requireNonNull(clocks);this.policy=Objects.requireNonNull(policy);this.registry=policy.registry();
        require("observation.write".equals(context.action()));
    }
    @Override public Object assessCapture(Map<String,Object> input,Map<String,Object> assessmentContext) {
        require(captureDecision==null&&captureSubmission==null&&modelDecision==null);
        var submission=ObservationWire.capture(input);String account=context.authorization().accountId();
        require(keys(assessmentContext,"accountId","receivedAt")&&Objects.equals(assessmentContext.get("accountId"),account)
                &&instant(assessmentContext.get("receivedAt")));
        String received=(String)assessmentContext.get("receivedAt");
        require(compare(ServiceTime.format(context.startedAt()),received)<=0&&compare(received,ServiceTime.format(context.now()))<=0);
        captureDecision=streams.access(context,streamAccess->{
            var stream=streamAccess.byId((String)submission.get("captureStreamId"));
            String end=stream==null?null:streamAccess.effectiveEnd(stream);
            return clocks.access(context,clockAccess->{
                var receipt=submission.get("clockSyncId")==null?null:clockAccess.bySyncId((String)submission.get("clockSyncId"));
                return ObservationCaptureAssessment.assess(submission,account,received,stream,end,receipt,policy.capturePolicy());
            });
        });
        captureSubmission=submission;
        return captureDecision.assessment();
    }
    @Override public Object assessCompatibility(Map<String,Object> input) {
        require(captureDecision==null&&captureSubmission==null&&modelDecision==null&&observationSubmission==null);
        observationSubmission=ObservationWire.observation(input);modelDecision=registry.assess(observationSubmission);
        return modelDecision.compatibility();
    }
    @Override public Object assessSessionEvent(Map<String,Object> input,Map<String,Object> assessmentContext) {
        // A generic producer must prove ownership before any new event path can be exposed.
        throw new IllegalStateException("unsupported_session_event_producer");
    }
    Map<String,Object> captureAudit(Object input) {
        var record=ObservationWire.storedCapture(input);
        require(captureDecision!=null&&Objects.equals(record.get("submission"),captureSubmission));
        var evidence=captureDecision.evidence();
        var expected=map("scope",pick(captureSubmission,"facilityId","studentId","deviceId"),
                "captureId",captureSubmission.get("captureId"),"capturedAt",captureSubmission.get("capturedAt"),
                "sessionId",captureSubmission.get("sessionId"),"associationStatus",record.get("associationStatus"),
                "assignmentRevision",record.get("assignmentRevision"),"timeTrust",record.get("timeTrust"));
        require(expected.equals(captureDecision.assessment()));
        return ObservationAuditRecords.capture(map("schemaVersion",1L,"accountId",context.authorization().accountId(),
                "assessmentPolicyVersion",policy.version(),"assessedAt",record.get("receivedAt"),"capture",record,
                "knownCaptureStreamId",captureDecision.captureStreamId(),"knownClockSyncId",captureDecision.clockSyncId(),
                "evidence",evidence,"policy",map("version",policy.version(),"maxUncertaintyMs",policy.maxUncertaintyMs(),
                        "frameTimingBudgetMs",policy.frameTimingBudgetMs())));
    }
    Map<String,Object> observationAudit(Object input) {
        var record=ObservationWire.scopedObservation(input);var revision=object(record.get("revision"));
        require(modelDecision!=null&&Objects.equals(revision.get("submission"),observationSubmission)
                &&Objects.equals(revision.get("compatibility"),modelDecision.compatibility()));
        return ObservationAuditRecords.observation(map("schemaVersion",1L,"accountId",context.authorization().accountId(),
                "assessmentPolicyVersion",policy.version(),"modelRegistryVersion",modelDecision.registryVersion(),
                "assessedAt",revision.get("receivedAt"),"scope",record.get("scope"),"revision",revision));
    }
    private static void require(boolean value) {if(!value)throw new IllegalStateException("dependency_failure");}
}
