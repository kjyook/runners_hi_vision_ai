package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.manifestHash;

/** Server-owned policy companion preparation. Explicit construction only: no route/bean/job.
 * It records policy provenance, not a running plan or proof of student attention/continuity. */
public final class CapturePlanPolicyService {
    record Source(Map<String,Object> stored,Map<String,Object> facts,String effectiveEnd){Source{stored=CaptureStreamRecords.stored(stored);facts=copy(facts);}}
    interface Access {
        String accountId();String sessionHash();String now();Source source(String stream);
        Map<String,Object> policy(String stream);Map<String,Object> request(String id);
        void putPolicy(Map<String,Object> record);void putRequest(Map<String,Object> record);
        void device();void beforeCommit(Runnable validator);
    }
    interface Boundary {<T>T execute(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object>query,Function<Access,T> operation);}
    private final Boundary boundary;
    private final Supplier<StudentCaptureSettingsRegistry> settings;
    private final Supplier<String> ids;
    public CapturePlanPolicyService(SessionBoundTransactions transactions,DeviceService devices,MysqlCaptureStreamRepository streams,
            MysqlCapturePlanPolicyRepository repository,Supplier<StudentCaptureSettingsRegistry> settings,Supplier<String> ids){
        Objects.requireNonNull(transactions);Objects.requireNonNull(devices);Objects.requireNonNull(streams);Objects.requireNonNull(repository);this.settings=Objects.requireNonNull(settings);this.ids=Objects.requireNonNull(ids);
        boundary=new Boundary(){public <T>T execute(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object>q,Function<Access,T>f){
            return transactions.execute(actor,session,"observation.write",text(q,"facilityId"),text(q,"studentId"),ctx->{
                Runnable device=()->devices.authorizeObservation(ctx,text(q,"facilityId"),text(q,"studentId"),text(q,"deviceId"),proof);device.run();
                return f.apply(new Access(){
                    public String accountId(){return ctx.authorization().accountId();}public String sessionHash(){return ctx.sessionKeyHash();}public String now(){return ServiceTime.format(ctx.now());}
                    public Source source(String id){return streams.access(ctx,a->{var stored=a.byId(id);if(stored==null)return null;return new Source(stored,a.facts(object(stored.get("request"))),a.effectiveEnd(stored));});}
                    public Map<String,Object> policy(String stream){return repository.access(ctx,a->a.getPolicy(stream));}
                    public Map<String,Object> request(String id){return repository.access(ctx,a->a.getRequest(id));}
                    public void putPolicy(Map<String,Object>record){repository.access(ctx,a->{a.putPolicy(record);return null;});}
                    public void putRequest(Map<String,Object>record){repository.access(ctx,a->{a.putRequest(record);return null;});}
                    public void device(){devices.verifyObservation(ctx,text(q,"facilityId"),text(q,"studentId"),text(q,"deviceId"),proof);}public void beforeCommit(Runnable validator){ctx.beforeCommit(validator);}
                });
            });
        }};
    }
    /** Pure orchestration test seam, never a public DTO authority mechanism. */
    CapturePlanPolicyService(Boundary boundary,Supplier<StudentCaptureSettingsRegistry>settings,Supplier<String>ids){this.boundary=Objects.requireNonNull(boundary);this.settings=Objects.requireNonNull(settings);this.ids=Objects.requireNonNull(ids);}
    private static void require(boolean yes){if(!yes)throw new IllegalStateException("capture_plan_policy_unavailable");}
    private static String text(Map<String,Object>v,String k){Object value=v.get(k);require(value instanceof String);return (String)value;}
    private static Map<String,Object> result(String status,Map<String,Object>q,String reason){return CapturePlanPolicyWire.result(map("status",status,"requestId",q.get("requestId"),"reason",reason));}
    private static void scope(Access a,Map<String,Object>q,Source source){
        require(source!=null&&Objects.equals(a.accountId(),source.stored().get("accountId")));var binding=object(source.stored().get("binding"));
        for(String key:new String[]{"facilityId","studentId","deviceId","captureStreamId"})require(Objects.equals(q.get(key),binding.get(key)));
    }
    private static boolean usable(Access a,Map<String,Object>q,Source s){return usable(a,q,s,a.now());}
    private static boolean usable(Access a,Map<String,Object>q,Source s,String observed){scope(a,q,s);return CaptureStreamService.usable(s.stored(),object(s.stored().get("request")),s.facts(),s.effectiveEnd(),observed,a.sessionHash());}
    private String nextId(){String id=ids.get();require(id(id));return id;}
    private record Configuration(String version,Map<String,Object> facility){}
    private Configuration configuration(String facility){var current=Objects.requireNonNull(settings.get());var value=current.select(facility);return value==null?null:new Configuration(current.version(),StudentCaptureSettingsWire.facility(value));}
    private Map<String,Object> issue(Access a,Source s,Configuration config){
        var b=object(s.stored().get("binding"));var capture=StudentCaptureSettingsWire.samplingPolicy(config.facility().get("capture"));String at=a.now();require(compare(at,b.get("validUntil"))<0);
        var policy=new LinkedHashMap<>(pick(b,"facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId","captureStreamId","bindingRevision"));
        policy.putAll(map("schemaVersion",1L,"policyReceiptId",nextId(),"settingsVersion",config.version(),"capture",capture,"policyHash",manifestHash(capture),"issuedAt",at,"validUntil",b.get("validUntil")));
        return CapturePlanPolicyRecords.policy(map("policy",CapturePlanPolicyWire.policy(policy),"accountId",a.accountId(),"authSessionKeyHash",a.sessionHash(),"streamRecordHash",manifestHash(s.stored())));
    }
    private static Map<String,Object> ready(Map<String,Object>q,Map<String,Object>policy,String observed,boolean usable){require(compare(observed,object(policy.get("policy")).get("issuedAt"))>=0);return CapturePlanPolicyWire.result(map("status","ready","requestId",q.get("requestId"),"policy",policy.get("policy"),"observedAt",observed,"usable",usable));}
    private void watch(Access a,Map<String,Object>q,Map<String,Object>savedPolicy,Map<String,Object>savedRequest,boolean mustBeUsable,Configuration issuedConfig){
        a.beforeCommit(()->{
            a.device();var source=a.source(text(q,"captureStreamId"));scope(a,q,source);CapturePlanPolicyRecords.source(savedPolicy,source.stored());
            require(savedPolicy.equals(a.policy(text(q,"captureStreamId")))&&savedRequest.equals(a.request(text(q,"requestId"))));CapturePlanPolicyRecords.link(savedRequest,savedPolicy);
            if(mustBeUsable)require(usable(a,q,source));
            if(issuedConfig!=null)require(issuedConfig.equals(configuration(text(q,"facilityId"))));
        });
    }
    public Map<String,Object> prepare(AccountPrincipal actor,HttpSession session,String proof,Object input){
        var q=CapturePlanPolicyWire.request(input);
        try{return boundary.execute(actor,session,proof,q,a->{
            var prior=a.request(text(q,"requestId"));if(prior!=null){prior=CapturePlanPolicyRecords.request(prior);if(!Objects.equals(prior.get("request"),q))return result("conflict",q,"idempotency_conflict");require(compare(prior.get("receivedAt"),a.now())<=0);
                var p=a.policy(text(q,"captureStreamId"));require(p!=null);p=CapturePlanPolicyRecords.policy(p);CapturePlanPolicyRecords.link(prior,p);var s=a.source(text(q,"captureStreamId"));scope(a,q,s);CapturePlanPolicyRecords.source(p,s.stored());String observed=a.now();boolean usable=usable(a,q,s,observed);
                watch(a,q,p,prior,false,null);return ready(q,p,observed,usable);
            }
            var source=a.source(text(q,"captureStreamId"));if(source==null||!usable(a,q,source))return result("rejected",q,"stream_unavailable");
            var p=a.policy(text(q,"captureStreamId"));Configuration config=null;if(p==null){config=configuration(text(q,"facilityId"));if(config==null)return result("unavailable",q,"settings_not_configured");p=issue(a,source,config);a.putPolicy(p);}else p=CapturePlanPolicyRecords.policy(p);
            CapturePlanPolicyRecords.source(p,source.stored());var r=CapturePlanPolicyRecords.request(map("accountId",a.accountId(),"authSessionKeyHash",a.sessionHash(),"request",q,"policyReceiptId",object(p.get("policy")).get("policyReceiptId"),"receivedAt",a.now()));CapturePlanPolicyRecords.link(r,p);a.putRequest(r);
            watch(a,q,p,r,true,config);String observed=a.now();return ready(q,p,observed,usable(a,q,source,observed));
        });}
        catch(MysqlCapturePlanPolicyRepository.CapacityExceeded full){return result("retryable_error",q,"capacity_exceeded");}
        catch(org.springframework.security.core.AuthenticationException|org.springframework.security.access.AccessDeniedException denied){throw denied;}
        catch(com.runnershigh.service.devices.DeviceFailure denied){throw denied;}
        catch(RuntimeException failed){return result("retryable_error",q,"dependency_failure");}
    }
}
