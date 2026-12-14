package com.runnershigh.service.reports;

import com.runnershigh.service.aggregation.*;
import com.runnershigh.service.shared.ServiceTime;
import java.time.Clock;
import java.util.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Internal publication orchestration, not an HTTP endpoint or an automatically enabled scheduler.
 * Authoritative snapshot reads, job authorization and durable repository adapters remain explicit ports. */
public final class ReportPublicationEngine {
    @FunctionalInterface public interface Input {
        Object read(Map<String,Object> request);
        default InputSnapshot readSnapshot(Map<String,Object> request) {
            return new InputSnapshot(read(request),Map.of());
        }
    }
    public record InputSnapshot(Object aggregation,Map<String,Map<String,Object>> timelines) {
        public InputSnapshot {
            timelines = Map.copyOf(timelines);
        }
    }
    public interface Evidence {
        Object resolveMetadata(List<Map<String,Object>> candidates,ReportEvidenceCalls.Cancellation cancellation);
        Object dispatch(List<Map<String,Object>> intents,ReportEvidenceCalls.Cancellation cancellation);
    }
    public record Ports(Clock clock,Input input,ReportPublicationRepository repository,Evidence evidence){
        public Ports {Objects.requireNonNull(clock);Objects.requireNonNull(input);Objects.requireNonNull(repository);Objects.requireNonNull(evidence);}
    }
    private final Ports ports;private final ReportEvidenceCalls calls;
    public ReportPublicationEngine(Ports ports,ReportEvidenceCalls calls){this.ports=Objects.requireNonNull(ports);this.calls=Objects.requireNonNull(calls);}
    private String now(){return ServiceTime.format(ports.clock().instant());}
    /** Shared exact policy identity for the job registry, input reader and immutable publication. */
    public static String policyHash(Map<String,Object> schedule,Object aggregationPolicy,Object evidencePolicy){
        return manifestHash(map("period",schedule.get("period"),"firstDataCutoff",schedule.get("firstDataCutoff"),"supplementDataCutoff",schedule.get("supplementDataCutoff"),"aggregationPolicy",aggregationPolicy,"evidencePolicy",evidencePolicy,"templateVersion",ReportRenderer.TEMPLATE_VERSION));
    }
    private static List<String> unique(Collection<String> values){return values.stream().distinct().sorted().toList();}
    private static List<Map<String,Object>> maps(Object value){return records(value);}
    private static Map<String,Object> update(Map<String,Object> value,Object...fields){var copy=new LinkedHashMap<>(value);for(int i=0;i<fields.length;i+=2)copy.put((String)fields[i],fields[i+1]);return copy(copy);}
    private static long n(Map<String,Object> value,String key){return countValue(value.get(key));}
    private static String s(Map<String,Object> value,String key){return (String)value.get(key);}
    private static String evidenceKey(Map<String,Object> value){return canonical(Arrays.asList(value.get("studentId"),value.get("evidenceId"),value.get("contentHash")));}
    private static String reportId(String facility,String date,String student){return (student==null?"facility-report-":"student-report-")+manifestHash(Arrays.asList(facility,date,student));}
    public static boolean validEvidencePolicy(Object raw){
        if(raw==null)return true;if(!record(raw))return false;var p=object(raw);
        return version(p.get("version"))&&Objects.equals(p.get("strategy"),"finding_order_round_robin")
            &&Arrays.stream(new String[]{"maxPerStudent","maxPerReport","maxBytesPerReport","maxBytesPerImage"}).allMatch(k->count(p.get(k),0))
            &&Arrays.stream(new String[]{"metadataTimeoutMs","dispatchTimeoutMs"}).allMatch(k->count(p.get(k),1)&&countValue(p.get(k))<=2147483647L);
    }
    private record Prepared(Map<String,Object> input,Map<String,Object> aggregate,String semantic,String policy,Map<String,Map<String,Object>> rendered,
            Map<String,Map<String,Object>> timelines){}
    private record PreparedEvidence(List<Map<String,Object>> requested,List<Map<String,Object>> selected,List<Map<String,Object>> issues){}
    private record RosterUnavailable(Map<String,Object> outcome,String policyHash){}
    private String semanticHash(Map<String,Object> input,Map<String,Object> aggregate){
        var targetIds=new HashSet<Object>();for(var c:maps(input.get("captures"))){var sub=object(c.get("submission"));if(Objects.equals(sub.get("capturePurpose"),"study_analysis")&&Objects.equals(sub.get("analysisEligibility"),"eligible"))targetIds.add(sub.get("captureId"));}
        var selected=update(input,"captures",maps(input.get("captures")).stream().filter(c->targetIds.contains(object(c.get("submission")).get("captureId"))).toList(),"observations",maps(input.get("observations")).stream().filter(o->targetIds.contains(object(object(o.get("revision")).get("submission")).get("captureId"))).toList());
        var roster=object(aggregate.get("roster"));var students=Objects.equals(roster.get("status"),"ready")?maps(roster.get("students")):List.<Map<String,Object>>of();var projected=new ArrayList<Map<String,Object>>();var period=object(input.get("period"));
        for(var student:students){String studentId=s(student,"studentId");try{
            var prepared=AggregationPreparation.prepare(selected,studentId);var sessionIds=new HashSet<Object>();for(var row:maps(prepared.get("rows")))if(row.get("capture")!=null){var sid=object(object(row.get("capture")).get("submission")).get("sessionId");if(sid!=null)sessionIds.add(sid);}
            var events=maps(object(selected.get("sessions")).get("events"));var own=events.stream().filter(e->Objects.equals(e.get("studentId"),studentId)&&Objects.equals(e.get("facilityId"),period.get("facilityId"))).toList();var sessions=new ArrayList<Map<String,Object>>();
            for(String sessionId:unique(own.stream().map(e->s(e,"sessionId")).toList())){
                var replay=StudySessionReplay.replay(events,map("sessionId",sessionId,"dataCutoff",input.get("dataCutoff")));
                boolean touches=maps(replay.get("intervals")).stream().anyMatch(i->compare(i.get("start"),period.get("end"))<0&&(i.get("end")==null||compare(i.get("end"),period.get("start"))>0));
                if(!touches&&!sessionIds.contains(sessionId)&&own.stream().noneMatch(event->Objects.equals(event.get("sessionId"),sessionId)&&between(event.get("occurredAt"),period.get("start"),period.get("end"))))continue;
                sessions.add(map("sessionId",sessionId,"status",replay.get("status"),"endStatus",replay.get("endStatus"),"intervals",replay.get("intervals"),"selectedEvents",maps(replay.get("selectedEvents")).stream().map(event->update(event,"receivedAt",null)).toList()));
            }
            projected.add(map("studentId",studentId,"sessionState",prepared.get("sessionState"),"limitations",prepared.get("limitations"),"expectedObservations",prepared.get("expectedObservations"),"expectedSlotIdsInWindow",prepared.get("expectedSlotIdsInWindow"),"samplingPolicyVersions",prepared.get("samplingPolicyVersions"),"sessions",sessions,"rows",maps(prepared.get("rows")).stream().map(row->update(row,"capture",row.get("capture")==null?null:update(object(row.get("capture")),"receivedAt",null),"revision",row.get("revision")==null?null:update(object(row.get("revision")),"receivedAt",null))).toList()));
        }catch(RuntimeException failed){projected.add(map("studentId",studentId,"status","processing_failed"));}}
        projected.sort((a,b)->localeCompare(s(a,"studentId"),s(b,"studentId")));var ordered=new ArrayList<>(students);ordered.sort((a,b)->localeCompare(s(a,"studentId"),s(b,"studentId")));
        return manifestHash(map("period",input.get("period"),"roster",Objects.equals(roster.get("status"),"ready")?map("rosterVersion",roster.get("rosterVersion"),"students",ordered.stream().map(student->update(student,"teacherAccountIds",unique(strings(student.get("teacherAccountIds"))))).toList()):null,"students",projected));
    }
    private Object prepare(Map<String,Object> schedule,String slot,Map<String,Object> policy,String triggeredAt){
        var plan=ReportSchedule.plan(schedule,slot,triggeredAt);if(!Objects.equals(plan.get("status"),"due"))return plan;final InputSnapshot snapshot;
        try{snapshot=ports.input().readSnapshot(map("period",plan.get("period"),"dataCutoff",plan.get("dataCutoff")));}catch(RuntimeException failed){return map("status","retryable_error","reason","read_failed");}
        var checked=AggregationInput.validate(snapshot.aggregation());if(!Objects.equals(checked.get("ok"),true))return map("status","invalid_input","issues",checked.get("issues"));var input=object(checked.get("value"));var period=object(plan.get("period"));var window=object(input.get("window"));
        if(!Objects.equals(input.get("dataCutoff"),plan.get("dataCutoff"))||!canonical(input.get("period")).equals(canonical(period))||!Objects.equals(object(input.get("policy")).get("scope"),"day")||!Objects.equals(window.get("start"),period.get("start"))||!Objects.equals(window.get("end"),period.get("end")))return map("status","invalid_input","issues",List.of("publication_snapshot_scope"));
        var aggregate=StudyAggregator.aggregate(input);if(Objects.equals(aggregate.get("status"),"invalid_input"))return aggregate;
        if (Objects.equals(aggregate.get("status"),"roster_unavailable")) {
            var roster=object(aggregate.get("roster"));
            var reason=Objects.equals(roster.get("status"),"unavailable")?roster.get("reason"):"not_loaded";
            return new RosterUnavailable(map("status","roster_unavailable","reason",reason),
                    policyHash(schedule,input.get("policy"),policy));
        }
        var rendered=new LinkedHashMap<String,Map<String,Object>>();try{for(var student:maps(aggregate.get("students")))if(Objects.equals(student.get("status"),"available"))rendered.put(s(student,"studentId"),ReportRenderer.render(object(student.get("aggregate")),map("periodMinutes",object(input.get("policy")).get("periodMinutes"))));}catch(RuntimeException invalid){return map("status","invalid_input","issues",List.of("report_render_context"));}
        var timelines = new TreeMap<String,Map<String,Object>>();
        try {
            for (String student : rendered.keySet()) {
                if (!snapshot.timelines().containsKey(student)) continue;
                var timeline = copy(snapshot.timelines().get(student));
                ReportTimeline.validate(timeline,period);
                timelines.put(student,timeline);
            }
        } catch (RuntimeException invalid) {
            return map("status","invalid_input","issues",List.of("publication_timeline_scope"));
        }
        String semantic = semanticHash(input,aggregate);
        if (!timelines.isEmpty()) semantic = manifestHash(map("report",semantic,"timelines",timelines));
        return new Prepared(input,aggregate,semantic,policyHash(schedule,input.get("policy"),policy),rendered,timelines);
    }
    private static boolean matches(Map<String,Object> value,Map<String,Object> ref){return Objects.equals(value.get("evidenceId"),ref.get("evidenceId"))&&Objects.equals(value.get("contentHash"),ref.get("contentHash"));}
    private PreparedEvidence candidates(Prepared prepared){
        var issues=new ArrayList<Map<String,Object>>();var perStudent=new ArrayList<List<Map<String,Object>>>();var ids=new ArrayList<>(prepared.rendered().keySet());ids.sort(AggregationSupport::localeCompare);
        for(String studentId:ids){var student=maps(prepared.aggregate().get("students")).stream().filter(st->Objects.equals(st.get("studentId"),studentId)).findFirst().orElseThrow();if(!Objects.equals(student.get("status"),"available")){perStudent.add(List.of());continue;}var aggregate=object(student.get("aggregate"));var content=prepared.rendered().get(studentId);var refs=new ArrayList<Map<String,Object>>();
            for(var finding:maps(content.get("findings")))for(var original:maps(aggregate.get("findings")))if(Objects.equals(finding.get("findingId"),original.get("findingId")))refs.addAll(maps(original.get("evidenceRefs")));refs.addAll(maps(content.get("evidenceRefs")));
            var rows=maps(AggregationPreparation.prepare(prepared.input(),studentId).get("rows")).stream().filter(row->Boolean.TRUE.equals(row.get("inWindow"))&&Boolean.TRUE.equals(row.get("withinDay"))&&Boolean.TRUE.equals(row.get("targetEligible"))&&Objects.equals(row.get("status"),"eligible")&&row.get("capture")!=null&&row.get("factors")!=null&&Boolean.TRUE.equals(row.get("hasReceivedObservation"))&&row.get("revision")!=null&&Objects.equals(object(row.get("revision")).get("compatibility"),"compatible")&&Objects.equals(object(object(row.get("revision")).get("submission")).get("inferenceStatus"),"success")).toList();
            var seen=new HashSet<String>();var selected=new ArrayList<Map<String,Object>>();
            for(var ref:refs){if(!seen.add(canonical(Arrays.asList(ref.get("evidenceId"),ref.get("contentHash")))))continue;var supporting=new ArrayList<Map<String,Object>>();
                for(var row:rows){var capture=object(object(row.get("capture")).get("submission"));if(capture.get("imageRef")==null||!matches(object(capture.get("imageRef")),ref))continue;
                    var episodes=maps(object(aggregate.get("facts")).get("episodes")).stream().filter(ep->((List<?>)ep.get("captureIds")).contains(capture.get("captureId"))&&maps(ep.get("evidenceRefs")).stream().anyMatch(r->matches(r,ref))).map(ep->s(ep,"episodeId")).toList();var episodeIds=unique(episodes);var factors=object(row.get("factors"));
                    boolean stable=!Boolean.TRUE.equals(row.get("authorizedPhoneStudy"))&&Objects.equals(factors.get("person_visible"),"yes")&&Objects.equals(factors.get("reading_or_writing"),"yes")&&Objects.equals(factors.get("phone_interaction"),"no")&&Objects.equals(factors.get("desk_resting"),"no");
                    var findingIds=unique(maps(aggregate.get("findings")).stream().filter(f->maps(f.get("evidenceRefs")).stream().anyMatch(r->matches(r,ref))&&(Objects.equals(f.get("kind"),"stable_study_observation")?stable:strings(f.get("episodeIds")).stream().anyMatch(episodeIds::contains))).map(f->s(f,"findingId")).toList());
                    if(!episodeIds.isEmpty()||!findingIds.isEmpty())supporting.add(update(ref,"facilityId",object(prepared.input().get("period")).get("facilityId"),"studentId",studentId,"captureId",capture.get("captureId"),"deviceId",capture.get("deviceId"),"capturedAt",capture.get("capturedAt"),"findingIds",findingIds,"episodeIds",episodeIds));
                }
                supporting.sort((a,b)->{int c=localeCompare(s(a,"capturedAt"),s(b,"capturedAt"));return c!=0?c:localeCompare(s(a,"captureId"),s(b,"captureId"));});
                if(!supporting.isEmpty())selected.add(supporting.getFirst());else issues.add(update(ref,"studentId",studentId,"reason","source_capture_unresolved"));
            }perStudent.add(selected);
        }
        var requested=new ArrayList<Map<String,Object>>();for(int round=0;;round++){boolean found=false;for(var values:perStudent)if(values.size()>round){requested.add(values.get(round));found=true;}if(!found)break;}return new PreparedEvidence(requested,List.of(),issues);
    }
    private static Map<String,Object> resolved(Map<String,Object> candidate,Object raw){
        if(!(raw instanceof List<?> list))return null;var entries=list.stream().filter(com.runnershigh.service.observations.ObservationValues::record).map(com.runnershigh.service.observations.ObservationValues::object).filter(e->Objects.equals(e.get("facilityId"),candidate.get("facilityId"))&&Objects.equals(e.get("studentId"),candidate.get("studentId"))&&matches(e,candidate)).toList();if(entries.isEmpty())return null;var entry=entries.getFirst();
        if(!Objects.equals(entry.get("captureId"),candidate.get("captureId"))||!Objects.equals(entry.get("deviceId"),candidate.get("deviceId"))||!count(entry.get("byteSize"),1)||!member(entry.get("mimeType"),"image/jpeg","image/png","image/webp")||entries.stream().anyMatch(other->!canonical(other).equals(canonical(entry))))return null;
        return map("facilityId",candidate.get("facilityId"),"studentId",candidate.get("studentId"),"evidenceId",candidate.get("evidenceId"),"contentHash",candidate.get("contentHash"),"captureId",candidate.get("captureId"),"deviceId",candidate.get("deviceId"),"byteSize",entry.get("byteSize"),"mimeType",entry.get("mimeType"));
    }
    private Object metadata(List<Map<String,Object>> requested,long timeout){return calls.run(timeout,cancellation->snapshot(ports.evidence().resolveMetadata(maps(snapshot(requested)),cancellation)));}
    private PreparedEvidence prepareEvidence(Prepared prepared,Map<String,Object> policy){
        if(policy==null)return new PreparedEvidence(List.of(),List.of(),List.of());var binding=candidates(prepared);if(binding.requested().isEmpty())return binding;Object response;try{response=metadata(binding.requested(),n(policy,"metadataTimeoutMs"));}catch(RuntimeException failed){response=null;}
        var selected=new ArrayList<Map<String,Object>>();var issues=new ArrayList<>(binding.issues());long total=0;var counts=new HashMap<Object,Long>();
        for(var candidate:binding.requested()){var metadata=resolved(candidate,response);String reason=null;
            if(metadata==null)reason="metadata_unavailable";else if(n(metadata,"byteSize")>n(policy,"maxBytesPerImage")||n(metadata,"byteSize")>n(policy,"maxBytesPerReport")-total||selected.size()>=n(policy,"maxPerReport")||counts.getOrDefault(candidate.get("studentId"),0L)>=n(policy,"maxPerStudent"))reason="selection_limit";
            if(reason!=null){issues.add(map("studentId",candidate.get("studentId"),"evidenceId",candidate.get("evidenceId"),"contentHash",candidate.get("contentHash"),"reason",reason));continue;}
            selected.add(map("candidate",candidate,"metadata",metadata));total+=n(metadata,"byteSize");counts.merge(candidate.get("studentId"),1L,Long::sum);
        }return new PreparedEvidence(binding.requested(),selected,issues);
    }
    private static Map<String,Object> intent(Map<String,Object> candidate,Map<String,Object> metadata,Map<String,Object> work){return update(metadata,"intentId","report-evidence-"+manifestHash(Arrays.asList(candidate.get("reportId"),candidate.get("reportRevision"),evidenceKey(candidate),object(work.get("policy")).get("version"))),"facilityId",work.get("facilityId"),"serviceDate",work.get("serviceDate"),"facilityReportId",work.get("facilityReportId"),"facilityRevision",work.get("facilityRevision"),"reportId",candidate.get("reportId"),"reportRevision",candidate.get("reportRevision"),"purpose","report_evidence","findingIds",candidate.get("findingIds"),"episodeIds",candidate.get("episodeIds"),"selectedAt",work.get("selectedAt"),"capturedAt",candidate.get("capturedAt"),"policyVersion",object(work.get("policy")).get("version"));}
    private void completePending(Map<String,Object> state){
        var work=object(state.get("work"));var pending=new HashSet<Object>();for(var entry:maps(state.get("resolutions")))if(Objects.equals(entry.get("status"),"pending_metadata"))pending.add(entry.get("candidateKey"));var requested=maps(work.get("candidates")).stream().filter(c->pending.contains(evidenceKey(c))).toList();if(requested.isEmpty())return;final Object response;try{response=metadata(requested,n(object(work.get("policy")),"metadataTimeoutMs"));}catch(RuntimeException failed){return;}
        ports.repository().transaction(s(work,"facilityId"),s(work,"serviceDate"),tx->{var current=tx.getEvidenceSelection(s(work,"workId"));if(current==null||!canonical(current.get("work")).equals(canonical(work)))throw new IllegalStateException("evidence_selection_identity_conflict");var currentWork=object(current.get("work"));var policy=object(currentWork.get("policy"));var resolutions=new ArrayList<>(maps(current.get("resolutions")));long selected=0,total=0;var perStudent=new HashMap<Object,Long>();
            for(var entry:resolutions)if(Objects.equals(entry.get("status"),"selected")){selected++;if(entry.get("metadata")!=null){var metadata=object(entry.get("metadata"));total+=n(metadata,"byteSize");perStudent.merge(metadata.get("studentId"),1L,Long::sum);}}
            for(var candidate:maps(currentWork.get("candidates"))){int index=-1;for(int i=0;i<resolutions.size();i++)if(Objects.equals(resolutions.get(i).get("candidateKey"),evidenceKey(candidate))){index=i;break;}if(index<0)continue;var entry=resolutions.get(index);if(!Objects.equals(entry.get("status"),"pending_metadata"))continue;var metadata=resolved(candidate,response);
                if(selected>=n(policy,"maxPerReport")||perStudent.getOrDefault(candidate.get("studentId"),0L)>=n(policy,"maxPerStudent")||metadata!=null&&(n(metadata,"byteSize")>n(policy,"maxBytesPerImage")||n(metadata,"byteSize")>n(policy,"maxBytesPerReport")-total)){resolutions.set(index,update(entry,"status","selection_limit"));continue;}if(metadata==null)continue;
                var intent=intent(candidate,metadata,currentWork);tx.putEvidenceIntent(intent);resolutions.set(index,update(entry,"status","selected","metadata",metadata,"intentId",intent.get("intentId")));selected++;total+=n(metadata,"byteSize");perStudent.merge(candidate.get("studentId"),1L,Long::sum);
            }
            if(!canonical(resolutions).equals(canonical(current.get("resolutions"))))tx.putEvidenceSelection(map("work",currentWork,"resolutions",resolutions));return null;
        });
    }
    public Map<String,Object> dispatchPending(String facility,String date,long timeout,boolean resolvePendingMetadata){
        if(timeout<1||timeout>2147483647L)return map("status","pending","attempted",0);
        if(resolvePendingMetadata)try{for(var state:ports.repository().listPendingEvidenceSelections(facility,date)){var work=object(state.get("work"));if(Objects.equals(work.get("facilityId"),facility)&&Objects.equals(work.get("serviceDate"),date))completePending(state);}}catch(RuntimeException unavailable){/* Already prepared intents may still proceed. */}
        final List<Map<String,Object>> intents;try{intents=ports.repository().listPendingEvidence(facility,date);}catch(RuntimeException unavailable){return map("status","pending","attempted",0);}
        if(intents.stream().anyMatch(i->!Objects.equals(i.get("facilityId"),facility)||!Objects.equals(i.get("serviceDate"),date)))return map("status","pending","attempted",0);if(intents.isEmpty())return map("status","attempted","attempted",0);
        final String attemptedAt;try{attemptedAt=now();}catch(RuntimeException failed){return map("status","pending","attempted",0);}if(!instant(attemptedAt))return map("status","pending","attempted",0);
        Object response;try{response=calls.run(timeout,cancellation->snapshot(ports.evidence().dispatch(maps(snapshot(intents)),cancellation)));}catch(RuntimeException failed){response=null;}var raw=response;var dispatches=new ArrayList<Map<String,Object>>();
        for(var intent:intents){var values=raw instanceof List<?> list?list.stream().filter(com.runnershigh.service.observations.ObservationValues::record).map(com.runnershigh.service.observations.ObservationValues::object).filter(v->Objects.equals(v.get("intentId"),intent.get("intentId"))).toList():List.<Map<String,Object>>of();var value=values.isEmpty()?null:values.getFirst();String status="pending";Object requestId=null;
            if(values.size()==1&&Objects.equals(value.get("status"),"request_registered")&&id(value.get("requestId"))){status="request_registered";requestId=value.get("requestId");}else if(values.size()==1&&Objects.equals(value.get("status"),"unavailable"))status="unavailable";
            dispatches.add(map("intentId",intent.get("intentId"),"attemptedAt",attemptedAt,"status",status,"requestId",requestId));}
        try{ports.repository().recordEvidenceDispatch(facility,date,dispatches);}catch(RuntimeException failed){return map("status","pending","attempted",intents.size());}return map("status","attempted","attempted",intents.size());
    }
    private Map<String,Object> publish(Map<String,Object> schedule,String slot,Map<String,Object> policy,String triggeredAt){
        var plan=ReportSchedule.plan(schedule,slot,triggeredAt);
        if(!Objects.equals(plan.get("status"),"due"))return plan;
        var period=object(plan.get("period"));String facility=s(period,"facilityId"),date=s(period,"serviceDate");
        Object preparation=prepare(schedule,slot,policy,triggeredAt);
        if (preparation instanceof RosterUnavailable unavailable) {
            try {
                ports.repository().recordRosterUnavailable(facility,date,unavailable.policyHash());
                return unavailable.outcome();
            } catch (RuntimeException failed) {
                return map("status","retryable_error","reason","repository_failed");
            }
        }
        if(!(preparation instanceof Prepared prepared))return object(preparation);
        var evidence=prepareEvidence(prepared,policy);final Map<String,Object> result;
        try{result=ports.repository().transaction(facility,date,tx->{var latest=tx.getLatest();var completed=tx.getSlot(slot);
            if(latest!=null&&!Objects.equals(object(latest.get("metadata")).get("policyHash"),prepared.policy()))return map("status","policy_change_requires_command");
            if(completed!=null){var bundle=tx.getRevision(n(completed,"facilityRevision"));if(bundle==null)throw new IllegalStateException("missing_committed_revision");String status=Objects.equals(completed.get("inputSemanticHash"),prepared.semantic())?Objects.equals(completed.get("outcome"),"unchanged")?"unchanged":"duplicate":"slot_locked";return map("status",status,"bundle",bundle);}
            if(slot.equals("supplement_02")&&latest==null)throw new IllegalStateException("first_publication_missing");String publishedAt=now();if(!instant(publishedAt)||compare(publishedAt,triggeredAt)<0)throw new IllegalStateException("invalid_publication_clock");
            if(slot.equals("supplement_02")&&latest!=null&&Objects.equals(object(latest.get("metadata")).get("inputSemanticHash"),prepared.semantic())){tx.putSlot(map("slot",slot,"outcome","unchanged","inputSemanticHash",prepared.semantic(),"policyHash",prepared.policy(),"facilityRevision",object(latest.get("facility")).get("revision"),"evaluatedAt",publishedAt,"dataCutoff",plan.get("dataCutoff")));return map("status","unchanged","bundle",latest);}
            long revision=latest==null?1:n(object(latest.get("facility")),"revision")+1;String facilityReportId=reportId(facility,date,null);var reports=new ArrayList<Map<String,Object>>();
            for(var student:maps(prepared.aggregate().get("students"))){if(!Objects.equals(student.get("status"),"available"))continue;String studentId=s(student,"studentId");var previous=latest==null?null:maps(latest.get("reports")).stream().filter(r->Objects.equals(object(r.get("facts")).get("studentId"),studentId)).findFirst().orElse(null);var content=prepared.rendered().get(studentId);var attention=object(prepared.input().get("policy")).get("attention");
                var report = map("reportId",reportId(facility,date,studentId),"revision",previous==null?1:n(previous,"revision")+1,"facts",object(student.get("aggregate")).get("facts"),"generatedAt",publishedAt,"publishedAt",publishedAt,"ruleVersion",attention==null?null:object(attention).get("version"),"templateVersion",content.get("templateVersion"),"supersedes",previous==null?null:pick(previous,"reportId","revision"),"findings",content.get("findings"),"summary",content.get("summary"),"evidenceRefs",content.get("evidenceRefs"),"content",content);
                var timeline = prepared.timelines().get(studentId);
                reports.add(timeline == null ? report : update(report,"timeline",timeline));}
            Map<String,Object> work=null;if(policy!=null){var saved=new ArrayList<Map<String,Object>>();for(var candidate:evidence.requested()){var report=reports.stream().filter(r->Objects.equals(object(r.get("facts")).get("studentId"),candidate.get("studentId"))).findFirst().orElseThrow();saved.add(update(candidate,"reportId",report.get("reportId"),"reportRevision",report.get("revision")));}work=map("workId","report-selection-"+manifestHash(Arrays.asList(facilityReportId,revision,policy.get("version"))),"facilityId",facility,"serviceDate",date,"facilityReportId",facilityReportId,"facilityRevision",revision,"selectedAt",publishedAt,"policy",policy,"candidates",saved);}
            var intents=new ArrayList<Map<String,Object>>();if(work!=null)for(var chosen:evidence.selected()){var candidate=object(chosen.get("candidate"));var saved=maps(work.get("candidates")).stream().filter(c->evidenceKey(c).equals(evidenceKey(candidate))).findFirst().orElseThrow();intents.add(intent(saved,object(chosen.get("metadata")),work));}
            Map<String,Object> state=null;if(work!=null){var resolutions=new ArrayList<Map<String,Object>>();for(var candidate:maps(work.get("candidates"))){var chosen=evidence.selected().stream().filter(entry->evidenceKey(object(entry.get("candidate"))).equals(evidenceKey(candidate))).findFirst().orElse(null);var selectedIntent=intents.stream().filter(i->evidenceKey(i).equals(evidenceKey(candidate))).findFirst().orElse(null);var issue=evidence.issues().stream().filter(i->evidenceKey(i).equals(evidenceKey(candidate))).findFirst().orElse(null);resolutions.add(map("candidateKey",evidenceKey(candidate),"status",chosen!=null?"selected":issue!=null&&Objects.equals(issue.get("reason"),"selection_limit")?"selection_limit":"pending_metadata","metadata",chosen==null?null:chosen.get("metadata"),"intentId",selectedIntent==null?null:selectedIntent.get("intentId")));}state=map("work",work,"resolutions",resolutions);}
            var studentManifest=new ArrayList<Map<String,Object>>();for(var student:maps(prepared.aggregate().get("students"))){if(Objects.equals(student.get("status"),"failed"))studentManifest.add(map("status","failed","studentId",student.get("studentId"),"reason","processing_failed"));else{var report=reports.stream().filter(r->Objects.equals(object(r.get("facts")).get("studentId"),student.get("studentId"))).findFirst().orElseThrow();studentManifest.add(map("status","available","studentId",student.get("studentId"),"reportId",report.get("reportId"),"revision",report.get("revision")));}}
            var selections=new ArrayList<Map<String,Object>>();for(var report:reports){var studentId=object(report.get("facts")).get("studentId");var issues=evidence.issues().stream().filter(i->Objects.equals(i.get("studentId"),studentId)).map(i->pick(i,"evidenceId","reason")).toList();selections.add(map("studentId",studentId,"reportId",report.get("reportId"),"revision",report.get("revision"),"status",policy==null?"unconfigured":issues.stream().anyMatch(i->!Objects.equals(i.get("reason"),"selection_limit"))?"metadata_unavailable":"prepared","intentIds",intents.stream().filter(i->Objects.equals(i.get("studentId"),studentId)).map(i->i.get("intentId")).toList(),"issues",issues));}
            var counts=object(prepared.aggregate().get("counts"));var bundle=map("facility",map("facilityReportId",facilityReportId,"revision",revision,"roster",prepared.aggregate().get("roster"),"publicationSlot",slot,"publicationState",n(counts,"processingFailedStudents")>0||n(counts,"limitedStudents")>0?"limited":"published","dataCutoff",plan.get("dataCutoff"),"publishedAt",publishedAt,"students",studentManifest),"reports",reports,"counts",counts,"metadata",map("publicationKind",slot.equals("supplement_02")?"supplement":compare(triggeredAt,plan.get("scheduledAt"))>0?"delayed_first":"first","scheduledAt",plan.get("scheduledAt"),"generatedAt",publishedAt,"inputSemanticHash",prepared.semantic(),"policyHash",prepared.policy(),"aggregationPolicy",prepared.input().get("policy"),"evidencePolicy",policy,"supersedes",latest==null?null:pick(object(latest.get("facility")),"facilityReportId","revision")),"evidenceSelections",selections);
            tx.putBundle(bundle,intents);if(state!=null)tx.putEvidenceSelection(state);tx.putSlot(map("slot",slot,"outcome","published","inputSemanticHash",prepared.semantic(),"policyHash",prepared.policy(),"facilityRevision",revision,"evaluatedAt",publishedAt,"dataCutoff",plan.get("dataCutoff")));return map("status","published","bundle",bundle);
        });}catch(RuntimeException failed){return map("status","retryable_error","reason","repository_failed");}
        if(result.containsKey("bundle")&&policy!=null)dispatchPending(facility,date,n(policy,"dispatchTimeoutMs"),!Objects.equals(result.get("status"),"published"));return result;
    }
    public Map<String,Object> run(Object raw){
        if(!record(raw)||!record(object(raw).get("schedule")))return map("status","invalid_configuration","reason","invalid_trigger");final Map<String,Object> request;try{request=object(snapshot(raw));}catch(RuntimeException invalid){return map("status","invalid_configuration","reason","invalid_trigger");}
        if(!request.containsKey("evidencePolicy")||!validEvidencePolicy(request.get("evidencePolicy")))return map("status","invalid_configuration","reason","invalid_evidence_policy");var policy=request.get("evidencePolicy")==null?null:object(request.get("evidencePolicy"));final String now;try{now=now();}catch(RuntimeException invalid){return map("status","invalid_configuration","reason","invalid_clock");}
        var schedule=object(request.get("schedule"));var plan=ReportSchedule.plan(schedule,request.get("slot"),now);if(!Objects.equals(plan.get("status"),"due"))return plan;String slot=(String)request.get("slot");Map<String,Object> recovered=null;
        if(slot.equals("supplement_02")){final Map<String,Object> latest;try{var period=object(plan.get("period"));latest=ports.repository().getLatest(s(period,"facilityId"),s(period,"serviceDate"));}catch(RuntimeException failed){return map("status","retryable_error","reason","repository_failed");}if(latest==null){var recovery=publish(schedule,"first_22",policy,now);if(!recovery.containsKey("bundle"))return recovery;recovered=object(recovery.get("bundle"));}}
        var result=publish(schedule,slot,policy,now);return recovered==null?result:update(result,"recoveredFirst",recovered);
    }
}
