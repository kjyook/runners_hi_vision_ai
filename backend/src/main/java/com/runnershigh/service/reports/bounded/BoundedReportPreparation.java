package com.runnershigh.service.reports.bounded;

import java.util.*;
import java.security.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import com.runnershigh.service.aggregation.*;
import com.runnershigh.service.intervals.*;
import com.runnershigh.service.reports.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.bounded.BoundedReportPorts.*;

/** One student's bounded preparation. Semantic projection deliberately differs from actual source hashes. */
public final class BoundedReportPreparation {
    public static final String VERSION="bounded-day-prepare-v1",SEMANTIC_VERSION="bounded-day-semantic-v1",PAYLOAD_SCHEMA="bounded-student-payload-v1";
    private BoundedReportPreparation(){}
    public static String reportId(String facility,String date,String student){return (student==null?"facility-report-":"student-report-")+manifestHash(Arrays.asList(facility,date,student));}
    public static Map<String,Object> analysisPolicy(Map<String,Object> p){
        boolean approved=p.get("qualityEvidenceRef")!=null&&(Objects.equals(p.get("modelQuality"),"field_validated")||Objects.equals(p.get("mode"),"research")&&Objects.equals(p.get("modelQuality"),"research_validated"));
        return map("qualityApproved",approved,"quality",p.get("quality"),"attention",p.get("attention"),"absence",null);
    }
    public static Prepared prepare(JobSnapshot job,Member member,StudentSources source){
        return prepare(job, member, source, false, false);
    }
    static Prepared prepare(JobSnapshot job, Member member, StudentSources source, boolean ended, boolean finalIncomplete) {
        String student=member.studentId(),kind;Map<String,Object> facts,content,timeline;Object rawMeaning=null;var refs=new ArrayList<>(source.sourceRefs());
        for(var stored:source.intervals()){
            var b=StudyIntervalWire.batch(stored.body());var scope=object(b.get("scope"));var receipt=StudyIntervalWire.receipt(stored.receipt());if(!Objects.equals(scope.get("facilityId"),job.facilityId())||!Objects.equals(scope.get("studentId"),student)||!canonical(b.get("period")).equals(canonical(job.period()))||!stored.acceptance().serverPolicyHash().equals(job.policyHash())||stored.rowId()<1||stored.rowId()>job.input().intervalMaxRowId()||compare(receipt.get("receivedAt"),job.dataCutoff())>0||!StudyIntervalWire.contentHash(b).equals(stored.contentHash())||!Objects.equals(receipt.get("contentHash"),stored.contentHash())||!Objects.equals(receipt.get("batchId"),b.get("batchId"))||!Objects.equals(receipt.get("intervalId"),b.get("intervalId"))||!Objects.equals(receipt.get("revision"),b.get("revision")))throw new IllegalArgumentException("report_source_scope");
            refs.add(map("sourceKind","interval-v1","rowId",stored.rowId(),"intervalId",b.get("intervalId"),"batchId",b.get("batchId"),"revision",b.get("revision"),"contentHash",stored.contentHash(),"serverPolicyHash",stored.acceptance().serverPolicyHash(),"modelRegistryVersion",stored.acceptance().modelRegistryVersion(),"receivedAt",stored.receipt().get("receivedAt"),"candidates",b.get("candidates")));
        }
        if(source.rawPresent()&&!source.intervals().isEmpty()){
            kind="mixed-unsupported-v1";facts=limited(job,student,"limited",mixedReason(source));content=BoundedReportRenderer.render(facts,kind);timeline=map("schemaVersion",2,"resolution","interval-v1","status","limited","entries",List.of());
        }else if(!source.intervals().isEmpty()){
            kind="interval-v1";var batches=source.intervals().stream().map(s->s.body()).toList();facts=StudyIntervalAggregation.merge(batches,analysisPolicy(job.aggregationPolicy()));content=BoundedReportRenderer.render(facts,kind);
            timeline=map("schemaVersion",2,"resolution","interval-v1","status","available","entries",batches.stream().sorted(Comparator.comparing(b->(String)object(b.get("window")).get("start"))).map(b->map("window",b.get("window"),"observedRange",observedRange(b),"summary",b.get("summary"),"sourceRef",pick(b,"intervalId","batchId","revision"))).toList());
        }else if(source.rawPresent()){
            kind="raw-observations-v1";var input=source.rawAggregationInput();if(!Objects.equals(input.get("dataCutoff"),job.dataCutoff())||!canonical(input.get("period")).equals(canonical(job.period()))||!canonical(input.get("policy")).equals(canonical(job.aggregationPolicy())))throw new IllegalArgumentException("report_raw_scope");
            var result=StudyAggregator.aggregate(input);var students=records(result.get("students"));if(!Objects.equals(result.get("status"),"available")||students.size()!=1||!Objects.equals(students.getFirst().get("studentId"),student)||!Objects.equals(students.getFirst().get("status"),"available"))throw new IllegalArgumentException("report_raw_aggregate");
            var aggregate=object(students.getFirst().get("aggregate"));facts=object(aggregate.get("facts"));content=ReportRenderer.render(aggregate,map("periodMinutes",job.aggregationPolicy().get("periodMinutes")));timeline=source.rawTimeline();rawMeaning=semantic(pick(input,"period","policy","sessions","plans","captures","observations","context"));
        }else{kind="no-data-v1";facts=limited(job,student,"no_data","no_observations");
            if(source.rawAggregationInput()!=null){var input=source.rawAggregationInput();if(!Objects.equals(input.get("dataCutoff"),job.dataCutoff())||!canonical(input.get("period")).equals(canonical(job.period()))||!canonical(input.get("policy")).equals(canonical(job.aggregationPolicy())))throw new IllegalArgumentException("report_raw_scope");var baseline=StudyAggregator.aggregate(input);var students=records(baseline.get("students"));if(!Objects.equals(baseline.get("status"),"available")||students.size()!=1||!Objects.equals(students.getFirst().get("studentId"),student)||!Objects.equals(students.getFirst().get("status"),"available"))throw new IllegalArgumentException("report_raw_aggregate");var aggregate=object(students.getFirst().get("aggregate"));var original=object(aggregate.get("facts"));var resolved=new LinkedHashMap<>(facts);resolved.put("sessionState",original.get("sessionState"));resolved.put("limitations",original.get("limitations"));resolved.put("observationCounts",aggregate.get("counts"));resolved.put("expectedObservations",object(original.get("focus")).get("expectedObservations"));facts=copy(resolved);rawMeaning=semantic(pick(input,"period","policy","sessions","plans","captures","observations","context"));}
            content=BoundedReportRenderer.render(facts,kind);timeline=map("schemaVersion",2,"resolution","interval-v1","status","available","entries",List.of());}
        if (ended && (finalIncomplete || "no-data-v1".equals(kind))) {
            var endFacts = new LinkedHashMap<>(facts);
            if ("no-data-v1".equals(kind)) endFacts.put("sessionState", "observed");
            if (finalIncomplete) {
                var limitations = new ArrayList<>(strings(facts.get("limitations")));
                limitations.add("final_interval_unavailable");
                endFacts.put("limitations", limitations);
                if ("sufficient".equals(facts.get("quality"))) endFacts.put("quality", "limited");
                if ("interval-v1".equals(kind)) {
                    endFacts.put("findings", records(facts.get("findings")).stream()
                            .filter(f -> !"stable_study_observation".equals(f.get("kind"))).toList());
                }
            }
            facts = copy(endFacts);
            content = BoundedReportRenderer.render(facts, kind);
        }
        refs.sort(Comparator.comparing(AggregationSupport::canonical));var manifest=map("dataCutoff",job.dataCutoff(),"selected",refs,"manifestHash",manifestHash(refs));
        var target=map("facilityId",job.facilityId(),"serviceDate",job.serviceDate(),"facilityRevision",job.candidateRevision(),"studentId",student,"reportId",member.reportId(),"revision",member.revision());
        var payload=map("schemaVersion",1,"target",target,"supersedes",member.supersedes(),"sourceKind",kind,"preparationVersion",VERSION,"rendererVersion",content.get("templateVersion"),"semanticVersion",SEMANTIC_VERSION,"ruleVersion",job.aggregationPolicy().get("attention")==null?null:object(job.aggregationPolicy().get("attention")).get("version"),"sourceManifest",manifest,"facts",facts,"content",content,"timeline",timeline);
        BoundedReportRecords.payload(payload);var semantic=map("roster",member.roster(),"facts",semantic(facts),"timeline",semantic(timeline),"rawMeaning",rawMeaning);
        return new Prepared(payload,manifestHash(payload),manifestHash(semantic),!Objects.equals(facts.get("quality"),"sufficient"),Objects.equals(facts.get("quality"),"no_data"));
    }
    private static String mixedReason(StudentSources source){
        Object captures=source.rawAggregationInput().get("captures");if(!(captures instanceof List<?>))return "mixed_source_unsupported";
        for(var capture:records(captures)){var submission=object(capture.get("submission"));Object at=submission.get("capturedAt");if(!instant(at))continue;for(var interval:source.intervals()){var w=object(interval.body().get("window"));if(compare(w.get("start"),at)<=0&&compare(at,w.get("end"))<0)return "source_conflict";}}
        return "mixed_source_unsupported";
    }
    private static Map<String,Object> limited(JobSnapshot job,String student,String quality,String reason){return map("studentId",student,"period",job.period(),"sessionState","unresolved","quality",quality,"limitations",List.of(reason),"metrics",null,"focusValue",null,"observationCounts",null,"expectedObservations",null);}
    private static Object observedRange(Map<String,Object> b){var runs=records(b.get("runs")).stream().filter(r->Boolean.TRUE.equals(r.get("captured"))).toList();if(runs.isEmpty())return null;return map("firstObservedAt",runs.getFirst().get("firstAt"),"lastObservedAt",StudyIntervalWire.lastAt(runs.getLast()));}
    private static final Set<String> TRANSPORT=Set.of("receivedAt","dataCutoff","intervalRefs","sourceRef","sourceRefs","input","evidenceRefs","evidenceCandidates","imageRef","manifestHash","generatedAt","publishedAt");
    public static Object semantic(Object value){
        if(value instanceof Map<?,?> m){var out=new TreeMap<String,Object>();for(var e:m.entrySet())if(!TRANSPORT.contains(e.getKey()))out.put((String)e.getKey(),semantic(e.getValue()));return out;}
        if(value instanceof List<?> l)return l.stream().map(BoundedReportPreparation::semantic).toList();return value;
    }
    /** Incremental framed small-index hashing, never facility documents or a joined JSON string. */
    public static final class FacilityDigest {
        private final MessageDigest digest;private String previous;
        public FacilityDigest(JobSnapshot s){try{digest=MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}frame(SEMANTIC_VERSION);frame(canonical(map("period",s.period(),"aggregationPolicy",s.aggregationPolicy(),"preparationVersion",VERSION,"rendererVersion",BoundedReportRenderer.VERSION)));}
        private void frame(String text){byte[] b=text.getBytes(StandardCharsets.UTF_8);digest.update(ByteBuffer.allocate(4).putInt(b.length).array());digest.update(b);}
        public void add(String studentId,String hash){if(!id(studentId)||!com.runnershigh.service.observations.ObservationValues.hash(hash)||previous!=null&&previous.compareTo(studentId)>=0)throw new IllegalArgumentException("report_digest_order");frame(studentId);digest.update(HexFormat.of().parseHex(hash));previous=studentId;}
        public String finish(Map<String,Object> counts){frame(canonical(counts));return HexFormat.of().formatHex(digest.digest());}
    }
}
