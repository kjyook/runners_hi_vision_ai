package com.runnershigh.service.reports;

import com.runnershigh.service.evidence.EvidenceWire;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Private relational/JSON agreement and append-only crosslink checks. Never supplies authority. */
final class ReportLedger {
    private ReportLedger(){}
    static IllegalStateException failure(){return new IllegalStateException("invalid_stored_report");}
    static void require(boolean value){if(!value)throw failure();}
    static String text(Map<String,Object>v,String key){require(v.get(key) instanceof String);return (String)v.get(key);}
    static long integer(Map<String,Object>v,String key){require(count(v.get(key),0));return countValue(v.get(key));}
    static long timestamp(Map<String,Object>row,String key){Object v=row.get(key);require(number(v,-MAX,MAX)&&((Number)v).doubleValue()==Math.rint(((Number)v).doubleValue()));return ((Number)v).longValue();}
    static long epoch(Object value){require(instant(value));return ms(value);}
    static boolean date(Object value){return value instanceof String s&&s.matches("\\d{4}-\\d{2}-\\d{2}")&&instant(s+"T00:00:00.000Z");}
    static Map<String,Object> period(Map<String,Object>bundle){return object(object(object(bundle.get("facility")).get("roster")).get("period"));}
    static void scope(Map<String,Object>bundle,String facility,String date){var p=period(bundle);require(Objects.equals(p.get("facilityId"),facility)&&Objects.equals(p.get("serviceDate"),date));}
    static Map<String,Object> bundleRow(Map<String,Object>row){
        try{var v=ReportRecords.bundle(json(text(row,"record_json")));var facility=object(v.get("facility"));var metadata=object(v.get("metadata"));scope(v,text(row,"facility_id"),text(row,"service_date"));
            require(integer(row,"revision")==integer(facility,"revision")&&Objects.equals(row.get("facility_report_id"),facility.get("facilityReportId"))&&Objects.equals(row.get("policy_hash"),metadata.get("policyHash"))&&Objects.equals(row.get("semantic_hash"),metadata.get("inputSemanticHash"))&&timestamp(row,"data_cutoff_ms")==epoch(facility.get("dataCutoff"))&&timestamp(row,"published_at_ms")==epoch(facility.get("publishedAt")));return v;
        }catch(RuntimeException bad){throw failure();}
    }
    static Map<String,Object> slotRow(Map<String,Object>row){try{var v=ReportRecords.slot(json(text(row,"record_json")));require(Objects.equals(row.get("slot"),v.get("slot"))&&integer(row,"facility_revision")==integer(v,"facilityRevision"));return v;}catch(RuntimeException bad){throw failure();}}
    static Map<String,Object> selectionRow(Map<String,Object>row){try{var v=ReportRecords.selection(json(text(row,"record_json")));var work=object(v.get("work"));require(Objects.equals(row.get("work_id"),work.get("workId"))&&Objects.equals(row.get("facility_id"),work.get("facilityId"))&&Objects.equals(row.get("service_date"),work.get("serviceDate"))&&integer(row,"facility_revision")==integer(work,"facilityRevision"));return v;}catch(RuntimeException bad){throw failure();}}
    static Map<String,Object> intentRow(Map<String,Object>row){try{var v=ReportRecords.intent(json(text(row,"record_json")));for(var e:Map.ofEntries(Map.entry("intent_id","intentId"),Map.entry("facility_id","facilityId"),Map.entry("service_date","serviceDate"),Map.entry("report_id","reportId"),Map.entry("student_id","studentId"),Map.entry("device_id","deviceId"),Map.entry("capture_id","captureId"),Map.entry("evidence_id","evidenceId"),Map.entry("content_hash","contentHash")).entrySet())require(Objects.equals(row.get(e.getKey()),v.get(e.getValue())));
            require(integer(row,"facility_revision")==integer(v,"facilityRevision")&&integer(row,"report_revision")==integer(v,"reportRevision")&&member(row.get("state"),"pending","request_registered","unavailable")&&count(row.get("attempts"),0));
            require(Objects.equals(row.get("state"),"request_registered")?id(row.get("request_id")):row.get("request_id")==null);require(integer(row,"attempts")==0?row.get("attempted_at_ms")==null:number(row.get("attempted_at_ms"),-MAX,MAX)&&((Number)row.get("attempted_at_ms")).doubleValue()==Math.rint(((Number)row.get("attempted_at_ms")).doubleValue()));return v;
        }catch(RuntimeException bad){throw failure();}}
    static Map<String,Object> document(Map<String,Object>bundle,String reportId,long revision){var matches=records(bundle.get("reports")).stream().filter(r->Objects.equals(r.get("reportId"),reportId)&&integer(r,"revision")==revision).toList();require(matches.size()==1);return matches.getFirst();}
    static Map<String,Object> studentRow(Map<String,Object>row,Map<String,Object>bundle){var doc=document(bundle,text(row,"report_id"),integer(row,"revision"));scope(bundle,text(row,"facility_id"),text(row,"service_date"));require(integer(object(bundle.get("facility")),"revision")==integer(row,"facility_revision")&&Objects.equals(object(doc.get("facts")).get("studentId"),row.get("student_id"))&&doc.equals(copy(json(text(row,"record_json")))));return doc;}
    static Map<String,Object> binding(Map<String,Object>value){return EvidenceWire.binding(pick(value,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash"));}
    static String key(Map<String,Object>value){return canonical(List.of(value.get("studentId"),value.get("evidenceId"),value.get("contentHash")));}
    private static boolean ref(List<Map<String,Object>>refs,Map<String,Object>value){return refs.stream().anyMatch(r->Objects.equals(r.get("evidenceId"),value.get("evidenceId"))&&Objects.equals(r.get("contentHash"),value.get("contentHash")));}
    static void supports(Map<String,Object>bundle,Map<String,Object>candidate){
        scope(bundle,text(candidate,"facilityId"),text(candidate,"serviceDate"));var facility=object(bundle.get("facility"));require(integer(facility,"revision")==integer(candidate,"facilityRevision")&&Objects.equals(facility.get("facilityReportId"),candidate.get("facilityReportId")));
        var doc=document(bundle,text(candidate,"reportId"),integer(candidate,"reportRevision"));var facts=object(doc.get("facts"));var input=object(facts.get("input"));var p=object(facts.get("period"));var b=binding(candidate);
        require(Objects.equals(facts.get("studentId"),b.get("studentId"))&&between(candidate.get("capturedAt"),p.get("start"),p.get("end"))&&compare(candidate.get("selectedAt"),doc.get("publishedAt"))==0);
        require(records(input.get("selected")).stream().anyMatch(r->Objects.equals(r.get("captureId"),candidate.get("captureId"))));
        require(records(input.get("excluded")).stream().noneMatch(r->Objects.equals(r.get("captureId"),candidate.get("captureId"))&&!Objects.equals(r.get("reason"),"focus_authorized_phone_study")));
        require(ref(records(doc.get("evidenceRefs")),candidate));var content=object(doc.get("content"));var supporting=records(object(content.get("supportingFacts")).get("findings"));
        var episodeIds=strings(candidate.get("episodeIds"));var findingIds=strings(candidate.get("findingIds"));require(!episodeIds.isEmpty()||!findingIds.isEmpty());
        for(String id:episodeIds){var matches=records(facts.get("episodes")).stream().filter(e->Objects.equals(e.get("episodeId"),id)).toList();require(matches.size()==1);var episode=matches.getFirst();require(Objects.equals(episode.get("facilityId"),b.get("facilityId"))&&Objects.equals(episode.get("studentId"),b.get("studentId"))&&strings(episode.get("captureIds")).contains(candidate.get("captureId"))&&ref(records(episode.get("evidenceRefs")),candidate));}
        for(String id:findingIds){var matches=supporting.stream().filter(f->Objects.equals(f.get("findingId"),id)).toList();require(matches.size()==1);var finding=matches.getFirst();require(ref(records(finding.get("evidenceRefs")),candidate));
            if(Objects.equals(finding.get("kind"),"stable_study_observation"))require(records(input.get("excluded")).stream().noneMatch(r->Objects.equals(r.get("captureId"),candidate.get("captureId"))));
            else require(strings(finding.get("episodeIds")).stream().anyMatch(episodeIds::contains));}
    }
    static void selectionSupports(Map<String,Object>bundle,Map<String,Object>selection){
        var work=object(selection.get("work"));scope(bundle,text(work,"facilityId"),text(work,"serviceDate"));var f=object(bundle.get("facility"));
        require(integer(f,"revision")==integer(work,"facilityRevision")&&Objects.equals(work.get("facilityReportId"),f.get("facilityReportId"))&&Objects.equals(work.get("selectedAt"),f.get("publishedAt"))&&Objects.equals(work.get("policy"),object(bundle.get("metadata")).get("evidencePolicy")));
        for(var candidate:records(work.get("candidates"))){var enriched=new LinkedHashMap<>(candidate);for(String field:new String[]{"serviceDate","facilityRevision","facilityReportId","selectedAt"})enriched.put(field,work.get(field));supports(bundle,copy(enriched));}
    }
    static void selectionHistory(Map<String,Object>old,Map<String,Object>next){
        var work=object(next.get("work"));var resolutions=records(next.get("resolutions"));var candidates=records(work.get("candidates"));require(resolutions.size()==candidates.size());var seen=new HashSet<String>();long total=0,selected=0;var perStudent=new HashMap<String,Long>();var policy=object(work.get("policy"));
        for(int i=0;i<candidates.size();i++){
            var c=candidates.get(i);String key=key(c);require(seen.add(key));var resolution=resolutions.get(i);require(Objects.equals(resolution.get("candidateKey"),key));
            if(Objects.equals(resolution.get("status"),"selected")){var metadata=object(resolution.get("metadata"));require(binding(metadata).equals(binding(c)));require(integer(metadata,"byteSize")<=integer(policy,"maxBytesPerImage")&&integer(metadata,"byteSize")<=integer(policy,"maxBytesPerReport")-total);total+=integer(metadata,"byteSize");selected++;perStudent.merge(text(c,"studentId"),1L,Long::sum);require(perStudent.get(text(c,"studentId"))<=integer(policy,"maxPerStudent"));}
            else require(member(resolution.get("status"),"pending_metadata","selection_limit")&&resolution.get("metadata")==null&&resolution.get("intentId")==null);
        }require(selected<=integer(policy,"maxPerReport"));
        if(old!=null){require(object(old.get("work")).equals(work));var before=records(old.get("resolutions"));require(before.size()==resolutions.size());for(int i=0;i<before.size();i++)if(!Objects.equals(before.get(i).get("status"),"pending_metadata"))require(before.get(i).equals(resolutions.get(i)));}
    }
    static void intentSelection(Map<String,Object>intent,Map<String,Object>selection){
        var work=object(selection.get("work"));require(Objects.equals(work.get("facilityId"),intent.get("facilityId"))&&Objects.equals(work.get("serviceDate"),intent.get("serviceDate"))&&Objects.equals(work.get("facilityReportId"),intent.get("facilityReportId"))&&Objects.equals(work.get("facilityRevision"),intent.get("facilityRevision"))&&Objects.equals(work.get("selectedAt"),intent.get("selectedAt"))&&Objects.equals(object(work.get("policy")).get("version"),intent.get("policyVersion")));
        var matches=records(work.get("candidates")).stream().filter(c->key(c).equals(key(intent))).toList();require(matches.size()==1);var candidate=matches.getFirst();for(String field:new String[]{"reportId","reportRevision","captureId","deviceId","capturedAt","findingIds","episodeIds"})require(Objects.equals(candidate.get(field),intent.get(field)));
        var resolutions=records(selection.get("resolutions")).stream().filter(c->Objects.equals(c.get("candidateKey"),key(intent))).toList();require(resolutions.size()==1);var resolution=resolutions.getFirst();require(Objects.equals(resolution.get("status"),"selected")&&Objects.equals(resolution.get("intentId"),intent.get("intentId"))&&object(resolution.get("metadata")).equals(pick(intent,"facilityId","studentId","captureId","deviceId","evidenceId","contentHash","byteSize","mimeType")));
    }
}
