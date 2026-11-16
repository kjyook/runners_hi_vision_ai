package com.runnershigh.service.aggregation;

import com.runnershigh.service.observations.ObservationSelector;
import java.util.*;
import java.util.function.Predicate;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Pure preparation of trusted read inputs. Plan events are expectations, never representative photographs. */
public final class AggregationPreparation {
    private AggregationPreparation() {}
    private record Active(String sessionId,String deviceId,String start,String end,boolean originKnown) {}
    private record Expected(String key,String slotId,String at,String until,Map<String,Object> plan,long ordinal,Active active) {}
    private static String text(Map<String,Object> value,String field){return (String)value.get(field);}
    private static Map<String,Object> sub(Map<String,Object> value){return object(value.get("submission"));}
    private static boolean sameScope(Map<String,Object> value,Map<String,Object> period,String student){return Objects.equals(value.get("facilityId"),period.get("facilityId"))&&Objects.equals(value.get("studentId"),student);}
    private static boolean intersects(Object start,Object end,Object otherStart,Object otherEnd){return compare(start,otherEnd)<0&&compare(end,otherStart)>0;}
    private static Map<String,Object> change(Map<String,Object> value,Object... changes){var result=new LinkedHashMap<>(value);for(int i=0;i<changes.length;i+=2)result.put((String)changes[i],changes[i+1]);return copy(result);}
    private static Map<String,Object> withoutReceipt(Map<String,Object> value){return change(value,"receivedAt",null);}
    private static List<Map<String,Object>> uniquePlans(List<Map<String,Object>> values){
        var groups=new LinkedHashMap<String,Map<String,Object>>();
        for(var value:values){String id=text(value,"planId");var previous=groups.get(id);
            if(previous!=null&&!canonical(withoutReceipt(previous)).equals(canonical(withoutReceipt(value))))throw new IllegalArgumentException("conflicting_configuration");
            if(previous==null||compare(value.get("receivedAt"),previous.get("receivedAt"))<0)groups.put(id,value);
        }
        return groups.values().stream().sorted((a,b)->localeCompare(text(a,"planId"),text(b,"planId"))).toList();
    }
    private static boolean context(List<Map<String,Object>> values,Object sessionId,Object at,String reason){return values.stream().anyMatch(c->Objects.equals(c.get("sessionId"),sessionId)&&Objects.equals(c.get("reason"),reason)&&between(at,c.get("start"),c.get("end")));}
    /** Resolve revisions before testing relevance, so moved exclusions never survive from an older revision. */
    public static List<Map<String,Object>> visibleContextRevisions(Map<String,Object> input,String studentId,
            Predicate<Map<String,Object>> relevant) {
        var period=object(input.get("period"));String cutoff=text(input,"dataCutoff");
        var groups=new LinkedHashMap<String,List<Map<String,Object>>>();
        for(var c:records(input.get("context")))if(compare(c.get("receivedAt"),cutoff)<=0&&sameScope(c,period,studentId))
            groups.computeIfAbsent(text(c,"exclusionId"),k->new ArrayList<>()).add(c);
        var contexts=new ArrayList<Map<String,Object>>();
        for(var group:groups.values()){
            long revision=group.stream().mapToLong(c->countValue(c.get("revision"))).max().orElse(0);
            var latest=group.stream().filter(c->countValue(c.get("revision"))==revision)
                    .sorted((a,b)->localeCompare(text(a,"receivedAt"),text(b,"receivedAt"))).toList();
            if(latest.stream().noneMatch(relevant))continue;
            if(latest.stream().map(c->canonical(withoutReceipt(c))).distinct().count()>1)
                throw new IllegalArgumentException("conflicting_context_revision");
            contexts.add(latest.getFirst());
        }
        contexts.sort((a,b)->localeCompare(text(a,"exclusionId"),text(b,"exclusionId")));
        return List.copyOf(contexts);
    }
    private static boolean relevantCapture(Map<String,Object> capture,Map<String,Object> period,String student,Map<String,Object> window,List<Active> active){
        var c=sub(capture);return sameScope(c,period,student)&&(between(c.get("capturedAt"),window.get("start"),window.get("end"))||active.stream().anyMatch(i->Objects.equals(i.sessionId,c.get("sessionId"))&&Objects.equals(i.deviceId,c.get("deviceId"))&&between(c.get("capturedAt"),i.start,i.end)));
    }
    public static Map<String,Object> prepare(Map<String,Object> input,String studentId){
        var period=object(input.get("period"));var window=object(input.get("window"));var policy=object(input.get("policy"));String cutoff=text(input,"dataCutoff");
        var sessions=object(input.get("sessions"));var limitations=new LinkedHashSet<String>();
        var captures=records(input.get("captures")).stream().filter(c->compare(c.get("receivedAt"),cutoff)<=0).toList();
        var observations=records(input.get("observations")).stream().filter(o->compare(object(o.get("revision")).get("receivedAt"),cutoff)<=0).toList();
        var visiblePlans=input.get("plans")==null?List.<Map<String,Object>>of():records(input.get("plans")).stream().filter(p->compare(p.get("receivedAt"),cutoff)<=0&&sameScope(p,period,studentId)).toList();
        boolean catalog=Objects.equals(sessions.get("status"),"available")&&compare(sessions.get("receivedAt"),cutoff)<=0;
        var events=catalog?records(sessions.get("events")).stream().filter(e->compare(e.get("receivedAt"),cutoff)<=0).toList():List.<Map<String,Object>>of();
        var sessionIds=new TreeSet<String>();
        for(var e:events)if(sameScope(e,period,studentId))sessionIds.add(text(e,"sessionId"));
        for(var p:visiblePlans)if(intersects(p.get("start"),p.get("end"),window.get("start"),window.get("end")))sessionIds.add(text(p,"sessionId"));
        for(var c:captures)if(sameScope(sub(c),period,studentId)&&between(sub(c).get("capturedAt"),window.get("start"),window.get("end"))&&sub(c).get("sessionId")!=null)sessionIds.add(text(sub(c),"sessionId"));
        var active=new ArrayList<Active>();boolean unresolved=!catalog,endUnknown=false,anySession=false;var sessionManifest=new ArrayList<Map<String,Object>>();
        if(!catalog)limitations.add("session_unresolved");
        if(sessions.get("completeFrom")==null||compare(sessions.get("completeFrom"),window.get("start"))>0)limitations.add("incomplete_session_history");
        for(String sessionId:sessionIds){
            var ownEvents=events.stream().filter(e->Objects.equals(e.get("sessionId"),sessionId)).toList();
            boolean referenced=captures.stream().anyMatch(c->sameScope(sub(c),period,studentId)&&Objects.equals(sub(c).get("sessionId"),sessionId)&&between(sub(c).get("capturedAt"),window.get("start"),window.get("end")))
                ||visiblePlans.stream().anyMatch(p->Objects.equals(p.get("sessionId"),sessionId)&&intersects(p.get("start"),p.get("end"),window.get("start"),window.get("end")));
            long terminal=ownEvents.stream().mapToLong(e->countValue(e.get("sequence"))).max().orElse(0);
            if(!referenced&&!ownEvents.isEmpty()&&ownEvents.stream().allMatch(e->compare(e.get("occurredAt"),window.get("start"))<0)
                &&ownEvents.stream().filter(e->countValue(e.get("sequence"))==terminal).allMatch(e->Objects.equals(e.get("kind"),"end")&&Objects.equals(e.get("timeTrust"),"verified")))continue;
            var replay=StudySessionReplay.replay(events,map("sessionId",sessionId,"dataCutoff",cutoff));
            if(replay.get("identity")==null||!sameScope(object(replay.get("identity")),period,studentId)){unresolved=true;limitations.add("session_unresolved");continue;}
            var intervals=records(replay.get("intervals"));var selected=records(replay.get("selectedEvents"));
            if(intervals.stream().noneMatch(i->compare(i.get("start"),window.get("end"))<0&&(i.get("end")==null||compare(i.get("end"),window.get("start"))>0)))continue;
            anySession=true;
            String through=records(sessions.get("activeConfirmations")).stream().filter(c->Objects.equals(c.get("sessionId"),sessionId)&&compare(c.get("receivedAt"),cutoff)<=0).map(c->text(c,"through")).max(String::compareTo).orElse(null);
            sessionManifest.add(map("sessionId",sessionId,"selectedEvents",selected,"confirmedThrough",through));
            for(var interval:intervals){
                if(!Objects.equals(interval.get("state"),"paused")||compare(interval.get("start"),window.get("end"))>=0||interval.get("end")!=null&&compare(interval.get("end"),window.get("start"))<=0)continue;
                String first=strings(interval.get("sourceEventIds")).getFirst();var pause=selected.stream().filter(e->Objects.equals(e.get("eventId"),first)).findFirst().orElse(null);
                Object origin=pause==null?null:object(pause.get("reason")).get("origin");
                if(Objects.equals(origin,"automatic"))limitations.add("automatic_pause_observation_gap");else if(!Objects.equals(origin,"manual"))limitations.add("unknown_pause_observation_gap");
            }
            if(Objects.equals(replay.get("status"),"unresolved")||intervals.stream().anyMatch(i->Objects.equals(i.get("state"),"unknown")&&compare(i.get("start"),window.get("end"))<0&&(i.get("end")==null||compare(i.get("end"),window.get("start"))>0))){unresolved=true;limitations.add("session_unresolved");}
            if(Objects.equals(replay.get("endStatus"),"session_end_unknown")&&(Objects.equals(policy.get("scope"),"day")||through==null||compare(through,window.get("end"))<0)){endUnknown=true;limitations.add("session_end_unknown");}
            for(var interval:intervals){
                if(!Objects.equals(interval.get("state"),"active"))continue;String end=interval.get("end")==null?through:text(interval,"end");
                if(end==null||compare(end,interval.get("start"))<=0)continue;
                boolean originKnown=!selected.isEmpty()&&Objects.equals(selected.getFirst().get("kind"),"start")&&Objects.equals(selected.getFirst().get("occurredAt"),interval.get("start"))
                    &&sessions.get("completeFrom")!=null&&compare(sessions.get("completeFrom"),interval.get("start"))<=0
                    &&events.stream().noneMatch(e->sameScope(e,period,studentId)&&!Objects.equals(e.get("sessionId"),sessionId)&&Objects.equals(e.get("kind"),"start")&&compare(e.get("occurredAt"),sessions.get("completeFrom"))>=0&&compare(e.get("occurredAt"),interval.get("start"))<0);
                active.add(new Active(sessionId,text(object(replay.get("identity")),"deviceId"),text(interval,"start"),compare(end,window.get("end"))<0?end:text(window,"end"),originKnown));
            }
        }
        var relevantPlanIds=new HashSet<String>();for(var p:visiblePlans)if(active.stream().anyMatch(i->Objects.equals(i.sessionId,p.get("sessionId"))&&Objects.equals(i.deviceId,p.get("deviceId"))&&intersects(p.get("start"),p.get("end"),i.start,i.end)))relevantPlanIds.add(text(p,"planId"));
        var plans=uniquePlans(visiblePlans.stream().filter(p->relevantPlanIds.contains(p.get("planId"))).toList());
        var contexts=visibleContextRevisions(input,studentId,c->active.stream().anyMatch(i->
                Objects.equals(c.get("sessionId"),i.sessionId)&&intersects(c.get("start"),c.get("end"),i.start,i.end)));
        for(int i=0;i<active.size();i++)for(int j=i+1;j<active.size();j++)if(intersects(active.get(i).start,active.get(i).end,active.get(j).start,active.get(j).end))limitations.add("overlapping_sessions");
        var relevantPlans=plans.stream().filter(p->active.stream().anyMatch(i->Objects.equals(i.sessionId,p.get("sessionId"))&&Objects.equals(i.deviceId,p.get("deviceId"))
            &&Math.max(ms(p.get("start")),Math.max(ms(i.start),ms(window.get("start"))))<Math.min(ms(p.get("end")),Math.min(ms(i.end),ms(window.get("end")))))).toList();
        if(relevantPlans.stream().map(p->p.get("cadenceMs")).distinct().count()>1)limitations.add("mixed_sampling_cadence");
        var expected=new ArrayList<Expected>();long evaluated=0;
        if(input.get("plans")==null)limitations.add("schedule_unavailable");
        for(var plan:plans)for(var interval:active){
            if(!Objects.equals(interval.sessionId,plan.get("sessionId"))||!Objects.equals(interval.deviceId,plan.get("deviceId")))continue;
            long start=Math.max(ms(plan.get("start")),ms(interval.start));long end=Math.min(ms(plan.get("end")),Math.min(ms(interval.end),ms(window.get("end"))));
            long cadence=countValue(plan.get("cadenceMs")),anchor=ms(plan.get("anchorAt"));long first=Math.max(0,(long)Math.ceil((double)(start-anchor)/cadence));
            for(long ordinal=first;anchor+(double)ordinal*cadence<end;ordinal++){
                if(++evaluated>countValue(policy.get("maxExpectedSlots")))throw new IllegalArgumentException("expected_slot_limit");
                String at=iso(anchor+ordinal*cadence);if(context(contexts,plan.get("sessionId"),at,"authorized_break"))continue;
                expected.add(new Expected(text(plan,"planId")+":"+ordinal,text(plan,"slotIdPrefix")+"_"+ordinal,at,iso(Math.min(end,ms(at)+cadence)),plan,ordinal,interval));
            }
        }
        expected.sort((a,b)->{int compared=localeCompare(a.at,b.at);return compared!=0?compared:localeCompare(a.key,b.key);});
        var relevantIds=new HashSet<String>();for(var capture:captures)if(relevantCapture(capture,period,studentId,window,active))relevantIds.add(text(sub(capture),"captureId"));
        var grouped=new LinkedHashMap<String,List<Map<String,Object>>>();for(var capture:captures)if(relevantIds.contains(sub(capture).get("captureId")))grouped.computeIfAbsent(text(sub(capture),"captureId"),k->new ArrayList<>()).add(capture);
        var rows=new ArrayList<Map<String,Object>>();var matches=new LinkedHashMap<String,List<Integer>>();long duplicateCaptures=0,duplicateObservations=0;
        for(var group:grouped.values()){
            var sorted=group.stream().sorted((a,b)->{int compared=localeCompare(text(a,"receivedAt"),text(b,"receivedAt"));return compared!=0?compared:localeCompare(canonical(a),canonical(b));}).toList();
            var capture=sorted.stream().filter(c->sameScope(sub(c),period,studentId)&&between(sub(c).get("capturedAt"),window.get("start"),window.get("end"))).findFirst().orElseGet(()->sorted.stream().filter(c->relevantCapture(c,period,studentId,window,active)).findFirst().orElseThrow());
            var c=sub(capture);duplicateCaptures+=sorted.size()-1;boolean inWindow=between(c.get("capturedAt"),window.get("start"),window.get("end"));var exclusions=new ArrayList<String>();
            if(sorted.stream().map(x->canonical(withoutReceipt(x))).distinct().count()>1){exclusions.add("conflicting_capture");limitations.add("conflicting_capture");}
            if(!Objects.equals(capture.get("associationStatus"),"matched"))exclusions.add("session_unresolved");
            if(!Objects.equals(capture.get("timeTrust"),"verified"))exclusions.add("unverified_capture_time");
            if(!Objects.equals(c.get("capturePurpose"),"study_analysis")||!Objects.equals(c.get("analysisEligibility"),"eligible"))exclusions.add("not_analysis_target");
            if(!Objects.equals(c.get("targetScope"),"assigned_study_place"))exclusions.add("unresolved_target");
            var intervals=active.stream().filter(i->Objects.equals(i.sessionId,c.get("sessionId"))&&Objects.equals(i.deviceId,c.get("deviceId"))&&between(c.get("capturedAt"),i.start,i.end)).toList();
            if(intervals.size()!=1||active.stream().filter(i->between(c.get("capturedAt"),i.start,i.end)).count()>1)exclusions.add("outside_verified_active_interval");
            if(c.get("sessionId")!=null&&context(contexts,c.get("sessionId"),c.get("capturedAt"),"authorized_break"))exclusions.add("authorized_break");boolean target=exclusions.isEmpty();
            var matching=expected.stream().filter(ev->Objects.equals(ev.slotId,c.get("analysisSlotId"))&&Objects.equals(ev.plan.get("sessionId"),c.get("sessionId"))&&Objects.equals(ev.plan.get("deviceId"),c.get("deviceId"))
                &&Objects.equals(ev.plan.get("captureStreamId"),c.get("captureStreamId"))&&Objects.equals(ev.plan.get("samplingPolicyVersion"),c.get("samplingPolicyVersion"))&&Objects.equals(ev.plan.get("analysisScheduleVersion"),c.get("analysisScheduleVersion"))&&between(c.get("capturedAt"),ev.at,ev.until)).toList();
            var overlapping=plans.stream().filter(p->Objects.equals(p.get("sessionId"),c.get("sessionId"))&&Objects.equals(p.get("deviceId"),c.get("deviceId"))&&Objects.equals(p.get("captureStreamId"),c.get("captureStreamId"))&&between(c.get("capturedAt"),p.get("start"),p.get("end"))).toList();
            Expected event=target&&matching.size()==1&&overlapping.size()==1?matching.getFirst():null;
            if(target&&event==null&&inWindow)limitations.add(matching.size()>1||overlapping.size()>1?"ambiguous_schedule_mapping":"unplanned_capture");
            var obs=observations.stream().filter(o->Objects.equals(sub(object(o.get("revision"))).get("captureId"),c.get("captureId"))).toList();
            duplicateObservations+=obs.size()-obs.stream().map(o->sub(object(o.get("revision"))).get("analysisRevision")).distinct().count();
            var selected=ObservationSelector.select(obs,map("captureId",c.get("captureId"),"dataCutoff",cutoff,"compatibility","all"));Map<String,Object> revision=null;String status=target?"pending":"excluded";
            if(Objects.equals(selected.get("status"),"unresolved")){exclusions.add(text(selected,"reason"));status="excluded";}
            if(Objects.equals(selected.get("status"),"selected")){
                var o=object(selected.get("record"));revision=object(o.get("revision"));
                if(!sameScope(object(o.get("scope")),period,studentId)||!Objects.equals(object(o.get("scope")).get("deviceId"),c.get("deviceId"))||!Objects.equals(o.get("captureReceivedAt"),capture.get("receivedAt"))){exclusions.add("observation_scope_or_receipt_mismatch");status="excluded";}
                else if(target){status=!Objects.equals(revision.get("compatibility"),"compatible")?"unknown":Objects.equals(sub(revision).get("inferenceStatus"),"failed")?"failed":Objects.equals(sub(revision).get("inferenceStatus"),"skipped")?"skipped":"eligible";
                    if(!Objects.equals(revision.get("compatibility"),"compatible")&&inWindow)limitations.add("incompatible_observation_model");}
            }
            Map<String,Object> factors=revision!=null&&Objects.equals(revision.get("compatibility"),"compatible")&&Objects.equals(sub(revision).get("inferenceStatus"),"success")?object(sub(revision).get("factors")):null;
            if(status.equals("eligible")&&factors!=null&&Objects.equals(factors.get("person_visible"),"unknown"))status="unknown";
            if(status.equals("eligible")&&factors!=null&&Objects.equals(factors.get("person_visible"),"no")&&java.util.stream.Stream.of("head_down","phone_interaction","reading_or_writing","desk_resting").anyMatch(k->Objects.equals(factors.get(k),"yes"))){status="inconsistent";exclusions.add("inconsistent_observation");}
            boolean withinDay=between(c.get("capturedAt"),period.get("start"),period.get("end"));
            boolean history=event!=null&&event.active.originKnown&&compare(event.plan.get("start"),event.active.start)<=0&&event.ordinal==(long)Math.ceil((double)(ms(event.active.start)-ms(event.plan.get("anchorAt")))/countValue(event.plan.get("cadenceMs")));
            rows.add(map("key","capture:"+c.get("captureId"),"kind","observation","at",c.get("capturedAt"),"capture",capture,"revision",revision,"hasReceivedObservation",!obs.isEmpty(),"status",status,"factors",factors,
                "inWindow",inWindow,"withinDay",withinDay,"operatingDayKey",withinDay?period.get("serviceDate"):"before:"+period.get("serviceDate"),"targetEligible",target,"exclusionReasons",exclusions,"expectedSlotId",event==null?null:event.key,
                "continuityKey",event==null?null:text(event.plan,"planId")+":"+event.active.start,"contiguousToPrevious",false,"historyOriginKnown",history,"samplingPolicyVersion",c.get("samplingPolicyVersion"),"cadenceMs",event==null?null:event.plan.get("cadenceMs"),
                "authorizedPhoneStudy",c.get("sessionId")!=null&&context(contexts,c.get("sessionId"),c.get("capturedAt"),"authorized_phone_study")));
            if(event!=null)matches.computeIfAbsent(event.key,k->new ArrayList<>()).add(rows.size()-1);
        }
        for(var event:expected){
            var matching=matches.getOrDefault(event.key,List.of());if(matching.size()==1)continue;
            for(int index:matching)rows.set(index,change(rows.get(index),"expectedSlotId",null,"continuityKey",null,"historyOriginKnown",false));
            if(matching.size()>1&&between(event.at,window.get("start"),window.get("end")))limitations.add("ambiguous_schedule_mapping");
            boolean within=between(event.at,period.get("start"),period.get("end"));
            rows.add(map("key","missing:"+event.key,"kind","missing","at",event.at,"capture",null,"revision",null,"hasReceivedObservation",false,"status","missing","factors",null,"inWindow",between(event.at,window.get("start"),window.get("end")),
                "withinDay",within,"operatingDayKey",within?period.get("serviceDate"):"before:"+period.get("serviceDate"),"targetEligible",true,"exclusionReasons",List.of("missing_expected_capture"),"expectedSlotId",event.key,"continuityKey",text(event.plan,"planId")+":"+event.active.start,
                "contiguousToPrevious",false,"historyOriginKnown",false,"samplingPolicyVersion",event.plan.get("samplingPolicyVersion"),"cadenceMs",event.plan.get("cadenceMs"),"authorizedPhoneStudy",false));
        }
        rows.sort((a,b)->{int compared=localeCompare(text(a,"at"),text(b,"at"));return compared!=0?compared:localeCompare(text(a,"key"),text(b,"key"));});
        var expectedByKey=new HashMap<String,Expected>();for(var event:expected)expectedByKey.put(event.key,event);
        Map<String,Object> previous=null;
        for(int index=0;index<rows.size();index++){
            var row=rows.get(index);if(Objects.equals(row.get("kind"),"observation")&&strings(row.get("exclusionReasons")).contains("not_analysis_target"))continue;
            if(previous==null){previous=row;continue;}
            var current=expectedByKey.get(row.get("expectedSlotId"));var prior=expectedByKey.get(previous.get("expectedSlotId"));
            boolean contiguous=row.get("continuityKey")!=null&&Objects.equals(row.get("continuityKey"),previous.get("continuityKey"))&&current!=null&&prior!=null&&current.ordinal==prior.ordinal+1&&compare(row.get("at"),previous.get("at"))>0;
            rows.set(index,change(row,"contiguousToPrevious",contiguous));previous=rows.get(index);
        }
        var expectedInWindow=expected.stream().filter(ev->between(ev.at,window.get("start"),window.get("end"))).toList();
        boolean schedule=input.get("plans")!=null&&!limitations.contains("overlapping_sessions");
        for(var interval:active){
            String start=compare(interval.start,window.get("start"))>0?interval.start:text(window,"start");String end=compare(interval.end,window.get("end"))<0?interval.end:text(window,"end");
            if(compare(start,end)>=0)continue;
            var spans=plans.stream().filter(p->Objects.equals(p.get("sessionId"),interval.sessionId)&&Objects.equals(p.get("deviceId"),interval.deviceId)).sorted((a,b)->localeCompare(text(a,"start"),text(b,"start"))).toList();
            String through=start;for(var span:spans){if(compare(span.get("start"),through)>0)break;if(compare(span.get("end"),through)>0)through=text(span,"end");}
            if(compare(through,end)<0)schedule=false;
        }
        if(!schedule)limitations.add("schedule_unavailable");
        String state=unresolved?"unresolved":endUnknown?"end_unknown":anySession?"observed":sessions.get("completeFrom")!=null&&compare(sessions.get("completeFrom"),window.get("start"))<=0?"not_started":"unresolved";
        if(state.equals("unresolved"))limitations.add("session_unresolved");
        var sampling=new TreeSet<String>();for(var row:rows)if(Boolean.TRUE.equals(row.get("inWindow"))&&Boolean.TRUE.equals(row.get("targetEligible"))&&row.get("samplingPolicyVersion")!=null)sampling.add(text(row,"samplingPolicyVersion"));for(var ev:expectedInWindow)sampling.add(text(ev.plan,"samplingPolicyVersion"));
        long expectedCaptured=expectedInWindow.stream().filter(ev->matches.getOrDefault(ev.key,List.of()).size()==1).count();
        Long expectedCount=schedule&&!state.equals("unresolved")&&!state.equals("end_unknown")?(long)expectedInWindow.size():null;var ordered=limitations.stream().sorted().toList();
        var relevantContexts=contexts.stream().filter(c->active.stream().anyMatch(i->Objects.equals(i.sessionId,c.get("sessionId"))&&intersects(c.get("start"),c.get("end"),i.start,i.end))).toList();
        String hash=manifestHash(map("studentId",studentId,"period",period,"window",window,"policy",policy,"rows",rows,"sessionState",state,"limitations",ordered,"expectedObservations",expectedCount,"expectedCapturedObservations",expectedCaptured,"sessionManifest",sessionManifest,"contexts",relevantContexts));
        return map("studentId",studentId,"period",period,"window",window,"dataCutoff",cutoff,"policy",policy,"rows",rows,"sessionState",state,"limitations",ordered,"expectedObservations",expectedCount,
            "expectedCapturedObservations",expectedCaptured,"expectedSlotIdsInWindow",expectedInWindow.stream().map(ev->ev.key).toList(),"samplingPolicyVersions",new ArrayList<>(sampling),"duplicateCaptures",duplicateCaptures,"duplicateObservations",duplicateObservations,"inputManifestHash",hash);
    }
}
