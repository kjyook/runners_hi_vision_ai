package com.runnershigh.service.evidence;

import com.runnershigh.service.reports.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.manifestHash;
import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.evidence.EvidenceAcquisitionKernelTest.*;

/** Actual kernel/provider composition, synthetic ports only; not MySQL/auth/browser verification. */
class JobEvidenceServiceTest {
    @Test void deletedLocalCanResolveExactUnexpiredCachedImageWithoutExtendingReceipt(){
        var h=new Harness();h.f.ready();var receipt=h.f.blob.receipt;
        h.f.repo.locals.put(MemoryRepository.key(h.f.binding),edit(h.f.local(),"localState","deleted"));
        assertEquals(1,h.metadata().size());assertEquals("request_registered",h.dispatch(h.intent).getFirst().get("status"));
        assertEquals(receipt,h.f.blob.receipt);h.f.clock.advance(DAYS);assertTrue(h.metadata().isEmpty());
    }
    @Test void expiredLocalCanResolveLaterStoredCachedImageOnlyUntilItsOriginalExpiry(){
        var h=new Harness();h.register();h.f.clock.advance(3600000);value(h.f.upload(h.f.create()));var receipt=h.f.blob.receipt;
        h.f.clock.advance(DAYS-3600000+1);assertEquals(1,h.metadata().size());assertEquals(receipt,h.f.blob.receipt);
        h.f.clock.current=java.time.Instant.parse(receipt.serverExpiresAt());assertTrue(h.metadata().isEmpty());
    }
    static class Harness implements JobEvidenceService.Boundary {
        final Fixture f=new Fixture();final Map<String,Object>capture=f.auth.capture(null,"evidence.job",f.binding,at(f.clock.instant()));
        final Map<String,Object>intent;final Map<Map<String,Object>,Map<String,Object>> otherCaptures=new HashMap<>();Map<String,Object>persisted;final JobEvidenceService service=new JobEvidenceService(this,f.clock);
        boolean inside,enabled=true,selected=true;String registry="registry-v1",policy="a".repeat(64);int txs;Runnable afterMetadata=()->{};
        Harness(){var v=new LinkedHashMap<>(f.binding);v.putAll(map("byteSize",(long)f.bytes.length,"mimeType","image/png","serviceDate","2026-11-01","facilityReportId","facility-report","facilityRevision",1L,"reportId","report","reportRevision",1L,"purpose","report_evidence","findingIds",List.of("finding"),"episodeIds",List.of("episode"),"selectedAt",at(f.clock.instant()),"capturedAt",at(BASE),"policyVersion","select-v1"));v.put("intentId","report-evidence-"+manifestHash(List.of("report",1L,ReportRecords.candidateKey(v),"select-v1")));intent=ReportRecords.intent(v);persisted=intent;}
        public <T>T execute(String facility,String date,Function<JobEvidenceService.Access,T>operation){
            assertFalse(inside);assertEquals("facility",facility);assertEquals("2026-11-01",date);if(!enabled)throw new AccessDeniedException("private-detail");inside=true;txs++;
            var oldRequests=new LinkedHashMap<>(f.repo.requests);var oldAssets=new LinkedHashMap<>(f.repo.assets);var validators=new ArrayList<Runnable>();
            try{T result=operation.apply(new JobEvidenceService.Access(){
                public String jobId(){return "report-job";}public String registryVersion(){return registry;}public String policyHash(){return policy;}
                public String now(){assertTrue(inside);return at(f.clock.instant());}
                public Map<String,Object>capture(Map<String,Object>b){assertTrue(inside);return otherCaptures.getOrDefault(b,capture);}
                public Map<String,Object>intent(String id){assertTrue(inside);return enabled?persisted:null;}
                public boolean selected(Map<String,Object>b,Map<String,Object>u,String id){assertTrue(inside);return enabled&&selected&&f.binding.equals(b)&&id.equals(intent.get("intentId"));}
                @SuppressWarnings("unchecked") public <R>R metadata(Function<EvidenceRepository.Transaction,R>op){
                    assertTrue(inside);R r=f.repo.transaction(tx->{var guarded=(EvidenceRepository.Transaction)Proxy.newProxyInstance(EvidenceRepository.Transaction.class.getClassLoader(),new Class<?>[]{EvidenceRepository.Transaction.class},(o,m,args)->{assertTrue(f.repo.inside,"retained metadata transaction escaped callback");try{return m.invoke(tx,args);}catch(InvocationTargetException error){throw error.getCause();}});return op.apply(guarded);});afterMetadata.run();return r;
                }
                public void beforeCommit(Runnable validator){assertTrue(inside);validators.add(validator);}
            });for(var validator:List.copyOf(validators))validator.run();if(!enabled)throw new AccessDeniedException("revoked");return result;}
            catch(RuntimeException|Error error){f.repo.requests=oldRequests;f.repo.assets=oldAssets;throw error;}finally{inside=false;}
        }
        EvidenceBlobStore store(){return new EvidenceBlobStore(){
            void outside(){assertFalse(inside,"file operation inside job transaction");}
            public Descriptor put(Map<String,Object>b,String mime,byte[]bytes,String version,long ttl){outside();return f.blob.put(b,mime,bytes,version,ttl);}
            public Descriptor inspect(Map<String,Object>b){outside();return f.blob.inspect(b);}
            public boolean deleteExpired(Descriptor d){outside();return f.blob.deleteExpired(d);}
            public ReadLease open(Descriptor d){outside();var lease=f.blob.open(d);return new ReadLease(){public Descriptor descriptor(){outside();return lease.descriptor();}public byte[]bytes(){outside();return lease.bytes();}public void verify(){outside();lease.verify();}public void close(){outside();lease.close();}};}
        };}
        ReportPublicationEngine.Evidence provider(){return service.forReport("facility","2026-11-01",f.policy,store(),()->"job-item-"+(++f.seq));}
        List<Map<String,Object>> dispatch(Map<String,Object>i){try(var calls=new ReportEvidenceCalls(1)){return records(calls.run(5000,c->provider().dispatch(List.of(i),c)));}}
        List<Map<String,Object>> metadata(){return metadata(List.of(intent));}
        List<Map<String,Object>> metadata(List<Map<String,Object>> candidates){try(var calls=new ReportEvidenceCalls(1)){return records(calls.run(5000,c->provider().resolveMetadata(candidates,c)));}}
        void register(){f.register();}
    }
    @Test void selectedPersistedIntentCreatesExactlyOneIdempotentRequest(){var h=new Harness();h.register();var first=h.dispatch(h.intent);assertEquals("request_registered",first.getFirst().get("status"));assertEquals(first,h.dispatch(h.intent));assertEquals(1,h.f.repo.requests.size());var request=h.f.repo.requests.values().iterator().next().request();assertEquals("service_job",object(request.get("requesterScope")).get("kind"));assertEquals("report-job",object(request.get("requesterScope")).get("jobId"));assertEquals(h.intent.get("intentId"),first.getFirst().get("intentId"));assertTrue(h.txs>8);assertEquals(0,h.f.blob.puts);}
    @Test void metadataReturnsOnlyExactSizeMimeAndBindingWithoutImageOrPaths(){var h=new Harness();h.register();var result=h.metadata();assertEquals(1,result.size());assertEquals(pick(h.intent,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash","mimeType","byteSize"),result.getFirst());assertEquals(0,h.f.blob.puts);assertTrue(h.f.repo.requests.isEmpty());}
    @Test void missingLocalMetadataDoesNotBlockPublicationOrInventRequest(){var h=new Harness();assertTrue(h.metadata().isEmpty());assertEquals("unavailable",h.dispatch(h.intent).getFirst().get("status"));assertTrue(h.f.repo.requests.isEmpty());}
    @Test void forgedIntentSizeCannotUseRealSelection(){var h=new Harness();h.register();assertEquals("pending",h.dispatch(edit(h.intent,"byteSize",99L)).getFirst().get("status"));assertTrue(h.f.repo.requests.isEmpty());}
    @Test void unpersistedIntentCannotBeUsedAsProof(){var h=new Harness();h.register();h.persisted=null;assertEquals("pending",h.dispatch(h.intent).getFirst().get("status"));assertTrue(h.f.repo.requests.isEmpty());}
    @Test void revokedSelectionBeforeCommitRollsBackCreatedRequest(){var h=new Harness();h.register();h.afterMetadata=()->h.selected=false;assertEquals("pending",h.dispatch(h.intent).getFirst().get("status"));assertTrue(h.f.repo.requests.isEmpty());}
    @Test void registryChangeBetweenPhasesCannotReuseOriginalPermit(){var h=new Harness();h.register();h.afterMetadata=()->h.registry="registry-v2";assertEquals("pending",h.dispatch(h.intent).getFirst().get("status"));assertTrue(h.f.repo.requests.isEmpty());}
    @Test void expiredLocalReferenceIsNotResolvedOrDispatched(){var h=new Harness();h.register();h.f.clock.advance(DAYS);assertTrue(h.metadata().isEmpty());assertEquals("unavailable",h.dispatch(h.intent).getFirst().get("status"));assertTrue(h.f.repo.requests.isEmpty());}
    @Test void currentPolicyCanRemoveMimeBeforeMetadataOrRequest(){var h=new Harness();h.register();h.f.policy=new EvidencePolicy("local-v1","server-v1",DAYS,1000,100,List.of("image/jpeg"));assertTrue(h.metadata().isEmpty());assertEquals("pending",h.dispatch(h.intent).getFirst().get("status"));assertTrue(h.f.repo.requests.isEmpty());}
    @Test void rejectedCandidateDoesNotDiscardOtherStudentsMetadata(){
        var h=new Harness();h.register();
        var second=edit(h.intent,"studentId","another-student","captureId","another-capture","evidenceId","another-photo","mimeType","image/jpeg");
        var binding=pick(second,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash");
        var submission=edit(object(h.capture.get("submission")),"studentId",binding.get("studentId"),"captureId",binding.get("captureId"),
                "imageRef",pick(binding,"evidenceId","contentHash"));
        h.otherCaptures.put(binding,edit(h.capture,"submission",submission));
        h.f.repo.locals.put(MemoryRepository.key(binding),edit(h.f.local(),"studentId",binding.get("studentId"),"captureId",binding.get("captureId"),
                "evidenceId",binding.get("evidenceId"),"mimeType","image/jpeg"));
        h.f.policy=new EvidencePolicy("local-v1","server-v1",DAYS,1000,100,List.of("image/jpeg"));
        var expected=pick(second,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash","mimeType","byteSize");
        assertEquals(List.of(expected),h.metadata(List.of(h.intent,second)));
        assertEquals(List.of(expected),h.metadata(List.of(second,h.intent)));
        h.enabled=false;assertThrows(IllegalStateException.class,()->h.metadata(List.of(second,h.intent)));
    }
    @Test void alreadyStoredImageAddsReportUsageWithoutNewBytesOrExpiry(){var h=new Harness();h.f.ready();var receipt=h.f.blob.receipt;int puts=h.f.blob.puts;var response=h.dispatch(h.intent);assertEquals("request_registered",response.getFirst().get("status"));assertEquals(receipt,h.f.blob.receipt);assertEquals(puts,h.f.blob.puts);assertEquals(2,((List<?>)h.f.repo.assets.values().iterator().next().asset().get("usageRefs")).size());}
    @Test void revocationAfterFileVerificationNeverReturnsRegistered(){var h=new Harness();h.f.ready();h.f.blob.onVerify=()->h.enabled=false;assertEquals("pending",h.dispatch(h.intent).getFirst().get("status"));assertEquals(1,((List<?>)h.f.repo.assets.values().iterator().next().asset().get("usageRefs")).size());}
    @Test void noAutomaticBeanOrPublicJobCredential(){assertFalse(JobEvidenceService.class.isAnnotationPresent(org.springframework.stereotype.Service.class));assertThrows(NullPointerException.class,()->new JobEvidenceService(null,null,null,null,java.time.Clock.systemUTC()));}
}
