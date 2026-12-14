package com.runnershigh.service.intervals;

import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Compact checked runs only: does not fabricate captures or decide identity, time trust or model authority. */
public final class StudyIntervalAggregation {
    private StudyIntervalAggregation() {}
    private static void require(boolean value,String reason){if(!value)throw new IllegalArgumentException(reason);}
    private static long n(Map<String,Object> map,String key){return countValue(map.get(key));}
    private static String s(Map<String,Object> map,String key){return (String)map.get(key);}
    private static boolean flag(Map<String,Object> map,String key){return Boolean.TRUE.equals(map.get(key));}
    private static boolean valid(Map<String,Object> r){return flag(r,"captured")&&flag(r,"received")&&flag(r,"targetEligible")&&flag(r,"compatible")&&Objects.equals(r.get("status"),"eligible")&&r.get("code")!=null;}
    private static List<Map<String,Object>> runs(Map<String,Object> b){return records(b.get("runs"));}
    private static String sourceKey(Map<String,Object> b){var s=object(b.get("scope"));return canonical(List.of(s.get("deviceId"),s.get("sessionId"),s.get("captureStreamId"),s.get("planId")));}
    private record OrdinalRange(long first,long last){}
    private static long overlapCount(List<OrdinalRange> ranges,long first,long last){
        int low=0,high=ranges.size();while(low<high){int middle=(low+high)/2;if(ranges.get(middle).last<first)low=middle+1;else high=middle;}
        long count=0;for(int i=low;i<ranges.size()&&ranges.get(i).first<=last;i++){var r=ranges.get(i);count+=Math.max(0,Math.min(last,r.last)-Math.max(first,r.first)+1);}return count;
    }
    private record CoverageProof(Map<String,Object> coverage,Map<String,List<OrdinalRange>> captured){}
    private static CoverageProof coverageProof(List<Map<String,Object>> batches){
        if(batches.stream().anyMatch(b->!object(b.get("coverage")).containsKey("expectedFirstSlotOrdinal")))return null;
        var expected=new HashMap<String,List<OrdinalRange>>();var captured=new HashMap<String,List<OrdinalRange>>();long denominator=0,captureCount=0,presenceCount=0;
        for(var b:batches){String key=sourceKey(b);var ranges=expected.computeIfAbsent(key,ignored->new ArrayList<>());var c=object(b.get("coverage"));long first=n(c,"expectedFirstSlotOrdinal"),count=n(c,"expectedObservations");if(count>0)ranges.add(new OrdinalRange(first,first+count-1));denominator+=count;}
        for(var b:batches){String key=sourceKey(b);var ranges=expected.get(key);var actual=captured.computeIfAbsent(key,ignored->new ArrayList<>());
            for(var r:runs(b))if(r.get("firstSlotOrdinal")!=null&&flag(r,"captured")){
                long first=n(r,"firstSlotOrdinal"),last=first+n(r,"count")-1;actual.add(new OrdinalRange(first,last));long count=overlapCount(ranges,first,last);captureCount+=count;
                if(valid(r)&&!Objects.equals(StudyIntervalWire.factors(n(r,"code")).get("person_visible"),"unknown"))presenceCount+=count;
            }
        }
        return new CoverageProof(map("expectedObservations",denominator,"expectedCapturedObservations",captureCount,"coveredPresenceObservations",presenceCount),captured);
    }
    private static boolean neutralEmpty(Map<String,Object> b,CoverageProof proof){
        if(!Objects.equals(b.get("sessionState"),"observed"))return false;var c=object(b.get("coverage"));if(c.get("expectedObservations")==null)return false;long count=n(c,"expectedObservations");if(count==0)return true;
        if(proof==null||!c.containsKey("expectedFirstSlotOrdinal"))return false;long first=n(c,"expectedFirstSlotOrdinal");return overlapCount(proof.captured.getOrDefault(sourceKey(b),List.of()),first,first+count-1)==count;
    }
    private static Map<String,Object> coverage(List<Map<String,Object>> batches){
        var proof=coverageProof(batches);if(proof!=null)return proof.coverage;
        long expected=0,captured=0,presence=0;boolean known=true;
        for(var b:batches){var c=object(b.get("coverage"));if(c.get("expectedObservations")==null)known=false;else expected+=n(c,"expectedObservations");captured+=n(c,"expectedCapturedObservations");presence+=n(c,"coveredPresenceObservations");}
        return map("expectedObservations",known?expected:null,"expectedCapturedObservations",captured,"coveredPresenceObservations",presence);
    }
    private static Map<String,Object> summary(List<Map<String,Object>> batches){
        var header=new LinkedHashMap<>(batches.getFirst());header.put("coverage",coverage(batches));
        return StudyIntervalWire.summarize(header,batches.stream().flatMap(b->runs(b).stream()).toList());
    }
    private static String periodKey(Map<String,Object> b,String at){var period=object(b.get("period"));return period.get("serviceDate")+":period:"+((ms(at)-ms(period.get("start")))/(n(object(b.get("policy")),"qualityPeriodMinutes")*60_000));}
    public static String episodeKey(Map<String,Object> scope,String reason,long ordinal){return String.join("/",s(scope,"facilityId"),s(scope,"studentId"),s(scope,"sessionId"),s(scope,"captureStreamId"),s(scope,"planId"),reason,Long.toString(ordinal));}
    private static boolean continuity(Map<String,Object> a,Map<String,Object> b){
        var x=object(a.get("scope"));var y=object(b.get("scope"));
        return List.of("facilityId","studentId","deviceId","sessionId","captureStreamId","planId").stream().allMatch(k->Objects.equals(x.get(k),y.get(k)))&&canonical(a.get("policy")).equals(canonical(b.get("policy")));
    }
    private static boolean renewalBoundary(Map<String,Object> previous,Map<String,Object> current){
        if(!current.containsKey("renewal")||!Objects.equals(previous.get("sessionState"),"observed")
                ||!Objects.equals(current.get("sessionState"),"observed")
                ||object(previous.get("clock")).get("clockSyncId")==null||object(current.get("clock")).get("clockSyncId")==null
                ||!canonical(previous.get("policy")).equals(canonical(current.get("policy"))))return false;
        var renewal=object(current.get("renewal"));
        var oldScope=object(previous.get("scope"));
        var newScope=object(current.get("scope"));
        if(!Objects.equals(renewal.get("previousCaptureStreamId"),oldScope.get("captureStreamId"))
                ||!Objects.equals(renewal.get("previousPlanId"),oldScope.get("planId"))
                ||!List.of("facilityId","studentId","deviceId","sessionId").stream().allMatch(key->Objects.equals(oldScope.get(key),newScope.get(key))))return false;

        var end=object(previous.get("window")).get("end");var start=object(current.get("window")).get("start");
        long cadence=n(object(current.get("policy")),"cadenceMs"),windowGap=ms(start)-ms(end);
        if(!Objects.equals(renewal.get("previousPlanStoppedAt"),end)||windowGap<0||windowGap>cadence)return false;
        var coverage=object(previous.get("coverage"));var nextCoverage=object(current.get("coverage"));
        if(!coverage.containsKey("expectedFirstSlotOrdinal")||n(coverage,"expectedObservations")==0
                ||!nextCoverage.containsKey("expectedFirstSlotOrdinal")||n(nextCoverage,"expectedFirstSlotOrdinal")!=0
                ||n(nextCoverage,"expectedObservations")==0)return false;

        long oldOrdinal=n(coverage,"expectedFirstSlotOrdinal")+n(coverage,"expectedObservations")-1;
        Long lastAt=observedBoundaryPoint(previous,oldOrdinal,false),firstAt=observedBoundaryPoint(current,0,true);
        return lastAt!=null&&firstAt!=null&&firstAt>lastAt&&firstAt-lastAt<=2*cadence;
    }
    private static Long observedBoundaryPoint(Map<String,Object> batch,long expected,boolean first){
        var eligibleRuns=runs(batch).stream().filter(r->r.get("firstSlotOrdinal")!=null).toList();
        if(eligibleRuns.isEmpty())return null;
        var run=first?eligibleRuns.getFirst():eligibleRuns.getLast();
        long offset=first?0:n(run,"count")-1;
        if(n(run,"firstSlotOrdinal")+offset!=expected||!valid(run)
                ||Objects.equals(StudyIntervalWire.factors(n(run,"code")).get("person_visible"),"unknown"))return null;
        return ms(run.get("firstAt"))+offset*n(run,"stepMs");
    }
    private static boolean positive(Map<String,Object> run,Map<String,Object> f,String reason){
        if(!valid(run)||f==null)return false;
        if(reason.equals("absence_observed"))return Objects.equals(f.get("person_visible"),"no");
        if(!Objects.equals(f.get("person_visible"),"yes"))return false;
        return reason.equals("phone_interaction_observed")?!flag(run,"authorizedPhoneStudy")&&Objects.equals(f.get("phone_interaction"),"yes"):Objects.equals(f.get("desk_resting"),"yes");
    }
    private static Map<String,Object> checkedPolicy(Object input){
        if(input==null)return null;var p=copy(input);var q=object(p.get("quality"));
        require(p.get("qualityApproved") instanceof Boolean&&count(q.get("minPresenceObservations"),0)&&count(q.get("minDistinctPeriods"),0)&&number(q.get("minReceivedCoverage"),0,1)&&number(q.get("minPresenceCoverage"),0,1),"invalid_interval_analysis_policy");
        if(p.get("absence")!=null){var a=object(p.get("absence"));require(count(a.get("graceMs"),900000)&&n(a,"graceMs")==900000&&count(a.get("minReturnObservations"),1)&&count(a.get("minReturnSpanMs"),0),"invalid_interval_analysis_policy");}
        if(p.get("attention")!=null){var a=object(p.get("attention"));require(version(a.get("version"))&&count(a.get("stableMinJointObservations"),0)&&number(a.get("stableMinJointRatio"),0,1)&&number(a.get("stableMinPresenceRatio"),0,1),"invalid_interval_analysis_policy");
            for(String reason:StudyIntervalWire.REASONS){var r=object(object(a.get("rules")).get(reason));require(count(r.get("minObservations"),1)&&count(r.get("minSpanMs"),0)&&count(r.get("prolongedSpanMs"),0)&&count(r.get("minEpisodesForRepeat"),1)&&count(r.get("minPeriodsForRepeat"),1),"invalid_interval_analysis_policy");}}
        return p;
    }
    private static final class Episode {
        String key,session,stream,reason,first,last,origin;long count,gap;SortedSet<String> periods=new TreeSet<>();
        Map<String,Object> value(Map<String,Object> policy){
            Map<String,Object> rule=policy!=null&&policy.get("attention")!=null?object(object(object(policy.get("attention")).get("rules")).get(reason)):null;
            String status=rule!=null&&flag(policy,"qualityApproved")&&count>=n(rule,"minObservations")&&ms(last)-ms(first)>=n(rule,"minSpanMs")?"candidate":"limited";
            return map("episodeKey",key,"sessionId",session,"captureStreamId",stream,"reason",reason,"firstObservedAt",first,"lastObservedAt",last,"observationCount",count,"maxObservedGapMs",gap,"originPeriodKey",origin,"periodKeys",new ArrayList<>(periods),"status",status);
        }
    }
    private record Analysis(List<Map<String,Object>> episodes,List<Map<String,Object>> findings,Map<String,Object> absence){}
    private static Analysis analyze(List<Map<String,Object>> batches,Map<String,Object> policy,CoverageProof proof,Set<String> renewals){
        var episodes=new ArrayList<Episode>();var active=new HashMap<String,Episode>();long grace=0,charged=0,unknown=0;
        String state="unknown",origin=null,returnFirst=null;long returnCount=0;Map<String,Object> previousBatch=null,previousWindow=null;String previousAt=null;long previousOrdinal=-1;boolean firstPoint=true;
        var absence=policy==null||policy.get("absence")==null?null:object(policy.get("absence"));
        for(var b:batches){
            // Only the first genuine analysis point may continue across a verified rotation.
            var previousPart=previousWindow;
            boolean renewed=renewals.contains(s(b,"intervalId"));
            if(previousWindow!=null&&!renewed&&(!Objects.equals(object(previousWindow.get("window")).get("end"),object(b.get("window")).get("start"))||!continuity(previousWindow,b))){previousBatch=null;previousAt=null;active.clear();state="unknown";origin=null;returnFirst=null;returnCount=0;}
            // Nonanalysis-only partial blocks must not consume or interrupt the analysis sequence.
            previousWindow=b;
            if(runs(b).stream().noneMatch(r->r.get("firstSlotOrdinal")!=null)&&!neutralEmpty(b,proof)){previousBatch=null;previousAt=null;active.clear();state="unknown";origin=null;returnFirst=null;returnCount=0;}
            for(var r:runs(b)){
                if(flag(r,"captured")&&strings(r.get("exclusionReasons")).contains("not_analysis_target"))continue;
                var factors=r.get("code")==null?null:StudyIntervalWire.factors(n(r,"code"));
                for(long i=0;i<n(r,"count");i++){
                    String at=iso(ms(r.get("firstAt"))+i*n(r,"stepMs"));long ordinal=n(r,"firstSlotOrdinal")+i;
                    boolean renewedFirst=renewed&&previousPart!=null&&previousBatch==previousPart&&ordinal==0;
                    boolean adjacent=renewedFirst||previousBatch!=null&&(i>0||flag(r,"contiguousToPrevious"))&&continuity(previousBatch,b)&&at.compareTo(previousAt)>0&&ordinal==previousOrdinal+1;
                    if(firstPoint&&flag(r,"historyOriginKnown"))state="ready";
                    if(previousBatch!=null&&!adjacent){state="unknown";origin=null;returnFirst=null;returnCount=0;}
                    Object person=valid(r)?factors.get("person_visible"):"unknown";
                    if(Objects.equals(person,"unknown")){state="unknown";origin=null;returnFirst=null;returnCount=0;}
                    else if(Objects.equals(person,"yes")){
                        if(returnFirst==null)returnFirst=at;returnCount++;
                        if(absence!=null&&returnCount>=n(absence,"minReturnObservations")&&ms(at)-ms(returnFirst)>=n(absence,"minReturnSpanMs")){state="ready";origin=null;}
                    }else{
                        returnFirst=null;returnCount=0;if(state.equals("ready")){state="absent";origin=at;}
                        if(absence==null||!state.equals("absent")||origin==null)unknown++;
                        else if(ms(at)-ms(origin)>n(absence,"graceMs"))charged++;else grace++;
                    }
                    for(String reason:StudyIntervalWire.REASONS){
                        if(!positive(r,factors,reason)){active.remove(reason);continue;}
                        var e=active.get(reason);
                        if(e==null||!adjacent){var scope=object(b.get("scope"));e=new Episode();e.key=episodeKey(scope,reason,ordinal);e.session=s(scope,"sessionId");e.stream=s(scope,"captureStreamId");e.reason=reason;e.first=at;e.last=at;e.origin=periodKey(b,at);active.put(reason,e);episodes.add(e);}
                        if(e.count>0)e.gap=Math.max(e.gap,ms(at)-ms(e.last));e.count++;e.last=at;e.periods.add(periodKey(b,at));
                    }
                    previousBatch=b;previousAt=at;previousOrdinal=ordinal;firstPoint=false;
                }
            }
        }
        var values=new ArrayList<Map<String,Object>>();for(var e:episodes)values.add(e.value(policy));
        values.sort((a,b)->{int c=localeCompare(s(a,"firstObservedAt"),s(b,"firstObservedAt"));if(c==0)c=localeCompare(s(a,"reason"),s(b,"reason"));return c==0?localeCompare(s(a,"episodeKey"),s(b,"episodeKey")):c;});
        var findings=new ArrayList<Map<String,Object>>();
        if(policy!=null&&flag(policy,"qualityApproved")&&policy.get("attention")!=null){var attention=object(policy.get("attention"));
            for(String reason:StudyIntervalWire.REASONS){var rule=object(object(attention.get("rules")).get(reason));var candidates=values.stream().filter(e->Objects.equals(e.get("reason"),reason)&&Objects.equals(e.get("status"),"candidate")).toList();
                var origins=candidates.stream().map(e->s(e,"originPeriodKey")).distinct().sorted().toList();
                if(candidates.size()>=n(rule,"minEpisodesForRepeat")&&origins.size()>=n(rule,"minPeriodsForRepeat"))findings.add(map("reason",reason,"kind","repeated_across_periods","episodeKeys",candidates.stream().map(e->e.get("episodeKey")).toList(),"periodKeys",origins));
                else for(var e:candidates)if(ms(e.get("lastObservedAt"))-ms(e.get("firstObservedAt"))>=n(rule,"prolongedSpanMs"))findings.add(map("reason",reason,"kind","single_prolonged","episodeKeys",List.of(e.get("episodeKey")),"periodKeys",e.get("periodKeys")));
            }
        }
        return new Analysis(values,findings,map("grace",grace,"charged",charged,"unknown",unknown));
    }
    /** Caller supplies only revisions selected as-of one cutoff, and an independently authorized server policy. */
    public static Map<String,Object> merge(Object input,Object policyInput){
        return merge(input,policyInput,false);
    }
    /** Uses merged quality while retaining each photograph's original episode key. */
    public static Map<String,Object> mergeForEvidence(Object input,Object policyInput){
        return merge(input,policyInput,true);
    }
    private static Map<String,Object> merge(Object input,Object policyInput,boolean sourceLocalEpisodes){
        require(input instanceof List<?> list&&!list.isEmpty()&&list.size()<=1024,"invalid_interval_merge");var raw=(List<?>)input;var policy=checkedPolicy(policyInput);
        var unique=new LinkedHashMap<String,Map<String,Object>>();var identities=new HashMap<String,String>();
        for(var item:raw){Map<String,Object> b;try{b=StudyIntervalWire.batch(item);}catch(RuntimeException invalid){throw new IllegalArgumentException("invalid_interval_merge");}
            String key=s(b,"intervalId");var prior=unique.get(key);if(prior!=null){require(n(prior,"revision")==n(b,"revision"),"interval_revision_selection_required");require(canonical(prior).equals(canonical(b)),"interval_content_conflict");continue;}
            String original=identities.get(s(b,"batchId"));require(original==null||original.equals(key),"interval_identity_conflict");identities.put(s(b,"batchId"),key);unique.put(key,b);
        }
        var batches=new ArrayList<>(unique.values());batches.sort(Comparator.comparing((Map<String,Object> b)->s(object(b.get("window")),"start")).thenComparing(b->s(b,"intervalId")));var first=batches.getFirst();long total=0;boolean gap=false;var renewals=new HashSet<String>();var ordinals=new HashMap<String,Long>();var expectedOrdinals=new HashMap<String,OrdinalRange>();
        for(int i=0;i<batches.size();i++){var b=batches.get(i);var scope=object(b.get("scope"));var initial=object(first.get("scope"));
            require(Objects.equals(scope.get("facilityId"),initial.get("facilityId"))&&Objects.equals(scope.get("studentId"),initial.get("studentId"))&&canonical(b.get("period")).equals(canonical(first.get("period"))),"interval_scope_mismatch");
            require(n(object(b.get("policy")),"qualityPeriodMinutes")==n(object(first.get("policy")),"qualityPeriodMinutes"),"interval_quality_period_mismatch");
            if(i>0){
                var previous=batches.get(i-1);
                String end=s(object(previous.get("window")),"end"),start=s(object(b.get("window")),"start");
                require(end.compareTo(start)<=0,"overlapping_interval");
                boolean renewed=renewalBoundary(previous,b);
                if(renewed)renewals.add(s(b,"intervalId"));
                if(end.compareTo(start)<0&&!renewed)gap=true;
            }
            String stream=sourceKey(b);var coverage=object(b.get("coverage"));
            if(coverage.containsKey("expectedFirstSlotOrdinal")){long begin=n(coverage,"expectedFirstSlotOrdinal"),count=n(coverage,"expectedObservations");var prior=expectedOrdinals.get(stream);require(prior==null||begin>=prior.first&&(prior.last<0||begin>prior.last),"overlapping_expected_source_ordinal");expectedOrdinals.put(stream,new OrdinalRange(begin,count>0?begin+count-1:prior==null?-1:prior.last));}
            var rs=runs(b).stream().filter(r->r.get("firstSlotOrdinal")!=null).toList();
            if(!rs.isEmpty()){var end=rs.getLast();Long previous=ordinals.get(stream);require(previous==null||n(rs.getFirst(),"firstSlotOrdinal")>previous,"overlapping_source_ordinal");ordinals.put(stream,n(end,"firstSlotOrdinal")+n(end,"count")-1);}
            for(var r:runs(b))total+=n(r,"count");require(total<=200000,"interval_merge_capacity_exceeded");
        }
        var summary=summary(batches);var groups=new TreeMap<String,List<Map<String,Object>>>();for(var b:batches)groups.computeIfAbsent(canonical(b.get("policy")),ignored->new ArrayList<>()).add(b);
        var segments=new ArrayList<Map<String,Object>>();for(var values:groups.values()){var p=object(values.getFirst().get("policy"));segments.add(map("samplingPolicyVersion",p.get("samplingPolicyVersion"),"cadenceMs",p.get("cadenceMs"),"aggregationVersion",p.get("aggregationVersion"),"model",p.get("model"),"summary",summary(values)));}
        var versions=batches.stream().map(b->s(object(b.get("policy")),"samplingPolicyVersion")).distinct().sorted().toList();
        String state=batches.stream().anyMatch(b->Objects.equals(b.get("sessionState"),"unresolved"))?"unresolved":batches.stream().anyMatch(b->Objects.equals(b.get("sessionState"),"end_unknown"))?"end_unknown":batches.stream().anyMatch(b->Objects.equals(b.get("sessionState"),"observed"))?"observed":"not_started";
        var limitations=new TreeSet<String>();for(var b:batches)limitations.addAll(strings(b.get("limitations")));if(gap)limitations.add("interval_gap");
        var proof=coverageProof(batches);
        if(proof==null&&batches.stream().anyMatch(b->object(b.get("coverage")).containsKey("expectedFirstSlotOrdinal")))limitations.add("mixed_expected_slot_proof");
        if(batches.stream().anyMatch(b->runs(b).stream().noneMatch(r->r.get("firstSlotOrdinal")!=null)&&object(b.get("coverage")).get("expectedObservations")!=null&&n(object(b.get("coverage")),"expectedObservations")>0&&!neutralEmpty(b,proof)))limitations.add("missing_interval_analysis");
        var analysis=analyze(batches,policy,proof,renewals);Map<String,Object> attention=policy==null||policy.get("attention")==null?null:object(policy.get("attention"));
        if(attention==null)limitations.add("attention_policy_unconfigured");else if(!flag(policy,"qualityApproved"))limitations.add("attention_quality_unverified");
        if(n(analysis.absence,"unknown")>0)limitations.add(policy!=null&&policy.get("absence")!=null?"absence_continuity_unknown":"absence_policy_unconfigured");
        var c=object(summary.get("counts"));if(n(c,"observationsReceived")==0)limitations.add("no_observations");if(n(c,"targetCaptures")==0)limitations.add("no_target_captures");
        var q=policy==null?null:object(policy.get("quality"));
        for(String prefix:List.of("capture","presence")){Object value=summary.get(prefix+"Coverage");if(value==null||object(value).get("value")==null)limitations.add("unknown_"+prefix+"_coverage");else if(q!=null&&((Number)object(value).get("value")).doubleValue()<((Number)q.get(prefix.equals("capture")?"minReceivedCoverage":"minPresenceCoverage")).doubleValue())limitations.add("insufficient_"+prefix+"_coverage");}
        if(q!=null&&n(c,"presenceKnown")<n(q,"minPresenceObservations"))limitations.add("insufficient_presence_observations");var periods=records(summary.get("periodMetrics"));
        if(q!=null&&periods.stream().filter(p->n(p,"presenceKnown")>0).count()<n(q,"minDistinctPeriods"))limitations.add("insufficient_period_distribution");
        if(versions.size()>1)limitations.add("mixed_sampling_policy");if(segments.size()>versions.size())limitations.add("mixed_interval_policy");
        if(!state.equals("observed"))limitations.add(state.equals("not_started")?"learning_not_started":state.equals("end_unknown")?"session_end_unknown":"session_unresolved");
        if(policy==null||!flag(policy,"qualityApproved"))limitations.add("quality_unverified");boolean sufficient=limitations.stream().allMatch(r->r.equals("attention_policy_unconfigured"));String quality=n(c,"observationsReceived")==0?"no_data":sufficient?"sufficient":"limited";
        if(sourceLocalEpisodes){
            var local=renewals.isEmpty()?analysis.episodes:analyze(batches,policy,proof,Set.of()).episodes;
            return map("quality",quality,"episodes",local);
        }
        var findings=new ArrayList<>(analysis.findings);var study=object(summary.get("jointStudyObservation"));var presence=object(object(summary.get("metrics")).get("person_visible"));var positivePeriods=periods.stream().filter(p->n(p,"positiveStudyObservations")>0).map(p->s(p,"periodKey")).sorted().toList();
        if(sufficient&&policy!=null&&flag(policy,"qualityApproved")&&attention!=null&&findings.isEmpty()&&n(study,"numerator")>=n(attention,"stableMinJointObservations")&&study.get("value")!=null&&((Number)study.get("value")).doubleValue()>=((Number)attention.get("stableMinJointRatio")).doubleValue()&&presence.get("value")!=null&&((Number)presence.get("value")).doubleValue()>=((Number)attention.get("stableMinPresenceRatio")).doubleValue()&&positivePeriods.size()>=n(q,"minDistinctPeriods"))findings.add(map("reason","stable_study_observation","kind","stable_study_observation","episodeKeys",List.of(),"periodKeys",positivePeriods));
        if(!sufficient)findings.add(map("reason","limited_observation","kind","limited_observation","episodeKeys",List.of(),"periodKeys",List.of()));
        var latest=batches.stream().flatMap(b->runs(b).stream()).filter(r->flag(r,"captured")).map(StudyIntervalWire::lastAt).max(String::compareTo).orElse(null);
        return map("schemaVersion",1,"mode","interval-v1","period",first.get("period"),"studentId",object(first.get("scope")).get("studentId"),"window",map("start",object(first.get("window")).get("start"),"end",object(batches.getLast().get("window")).get("end")),"summary",summary,"policySegments",segments,"samplingPolicyVersions",versions,"sessionState",state,"quality",quality,"limitations",new ArrayList<>(limitations),"episodes",analysis.episodes,"findings",findings,"absence",analysis.absence,"intervalRefs",batches.stream().map(b->map("intervalId",b.get("intervalId"),"revision",b.get("revision"),"batchId",b.get("batchId"))).toList(),"latestObservedAt",latest,"focusValue",null);
    }
}
