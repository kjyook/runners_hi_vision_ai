package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.shared.ServiceTime;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Uses original START, historical stream/policy/clock and current server configuration; no per-photo rows. */
final class StudyIntervalAuthority {
    static final class Rejected extends RuntimeException {
        final String reason;
        Rejected(String reason){super(reason);this.reason=reason;}
    }
    static final class ProofPending extends RuntimeException {}
    private static final List<String> RENEWAL_STREAM_KEYS=List.of("accountId","membershipId","membershipValidFrom",
            "registrationRevision","connectionId","connectionAuthVersion","authSessionKeyHash","openingCommandId",
            "openingEventId","openingEventRevision","openingSequence","policyVersion");
    private static final List<String> RENEWAL_BINDING_KEYS=List.of("facilityId","studentId","deviceId","sessionId",
            "sessionRevision","clientInstanceId");
    private final MysqlCaptureStreamRepository streams;
    private final MysqlCapturePlanPolicyRepository policies;
    private final MysqlCaptureClockRepository clocks;
    private final MysqlCapturePlanEventRepository events;
    private final ObservationIntakePolicy intake;
    StudyIntervalAuthority(MysqlCaptureStreamRepository streams,MysqlCapturePlanPolicyRepository policies,
            MysqlCaptureClockRepository clocks,MysqlCapturePlanEventRepository events,ObservationIntakePolicy intake){
        this.streams=streams;this.policies=policies;this.clocks=clocks;this.events=events;this.intake=intake;
    }
    void authorize(SessionBoundTransactions.Context context,Map<String,Object> batch,StudyIntervalPolicyRegistry.Entry entry){
        var scope=object(batch.get("scope"));
        streams.access(context,access->{
            var stream=access.byId((String)scope.get("captureStreamId"));
            require(stream!=null&&Objects.equals(stream.get("accountId"),context.authorization().accountId()),"outside_session");
            var binding=object(stream.get("binding"));
            same(scope,binding,List.of("facilityId","studentId","deviceId","sessionId","captureStreamId"),"outside_session");
            var policy=policies.readPolicy(context,(String)scope.get("captureStreamId"));
            require(policy!=null,"unsupported_policy");CapturePlanPolicyRecords.source(policy,stream);
            var facts=events.byPlan(context,scope);CapturePlanEventCutoff.Committed start=null,stop=null;
            for(var fact:facts){if(Objects.equals(fact.submission().get("kind"),"start"))start=fact;else stop=fact;}
            if(start==null&&batch.containsKey("renewal"))throw new ProofPending();
            require(verified(start),"unverified_time");
            CapturePlanEventAssessment.requireBinding(start.submission(),context.authorization().accountId(),stream);
            require(stop==null||CapturePlanEventWire.samePlan(start.submission(),stop.submission()),"outside_session");
            var sync=object(batch.get("clock")).get("clockSyncId");
            var clock=sync==null?null:clocks.access(context,a->a.bySyncId((String)sync));
            assess(batch,entry,stream,policy,start,stop,access.effectiveEnd(stream),clock,ServiceTime.format(context.now()),intake);
            if(batch.containsKey("renewal"))authorizeRenewal(context,access,batch,stream,policy,start);
            return Boolean.TRUE;
        });
    }
    private void authorizeRenewal(SessionBoundTransactions.Context context,MysqlCaptureStreamRepository.Access access,
            Map<String,Object> batch,Map<String,Object> current,Map<String,Object> currentPolicy,CapturePlanEventCutoff.Committed start){
        var renewal=object(batch.get("renewal"));
        var previous=access.byId((String)renewal.get("previousCaptureStreamId"));
        require(previous!=null,"outside_session");
        same(previous,current,RENEWAL_STREAM_KEYS,"outside_session");
        same(object(previous.get("binding")),object(current.get("binding")),RENEWAL_BINDING_KEYS,"outside_session");
        Long renewedAt=access.automaticRenewalAt(previous,current);
        require(renewedAt!=null,"outside_session");

        var scope=object(batch.get("scope"));
        var facts=events.byPlan(context,map("planId",renewal.get("previousPlanId"),"facilityId",scope.get("facilityId"),
                "studentId",scope.get("studentId"),"deviceId",scope.get("deviceId")));
        CapturePlanEventCutoff.Committed previousStart=null,previousStop=null;
        for(var event:facts){
            CapturePlanEventAssessment.requireBinding(event.submission(),context.authorization().accountId(),previous);
            if(Objects.equals(event.submission().get("kind"),"start"))previousStart=event;else previousStop=event;
        }
        if(previousStart==null||previousStop==null)throw new ProofPending();
        var previousPolicy=policies.readPolicy(context,(String)renewal.get("previousCaptureStreamId"));
        require(previousPolicy!=null,"unsupported_policy");
        CapturePlanPolicyRecords.source(previousPolicy,previous);
        assessRenewal(batch,start,previousStart,previousStop,renewedAt,access.effectiveEnd(previous),
                object(previousPolicy.get("policy")),object(currentPolicy.get("policy")));
    }
    static void assessRenewal(Map<String,Object> batch,CapturePlanEventCutoff.Committed start,
            CapturePlanEventCutoff.Committed previousStart,CapturePlanEventCutoff.Committed previousStop,
            long renewedAt,String previousEnd,Map<String,Object> previousPolicy,Map<String,Object> currentPolicy){
        var renewal=object(batch.get("renewal"));var oldStart=previousStart.submission();var oldStop=previousStop.submission();
        require(verified(previousStart)&&verified(previousStop)&&verified(start)
                &&Objects.equals(oldStop.get("captureEnabled"),Boolean.TRUE)&&Objects.equals(oldStop.get("reason"),"connection_renewed")
                &&CapturePlanEventWire.samePlan(oldStart,oldStop)
                &&Objects.equals(oldStart.get("planId"),renewal.get("previousPlanId"))
                &&Objects.equals(oldStart.get("captureStreamId"),renewal.get("previousCaptureStreamId"))
                &&Objects.equals(previousStop.receipt().get("occurredAt"),renewal.get("previousPlanStoppedAt"))
                &&Objects.equals(start.receipt().get("occurredAt"),object(batch.get("window")).get("start")),"outside_session");
        Object stopAt=previousStop.receipt().get("occurredAt");
        require(compare(previousStart.receipt().get("occurredAt"),stopAt)<=0&&compare(stopAt,previousEnd)<0
                &&ms(stopAt)<renewedAt&&renewedAt<=ms(start.receipt().get("occurredAt")),"outside_session");
        same(oldStart,previousPolicy,List.of("policyReceiptId","settingsVersion","policyHash"),"unsupported_policy");
        same(start.submission(),currentPolicy,List.of("policyReceiptId","settingsVersion","policyHash"),"unsupported_policy");
        require(Objects.equals(previousPolicy.get("settingsVersion"),currentPolicy.get("settingsVersion"))
                &&Objects.equals(previousPolicy.get("policyHash"),currentPolicy.get("policyHash")),"unsupported_policy");
    }
    private static boolean verified(CapturePlanEventCutoff.Committed event){
        return event!=null&&Objects.equals(event.receipt().get("verification"),"verified");
    }
    static void assess(Map<String,Object> batch,StudyIntervalPolicyRegistry.Entry entry,Map<String,Object> stream,
            Map<String,Object> storedPolicy,CapturePlanEventCutoff.Committed start,CapturePlanEventCutoff.Committed stop,
            String streamEnd,Map<String,Object> clock,String receivedAt,ObservationIntakePolicy intake){
        var scope=object(batch.get("scope"));var policy=object(batch.get("policy"));var historical=object(storedPolicy.get("policy"));
        var capture=object(historical.get("capture"));var binding=object(stream.get("binding"));var window=object(batch.get("window"));
        same(scope,historical,List.of("facilityId","studentId","deviceId","sessionId","captureStreamId","policyReceiptId"),"unsupported_policy");
        same(policy,start.submission(),List.of("samplingPolicyVersion","analysisScheduleVersion","cadenceMs"),"unsupported_policy");
        require(Objects.equals(policy.get("samplingPolicyVersion"),capture.get("version"))
                &&Objects.equals(policy.get("analysisScheduleVersion"),capture.get("analysisScheduleVersion"))
                &&numberEqual(policy.get("cadenceMs"),capture.get("cadenceMs"))
                &&Objects.equals(policy.get("aggregationVersion"),entry.report().aggregationPolicy().get("version"))
                &&numberEqual(policy.get("qualityPeriodMinutes"),entry.report().aggregationPolicy().get("periodMinutes")),"unsupported_policy");
        require(Objects.equals(start.submission().get("policyReceiptId"),scope.get("policyReceiptId"))
                &&Objects.equals(start.submission().get("planId"),scope.get("planId"))
                &&Objects.equals(start.receipt().get("verification"),"verified"),"outside_session");
        long anchor=ms(start.receipt().get("occurredAt")),left=ms(window.get("start")),right=ms(window.get("end"));
        long until=Math.min(ms(streamEnd),ms(historical.get("validUntil")));
        if(stop!=null&&Objects.equals(stop.receipt().get("verification"),"verified"))until=Math.min(until,ms(stop.receipt().get("occurredAt")));
        require(left>=anchor&&right<=until&&right<=ms(receivedAt),"outside_session");
        require(clock!=null,"unverified_time");var measurement=object(clock.get("measurement"));var request=object(clock.get("request"));
        same(scope,request,List.of("facilityId","studentId","deviceId","captureStreamId"),"unverified_time");
        require(Objects.equals(clock.get("accountId"),stream.get("accountId"))&&Objects.equals(clock.get("authSessionKeyHash"),stream.get("authSessionKeyHash"))
                &&Objects.equals(clock.get("bindingRevision"),binding.get("bindingRevision"))
                &&Objects.equals(object(batch.get("clock")).get("clockSyncId"),measurement.get("clockSyncId")),"unverified_time");
        var uncertainty=decimal(object(batch.get("clock")).get("clockUncertaintyMs"));
        require(uncertainty.compareTo(BigDecimal.valueOf(intake.maxUncertaintyMs()))<=0,"unverified_time");
        long validFrom=Math.max(ms(binding.get("issuedAt")),Math.max(ms(historical.get("issuedAt")),ms(measurement.get("validFrom"))));
        long validUntil=Math.min(until,ms(measurement.get("validUntil"))),cadence=countValue(policy.get("cadenceMs"));
        long firstOrdinal=Math.max(0,ceil(left-anchor,cadence)),afterOrdinal=Math.max(firstOrdinal,ceil(right-anchor,cadence));
        var coverage=object(batch.get("coverage"));
        require(coverage.get("expectedObservations")!=null&&countValue(coverage.get("expectedObservations"))==afterOrdinal-firstOrdinal,"unsupported_policy");
        if(coverage.containsKey("expectedFirstSlotOrdinal"))
            require(count(coverage.get("expectedFirstSlotOrdinal"),0)&&countValue(coverage.get("expectedFirstSlotOrdinal"))==firstOrdinal,"unsupported_policy");
        var decision=policy.get("model")==null?null:intake.registry().assessModel(policy.get("model"));
        boolean compatible=decision!=null&&Objects.equals(decision.compatibility(),"compatible");
        boolean target=Objects.equals(capture.get("targetScope"),"assigned_study_place");
        var ordinals=new HashSet<Long>();long capturedExpected=0,coveredPresence=0;
        for(var run:records(batch.get("runs"))){
            require(!Boolean.TRUE.equals(run.get("authorizedPhoneStudy")),"unsupported_policy");
            if(run.get("firstSlotOrdinal")==null)continue; // Explicit general/nonanalysis captures never affect analysis coverage.
            long first=countValue(run.get("firstSlotOrdinal")),count=countValue(run.get("count"));
            require(!Boolean.TRUE.equals(run.get("targetEligible"))||target,"unsupported_policy");
            require(!Boolean.TRUE.equals(run.get("compatible"))||compatible,"unsupported_policy");
            require(!Boolean.TRUE.equals(run.get("historyOriginKnown"))||first==0,"unsupported_policy");
            for(long i=0;i<count;i++){
                long ordinal=first+i,time=ms(run.get("firstAt"))+i*countValue(run.get("stepMs")),scheduled;
                try{scheduled=Math.addExact(anchor,Math.multiplyExact(ordinal,cadence));}catch(ArithmeticException invalid){throw new Rejected("unverified_time");}
                require(ordinals.add(ordinal),"unsupported_policy");
                if(Boolean.TRUE.equals(run.get("captured"))){
                    require(time>=scheduled&&time-scheduled<=countValue(capture.get("maxLatenessMs"))+countValue(capture.get("frameTimeoutMs")),"unverified_time");
                    require(BigDecimal.valueOf(time).subtract(uncertainty).compareTo(BigDecimal.valueOf(validFrom))>=0
                            &&BigDecimal.valueOf(time).add(uncertainty).compareTo(BigDecimal.valueOf(validUntil))<0,"unverified_time");
                    var minimum=decimal(measurement.get("uncertaintyMs"))
                            .add(BigDecimal.valueOf(Math.abs(time-ms(measurement.get("estimatedServerAtClientReceive")))).multiply(decimal(measurement.get("maxDriftPpm"))).movePointLeft(6))
                            .add(BigDecimal.valueOf(intake.frameTimingBudgetMs())).add(new BigDecimal("0.5")).setScale(0,RoundingMode.CEILING);
                    require(uncertainty.compareTo(minimum)>=0,"unverified_time");
                    if(ordinal>=firstOrdinal&&ordinal<afterOrdinal){
                        capturedExpected++;
                        if(Objects.equals(run.get("status"),"eligible")&&Boolean.TRUE.equals(run.get("compatible"))&&target){
                            var f=StudyIntervalWire.factors(countValue(run.get("code")));
                            if(member(f.get("person_visible"),"yes","no"))coveredPresence++;
                        }
                    }
                }else require(time==scheduled&&ordinal>=firstOrdinal&&ordinal<afterOrdinal,"unverified_time");
            }
        }
        // The actual capture may fall in the next base bucket. The schedule denominator is
        // independently checked; a neighboring actual-time batch must not be fabricated here.
        require(countValue(coverage.get("expectedCapturedObservations"))==capturedExpected
                &&countValue(coverage.get("coveredPresenceObservations"))==coveredPresence,"unsupported_policy");
    }
    private static long ceil(long a,long b){return a/b+(a%b==0?0:1);}
    private static BigDecimal decimal(Object v){if(!(v instanceof Number n))throw new Rejected("unverified_time");return BigDecimal.valueOf(n.doubleValue());}
    private static boolean numberEqual(Object a,Object b){return a instanceof Number x&&b instanceof Number y&&Double.compare(x.doubleValue(),y.doubleValue())==0;}
    private static void same(Map<String,Object>a,Map<String,Object>b,List<String>keys,String reason){for(String k:keys)require(a.get(k) instanceof Number?numberEqual(a.get(k),b.get(k)):Objects.equals(a.get(k),b.get(k)),reason);}
    private static void require(boolean yes,String reason){if(!yes)throw new Rejected(reason);}
}
