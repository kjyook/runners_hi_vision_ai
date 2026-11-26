package com.runnershigh.service.observations;

import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Metadata-only intake and its first decision commit together in the caller's authority transaction. */
@Service
@LegacyStorageFixtureOnly
public final class ObservationIntakeService {
    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final MysqlObservationRepository repository;
    private final MysqlCaptureStreamRepository streams;
    private final MysqlCaptureClockRepository clocks;
    private final MysqlObservationAuditRepository audits;
    private final ObservationIntakePolicy policy;
    private StudyInputModeGuard intervalModes;
    private StudyRetentionPolicy retention = StudyRetentionPolicy.disabled();

    @org.springframework.beans.factory.annotation.Autowired
    void retention(StudyRetentionPolicy policy) {
        retention = policy;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void intervalModes(org.springframework.beans.factory.ObjectProvider<StudyInputModeGuard> provider){
        intervalModes=provider.getIfAvailable();
    }
    public ObservationIntakeService(SessionBoundTransactions transactions,DeviceService devices,
            MysqlObservationRepository repository,MysqlCaptureStreamRepository streams,MysqlCaptureClockRepository clocks,
            MysqlObservationAuditRepository audits,ObservationIntakePolicy policy) {
        this.transactions=Objects.requireNonNull(transactions);this.devices=Objects.requireNonNull(devices);
        this.repository=Objects.requireNonNull(repository);this.streams=Objects.requireNonNull(streams);
        this.clocks=Objects.requireNonNull(clocks);this.audits=Objects.requireNonNull(audits);this.policy=Objects.requireNonNull(policy);
    }
    public Map<String,Object> capture(AccountPrincipal actor,HttpSession session,String proof,Object input) {
        final Map<String,Object> submission;
        try {submission=ObservationWire.capture(input);}catch(ObservationFailure invalid){return rejected(invalid);}
        return ingest(actor,session,proof,submission,submission,true);
    }
    public Map<String,Object> observation(AccountPrincipal actor,HttpSession session,String proof,Object input) {
        final Map<String,Object> envelope;
        try {envelope=ObservationWire.envelope(input);}catch(ObservationFailure invalid){return rejected(invalid);}
        return ingest(actor,session,proof,envelope,object(envelope.get("scope")),false);
    }
    private Map<String,Object> ingest(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object> input,
            Map<String,Object> scope,boolean capture) {
        return transactions.execute(actor,session,"observation.write",(String)scope.get("facilityId"),(String)scope.get("studentId"),context->{
            devices.authorizeObservation(context,(String)scope.get("facilityId"),(String)scope.get("studentId"),(String)scope.get("deviceId"),proof);
            if (capture && retention.eventExpired(Instant.parse((String)input.get("capturedAt")), context.now())) {
                return expiredObservation();
            }
            if(capture&&intervalModes!=null)return intervalModes.withRawCaptureAdmission(context,input,()->ingestAuthorized(context,input,true));
            if(!capture&&intervalModes!=null&&!intervalModes.rawAnalysisAllowed(context,scope,(String)object(input.get("submission")).get("captureId")))
                return map("status","conflict","reason","identity_conflict");
            return ingestAuthorized(context,input,capture);
        });
    }
    private Map<String,Object> ingestAuthorized(SessionBoundTransactions.Context context,Map<String,Object> input,boolean capture){
        var provider=new ObservationAssessmentProvider(context,streams,clocks,policy);
        var kernel=new ObservationIntakeKernel(provider);
        return repository.observations(context,tx->{
            if (retention.enabled() && rawExpired(context, tx, input, capture)) return expiredObservation();
            final Map<String,Object> result;
            try {result=capture?kernel.ingestCapture(input,tx):kernel.ingestObservation(input,tx);}
            catch(ObservationCaptureAssessment.IdentityConflict conflict){return map("status","conflict","reason","identity_conflict");}
            String status=(String)result.get("status");
            if(!"accepted".equals(status)&&!"duplicate".equals(status))return result;
            var record=object(result.get("record"));
            String id=capture?(String)object(record.get("submission")).get("captureId"):
                    (String)object(object(record.get("revision")).get("submission")).get("observationId");
            if("accepted".equals(status)) {
                var audit=capture?provider.captureAudit(record):provider.observationAudit(record);
                audits.access(context,access->{
                    if(capture)access.insertCapture(audit,policy.maxAuditRecords());else access.insertObservation(audit,policy.maxAuditRecords());
                    return Boolean.TRUE;
                });
                context.beforeCommit(()->audits.access(context,access->{
                    var stored=capture?access.capture(id):access.observation(id);
                    if(!audit.equals(stored))throw new IllegalStateException("dependency_failure");
                    return Boolean.TRUE;
                }));
            } else {
                // Legacy null is explicit; a new receipt with missing audit must throw in the adapter.
                audits.access(context,access->{if(capture)access.capture(id);else access.observation(id);return Boolean.TRUE;});
            }
            return result;
        });
    }
    private boolean rawExpired(SessionBoundTransactions.Context context, ObservationTransaction tx,
            Map<String, Object> input, boolean capture) {
        var now = context.now();
        if (capture) return retention.eventExpired(Instant.parse((String)input.get("capturedAt")), now);
        var submission = object(input.get("submission"));
        if (retention.eventExpired(Instant.parse((String)submission.get("analyzedAt")), now)) return true;
        var stored = tx.getCapture((String)submission.get("captureId"));
        if (stored == null) return false;
        var target = object(stored.get("submission"));
        var source = object(input.get("scope"));
        if (!Objects.equals(target.get("facilityId"), source.get("facilityId"))
                || !Objects.equals(target.get("studentId"), source.get("studentId"))
                || !Objects.equals(target.get("deviceId"), source.get("deviceId"))) return false;
        return retention.eventExpired(Instant.parse((String)target.get("capturedAt")), now);
    }

    private static Map<String, Object> expiredObservation() {
        return map("status", "rejected", "reason", "stale_context");
    }

    private static Map<String,Object> rejected(ObservationFailure invalid) {
        return map("status","rejected","reason","invalid_payload","issues",invalid.issues());
    }
}
