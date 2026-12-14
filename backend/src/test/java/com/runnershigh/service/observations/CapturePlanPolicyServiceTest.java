package com.runnershigh.service.observations;

import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Pure orchestration with explicit authority fixtures. Not Spring auth, SQL, HTTP or lifecycle proof. */
class CapturePlanPolicyServiceTest {
    static class Harness implements CapturePlanPolicyService.Boundary {
        final AtomicReference<StudentCaptureSettingsRegistry>settings=new AtomicReference<>(new StudentCaptureSettingsRegistry(StudentCaptureSettingsRegistryTest.document(StudentCaptureSettingsRegistryTest.facility("facility"))));
        final Map<String,Object>stream=CaptureStreamServiceTest.original();Map<String,Object>facts=CaptureStreamServiceTest.facts();String now="2026-11-04T03:06:00.000Z";boolean device=true;int ids;
        Map<String,Map<String,Object>>policies=new LinkedHashMap<>(),requests=new LinkedHashMap<>();Runnable afterPolicy=()->{},afterRequest=()->{};
        final CapturePlanPolicyService service=new CapturePlanPolicyService(this,settings::get,()->"policy-"+(++ids));
        Map<String,Object>query(){return map("schemaVersion",1L,"requestId","query","facilityId","facility","studentId","student","deviceId","device","captureStreamId","stream");}
        public <T>T execute(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object>q,Function<CapturePlanPolicyService.Access,T>op){
            if(!device)throw new AccessDeniedException("private-device-detail");var p=new LinkedHashMap<>(policies);var r=new LinkedHashMap<>(requests);var validators=new ArrayList<Runnable>();
            try{T result=op.apply(new CapturePlanPolicyService.Access(){
                public String accountId(){return "account";}public String sessionHash(){return CaptureStreamServiceTest.HASH;}public String now(){return now;}
                public CapturePlanPolicyService.Source source(String id){return id.equals("stream")?new CapturePlanPolicyService.Source(stream,facts,(String)object(stream.get("binding")).get("validUntil")):null;}
                public Map<String,Object>policy(String id){return policies.get(id);}public Map<String,Object>request(String id){return requests.get(id);}
                public void putPolicy(Map<String,Object>record){policies.put((String)object(record.get("policy")).get("captureStreamId"),record);afterPolicy.run();}
                public void putRequest(Map<String,Object>record){requests.put((String)object(record.get("request")).get("requestId"),record);afterRequest.run();}
                public void device(){if(!device)throw new AccessDeniedException("private-device-detail");}public void beforeCommit(Runnable validator){validators.add(validator);}
            });for(var validator:List.copyOf(validators))validator.run();return result;}
            catch(RuntimeException|Error failure){policies=p;requests=r;throw failure;}
        }
        Map<String,Object> prepare(){return service.prepare(null,null,"test-proof",query());}
        void rotateSettings(){var facility=new LinkedHashMap<>(StudentCaptureSettingsRegistryTest.facility("facility"));var capture=new LinkedHashMap<>(object(facility.get("capture")));capture.put("cadenceMs",60000L);facility.put("capture",capture);settings.set(new StudentCaptureSettingsRegistry(encode(map("schemaVersion",1L,"version","changed-v2","facilities",List.of(facility)))));}
    }
    @Test void frozenPolicyAndRequestRetainOriginalTimesAcrossLostAckAndSettingsChange(){var h=new Harness();var first=h.prepare();assertEquals("ready",first.get("status"));var policy=first.get("policy");var privateRequest=h.requests.get("query");h.rotateSettings();h.now="2026-11-04T03:07:00.000Z";var retry=h.prepare();assertEquals(policy,retry.get("policy"));assertEquals(privateRequest,h.requests.get("query"));assertEquals(1,h.ids);assertEquals(1,h.policies.size());}
    @Test void newRequestAliasCannotReplaceOneStreamsOriginalPolicy(){var h=new Harness();var first=h.prepare();h.rotateSettings();var query=new LinkedHashMap<>(h.query());query.put("requestId","alias");var alias=h.service.prepare(null,null,"test-proof",query);assertEquals(first.get("policy"),alias.get("policy"));assertEquals(2,h.requests.size());assertEquals(1,h.policies.size());assertEquals(1,h.ids);}
    @Test void acceptedRetryMayBecomeUnusableWithoutChangingPolicyOrExpiry(){var h=new Harness();var p=h.prepare().get("policy");h.now="2026-11-04T03:21:00.000Z";var retry=h.prepare();assertEquals("ready",retry.get("status"));assertEquals(false,retry.get("usable"));assertEquals(p,retry.get("policy"));var alias=new LinkedHashMap<>(h.query());alias.put("requestId","alias");assertEquals("rejected",h.service.prepare(null,null,"test-proof",alias).get("status"));assertEquals(1,h.requests.size());}
    @Test void firstUnconfiguredFacilityNeverCreatesPolicyOrAlias(){var h=new Harness();h.settings.set(new StudentCaptureSettingsRegistry(StudentCaptureSettingsRegistryTest.document()));assertEquals("unavailable",h.prepare().get("status"));assertTrue(h.requests.isEmpty());assertTrue(h.policies.isEmpty());}
    @Test void registryChangeDuringFirstIssueRollsBackBothRecords(){var h=new Harness();h.afterRequest=h::rotateSettings;assertEquals("retryable_error",h.prepare().get("status"));assertTrue(h.policies.isEmpty());assertTrue(h.requests.isEmpty());}
    @Test void deviceRevokedBeforeCommitRollsBackWithoutMaskingAuthorizationFailure(){var h=new Harness();h.afterRequest=()->h.device=false;assertThrows(AccessDeniedException.class,h::prepare);assertTrue(h.policies.isEmpty());assertTrue(h.requests.isEmpty());}
    @Test void exclusiveStreamDeadlineDuringWriteCannotCommitOrExtendReceipt(){var h=new Harness();h.afterRequest=()->h.now="2026-11-04T03:20:00.000Z";assertEquals("retryable_error",h.prepare().get("status"));assertTrue(h.policies.isEmpty());assertTrue(h.requests.isEmpty());}
    @Test void exactIdCannotBeReusedForDifferentStreamOrScope(){var h=new Harness();h.prepare();var q=new LinkedHashMap<>(h.query());q.put("captureStreamId","different");assertEquals("conflict",h.service.prepare(null,null,"test-proof",q).get("status"));assertEquals(1,h.requests.size());}
    @Test void pausedSessionOrAnotherWriterCannotIssue(){for(String reason:List.of("paused","writer")){var h=new Harness();var state=object(h.facts.get("studyState"));var session=CaptureStreamServiceTest.change(object(state.get("session")),"writerInstanceId","another-tab");h.facts=reason.equals("paused")?CaptureStreamServiceTest.paused():CaptureStreamServiceTest.change(h.facts,"studyState",CaptureStreamServiceTest.change(state,"session",session));assertEquals("rejected",h.prepare().get("status"));assertTrue(h.policies.isEmpty());}}
    @Test void privateHashesAndFolderDataAreNeverPublicPolicyFields(){var h=new Harness();var result=h.prepare();assertFalse(encode(result).contains("authSessionKeyHash"));assertFalse(encode(result).contains("streamRecordHash"));assertFalse(encode(result).contains("folderId"));var q=new LinkedHashMap<>(h.query());q.put("folderId","local-folder");assertThrows(ObservationFailure.class,()->h.service.prepare(null,null,"test-proof",q));}
    @Test void sourceAndPolicyContentCorruptionCannotProduceNewAlias(){var h=new Harness();h.prepare();var bad=new LinkedHashMap<>(h.policies.get("stream"));bad.put("streamRecordHash","b".repeat(64));h.policies.put("stream",copy(bad));var q=new LinkedHashMap<>(h.query());q.put("requestId","alias");assertEquals("retryable_error",h.service.prepare(null,null,"test-proof",q).get("status"));assertFalse(h.requests.containsKey("alias"));}
    @Test void backwardsClockCannotObserveOrReissueFuturePolicy(){var h=new Harness();h.prepare();h.now="2026-11-04T03:05:30.000Z";assertEquals("retryable_error",h.prepare().get("status"));assertEquals(1,h.policies.size());assertEquals(1,h.requests.size());}
    @Test void explicitConstructionOnlyAndNoPermissiveAuthorityDefaults(){assertFalse(CapturePlanPolicyService.class.isAnnotationPresent(org.springframework.stereotype.Service.class));assertThrows(NullPointerException.class,()->new CapturePlanPolicyService(null,null,null,null,null,null));}
}
