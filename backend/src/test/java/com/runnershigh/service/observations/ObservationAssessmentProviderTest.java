package com.runnershigh.service.observations;

import com.runnershigh.service.access.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Pure request-local registry/kernel/audit projection only; private Context is a fixture, not login proof. */
class ObservationAssessmentProviderTest {
    static final String NOW="2026-11-04T04:00:00.000Z";
    static Map<String,Object> model() {return map("modelId","model-v1","modelArtifactSha256","a".repeat(64),"preprocessVersion","preprocess-v1","decisionPolicyHash","b".repeat(64));}
    static Map<String,Object> submission() {
        return ObservationWire.observation(map("schemaVersion",1L,"observationId","observation","captureId","capture","analysisRevision",1L,
                "analyzedAt",NOW,"inferenceStatus","success","factors",map("person_visible","yes","phone_interaction","no","head_down","yes",
                        "reading_or_writing","yes","desk_resting","no"),"failureReason",null,"model",model(),"focus",null));
    }
    static ObservationIntakePolicy policy(String version,String registry,String compatibility) {
        return new ObservationIntakePolicy(version,20000,0,100,encode(map("schemaVersion",1L,"registryVersion",registry,
                "entries",List.of(map("model",model(),"compatibility",compatibility)))));
    }
    static SessionBoundTransactions.Context context() throws Exception {
        var allowed=(AccessDecision.Allowed)AccessDecision.students("account","directory-v1","facility",List.of("student"));
        var outer=new SessionBoundTransactions(null,null,null,null,new JdbcTemplate(),Clock.fixed(Instant.parse(NOW),ZoneOffset.UTC));
        var validation=Class.forName("com.runnershigh.service.access.SessionBoundTransactions$Validation").getDeclaredConstructors()[0];validation.setAccessible(true);
        var value=validation.newInstance(Instant.parse(NOW).plusSeconds(60),allowed);
        var constructor=SessionBoundTransactions.Context.class.getDeclaredConstructors()[0];constructor.setAccessible(true);
        return (SessionBoundTransactions.Context)constructor.newInstance(outer,new DirectoryTransactions.Context(1,Instant.parse(NOW),allowed),
                "c".repeat(64),"observation.write",value);
    }
    static ObservationAssessmentProvider provider(ObservationIntakePolicy policy) throws Exception {
        // No DataSource: any accidental repository query fails instead of silently returning empty evidence.
        var jdbc=new JdbcTemplate();var streams=new MysqlCaptureStreamRepository(jdbc);
        return new ObservationAssessmentProvider(context(),streams,new MysqlCaptureClockRepository(jdbc,streams),policy);
    }
    static ObservationIntakeKernelTest.Memory memory() {
        var memory=new ObservationIntakeKernelTest.Memory();memory.account="account";memory.now=NOW;return memory;
    }
    static Map<String,Object> envelope(Map<String,Object> input) {
        return map("scope",map("facilityId","facility","studentId","student","deviceId","device"),"submission",input);
    }
    @Test void actualRegistryDecisionProjectsOriginalImmutableAuditWithoutImageOrNonce() throws Exception {
        var provider=provider(policy("assessment-v1","registry-v1","compatible"));
        var result=new ObservationIntakeKernel(provider).ingestObservation(envelope(submission()),memory());
        assertEquals("accepted",result.get("status"));var audit=provider.observationAudit(result.get("record"));
        assertEquals("registry-v1",audit.get("modelRegistryVersion"));assertEquals("assessment-v1",audit.get("assessmentPolicyVersion"));
        assertEquals("compatible",object(audit.get("revision")).get("compatibility"));assertEquals(NOW,audit.get("assessedAt"));
        assertEquals(Set.of("schemaVersion","accountId","assessmentPolicyVersion","modelRegistryVersion","assessedAt","scope","revision"),audit.keySet());
        assertThrows(UnsupportedOperationException.class,()->object(object(audit.get("revision")).get("submission")).put("focus",map()));
        assertThrows(IllegalStateException.class,()->provider.assessCompatibility(submission()));
    }
    @Test void changedRegistryOnDuplicateNeverReassessesOrCreatesReplacementAudit() throws Exception {
        var state=memory();var first=provider(policy("assessment-v1","registry-v1","compatible"));
        var accepted=new ObservationIntakeKernel(first).ingestObservation(envelope(submission()),state);
        var original=first.observationAudit(accepted.get("record"));
        var changed=provider(policy("assessment-v2","registry-v2","incompatible"));
        var replay=new ObservationIntakeKernel(changed).ingestObservation(envelope(submission()),state);
        assertEquals("duplicate",replay.get("status"));assertEquals(accepted.get("record"),replay.get("record"));
        assertEquals("compatible",object(original.get("revision")).get("compatibility"));
        assertThrows(IllegalStateException.class,()->changed.observationAudit(replay.get("record")));
        // Its first registry decision is still available, proving the duplicate path never called it.
        assertEquals("incompatible",changed.assessCompatibility(submission()));
    }
    @Test void aliasRetryKeepsCanonicalRevisionAndNeverMintsAnotherDecision() throws Exception {
        var state=memory();var first=provider(policy("assessment-v1","registry-v1","compatible"));
        var accepted=new ObservationIntakeKernel(first).ingestObservation(envelope(submission()),state);
        var changed=new LinkedHashMap<>(submission());changed.put("observationId","alias");
        var replayProvider=provider(policy("assessment-v2","registry-v2","incompatible"));
        var replay=new ObservationIntakeKernel(replayProvider).ingestObservation(envelope(changed),state);
        assertEquals("duplicate",replay.get("status"));assertEquals(accepted.get("record"),replay.get("record"));
        assertEquals("observation",state.aliases.get("alias"));assertEquals(1,state.observations.size());
        assertThrows(IllegalStateException.class,()->replayProvider.observationAudit(replay.get("record")));
    }
    @Test void genericEventCannotInventOwnedStudyState() throws Exception {
        var provider=provider(policy("assessment-v1","registry-v1","compatible"));
        var failure=assertThrows(IllegalStateException.class,()->provider.assessSessionEvent(map(),map()));
        assertEquals("unsupported_session_event_producer",failure.getMessage());
    }
    @Test void absentOrMalformedRegistryAndNonfiniteAssessmentPolicyNeverFallBack() {
        for(String registry:new String[]{"","{}","{\"schemaVersion\":1,\"schemaVersion\":1,\"registryVersion\":\"r-v1\",\"entries\":[]}"})
            assertThrows(IllegalArgumentException.class,()->new ObservationIntakePolicy("assessment-v1",20000,0,100,registry));
        assertThrows(IllegalArgumentException.class,()->new ObservationIntakePolicy("assessment-v1",Double.NaN,0,100,"{}"));
        assertThrows(IllegalArgumentException.class,()->new ObservationIntakePolicy("assessment-v1",20000,-1,100,"{}"));
    }
}
