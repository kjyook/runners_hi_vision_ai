package com.runnershigh.service.evidence;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.observations.ObservationWire;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.security.access.AccessDeniedException;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Request-bound application adapter. Deliberately not a Spring bean: genuine selection and policy
 * providers must be installed before an HTTP controller can expose it. Never holds a DB transaction
 * across kernel file operations; every metadata phase opens a fresh current-session boundary.
 */
public final class SessionEvidenceService {
    // Bound the JSON reply to the browser client's response budget even for maximum-length IDs.
    private static final int POLL_BATCH_SIZE=24;
    interface Boundary {
        <T>T execute(AccountPrincipal actor,HttpSession session,String proof,String action,Map<String,Object> scope,Function<Access,T> operation);
    }
    interface Access {
        String accountId(); String now();
        Map<String,Object> capture(Map<String,Object> binding);
        boolean selected(Map<String,Object> binding,Map<String,Object> usage);
        <T>T metadata(Function<EvidenceRepository.Transaction,T> operation);
        void beforeCommit(Runnable validator);
    }
    private final Boundary boundary;
    private final Clock clock;
    public SessionEvidenceService(SessionBoundTransactions transactions,DeviceService devices,
            MysqlObservationRepository observations,MysqlEvidenceRepository evidence,Clock clock,EvidenceSelectionAuthority selections) {
        Objects.requireNonNull(transactions);Objects.requireNonNull(devices);Objects.requireNonNull(observations);
        Objects.requireNonNull(evidence);Objects.requireNonNull(selections);this.clock=Objects.requireNonNull(clock);
        boundary=new Boundary(){
            public <T>T execute(AccountPrincipal actor,HttpSession session,String proof,String action,Map<String,Object> scope,Function<Access,T> operation){
                return transactions.execute(actor,session,action,text(scope,"facilityId"),text(scope,"studentId"),ctx->{
                    requireScope(ctx.authorization().scope(),scope);
                    if(action.equals("observation.write")){
                        var device=devices.authorizeObservation(ctx,text(scope,"facilityId"),text(scope,"studentId"),text(scope,"deviceId"),proof);
                        require(Objects.equals(device.accountId(),ctx.authorization().accountId()));
                    }else require(action.equals("evidence.read"));
                    return operation.apply(new Access(){
                        public String accountId(){return ctx.authorization().accountId();}
                        public String now(){return ServiceTime.format(ctx.now());}
                        public Map<String,Object> capture(Map<String,Object> b){
                            sameScope(scope,b);requireScope(ctx.authorization().scope(),b);
                            return observations.asOf(text(b,"facilityId"),text(b,"studentId"),text(b,"captureId"),now(),null).capture();
                        }
                        public boolean selected(Map<String,Object>b,Map<String,Object>u){sameScope(scope,b);return selections.selected(ctx,b,u);}
                        public <T>T metadata(Function<EvidenceRepository.Transaction,T> f){return evidence.access(ctx,f);}
                        public void beforeCommit(Runnable validator){ctx.beforeCommit(validator);}
                    });
                });
            }
        };
    }
    /** Package seam tests application orchestration; does not claim actual session/SQL execution. */
    SessionEvidenceService(Boundary boundary,Clock clock){this.boundary=Objects.requireNonNull(boundary);this.clock=Objects.requireNonNull(clock);}
    private static void require(boolean condition){if(!condition)throw new AccessDeniedException("forbidden");}
    private static String text(Map<String,Object>m,String key){Object v=m.get(key);require(v instanceof String);return (String)v;}
    private static Map<String,Object> owner(Map<String,Object>v){var scope=pick(v,"facilityId","studentId","deviceId");require(scope.size()==3&&scope.values().stream().allMatch(com.runnershigh.service.observations.ObservationValues::id));return copy(scope);}
    private static void sameScope(Map<String,Object>scope,Map<String,Object>v){require(owner(v).equals(scope));}
    private static void requireScope(AccessDecision.AccessScope grant,Map<String,Object>scope){
        if(grant instanceof AccessDecision.FacilityScope facility)require(facility.facilityId().equals(scope.get("facilityId")));
        else if(grant instanceof AccessDecision.StudentsScope students)require(students.facilityId().equals(scope.get("facilityId"))&&students.studentIds().contains(scope.get("studentId")));
        else require(false);
    }
    private static Map<String,Object> binding(Map<String,Object>v){var b=new LinkedHashMap<>(pick(v,"facilityId","studentId","deviceId","captureId","evidenceId"));b.put("contentHash",v.containsKey("expectedHash")?v.get("expectedHash"):v.get("contentHash"));return EvidenceWire.binding(b);}
    private static Map<String,Object> usage(Map<String,Object>v){return EvidenceWire.usage(pick(v,"purpose","targetRef"));}
    private static Map<String,Object> canonical(Access access,Map<String,Object>b){
        var record=ObservationWire.storedCapture(access.capture(b));var s=object(record.get("submission"));
        require(Objects.equals(record.get("associationStatus"),"matched")&&Objects.equals(s.get("captureId"),b.get("captureId"))&&owner(s).equals(owner(b))&&s.get("imageRef")!=null);
        var image=object(s.get("imageRef"));require(Objects.equals(image.get("evidenceId"),b.get("evidenceId"))&&Objects.equals(image.get("contentHash"),b.get("contentHash")));
        return map("capturedAt",s.get("capturedAt"),"captureTimeTrust",record.get("timeTrust"));
    }
    private static void watch(Access access,Map<String,Object> record,Map<String,Object> use,boolean local){
        var b=binding(record);var expected=canonical(access,b);
        if(record.containsKey("capturedAt"))require(Objects.equals(record.get("capturedAt"),expected.get("capturedAt"))
                &&(local?!Objects.equals(record.get("captureTimeTrust"),"verified")||Objects.equals(expected.get("captureTimeTrust"),"verified")
                   :Objects.equals(record.get("captureTimeTrust"),expected.get("captureTimeTrust"))));
        if(use!=null)require(access.selected(b,use));
        access.beforeCommit(()->{require(canonical(access,b).equals(expected));if(use!=null)require(access.selected(b,use));});
    }
    private final class Request {
        final AccountPrincipal actor;final HttpSession session;final String proof,action;final Map<String,Object> scope;final Object credential=new Object();final Map<String,Object> fixedUse;String denial;
        Request(AccountPrincipal actor,HttpSession session,String proof,String action,Map<String,Object>scope,Map<String,Object>fixedUse){
            this.actor=Objects.requireNonNull(actor);this.session=Objects.requireNonNull(session);this.proof=proof;this.action=action;this.scope=owner(scope);this.fixedUse=fixedUse;
        }
        <T>T execute(Function<Access,T> f){
            try{return boundary.execute(actor,session,proof,action,scope,f);}
            catch(org.springframework.security.core.AuthenticationException failure){denial="unauthenticated";throw failure;}
            catch(AccessDeniedException failure){denial="not_authorized";throw failure;}
            catch(com.runnershigh.service.devices.DeviceFailure failure){if(failure.status()==401)denial="unauthenticated";else if(failure.status()==403)denial="device_not_authorized";throw failure;}
        }
        Map<String,Object> finish(Map<String,Object> result){return denial!=null?map("status","rejected","reason",denial):result;}
        void credential(Object supplied,String requested,Map<String,Object>v){require(supplied==credential&&requested.equals(action));sameScope(scope,v);}
        EvidenceAcquisitionKernel kernel(EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids){
            Objects.requireNonNull(policy);Objects.requireNonNull(blobs);Objects.requireNonNull(ids);
            var auth=new EvidenceAcquisitionKernel.Authority(){
                public String access(Object c,String a,Map<String,Object>s,String at){credential(c,a,s);return execute(Access::accountId);}
                public boolean device(Object c,Map<String,Object>s,String account,String at){credential(c,"observation.write",s);return execute(a->Objects.equals(a.accountId(),account));}
                public Map<String,Object> capture(Object c,String a,Map<String,Object>b,String at){credential(c,a,b);return execute(access->{watch(access,b,null,true);return ObservationWire.storedCapture(access.capture(b));});}
                public boolean selected(Map<String,Object>b,Map<String,Object>u,String at){sameScope(scope,b);var use=EvidenceWire.usage(u);return execute(a->{boolean yes=a.selected(b,use);if(yes)watch(a,b,use,true);return yes;});}
                public boolean job(Object c,String job,Map<String,Object>command,String at){return false;}
            };
            EvidenceRepository repository=new EvidenceRepository(){public <T>T transaction(Function<Transaction,T>operation){return execute(a->a.metadata(tx->operation.apply(guarded(a,tx))));}};
            return new EvidenceAcquisitionKernel(new EvidenceAcquisitionKernel.Ports(clock,auth,repository,blobs,policy,ids));
        }
        EvidenceRepository.Transaction guarded(Access a,EvidenceRepository.Transaction tx){return new EvidenceRepository.Transaction(){
            void row(Map<String,Object>r,Map<String,Object>u,boolean local){sameScope(scope,r);watch(a,r,u,local);}
            public Map<String,Object> getLocal(Map<String,Object>b){sameScope(scope,b);watch(a,b,null,true);var r=tx.getLocal(b);if(r!=null)row(r,null,true);return r;}
            public void putLocal(Map<String,Object>r){require(action.equals("observation.write"));row(r,null,true);tx.putLocal(r);}
            public EvidenceRepository.StoredRequest getRequest(String id){var r=tx.getRequest(id);if(r!=null)row(r.request(),usage(r.request()),false);return r;}
            public EvidenceRepository.StoredRequest findRequest(String key){var r=tx.findRequest(key);if(r!=null)row(r.request(),usage(r.request()),false);return r;}
            public List<EvidenceRepository.StoredRequest> listRequests(Map<String,Object>s){sameScope(scope,s);var rows=tx.listRequests(s);for(var r:rows)sameScope(scope,r.request());return rows;}
            public void putRequest(EvidenceRepository.StoredRequest r){row(r.request(),usage(r.request()),false);tx.putRequest(r);}
            public EvidenceRepository.StoredAsset getAsset(String id){var r=tx.getAsset(id);if(r!=null)row(r.asset(),fixedUse,false);return r;}
            public List<EvidenceRepository.StoredAsset> listAssets(Map<String,Object>b){sameScope(scope,b);watch(a,b,fixedUse,true);var rows=tx.listAssets(b);for(var r:rows)row(r.asset(),fixedUse,false);return rows;}
            public void putAsset(EvidenceRepository.StoredAsset r){
                row(r.asset(),fixedUse,false);var prior=tx.getAsset(text(r.asset(),"assetId"));
                List<?> old=prior==null?List.of():(List<?>)prior.asset().get("usageRefs");
                for(Object raw:(List<?>)r.asset().get("usageRefs"))if(!old.contains(raw))row(r.asset(),EvidenceWire.usage(raw),false);
                tx.putAsset(r);
            }
        };}
    }
    private Map<String,Object> safe(Supplier<Map<String,Object>> operation){try{return operation.get();}catch(org.springframework.security.core.AuthenticationException denied){return map("status","rejected","reason","unauthenticated");}catch(AccessDeniedException denied){return map("status","rejected","reason","not_authorized");}catch(com.runnershigh.service.devices.DeviceFailure denied){return denied.status()==401?map("status","rejected","reason","unauthenticated"):denied.status()==403?map("status","rejected","reason","device_not_authorized"):map("status","retryable_error","reason","dependency_failure");}catch(com.runnershigh.service.observations.ObservationFailure invalid){return map("status","rejected","reason","invalid_payload");}catch(RuntimeException failed){return map("status","retryable_error","reason","dependency_failure");}}
    /** Resolve facility configuration only under the current student and device authority. */
    EvidencePolicy policyForStudent(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object> scope,
            Function<String,EvidencePolicy> policies){
        var request=new Request(actor,session,proof,"observation.write",scope,null);
        return request.execute(access->policies.apply(text(request.scope,"facilityId")));
    }
    public Map<String,Object> registerLocal(AccountPrincipal actor,HttpSession session,String proof,Object raw,EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids){return safe(()->{var value=EvidenceWire.local(raw);var r=new Request(actor,session,proof,"observation.write",value,null);return r.finish(r.kernel(policy,blobs,ids).registerLocal(value,r.credential));});}
    public Map<String,Object> poll(AccountPrincipal actor,HttpSession session,String proof,Object rawScope,EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids){return safe(()->{require(keys(rawScope,"facilityId","studentId","deviceId"));var scope=owner(object(rawScope));var r=new Request(actor,session,proof,"observation.write",scope,null);return r.finish(r.kernel(policy,blobs,ids).poll(scope,r.credential,POLL_BATCH_SIZE));});}
    public Map<String,Object> receipt(AccountPrincipal actor,HttpSession session,String proof,Object rawScope,String requestId,EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids){return safe(()->{
        require(keys(rawScope,"facilityId","studentId","deviceId"));
        var r=new Request(actor,session,proof,"observation.write",owner(object(rawScope)),null);
        return r.finish(r.kernel(policy,blobs,ids).receipt(r.scope,requestId,r.credential));
    });}
    public Map<String,Object> upload(AccountPrincipal actor,HttpSession session,String proof,Object rawScope,String requestId,byte[]body,EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids){return safe(()->{require(keys(rawScope,"facilityId","studentId","deviceId"));var r=new Request(actor,session,proof,"observation.write",owner(object(rawScope)),null);return r.finish(r.kernel(policy,blobs,ids).upload(r.scope,requestId,body,r.credential));});}
    public Map<String,Object> createForTeacher(AccountPrincipal actor,HttpSession session,Object raw,EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids){return safe(()->{var c=EvidenceWire.selection(raw);var r=new Request(actor,session,null,"evidence.read",object(c.get("binding")),object(c.get("usage")));return r.finish(r.kernel(policy,blobs,ids).createForTeacher(c,r.credential));});}
    public Map<String,Object> read(AccountPrincipal actor,HttpSession session,Object raw,String assetId,EvidencePolicy policy,EvidenceBlobStore blobs,Supplier<String>ids){return safe(()->{require(keys(raw,"binding","usage"));var value=object(raw);var b=EvidenceWire.binding(value.get("binding"));var u=EvidenceWire.usage(value.get("usage"));var r=new Request(actor,session,null,"evidence.read",b,u);return r.finish(r.kernel(policy,blobs,ids).read(map("binding",b,"usage",u),assetId,r.credential));});}
    /** Admission metadata only, before binary body consumption. Upload rechecks all conditions again. */
    public Map<String,Object> authorizeUpload(AccountPrincipal actor,HttpSession session,String proof,Object rawScope,String requestId,EvidencePolicy policy){return safe(()->{
        require(keys(rawScope,"facilityId","studentId","deviceId")&&id(requestId));Objects.requireNonNull(policy);
        var r=new Request(actor,session,proof,"observation.write",owner(object(rawScope)),null);
        return r.execute(a->a.metadata(tx->{var guarded=r.guarded(a,tx);var stored=guarded.getRequest(requestId);require(stored!=null);var request=stored.request();sameScope(r.scope,request);
            if(Objects.equals(request.get("status"),"ready"))return map("status","conflict","reason","receipt_available");
            if(Objects.equals(request.get("status"),"expired")||compare(request.get("expiresAt"),a.now())<=0)
                return map("status","unavailable","reason","request_expired");
            require(countValue(request.get("byteSize"))<=policy.maxBytesPerFile()&&policy.allowedMimeTypes().contains(request.get("mimeType")));
            var local=guarded.getLocal(binding(request));
            if(local==null||!Objects.equals(local.get("localState"),"stored")||compare(local.get("localExpiresAt"),a.now())<=0)
                return map("status","unavailable","reason","local_source_unavailable");
            a.beforeCommit(()->require(compare(request.get("expiresAt"),a.now())>0&&compare(local.get("localExpiresAt"),a.now())>0));
            return map("status","ok","value",request);
        }));
    });}
}
