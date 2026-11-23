package com.runnershigh.service.evidence;

import java.util.*;
import com.runnershigh.service.intervals.StudyIntervalAggregation;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.observations.StudyIntervalPolicyRegistry;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Recomputes episode/quality from acknowledged compact sources, never a client finding or a lone image. */
public final class IntervalEvidenceAuthority {
    private IntervalEvidenceAuthority(){}
    public record Candidate(Map<String,Object> value,Map<String,Object> source,String serviceDate,long timeBucket,String policyVersion) {
        public Candidate{value=copy(value);source=IntervalEvidenceWire.source(source);}
    }
    public static List<Candidate> candidates(List<MysqlStudyIntervalRepository.Stored> sources,Map<String,Object> requestedSource,
            Map<String,Object> scope,StudyIntervalPolicyRegistry.Entry entry){
        var exact=sources.stream().filter(s->canonical(s.receipt()).equals(canonical(map("schemaVersion",1,"intervalId",requestedSource.get("intervalId"),"revision",requestedSource.get("revision"),"batchId",requestedSource.get("batchId"),"contentHash",requestedSource.get("contentHash"),"receivedAt",s.receipt().get("receivedAt"))))).toList();
        if(exact.size()!=1)return List.of();var source=exact.getFirst();var batch=source.body();
        if(!pick(object(batch.get("scope")),"facilityId","studentId","deviceId").equals(scope)||!source.acceptance().serverPolicyHash().equals(entry.report().policyHash()))return List.of();
        // All inputs were accepted with this configured policy; no independent claim about model accuracy.
        if(sources.stream().anyMatch(s->!s.acceptance().serverPolicyHash().equals(entry.report().policyHash())))return List.of();
        var merged=StudyIntervalAggregation.mergeForEvidence(sources.stream().map(MysqlStudyIntervalRepository.Stored::body).toList(),entry.recentAnalysisPolicy());
        if(!Objects.equals(merged.get("quality"),"sufficient"))return List.of();
        var attention=entry.recentAnalysisPolicy().get("attention");if(attention==null)return List.of();
        var out=new ArrayList<Candidate>();
        for(var candidate:records(batch.get("candidates"))){
            var episodes=records(merged.get("episodes")).stream().filter(e->Objects.equals(e.get("episodeKey"),candidate.get("episodeKey"))&&Objects.equals(e.get("reason"),candidate.get("reason"))&&Objects.equals(e.get("status"),"candidate")&&countValue(e.get("observationCount"))>=2&&compare(candidate.get("capturedAt"),e.get("firstObservedAt"))>=0&&compare(candidate.get("capturedAt"),e.get("lastObservedAt"))<=0).toList();
            if(episodes.size()!=1||!matchesCapture(batch,candidate))continue;
            var period=object(batch.get("period"));long bucket=(ms(candidate.get("capturedAt"))-ms(period.get("start")))/StudyIntervalWire.INTERVAL_MS;
            var selected=new LinkedHashMap<>(candidate);selected.putAll(scope);out.add(new Candidate(selected,requestedSource,(String)period.get("serviceDate"),bucket,(String)object(attention).get("version")));
        }
        return List.copyOf(out);
    }
    static boolean matchesCapture(Map<String,Object> batch,Map<String,Object> candidate){
        long at=ms(candidate.get("capturedAt"));
        for(var run:records(batch.get("runs"))){long start=ms(run.get("firstAt")),step=countValue(run.get("stepMs")),count=countValue(run.get("count"));
            if(at<start||at>ms(StudyIntervalWire.lastAt(run))||count>1&&(step==0||(at-start)%step!=0))continue;
            if(!Boolean.TRUE.equals(run.get("captured"))||!Boolean.TRUE.equals(run.get("received"))||!Boolean.TRUE.equals(run.get("targetEligible"))||!Boolean.TRUE.equals(run.get("compatible"))||!Objects.equals(run.get("status"),"eligible")||run.get("code")==null)return false;
            var f=StudyIntervalWire.factors(countValue(run.get("code")));String reason=(String)candidate.get("reason");
            if(reason.equals("absence_observed"))return Objects.equals(f.get("person_visible"),"no");
            return Objects.equals(f.get("person_visible"),"yes")&&(reason.equals("phone_interaction_observed")?!Boolean.TRUE.equals(run.get("authorizedPhoneStudy"))&&Objects.equals(f.get("phone_interaction"),"yes"):Objects.equals(f.get("desk_resting"),"yes"));
        }return false;
    }
}
