package com.runnershigh.service.evidence;

import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.observations.ObservationWire;
import com.runnershigh.service.reports.*;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.security.access.AccessDeniedException;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Explicit internal report-job adapter. No HTTP credential, automatic bean or scheduler.
 * Every metadata phase gets a fresh genuine job transaction; file operations remain outside it. */
public final class JobEvidenceService {
    interface Boundary {<T>T execute(String facility,String date,Function<Access,T> operation);}
    interface Access {
        String jobId();String registryVersion();String policyHash();String now();
        Map<String,Object> capture(Map<String,Object> binding);
        Map<String,Object> intent(String id);
        boolean selected(Map<String,Object> binding,Map<String,Object> usage,String intentId);
        <T>T metadata(Function<EvidenceRepository.Transaction,T> operation);
        default <T>T metadataForIntent(String key,Function<EvidenceRepository.Transaction,T> operation){
            return metadata(operation);
        }
        void beforeCommit(Runnable validator);
    }
    private final Boundary boundary;
    private final Clock clock;
    public JobEvidenceService(ReportJobTransactions jobs,MysqlObservationRepository observations,
            MysqlEvidenceRepository evidence,MysqlReportPublicationRepository reports,Clock clock){
        Objects.requireNonNull(jobs);Objects.requireNonNull(observations);Objects.requireNonNull(evidence);Objects.requireNonNull(reports);
        this.clock=Objects.requireNonNull(clock);
        boundary=new Boundary(){public <T>T execute(String facility,String date,Function<Access,T> operation){
            return jobs.execute(facility,date,ctx->operation.apply(new Access(){
                public String jobId(){return ctx.jobId();}
                public String registryVersion(){return ctx.registryVersion();}
                public String policyHash(){return ctx.policyHash();}
                public String now(){return ctx.now();}
                public Map<String,Object> capture(Map<String,Object>b){require(facility.equals(b.get("facilityId")));return observations.asOfForJob(ctx,text(b,"studentId"),text(b,"captureId"),ctx.now(),null).capture();}
                public Map<String,Object> intent(String id){return reports.readIntentForJob(ctx,id);}
                public boolean selected(Map<String,Object>b,Map<String,Object>u,String id){return reports.selectedForJob(ctx,b,u,id);}
                public <R>R metadata(Function<EvidenceRepository.Transaction,R>f){return evidence.accessJob(ctx,f);}
                public <R>R metadataForIntent(String key,Function<EvidenceRepository.Transaction,R> f){
                    return evidence.accessReportIntent(ctx,key,f);
                }
                public void beforeCommit(Runnable validator){ctx.beforeCommit(validator);}
            }));
        }};
    }
    /** Test seam covers orchestration only, not genuine Spring/SQL authority. */
    JobEvidenceService(Boundary boundary,Clock clock){this.boundary=Objects.requireNonNull(boundary);this.clock=Objects.requireNonNull(clock);}
    private static void require(boolean yes){if(!yes)throw new AccessDeniedException("forbidden");}
    private static String text(Map<String,Object>v,String k){Object s=v.get(k);require(s instanceof String);return (String)s;}
    private static Map<String,Object> binding(Map<String,Object>v){var b=new LinkedHashMap<>(pick(v,"facilityId","studentId","deviceId","captureId","evidenceId"));b.put("contentHash",v.containsKey("expectedHash")?v.get("expectedHash"):v.get("contentHash"));return EvidenceWire.binding(b);}
    private static Map<String,Object> usage(Map<String,Object>intent){return EvidenceWire.usage(map("purpose","report_evidence","targetRef",map("kind","report","reportId",intent.get("reportId"),"revision",intent.get("reportRevision"))));}
    private static Map<String,Object> canonical(Access a,Map<String,Object>b){
        var r=ObservationWire.storedCapture(a.capture(b));var s=object(r.get("submission"));
        require(Objects.equals(r.get("associationStatus"),"matched")&&pick(s,"facilityId","studentId","deviceId","captureId").equals(pick(b,"facilityId","studentId","deviceId","captureId"))&&s.get("imageRef")!=null);
        require(pick(object(s.get("imageRef")),"evidenceId","contentHash").equals(pick(b,"evidenceId","contentHash")));
        return map("capturedAt",s.get("capturedAt"),"captureTimeTrust",r.get("timeTrust"));
    }
    private static void requireLocalMetadata(Map<String,Object>local,Map<String,Object>capture,Access a){
        EvidenceWire.local(local);require(Objects.equals(local.get("capturedAt"),capture.get("capturedAt"))
            &&(!Objects.equals(local.get("captureTimeTrust"),"verified")||Objects.equals(capture.get("captureTimeTrust"),"verified"))
            &&compare(local.get("lastConfirmedAt"),a.now())<=0
            &&Instant.parse(text(local,"localExpiresAt")).equals(Instant.parse(text(object(local.get("retentionAnchor")),"startedAt")).plusMillis(EvidenceBlobStore.SEVEN_DAYS_MS)));
    }
    private static boolean allowsLocal(Map<String,Object>local,EvidencePolicy policy){
        return countValue(local.get("byteSize"))<=policy.maxBytesPerFile()
            &&policy.allowedMimeTypes().contains(local.get("mimeType"))
            &&policy.localRetentionPolicyVersion().equals(local.get("retentionPolicyVersion"));
    }
    private static boolean metadataAvailable(Access a,EvidenceRepository.Transaction tx,Map<String,Object>b,Map<String,Object>local,Map<String,Object>capture){
        if(Objects.equals(local.get("localState"),"stored")&&compare(local.get("localExpiresAt"),a.now())>0)return true;
        for(var stored:tx.listAssets(b)){
            var asset=stored.asset();require(binding(asset).equals(b));
            if(Objects.equals(asset.get("storageStatus"),"available")&&asset.get("storedAt")!=null&&compare(asset.get("serverExpiresAt"),a.now())>0
                    &&Objects.equals(asset.get("capturedAt"),capture.get("capturedAt"))&&Objects.equals(asset.get("captureTimeTrust"),capture.get("captureTimeTrust"))
                    &&Objects.equals(asset.get("mimeType"),local.get("mimeType"))&&Objects.equals(asset.get("byteSize"),local.get("byteSize")))return true;
        }return false;
    }
    private final class Request {
        final String facility,date;final Map<String,Object>intent,b,use;final Runnable cancellation;final Object credential=new Object();
        List<String> grant;
        Request(String facility,String date,Map<String,Object>intent,Runnable cancellation){this.facility=facility;this.date=date;this.intent=intent;this.b=binding(intent);this.use=usage(intent);this.cancellation=cancellation;require(facility.equals(intent.get("facilityId"))&&date.equals(intent.get("serviceDate")));}
        void check(Access a){
            cancellation.run();var current=List.of(a.jobId(),a.registryVersion(),a.policyHash());if(grant==null)grant=current;else require(grant.equals(current));
            require(intent.equals(a.intent(text(intent,"intentId")))&&a.selected(b,use,text(intent,"intentId")));a.now();
        }
        <T>T execute(Function<Access,T>f){return boundary.execute(facility,date,a->{check(a);a.beforeCommit(()->check(a));T result=f.apply(a);check(a);return result;});}
        void same(Map<String,Object>r){require(binding(r).equals(b));}
        void watch(Access a,Map<String,Object>r,boolean local){
            same(r);var expected=canonical(a,b);if(r.containsKey("capturedAt"))require(Objects.equals(r.get("capturedAt"),expected.get("capturedAt"))
                &&(local?!Objects.equals(r.get("captureTimeTrust"),"verified")||Objects.equals(expected.get("captureTimeTrust"),"verified"):Objects.equals(r.get("captureTimeTrust"),expected.get("captureTimeTrust"))));
            require(Objects.equals(expected.get("capturedAt"),intent.get("capturedAt")));
            a.beforeCommit(()->{check(a);require(canonical(a,b).equals(expected));});
        }
        EvidenceRepository.Transaction guarded(Access a,EvidenceRepository.Transaction tx,EvidencePolicy policy){return new EvidenceRepository.Transaction(){
            public Map<String,Object> getLocal(Map<String,Object>raw){same(raw);watch(a,b,true);var r=tx.getLocal(b);if(r!=null){watch(a,r,true);requireLocalMetadata(r,canonical(a,b),a);require(allowsLocal(r,policy));require(Objects.equals(r.get("mimeType"),intent.get("mimeType"))&&Objects.equals(r.get("byteSize"),intent.get("byteSize")));}return r;}
            public void putLocal(Map<String,Object>r){throw new AccessDeniedException("forbidden");}
            void request(EvidenceRepository.StoredRequest r){if(r==null)return;watch(a,r.request(),false);require(pick(r.request(),"purpose","targetRef").equals(use));}
            void asset(EvidenceRepository.StoredAsset r){if(r!=null)watch(a,r.asset(),false);}
            public EvidenceRepository.StoredRequest getRequest(String id){var r=tx.getRequest(id);request(r);return r;}
            public EvidenceRepository.StoredRequest findRequest(String key){var r=tx.findRequest(key);request(r);return r;}
            public List<EvidenceRepository.StoredRequest> listRequests(Map<String,Object>scope){throw new AccessDeniedException("forbidden");}
            public void putRequest(EvidenceRepository.StoredRequest r){request(r);tx.putRequest(r);}
            public EvidenceRepository.StoredAsset getAsset(String id){var r=tx.getAsset(id);asset(r);return r;}
            public List<EvidenceRepository.StoredAsset> listAssets(Map<String,Object>raw){same(raw);var rows=tx.listAssets(b);rows.forEach(this::asset);return rows;}
            public void putAsset(EvidenceRepository.StoredAsset r){asset(r);var prior=tx.getAsset(text(r.asset(),"assetId"));asset(prior);List<?>old=prior==null?List.of():(List<?>)prior.asset().get("usageRefs");for(Object u:(List<?>)r.asset().get("usageRefs"))require(old.contains(u)||use.equals(u));tx.putAsset(r);}
        };}
        Map<String,Object> create(EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids){
            String job=execute(Access::jobId);
            var authority=new EvidenceAcquisitionKernel.Authority(){
                public String access(Object c,String action,Map<String,Object>s,String at){throw new AccessDeniedException("forbidden");}
                public boolean device(Object c,Map<String,Object>s,String account,String at){return false;}
                public Map<String,Object> capture(Object c,String action,Map<String,Object>raw,String at){require(c==credential&&action.equals("evidence.job"));same(raw);return execute(a->{watch(a,b,true);return a.capture(b);});}
                public boolean selected(Map<String,Object>raw,Map<String,Object>u,String at){same(raw);require(use.equals(u));return execute(a->a.selected(b,use,text(intent,"intentId")));}
                public boolean job(Object c,String id,Map<String,Object>command,String at){require(c==credential&&job.equals(id)&&command.equals(map("requestKey",intent.get("intentId"),"binding",b,"usage",use)));return execute(a->job.equals(a.jobId()));}
            };
            String intentId=text(intent,"intentId");
            String key=EvidenceAcquisitionKernel.reportIntentKey(intentId,b,use);
            var repository=new EvidenceRepository(){
                public <T>T transaction(Function<Transaction,T> f){
                    return execute(a->a.metadataForIntent(key,tx->f.apply(guarded(a,tx,policy))));
                }
            };
            return new EvidenceAcquisitionKernel(new EvidenceAcquisitionKernel.Ports(clock,authority,repository,blobs,policy,ids))
                .createForReportIntent(map("requestKey",intentId,"binding",b,"usage",use),job,credential);
        }
    }
    private Map<String,Object> create(String facility,String date,Object raw,EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids,Runnable cancellation){
        try{return new Request(facility,date,ReportRecords.intent(raw),cancellation).create(policy,blobs,ids);}
        catch(AccessDeniedException denied){return map("status","rejected","reason","not_authorized");}
        catch(RuntimeException failed){return map("status","retryable_error","reason","dependency_failure");}
    }
    /** Explicitly scoped provider for one server-configured report job, never browser input. */
    public ReportPublicationEngine.Evidence forReport(String facility,String date,EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids){
        require(id(facility)&&date!=null&&date.matches("\\d{4}-\\d{2}-\\d{2}")&&instant(date+"T00:00:00.000Z"));Objects.requireNonNull(policy);Objects.requireNonNull(blobs);Objects.requireNonNull(ids);
        return new ReportPublicationEngine.Evidence(){
            public Object resolveMetadata(List<Map<String,Object>> candidates,ReportEvidenceCalls.Cancellation cancellation){
                var results=new ArrayList<Map<String,Object>>();for(var raw:candidates){cancellation.throwIfCancelled();var b=binding(raw);require(facility.equals(b.get("facilityId")));
                    Map<String,Object>result=boundary.execute(facility,date,a->{
                        cancellation.throwIfCancelled();var capture=canonical(a,b);require(Objects.equals(raw.get("capturedAt"),capture.get("capturedAt")));
                        return a.metadata(tx->{var local=tx.getLocal(b);if(local==null)return null;requireLocalMetadata(local,capture,a);
                            if(!allowsLocal(local,policy)||!metadataAvailable(a,tx,b,local,capture))return null;
                            a.beforeCommit(()->{cancellation.throwIfCancelled();require(canonical(a,b).equals(capture));a.metadata(freshTx->{var fresh=freshTx.getLocal(b);require(local.equals(fresh)&&metadataAvailable(a,freshTx,b,fresh,capture));return null;});});
                            return map("facilityId",b.get("facilityId"),"studentId",b.get("studentId"),"deviceId",b.get("deviceId"),"captureId",b.get("captureId"),"evidenceId",b.get("evidenceId"),"contentHash",b.get("contentHash"),"mimeType",local.get("mimeType"),"byteSize",local.get("byteSize"));
                        });
                    });if(result!=null)results.add(result);
                }cancellation.throwIfCancelled();return List.copyOf(results);
            }
            public Object dispatch(List<Map<String,Object>> intents,ReportEvidenceCalls.Cancellation cancellation){
                var results=new ArrayList<Map<String,Object>>();for(var intent:intents){cancellation.throwIfCancelled();var r=create(facility,date,intent,policy,blobs,ids,cancellation::throwIfCancelled);cancellation.throwIfCancelled();
                    if(Objects.equals(r.get("status"),"ok")){
                        var request=EvidenceWire.request(r.get("value"));
                        // Keep the durable link even if the device failed or the request expired.
                        results.add(map("intentId",intent.get("intentId"),"status","request_registered","requestId",request.get("requestId")));
                    }else{
                        // Source metadata may arrive or recover during the job grant.
                        results.add(map("intentId",intent.get("intentId"),"status","pending","requestId",null));
                    }
                }return List.copyOf(results);
            }
        };
    }
}
