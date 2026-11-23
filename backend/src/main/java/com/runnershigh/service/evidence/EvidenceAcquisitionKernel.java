package com.runnershigh.service.evidence;

import com.runnershigh.service.observations.ObservationWire;
import com.runnershigh.service.shared.ServiceTime;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.evidence.EvidenceRepository.*;

/** Pure acquisition decisions. Ports are capabilities supplied by the real application, never public DTO credentials. */
public final class EvidenceAcquisitionKernel {
    public interface Authority {
        /** Reload and authorize the current principal/session/membership/assignment, returning its actual account id. */
        String access(Object credential,String action,Map<String,Object> scope,String checkedAt);
        boolean device(Object credential,Map<String,Object> scope,String accountId,String checkedAt);
        Map<String,Object> capture(Object credential,String action,Map<String,Object> binding,String checkedAt);
        boolean selected(Map<String,Object> binding,Map<String,Object> usage,String checkedAt);
        boolean job(Object credential,String jobId,Map<String,Object> command,String checkedAt);
    }
    public record Ports(Clock clock,Authority authority,EvidenceRepository repository,EvidenceBlobStore blobs,
            EvidencePolicy policy,Supplier<String> nextId) {
        public Ports {Objects.requireNonNull(clock);Objects.requireNonNull(authority);Objects.requireNonNull(repository);
            Objects.requireNonNull(blobs);Objects.requireNonNull(policy);Objects.requireNonNull(nextId);}
    }
    /** Binary-only return, not a JSON response DTO. Accessors copy bytes and diagnostics omit them. */
    public record ReadValue(String assetId,String mimeType,long byteSize,String serverExpiresAt,byte[] body) {
        public ReadValue {body=body.clone();if(body.length!=byteSize)throw new IllegalArgumentException("invalid_evidence_body");}
        @Override public byte[] body(){return body.clone();}
        @Override public String toString(){return "EvidenceReadValue[bytes="+byteSize+"]";}
    }
    private static final class Fault extends RuntimeException {
        final Map<String,Object> result;
        Fault(String status,String reason){super(reason);result=map("status",status,"reason",reason);}
    }
    private final Ports p;
    public EvidenceAcquisitionKernel(Ports ports){p=Objects.requireNonNull(ports);}
    private static <T>T fail(String status,String reason){throw new Fault(status,reason);}
    private static Map<String,Object> ok(Object value){return Collections.unmodifiableMap(new LinkedHashMap<>(Map.of("status","ok","value",value)));}
    private Map<String,Object> run(Supplier<Object> work){
        try{return ok(work.get());}catch(Fault error){return error.result;}
        catch(EvidenceBlobStore.Failure error){return switch(error.code()){
            case "invalid_input"->map("status","rejected","reason","invalid_image");
            case "expired","missing"->map("status","unavailable","reason","asset_unavailable");
            case "file_conflict"->map("status","conflict","reason","asset_metadata_conflict");
            default->map("status","retryable_error","reason","blob_unavailable");};}
        catch(RuntimeException error){return map("status","retryable_error","reason","dependency_failure");}
    }
    private String now(){String at=ServiceTime.format(p.clock().instant());if(!instant(at))throw new IllegalStateException("invalid_evidence_clock");return at;}
    private static String deadline(String at,long ms){try{String result=ServiceTime.format(Instant.parse(at).plusMillis(ms));if(!instant(result))throw new IllegalArgumentException();return result;}catch(RuntimeException bad){throw new IllegalStateException("invalid_evidence_deadline");}}
    private String nextId(){String id=p.nextId().get();if(!id(id))throw new IllegalStateException("invalid_evidence_identifier");return id;}
    private static Map<String,Object> scope(Map<String,Object> value){return copy(pick(value,"facilityId","studentId","deviceId"));}
    private static Map<String,Object> scopeInput(Object raw){if(!keys(raw,"facilityId","studentId","deviceId")||!object(raw).values().stream().allMatch(com.runnershigh.service.observations.ObservationValues::id))return fail("rejected","invalid_scope");return copy(raw);}
    private static Map<String,Object> binding(Map<String,Object> value){var b=new LinkedHashMap<>(pick(value,"facilityId","studentId","deviceId","captureId","evidenceId"));b.put("contentHash",value.containsKey("expectedHash")?value.get("expectedHash"):value.get("contentHash"));return EvidenceWire.binding(b);}
    private static Map<String,Object> usage(Map<String,Object> value){return EvidenceWire.usage(pick(value,"purpose","targetRef"));}
    private static boolean sameBinding(Map<String,Object> a,Map<String,Object> b){return binding(a).equals(binding(b));}
    private static Map<String,Object> changed(Map<String,Object> value,Object... fields){var result=new LinkedHashMap<>(value);for(int i=0;i<fields.length;i+=2)result.put((String)fields[i],fields[i+1]);return copy(result);}
    private static String stable(Object value){if(value instanceof Map<?,?> m){var sorted=new TreeMap<String,Object>();m.forEach((k,v)->sorted.put((String)k,v));return "{"+String.join(",",sorted.entrySet().stream().map(e->encode(e.getKey())+":"+stable(e.getValue())).toList())+"}";}if(value instanceof List<?> list)return "["+String.join(",",list.stream().map(EvidenceAcquisitionKernel::stable).toList())+"]";return encode(value);}
    private static String digest(Object value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(stable(value).getBytes(StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException("dependency_failure");}}
    private String access(Object credential,Map<String,Object> owner,String action){String account=p.authority().access(credential,action,scope(owner),now());if(!id(account))return fail("rejected","not_authorized");return account;}
    private void device(Object credential,Map<String,Object> owner){String account=access(credential,owner,"observation.write");if(!p.authority().device(credential,scope(owner),account,now()))fail("rejected","device_not_authorized");now();}
    private Map<String,Object> capture(Object credential,String action,Map<String,Object> b){
        final Map<String,Object> record;
        try{record=ObservationWire.storedCapture(p.authority().capture(credential,action,b,now()));}catch(RuntimeException invalid){return fail("unavailable","capture_unavailable");}
        var source=object(record.get("submission"));
        if(!Objects.equals(record.get("associationStatus"),"matched")||!Objects.equals(source.get("captureId"),b.get("captureId"))
                ||!scope(source).equals(scope(b))||source.get("imageRef")==null||!Objects.equals(object(source.get("imageRef")).get("evidenceId"),b.get("evidenceId"))
                ||!Objects.equals(object(source.get("imageRef")).get("contentHash"),b.get("contentHash")))return fail("conflict","capture_binding_mismatch");
        return map("capturedAt",source.get("capturedAt"),"captureTimeTrust",record.get("timeTrust"));
    }
    private void captureMatches(Object credential,String action,Map<String,Object> expected){
        var current=capture(credential,action,binding(expected));
        if(!Objects.equals(current.get("capturedAt"),expected.get("capturedAt"))||!Objects.equals(current.get("captureTimeTrust"),expected.get("captureTimeTrust")))fail("conflict","capture_metadata_changed");
    }
    private void selected(Map<String,Object> b,Map<String,Object> use){if(!p.authority().selected(b,use,now()))fail("rejected","evidence_not_selected");now();}
    private boolean available(StoredAsset a,String at){return a!=null&&Objects.equals(a.asset().get("storageStatus"),"available")&&a.asset().get("storedAt")!=null&&compare(a.asset().get("serverExpiresAt"),at)>0;}
    private StoredAsset usable(EvidenceRepository.Transaction tx,Map<String,Object> b,String at){return tx.listAssets(b).stream().filter(a->sameBinding(a.asset(),b)&&available(a,at)).sorted(Comparator.comparing(a->(String)a.asset().get("assetId"))).findFirst().orElse(null);}
    private StoredRequest update(StoredRequest r,String status,String assetId){return new StoredRequest(EvidenceWire.request(changed(r.request(),"status",status,"assetId",assetId)),r.deduplicationKey(),r.serverRetentionMs(),r.serverRetentionPolicyVersion());}
    private boolean expired(StoredRequest r,String at){return Objects.equals(r.request().get("status"),"expired")||compare(r.request().get("expiresAt"),at)<=0;}
    private boolean canReady(StoredRequest r,String at){return Objects.equals(r.request().get("status"),"ready")||!expired(r,at);}
    private StoredRequest complete(EvidenceRepository.Transaction tx,StoredRequest r,StoredAsset a){
        if(!sameBinding(r.request(),a.asset())||!Objects.equals(r.request().get("mimeType"),a.asset().get("mimeType"))
                ||!Objects.equals(r.request().get("byteSize"),a.asset().get("byteSize"))||!Objects.equals(r.request().get("capturedAt"),a.asset().get("capturedAt"))
                ||!Objects.equals(r.request().get("captureTimeTrust"),a.asset().get("captureTimeTrust")))return fail("conflict","asset_metadata_conflict");
        var refs=new ArrayList<Object>((List<?>)a.asset().get("usageRefs"));var use=usage(r.request());if(!refs.contains(use))refs.add(use);
        tx.putAsset(new StoredAsset(EvidenceWire.asset(changed(a.asset(),"usageRefs",refs)),a.blob()));
        var ready=update(r,"ready",(String)a.asset().get("assetId"));tx.putRequest(ready);return ready;
    }
    private Map<String,Object> ack(StoredRequest r,StoredAsset a){
        if(!Objects.equals(r.request().get("status"),"ready")||!Objects.equals(r.request().get("assetId"),a.asset().get("assetId"))
                ||!sameBinding(r.request(),a.asset())||!Objects.equals(r.request().get("captureTimeTrust"),a.asset().get("captureTimeTrust"))
                ||!Objects.equals(r.request().get("capturedAt"),a.asset().get("capturedAt"))||!Objects.equals(r.request().get("mimeType"),a.asset().get("mimeType"))
                ||countValue(r.request().get("byteSize"))!=countValue(a.asset().get("byteSize"))||!hasTarget(a,usage(r.request())))return fail("unavailable","asset_unavailable");
        return EvidenceWire.ack(map("requestId",r.request().get("requestId"),"assetId",a.asset().get("assetId"),"contentHash",a.asset().get("contentHash"),"storedAt",a.asset().get("storedAt"),"serverExpiresAt",a.asset().get("serverExpiresAt")));
    }
    private Map<String,Object> command(Object raw){try{return EvidenceWire.selection(raw);}catch(RuntimeException invalid){return fail("rejected","invalid_command");}}
    private void localPolicy(Map<String,Object> local,Map<String,Object> canonical){
        if(!Objects.equals(local.get("capturedAt"),canonical.get("capturedAt"))
                ||Objects.equals(local.get("captureTimeTrust"),"verified")&&!Objects.equals(canonical.get("captureTimeTrust"),"verified")
                ||compare(local.get("lastConfirmedAt"),now())>0||countValue(local.get("byteSize"))>p.policy().maxBytesPerFile()
                ||!p.policy().allowedMimeTypes().contains(local.get("mimeType"))||!Objects.equals(local.get("retentionPolicyVersion"),p.policy().localRetentionPolicyVersion())
                ||!Objects.equals(local.get("localExpiresAt"),deadline((String)object(local.get("retentionAnchor")).get("startedAt"),EvidenceBlobStore.SEVEN_DAYS_MS)))fail("rejected","local_policy_mismatch");
    }
    public Map<String,Object> registerLocal(Object raw,Object credential){return run(()->{
        final Map<String,Object> local;try{local=EvidenceWire.local(raw);}catch(RuntimeException invalid){return fail("rejected","invalid_local_reference");}
        device(credential,local);var canonical=capture(credential,"observation.write",binding(local));localPolicy(local,canonical);
        device(credential,local);canonical=capture(credential,"observation.write",binding(local));localPolicy(local,canonical);
        var result=p.repository().transaction(tx->{now();var prior=tx.getLocal(binding(local));if(prior!=null){prior=EvidenceWire.local(prior);
            if(!pickExcept(prior,"localState","lastConfirmedAt").equals(pickExcept(local,"localState","lastConfirmedAt")))return fail("conflict","local_metadata_conflict");
            if(compare(prior.get("lastConfirmedAt"),local.get("lastConfirmedAt"))>0)return prior;
            if(Objects.equals(prior.get("lastConfirmedAt"),local.get("lastConfirmedAt"))&&!Objects.equals(prior.get("localState"),local.get("localState")))return fail("conflict","local_state_conflict");
            if(member(prior.get("localState"),"expired","deleting","deleted")&&!member(local.get("localState"),"expired","deleting","deleted"))return fail("conflict","local_state_regression");}
            tx.putLocal(local);now();return local;});
        device(credential,local);now();return result;
    });}
    private static Map<String,Object> pickExcept(Map<String,Object> value,String... exclude){var m=new LinkedHashMap<>(value);for(String key:exclude)m.remove(key);return copy(m);}
    public Map<String,Object> createForTeacher(Object raw,Object credential){return run(()->{
        var c=command(raw);var use=object(c.get("usage"));if(!Objects.equals(use.get("purpose"),"teacher_evidence"))return fail("rejected","invalid_purpose");
        return create(c,credential,"evidence.read",()->map("kind","teacher","facilityId",object(c.get("binding")).get("facilityId"),"studentId",object(c.get("binding")).get("studentId"),"accountId",access(credential,object(c.get("binding")),"evidence.read")),false);
    });}
    public Map<String,Object> createForJob(Object raw,String jobId,Object credential){
        return createForJob(raw,jobId,credential,false);
    }
    static String reportIntentKey(String intentId,Map<String,Object> binding,Map<String,Object> usage){
        return digest(map("reportIntent",intentId,"binding",binding,"usage",usage));
    }
    Map<String,Object> createForReportIntent(Object raw,String jobId,Object credential){
        return createForJob(raw,jobId,credential,true);
    }
    private Map<String,Object> createForJob(Object raw,String jobId,Object credential,boolean reportIntent){return run(()->{
        var c=command(raw);var b=object(c.get("binding"));var purpose=object(c.get("usage")).get("purpose");
        if(!id(jobId)||Objects.equals(purpose,"teacher_evidence")||reportIntent&&!Objects.equals(purpose,"report_evidence"))return fail("rejected","invalid_job");
        return create(c,credential,"evidence.job",()->{if(!p.authority().job(credential,jobId,c,now()))return fail("rejected","job_not_authorized");return map("kind","service_job","facilityId",b.get("facilityId"),"studentId",b.get("studentId"),"jobId",jobId);},reportIntent);
    });}
    private Map<String,Object> create(Map<String,Object> c,Object credential,String action,Supplier<Map<String,Object>> authorize,
            boolean reportIntent){
        var b=object(c.get("binding"));var use=object(c.get("usage"));var requester=authorize.get();var canonical=capture(credential,action,b);selected(b,use);
        String legacyKey=digest(map("requesterScope",requester,"requestKey",c.get("requestKey")));
        // The selected intent survives a restart with a new job grant. The original requester remains in the audit record.
        String dedupe=reportIntent?reportIntentKey((String)c.get("requestKey"),b,use):legacyKey;
        var r=p.repository().transaction(tx->{String at=now();var prior=tx.findRequest(dedupe);
            if(prior==null&&reportIntent)prior=tx.findRequest(legacyKey);
            if(prior!=null){
            if(!sameBinding(prior.request(),b)||!usage(prior.request()).equals(use))return fail("conflict","request_key_conflict");return prior;}
            var local=tx.getLocal(b);if(local==null)return fail("unavailable","local_metadata_missing");local=EvidenceWire.local(local);localPolicy(local,canonical);
            var reusable=usable(tx,b,at);if(reusable==null&&(!Objects.equals(local.get("localState"),"stored")||compare(local.get("localExpiresAt"),at)<=0))return fail("unavailable","local_source_unavailable");
            String until=deadline(at,p.policy().requestTtlMs());if(reusable==null&&compare(local.get("localExpiresAt"),until)<0)until=(String)local.get("localExpiresAt");
            var request=new LinkedHashMap<>(pick(b,"facilityId","studentId","captureId","deviceId","evidenceId"));request.putAll(map("schemaVersion",1L,"requestId",nextId(),"expectedHash",b.get("contentHash"),"capturedAt",canonical.get("capturedAt"),"captureTimeTrust",canonical.get("captureTimeTrust"),"mimeType",local.get("mimeType"),"byteSize",local.get("byteSize"),"purpose",use.get("purpose"),"targetRef",use.get("targetRef"),"requesterScope",requester,"requestedAt",at,"expiresAt",until,"status","requested","assetId",null));
            var next=new StoredRequest(request,dedupe,p.policy().serverRetentionMs(),p.policy().serverRetentionPolicyVersion());tx.putRequest(next);return next;});
        Runnable reauthorize=()->{if(!authorize.get().equals(requester))fail("rejected","requester_changed");var current=capture(credential,action,b);if(!current.equals(canonical))fail("conflict","capture_metadata_changed");selected(b,use);};
        boolean replacement=reportIntent&&!requester.equals(r.request().get("requesterScope"));
        var asset=p.repository().transaction(tx->r.request().get("assetId")!=null?tx.getAsset((String)r.request().get("assetId")):usable(tx,b,now()));
        if(available(asset,now())&&(!replacement||canReady(r,now())))return link(r,asset,reauthorize).request().request();
        if(replacement){
            // Report-intent access permits completing the existing link, not changing the original grant or deadline.
            reauthorize.run();return r.request();
        }
        if(Objects.equals(r.request().get("status"),"ready"))return fail("unavailable","asset_unavailable");
        reauthorize.run();return p.repository().transaction(tx->{var fresh=required(tx.getRequest((String)r.request().get("requestId")),b);if(expired(fresh,now())){fresh=update(fresh,"expired",null);tx.putRequest(fresh);}return fresh.request();});
    }
    private StoredRequest required(StoredRequest r,Map<String,Object> b){if(r==null||!sameBinding(r.request(),b))return fail("unavailable","request_unavailable");return r;}
    private record Ready(StoredRequest request,StoredAsset asset) {}
    private Ready link(StoredRequest original,StoredAsset a,Runnable reauthorize){
        try(var lease=p.blobs().open(a.blob())){
            lease.verify();reauthorize.run();lease.verify();
            var ready=p.repository().transaction(tx->{String at=now();var r=required(tx.getRequest((String)original.request().get("requestId")),binding(original.request()));var fresh=tx.getAsset((String)a.asset().get("assetId"));
                if(!available(fresh,at)||!fresh.blob().equals(a.blob()))return fail("unavailable","asset_unavailable");if(!canReady(r,at))return fail("unavailable","request_expired");return complete(tx,r,fresh);});
            var fresh=finalReady(ready,a,lease,reauthorize);return new Ready(ready,fresh);
        }
    }
    private StoredAsset finalReady(StoredRequest ready,StoredAsset expected,EvidenceBlobStore.ReadLease lease,Runnable reauthorize){
        reauthorize.run();lease.verify();
        var fresh=p.repository().transaction(tx->{var r=required(tx.getRequest((String)ready.request().get("requestId")),binding(ready.request()));var a=tx.getAsset((String)ready.request().get("assetId"));
            if(!available(a,now())||!a.blob().equals(expected.blob())||!Objects.equals(r.request().get("status"),"ready")||!Objects.equals(r.request().get("assetId"),a.asset().get("assetId")))return fail("unavailable","asset_unavailable");ack(r,a);return a;});
        lease.verify();if(!available(fresh,now()))return fail("unavailable","asset_unavailable");return fresh;
    }
    public Map<String,Object> poll(Object raw,Object credential){return poll(raw,credential,Integer.MAX_VALUE);}
    Map<String,Object> poll(Object raw,Object credential,int batchSize){return run(()->{
        var owner=scopeInput(raw);device(credential,owner);var candidates=p.repository().transaction(tx->tx.listRequests(owner));var result=new ArrayList<Map<String,Object>>();var scheduled=new HashSet<String>();
        for(var candidate:candidates.stream().sorted(Comparator.comparing((StoredRequest x)->(String)x.request().get("requestedAt")).thenComparing(x->(String)x.request().get("requestId"))).toList()){
            var r=candidate.request();if(!scope(r).equals(owner))return fail("unavailable","request_unavailable");if(member(r.get("status"),"ready","expired"))continue;var b=binding(r);String key=digest(b);if(scheduled.contains(key))continue;
            device(credential,owner);capture(credential,"observation.write",b);if(!p.authority().selected(b,usage(r),now()))continue;now();
            var a=p.repository().transaction(tx->usable(tx,b,now()));Runnable auth=()->{device(credential,owner);captureMatches(credential,"observation.write",r);selected(b,usage(r));};
            if(available(a,now())){link(candidate,a,auth);continue;}
            auth.run();var current=p.repository().transaction(tx->{var fresh=required(tx.getRequest((String)r.get("requestId")),b);String at=now();if(member(fresh.request().get("status"),"ready","expired"))return (Map<String,Object>)null;
                var local=tx.getLocal(b);boolean expired=expired(fresh,at),can=!expired&&local!=null&&Objects.equals(local.get("localState"),"stored")&&compare(local.get("localExpiresAt"),at)>0;
                fresh=update(fresh,expired?"expired":can?"waiting_device":"failed",null);tx.putRequest(fresh);return can?fresh.request():null;});
            if(current!=null){result.add(current);scheduled.add(key);if(result.size()==batchSize)break;}
        }
        device(credential,owner);var response=new ArrayList<Map<String,Object>>();for(var r:result){var b=binding(r);capture(credential,"observation.write",b);if(!p.authority().selected(b,usage(r),now()))continue;
            var current=p.repository().transaction(tx->{var fresh=tx.getRequest((String)r.get("requestId"));var local=tx.getLocal(b);String at=now();return fresh!=null&&Objects.equals(fresh.request().get("status"),"waiting_device")&&!expired(fresh,at)&&local!=null&&Objects.equals(local.get("localState"),"stored")&&compare(local.get("localExpiresAt"),at)>0?fresh.request():null;});if(current!=null)response.add(current);}
        String responseAt=now();return response.stream().filter(r->compare(r.get("expiresAt"),responseAt)>0).toList();
    });}
    /** Recover a committed ACK without reading a local file or accepting another upload. */
    public Map<String,Object> receipt(Object scopeValue,String requestId,Object credential){return run(()->{
        var owner=scopeInput(scopeValue);
        if(!id(requestId))return fail("rejected","invalid_request_id");
        device(credential,owner);
        var request=p.repository().transaction(tx->tx.getRequest(requestId));
        if(request==null||!scope(request.request()).equals(owner))return fail("unavailable","request_unavailable");
        var record=request.request();var b=binding(record);var use=usage(record);
        Runnable auth=()->{device(credential,owner);captureMatches(credential,"observation.write",record);selected(b,use);};
        auth.run();
        if(!Objects.equals(record.get("status"),"ready"))
            return expired(request,now())?fail("unavailable","request_expired"):fail("unavailable","receipt_pending");
        var asset=p.repository().transaction(tx->tx.getAsset((String)record.get("assetId")));
        if(!available(asset,now()))return fail("unavailable","asset_unavailable");
        try(var lease=p.blobs().open(asset.blob())){
            return ack(request,finalReady(request,asset,lease,auth));
        }
    });}
    private static boolean matchesContent(byte[] body,Map<String,Object> request){
        if(body.length!=countValue(request.get("byteSize")))return false;
        try{return Objects.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)),request.get("expectedHash"));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException("dependency_failure");}
    }
    public Map<String,Object> upload(Object scopeValue,String requestId,byte[] body,Object credential){return run(()->{
        var owner=scopeInput(scopeValue);if(!id(requestId))return fail("rejected","invalid_request_id");device(credential,owner);
        var r=p.repository().transaction(tx->tx.getRequest(requestId));if(r==null||!scope(r.request()).equals(owner))return fail("unavailable","request_unavailable");var b=binding(r.request());var use=usage(r.request());
        Runnable auth=()->{device(credential,owner);captureMatches(credential,"observation.write",r.request());selected(b,use);};auth.run();
        if(body!=null&&!matchesContent(body,r.request()))return fail("rejected","invalid_image");
        var reusable=p.repository().transaction(tx->r.request().get("assetId")!=null?tx.getAsset((String)r.request().get("assetId")):usable(tx,b,now()));
        if(available(reusable,now())){var ready=link(r,reusable,auth);return ack(ready.request(),ready.asset());}
        if(Objects.equals(r.request().get("status"),"ready"))return fail("unavailable","asset_unavailable");if(expired(r,now()))return fail("unavailable","request_expired");
        auth.run();p.repository().transaction(tx->{var current=required(tx.getRequest(requestId),b);String at=now();if(!canReady(current,at))return fail("unavailable","request_expired");var local=tx.getLocal(b);
            if(local==null||!Objects.equals(local.get("localState"),"stored")||compare(local.get("localExpiresAt"),at)<=0)return fail("unavailable","local_source_unavailable");
            if(body==null||body.length!=countValue(current.request().get("byteSize"))||body.length>p.policy().maxBytesPerFile()
                    ||!p.policy().allowedMimeTypes().contains(current.request().get("mimeType")))return fail("rejected","invalid_image");
            if(!Objects.equals(current.request().get("status"),"ready"))tx.putRequest(update(current,"storing",null));return true;});
        auth.run();if(expired(r,now()))return fail("unavailable","request_expired");
        final EvidenceBlobStore.Descriptor blob;
        try{blob=p.blobs().put(b,(String)r.request().get("mimeType"),body.clone(),r.serverRetentionPolicyVersion(),r.serverRetentionMs());}
        catch(EvidenceBlobStore.Failure error){try{auth.run();p.repository().transaction(tx->{var current=tx.getRequest(requestId);if(current!=null&&!member(current.request().get("status"),"ready","expired"))tx.putRequest(update(current,"failed",null));return true;});}catch(RuntimeException ignored){/* Revoked authority cannot write an error record. */}throw error;}
        if(!blob.binding().equals(b)||blob.byteSize()!=countValue(r.request().get("byteSize"))||!Objects.equals(blob.mimeType(),r.request().get("mimeType")))return fail("conflict","asset_metadata_conflict");
        auth.run();try(var lease=p.blobs().open(blob)){
            lease.verify();auth.run();lease.verify();
            var ready=p.repository().transaction(tx->{String at=now();var current=required(tx.getRequest(requestId),b);if(!canReady(current,at))return fail("unavailable","request_expired");
                var a=usable(tx,b,at);if(a==null){a=new StoredAsset(EvidenceWire.asset(map("schemaVersion",1L,"assetId",nextId(),"facilityId",b.get("facilityId"),"studentId",b.get("studentId"),"deviceId",b.get("deviceId"),"captureId",b.get("captureId"),"evidenceId",b.get("evidenceId"),"contentHash",b.get("contentHash"),"capturedAt",current.request().get("capturedAt"),"captureTimeTrust",current.request().get("captureTimeTrust"),"mimeType",blob.mimeType(),"byteSize",blob.byteSize(),"storedAt",blob.storedAt(),"serverExpiresAt",blob.serverExpiresAt(),"serverRetentionPolicyVersion",blob.serverRetentionPolicyVersion(),"storageStatus","available","usageRefs",List.of(use))),blob);}
                if(!a.blob().equals(blob)||!available(a,at))return fail("unavailable","asset_unavailable");return complete(tx,current,a);});
            var a=p.repository().transaction(tx->tx.getAsset((String)ready.request().get("assetId")));var fresh=finalReady(ready,a,lease,auth);return ack(ready,fresh);
        }
    });}
    public Map<String,Object> read(Object raw,String assetId,Object credential){return run(()->{
        if(!keys(raw,"binding","usage")||!id(assetId))return fail("rejected","invalid_read");var c=command(map("requestKey","read","binding",object(raw).get("binding"),"usage",object(raw).get("usage")));var b=object(c.get("binding"));var use=object(c.get("usage"));
        Runnable auth=()->{access(credential,b,"evidence.read");capture(credential,"evidence.read",b);selected(b,use);};auth.run();
        var a=p.repository().transaction(tx->tx.getAsset(assetId));if(!available(a,now())||!sameBinding(a.asset(),b)||!hasTarget(a,use))return fail("unavailable","asset_unavailable");
        try(var lease=p.blobs().open(a.blob())){byte[] bytes=lease.bytes();auth.run();captureMatches(credential,"evidence.read",a.asset());lease.verify();var fresh=p.repository().transaction(tx->{var next=tx.getAsset(assetId);if(!available(next,now())||!sameBinding(next.asset(),b)||!next.blob().equals(a.blob())||!hasTarget(next,use))return fail("unavailable","asset_unavailable");return next;});
            lease.verify();if(!available(fresh,now())||bytes.length!=countValue(fresh.asset().get("byteSize")))return fail("unavailable","asset_unavailable");return new ReadValue(assetId,(String)fresh.asset().get("mimeType"),bytes.length,(String)fresh.asset().get("serverExpiresAt"),bytes);}
    });}
    private boolean hasTarget(StoredAsset a,Map<String,Object> use){return ((List<?>)a.asset().get("usageRefs")).stream().anyMatch(u->Objects.equals(object(u).get("targetRef"),use.get("targetRef")));}
}
