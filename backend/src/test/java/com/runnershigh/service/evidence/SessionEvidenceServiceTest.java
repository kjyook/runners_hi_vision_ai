package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpSession;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.evidence.EvidenceAcquisitionKernelTest.*;

/** Pure application orchestration with fake boundary. Does not execute Spring/MySQL/device proof. */
class SessionEvidenceServiceTest {
    static final AccountPrincipal ACTOR=new AccountPrincipal("account","login",1,BASE);
    static final HttpSession SESSION=(HttpSession)Proxy.newProxyInstance(HttpSession.class.getClassLoader(),new Class<?>[]{HttpSession.class},(o,m,a)->null);
    static class Harness implements SessionEvidenceService.Boundary {
        final Fixture f=new Fixture();final Map<String,Object> original=f.auth.capture("student","observation.write",f.binding,at(f.clock.instant()));
        final SessionEvidenceService service=new SessionEvidenceService(this,f.clock);
        boolean inside,student=true,teacher=true,device=true,selected=true;int transactions,studentChecks,teacherChecks;Runnable afterMetadata=()->{};String capturedId="capture",trust="verified";RuntimeException entryFailure;final Set<Long> revokedRevisions=new HashSet<>();
        public <T>T execute(AccountPrincipal actor,HttpSession session,String proof,String action,Map<String,Object>scope,Function<SessionEvidenceService.Access,T>operation){
            assertFalse(inside);if(entryFailure!=null)throw entryFailure;assertSame(ACTOR,actor);assertSame(SESSION,session);assertEquals(f.scope,scope);
            if(action.equals("observation.write")){studentChecks++;if(!student||!device||!Objects.equals(proof,"cookie-proof"))throw new AccessDeniedException("forbidden");}
            else{assertEquals("evidence.read",action);teacherChecks++;assertNull(proof);if(!teacher)throw new AccessDeniedException("forbidden");}
            transactions++;inside=true;var validators=new ArrayList<Runnable>();
            var locals=new LinkedHashMap<>(f.repo.locals);var requests=new LinkedHashMap<>(f.repo.requests);var assets=new LinkedHashMap<>(f.repo.assets);
            try{
                T result=operation.apply(new SessionEvidenceService.Access(){
                    public String accountId(){assertTrue(inside);return action.equals("observation.write")?"student_account":"teacher_account";}
                    public String now(){assertTrue(inside);return at(f.clock.instant());}
                    public Map<String,Object> capture(Map<String,Object>b){assertTrue(inside);return edit(original,"submission",edit(object(original.get("submission")),"captureId",capturedId),"timeTrust",trust);}
                    public boolean selected(Map<String,Object>b,Map<String,Object>u){assertTrue(inside);return selected&&!revokedRevisions.contains(((Number)object(u.get("targetRef")).get("revision")).longValue());}
                    public <R>R metadata(Function<EvidenceRepository.Transaction,R>op){assertTrue(inside);R result=f.repo.transaction(op);afterMetadata.run();return result;}
                    public void beforeCommit(Runnable validator){validators.add(validator);}
                });
                for(var validator:validators)validator.run();
                if(action.equals("observation.write")&&(!student||!device)||action.equals("evidence.read")&&!teacher)throw new AccessDeniedException("forbidden");
                return result;
            }catch(RuntimeException|AssertionError error){f.repo.locals=locals;f.repo.requests=requests;f.repo.assets=assets;throw error;}finally{inside=false;}
        }
        Map<String,Object> register(){return service.registerLocal(ACTOR,SESSION,"cookie-proof",f.local(),f.policy,store(),()->"item_"+(++f.seq));}
        Map<String,Object> create(){return service.createForTeacher(ACTOR,SESSION,f.command("key",1,"teacher_evidence"),f.policy,store(),()->"item_"+(++f.seq));}
        Map<String,Object> upload(Map<String,Object>r){return service.upload(ACTOR,SESSION,"cookie-proof",f.scope,text(r,"requestId"),f.bytes,f.policy,store(),()->"item_"+(++f.seq));}
        Map<String,Object> read(Map<String,Object>ack){return service.read(ACTOR,SESSION,map("binding",f.binding,"usage",f.usage(1,"teacher_evidence")),text(ack,"assetId"),f.policy,store(),()->"item_"+(++f.seq));}
        EvidenceBlobStore store(){return new EvidenceBlobStore(){
            void outside(){assertFalse(inside,"file operation inside application authorization transaction");}
            public Descriptor put(Map<String,Object>b,String mime,byte[]bytes,String policy,long ttl){outside();return f.blob.put(b,mime,bytes,policy,ttl);}
            public Descriptor inspect(Map<String,Object>b){outside();return f.blob.inspect(b);}
            public boolean deleteExpired(Descriptor d){outside();return f.blob.deleteExpired(d);}
            public ReadLease open(Descriptor d){outside();var lease=f.blob.open(d);return new ReadLease(){public Descriptor descriptor(){outside();return lease.descriptor();}public byte[]bytes(){outside();return lease.bytes();}public void verify(){outside();lease.verify();}public void close(){outside();lease.close();}};}
        };}
        static String text(Map<String,Object>v,String k){return (String)v.get(k);}
    }
    @Test void actualKernelApplicationCompositionRechecksAuthorityWithoutFileInsideTransaction(){var h=new Harness();value(h.register());var request=value(h.create());var ack=value(h.upload(request));assertArrayEquals(h.f.bytes,((EvidenceAcquisitionKernel.ReadValue)h.read(ack).get("value")).body());assertTrue(h.transactions>15);assertTrue(h.studentChecks>0);assertTrue(h.teacherChecks>0);}
    @Test void wrongDeviceProofCannotRegisterOrReadLocalIndex(){var h=new Harness();no(h.service.registerLocal(ACTOR,SESSION,"forged",h.f.local(),h.f.policy,h.store(),()->"id"));assertTrue(h.f.repo.locals.isEmpty());assertEquals("not_authorized",h.service.registerLocal(ACTOR,SESSION,"forged",h.f.local(),h.f.policy,h.store(),()->"id").get("reason"));}
    @Test void selectionRevokedDuringMetadataCallbackRollsBackRequest(){var h=new Harness();value(h.register());h.afterMetadata=()->h.selected=false;no(h.create());assertTrue(h.f.repo.requests.isEmpty());}
    @Test void canonicalBindingChangedDuringMetadataCallbackRollsBackLocal(){var h=new Harness();h.afterMetadata=()->h.capturedId="different";no(h.register());assertTrue(h.f.repo.locals.isEmpty());}
    @Test void trustChangedDuringMetadataCallbackRollsBackLocal(){var h=new Harness();h.afterMetadata=()->h.trust="quarantined";no(h.register());assertTrue(h.f.repo.locals.isEmpty());}
    @Test void studentDeviceRevokedBeforeMetadataCommitRollsBackLocal(){var h=new Harness();h.afterMetadata=()->h.device=false;no(h.register());assertTrue(h.f.repo.locals.isEmpty());}
    @Test void teacherRevokedAfterFileBytesCannotReceiveBody(){var h=new Harness();value(h.register());var request=value(h.create());var ack=value(h.upload(request));h.f.blob.afterBytes=()->h.teacher=false;no(h.read(ack));}
    @Test void selectedTargetRevokedAfterFileBytesCannotReceiveBody(){var h=new Harness();value(h.register());var ack=value(h.upload(value(h.create())));h.f.blob.afterBytes=()->h.selected=false;no(h.read(ack));}
    @Test void metadataWriteRevocationLeavesOriginalBlobForRetryButNoAck(){var h=new Harness();value(h.register());var request=value(h.create());h.f.repo.beforeAsset=()->h.selected=false;no(h.upload(request));assertNotNull(h.f.blob.receipt);assertTrue(h.f.repo.assets.isEmpty());h.f.repo.beforeAsset=()->{};h.selected=true;var first=h.f.blob.receipt;var ack=value(h.upload(request));assertEquals(first.storedAt(),ack.get("storedAt"));assertEquals(first.serverExpiresAt(),ack.get("serverExpiresAt"));}
    @Test void uploadAdmissionChecksSelectionScopeClockAndDoesNotTouchFile(){var h=new Harness();value(h.register());var request=value(h.create());assertEquals(request,value(h.service.authorizeUpload(ACTOR,SESSION,"cookie-proof",h.f.scope,text(request,"requestId"),h.f.policy)));assertEquals(0,h.f.blob.puts);h.selected=false;no(h.service.authorizeUpload(ACTOR,SESSION,"cookie-proof",h.f.scope,text(request,"requestId"),h.f.policy));}
    @Test void admissionExpiryDuringFinalMetadataValidationReturnsNoPermit(){var h=new Harness();value(h.register());var request=value(h.create());h.afterMetadata=()->h.f.clock.current=java.time.Instant.parse(text(request,"expiresAt"));no(h.service.authorizeUpload(ACTOR,SESSION,"cookie-proof",h.f.scope,text(request,"requestId"),h.f.policy));}
    @Test void publicCapabilityInjectionCannotOpenBoundary(){var h=new Harness();no(h.service.poll(ACTOR,SESSION,"cookie-proof",edit(h.f.scope,"principal",map("accountId","forged")),h.f.policy,h.store(),()->"id"));assertEquals(0,h.transactions);}
    @Test void noPermissiveSelectionProviderOrAutomaticBeanActivation(){assertThrows(NullPointerException.class,()->new SessionEvidenceService(null,null,null,null,java.time.Clock.systemUTC(),null));assertFalse(SessionEvidenceService.class.isAnnotationPresent(org.springframework.stereotype.Service.class));}
    @Test void expiredAuthenticationRemains401SemanticInsteadOfDependencyFailure(){var h=new Harness();h.entryFailure=new org.springframework.security.authentication.BadCredentialsException("private-secret");var result=h.register();assertEquals("rejected",result.get("status"));assertEquals("unauthenticated",result.get("reason"));assertFalse(result.toString().contains("private-secret"));assertEquals("unauthenticated",h.service.authorizeUpload(ACTOR,SESSION,"cookie-proof",h.f.scope,"request",h.f.policy).get("reason"));}
    @Test void deviceRejectionRemains403SemanticInsteadOfDependencyFailure(){var h=new Harness();h.entryFailure=new com.runnershigh.service.devices.DeviceFailure(403,"private-cookie-value");assertEquals("device_not_authorized",h.register().get("reason"));}
    @Test void authorityDenialDuringPostFilePhaseCannotBeReclassifiedAsStorageFailure(){var h=new Harness();value(h.register());var request=value(h.create());h.f.blob.afterPut=()->h.entryFailure=new org.springframework.security.authentication.BadCredentialsException("expired");var result=h.upload(request);assertEquals("unauthenticated",result.get("reason"));assertTrue(h.f.repo.assets.isEmpty());assertNotNull(h.f.blob.receipt);}
    @Test void revokedHistoricalUsageDoesNotBlockCurrentSelectedRevisionReuse(){var h=new Harness();value(h.register());var ack=value(h.upload(value(h.create())));int puts=h.f.blob.puts;h.revokedRevisions.add(1L);var second=value(h.service.createForTeacher(ACTOR,SESSION,h.f.command("new-key",2,"teacher_evidence"),h.f.policy,h.store(),()->"item_"+(++h.f.seq)));assertEquals("ready",second.get("status"));assertEquals(puts,h.f.blob.puts);assertEquals(1,h.f.repo.assets.size());var denied=h.read(ack);no(denied);var current=h.service.read(ACTOR,SESSION,map("binding",h.f.binding,"usage",h.f.usage(2,"teacher_evidence")),text(ack,"assetId"),h.f.policy,h.store(),()->"item_"+(++h.f.seq));assertEquals("ok",current.get("status"));}
    static String text(Map<String,Object>v,String k){return (String)v.get(k);}
}
