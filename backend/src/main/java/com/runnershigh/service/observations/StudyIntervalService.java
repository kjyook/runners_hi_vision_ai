package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Device calculations become contributions only after current authority and immutable source validation. */
public final class StudyIntervalService {
    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final MysqlStudyIntervalRepository store;
    private final StudyIntervalAuthority authority;
    private final StudyIntervalPolicyRegistry registry;
    private final ObservationModelRegistry models;
    private final StudyRetentionPolicy retention;
    public StudyIntervalService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyIntervalRepository store,
            MysqlCaptureStreamRepository streams,MysqlCapturePlanPolicyRepository policies,MysqlCaptureClockRepository clocks,
            MysqlCapturePlanEventRepository events,ObservationIntakePolicy intake,StudyIntervalPolicyRegistry registry){
        this(transactions, devices, store, streams, policies, clocks, events, intake, registry, StudyRetentionPolicy.disabled());
    }

    public StudyIntervalService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyIntervalRepository store,
            MysqlCaptureStreamRepository streams,MysqlCapturePlanPolicyRepository policies,MysqlCaptureClockRepository clocks,
            MysqlCapturePlanEventRepository events,ObservationIntakePolicy intake,StudyIntervalPolicyRegistry registry,
            StudyRetentionPolicy retention){
        this.retention = Objects.requireNonNull(retention);
        this.transactions=transactions;this.devices=devices;this.store=store;
        this.authority=new StudyIntervalAuthority(streams,policies,clocks,events,intake);this.registry=registry;this.models=intake.registry();
    }
    public Map<String,Object> receive(AccountPrincipal actor,HttpSession session,String proof,Object raw){
        var batch=StudyIntervalWire.batch(raw);var scope=object(batch.get("scope"));
        return transactions.executeConcurrent(actor,session,"observation.write",s(scope,"facilityId"),s(scope,"studentId"),ctx->{
            authorizeDevice(ctx,scope,proof);
            return receiveAuthorized(ctx,batch,false);
        });
    }
    Map<String,Object> receiveAuthorized(SessionBoundTransactions.Context ctx, Map<String,Object> batch, boolean waitForPredecessor) {
        if (retention.detailExpired(s(object(batch.get("period")), "serviceDate"), ctx.now())) {
            return baseError("rejected", "unsupported_policy");
        }
        var retry=store.retry(ctx,batch);if(retry!=null)return retry;
        var entry=registry.forPeriod(object(batch.get("period")));
        if(entry==null)return baseError("rejected","unsupported_policy");
        try{authority.authorize(ctx,batch,entry);}
        catch(StudyIntervalAuthority.ProofPending pending){return baseError("retryable_error","dependency_failure");}
        catch(StudyIntervalAuthority.Rejected bad){return baseError("rejected",bad.reason);}
        catch(CapturePlanEventAssessment.Conflict bad){return baseError("conflict","identity_conflict");}
        var model=object(batch.get("policy")).get("model");
        var modelVersion=model==null?(String)models.document().get("registryVersion"):models.assessModel(model).registryVersion();
        return store.accept(ctx,batch,new MysqlStudyIntervalRepository.Acceptance(entry.report().policyHash(),modelVersion),waitForPredecessor);
    }
    public Map<String,Object> sync(AccountPrincipal actor,HttpSession session,String proof,Object raw){
        var submission=StudyIntervalSyncWire.submission(raw);var batch=object(submission.get("batch"));
        // The base acknowledgement is committed first. Optional cache rejection or a separate dependency failure cannot undo it.
        var base=receive(actor,session,proof,batch);Map<String,Object> recent;
        if(submission.get("recentState")==null)recent=map("status","not_provided");
        else if(!member(base.get("status"),"accepted","duplicate"))recent=map("status","not_processed","reason","batch_not_accepted");
        else {
            try{recent=recent(actor,session,proof,object(submission.get("recentState")),object(batch.get("policy")).get("model"));}
            catch(RuntimeException dependency){recent=map("status","deferred","reason","dependency_failure");}
        }
        return StudyIntervalSyncWire.result(map("schemaVersion",1,"batch",base,"recentState",recent));
    }
    public Map<String,Object> prepare(AccountPrincipal actor,HttpSession session,String proof,Object raw){
        var request=StudyIntervalSyncWire.prepareRequest(raw);
        return transactions.executeConcurrent(actor,session,"observation.write",s(request,"facilityId"),s(request,"studentId"),ctx->{
            authorizeDevice(ctx,request,proof);
            var entry=registry.current(s(request,"facilityId"),ServiceTime.format(ctx.now()));
            if(entry==null)return StudyIntervalSyncWire.prepareResult(map("status","rejected","reason","policy_unavailable"));
            var policy=preparePolicy(request,entry,request.get("model"));
            var sources=recentSources(store.latest(ctx,entry.report().period(),s(request,"studentId")),null);
            try{return StudyIntervalSyncWire.prepareResult(map("status","ready","policy",policy,"policyHash",StudyIntervalSyncWire.policyHash(policy),
                    "sources",sources.stream().map(v->map("batch",v.body(),"receipt",v.receipt())).toList()));}
            catch(ObservationFailure capacity){return StudyIntervalSyncWire.prepareResult(map("status","retryable_error","reason","capacity_exceeded"));}
        });
    }
    private Map<String,Object> recent(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object> snapshot,Object model){
        var scope=object(snapshot.get("scope"));
        return transactions.executeConcurrent(actor,session,"observation.write",s(scope,"facilityId"),s(scope,"studentId"),ctx->{
            authorizeDevice(ctx,scope,proof);
            return recentAuthorized(ctx,snapshot,model);
        });
    }
    Map<String,Object> recentAuthorized(SessionBoundTransactions.Context ctx,Map<String,Object> snapshot,Object model){
        var scope=object(snapshot.get("scope"));
        if (retention.detailExpired(s(object(snapshot.get("period")), "serviceDate"), ctx.now())) {
            return recentError("rejected", "policy_mismatch");
        }
        var retry=store.retryRecent(ctx,snapshot);if(retry!=null)return retry;
        var entry=registry.forPeriod(object(snapshot.get("period")));
        if(entry==null)return recentError("deferred","policy_unavailable");
        var policy=preparePolicy(scope,entry,model);String expected=StudyIntervalSyncWire.policyHash(policy);
        if(!expected.equals(snapshot.get("policyHash")))return recentError("rejected","policy_mismatch");
        if(ms(snapshot.get("asOf"))>ctx.now().toEpochMilli())return recentError("rejected","source_conflict");
        var sources=recentSources(store.latest(ctx,entry.report().period(),s(scope,"studentId")),s(snapshot,"asOf"));
        if(sources.isEmpty())return recentError("deferred","sources_unavailable");
        var actualRefs=sources.stream().map(v->map("intervalId",v.body().get("intervalId"),"revision",v.body().get("revision"),
                "batchId",v.body().get("batchId"),"contentHash",v.contentHash())).toList();
        var claimedRefs=new HashMap<String,Map<String,Object>>();
        for(var ref:records(snapshot.get("sourceRefs")))claimedRefs.put(s(ref,"intervalId"),ref);
        boolean unavailable=actualRefs.size()<claimedRefs.size();
        for(var actual:actualRefs){
            var claimed=claimedRefs.get(s(actual,"intervalId"));
            if(claimed==null)return recentError("rejected","source_conflict");
            // An earlier packet or revision may still be in the device outbox. Never make
            // that recoverable dependency a permanent cache rejection after committing the base.
            if(countValue(actual.get("revision"))<countValue(claimed.get("revision"))){unavailable=true;continue;}
            if(!canonical(actual).equals(canonical(claimed)))return recentError("rejected","source_conflict");
        }
        if(unavailable)return recentError("deferred","sources_unavailable");
        var inputs=sources.stream().map(v->map("batch",v.body(),"contentHash",v.contentHash())).toList();
        if(!StudyIntervalSyncWire.claimMatches(snapshot,inputs,policy.get("recentAnalysisPolicy"),expected))return recentError("rejected","claim_mismatch");
        return store.acceptRecent(ctx,snapshot);
    }
    private Map<String,Object> preparePolicy(Map<String,Object> scope,StudyIntervalPolicyRegistry.Entry entry,Object model){
        var decision=model==null?new ObservationModelRegistry.Decision((String)models.document().get("registryVersion"),"unverified"):models.assessModel(model);
        var analysis=new LinkedHashMap<>(entry.recentAnalysisPolicy());
        if(!Objects.equals(decision.compatibility(),"compatible"))analysis.put("qualityApproved",false);
        return StudyIntervalSyncWire.preparePolicy(map("scope",pick(scope,"facilityId","studentId","deviceId"),"period",entry.report().period(),
                "aggregationVersion",entry.report().aggregationPolicy().get("version"),"qualityPeriodMinutes",entry.report().aggregationPolicy().get("periodMinutes"),
                "recentAnalysisPolicy",analysis,"modelRegistryVersion",decision.registryVersion(),"model",model,"modelCompatibility",decision.compatibility()));
    }
    static List<MysqlStudyIntervalRepository.Stored> recentSources(List<MysqlStudyIntervalRepository.Stored> all,String asOf){
        if(all.isEmpty())return List.of();
        long end=asOf==null?all.stream().mapToLong(v->ms(object(v.body().get("window")).get("end"))).max().orElseThrow():ms(asOf);
        long day=ms(object(all.getFirst().body().get("period")).get("start"));long bucket=(end-day-1)/StudyIntervalWire.INTERVAL_MS;
        long from=day+Math.max(0,bucket-1)*StudyIntervalWire.INTERVAL_MS;
        return all.stream().filter(v->{var w=object(v.body().get("window"));return ms(w.get("start"))>=from&&ms(w.get("end"))<=end;})
                .sorted(Comparator.comparing(v->s(v.body(),"intervalId"))).toList();
    }
    void authorizeDevice(SessionBoundTransactions.Context ctx,Map<String,Object> scope,String proof){devices.authorizeObservation(ctx,s(scope,"facilityId"),s(scope,"studentId"),s(scope,"deviceId"),proof);}
    private static Map<String,Object> baseError(String status,String reason){return StudyIntervalWire.result(map("status",status,"reason",reason));}
    private static Map<String,Object> recentError(String status,String reason){return StudyIntervalSyncWire.recentResult(map("status",status,"reason",reason));}
    private static String s(Map<String,Object> m,String k){return (String)m.get(k);}
}
