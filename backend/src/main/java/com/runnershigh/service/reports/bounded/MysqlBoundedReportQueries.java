package com.runnershigh.service.reports.bounded;

import java.util.*;
import java.nio.charset.StandardCharsets;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import com.runnershigh.service.access.*;
import com.runnershigh.service.reports.ReportRecords;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Committed small parent + indexed member pages + exact student payload. Never reads a full bundle. */
public final class MysqlBoundedReportQueries {
    public record Limits(int maxPageSize,int maxRows,long maxReadBytes,int maxScopeIds,int maxScopeBytes){
        public Limits {if(maxPageSize<1||maxPageSize>100||maxRows<1||maxReadBytes<1||maxScopeIds<1||maxScopeBytes<1)throw new IllegalArgumentException("invalid_bounded_report_query_limits");}
    }
    private static final StudyRetentionPolicy APPLIED_RETENTION = new StudyRetentionPolicy(true);
    private final JdbcTemplate jdbc;
    private final Limits limits;
    private final StudyRetentionPolicy retention;

    public MysqlBoundedReportQueries(JdbcTemplate jdbc, Limits limits) {
        this(jdbc, limits, StudyRetentionPolicy.disabled());
    }

    public MysqlBoundedReportQueries(JdbcTemplate jdbc, Limits limits, StudyRetentionPolicy retention) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.limits = Objects.requireNonNull(limits);
        this.retention = Objects.requireNonNull(retention);
    }
    private static void require(boolean ok){if(!ok)throw new IllegalStateException("bounded_report_query_dependency");}
    private static long n(Map<String,Object> r,String k){require(count(r.get(k),0));return countValue(r.get(k));}
    private static boolean flag(Map<String,Object> r,String k){Object v=r.get(k);return Boolean.TRUE.equals(v)||v instanceof Number x&&x.intValue()==1;}
    private static String text(Map<String,Object> r,String k){require(r.get(k) instanceof String);return (String)r.get(k);}
    private static Object parsed(Object raw){if(raw instanceof byte[] b)return json(b);require(raw instanceof String);return json((String)raw);}
    private record Scope(boolean all,String json,List<String> ids){boolean permits(String student){return all||ids.contains(student);}}
    private Scope scope(SessionBoundTransactions.Context c,String facility){Objects.requireNonNull(c).requireJdbc(jdbc);if(!Objects.equals(c.action(),"report.read"))throw new AccessDeniedException("forbidden");c.now();var allowed=c.authorization();if(!id(allowed.accountId()))throw new AccessDeniedException("forbidden");return switch(allowed.scope()){
        case AccessDecision.FacilityScope f -> {if(!f.facilityId().equals(facility))throw new AccessDeniedException("forbidden");yield new Scope(true,"[]",List.of());}
        case AccessDecision.StudentsScope s -> {if(!s.facilityId().equals(facility))throw new AccessDeniedException("forbidden");require(s.studentIds().size()<=limits.maxScopeIds()&&s.studentIds().stream().allMatch(com.runnershigh.service.observations.ObservationValues::id));var ids=s.studentIds().stream().distinct().sorted().toList();String encoded=encode(ids);require(encoded.getBytes(StandardCharsets.UTF_8).length<=limits.maxScopeBytes());yield new Scope(false,encoded,ids);}
    };}
    private final class Budget {
        final SessionBoundTransactions.Context context;int rows;long bytes;
        Budget(SessionBoundTransactions.Context c){context=c;}
        List<Map<String,Object>> query(String sql,Object...args){context.requireJdbc(jdbc);var result=jdbc.queryForList(sql,args);rows=Math.addExact(rows,result.size());require(rows<=limits.maxRows());context.requireJdbc(jdbc);return result;}
        Map<String,Object> one(String sql,Object...args){var result=query(sql,args);require(result.size()==1);return result.getFirst();}
        void reserve(long count){require(count>=0);bytes=Math.addExact(bytes,count);require(bytes<=limits.maxReadBytes());}
        Map<String,Object> body(Map<String,Object> row,String column,long expectedBytes){Object raw=row.get(column);String encoded=raw instanceof byte[] b?new String(b,StandardCharsets.UTF_8):(String)raw;require(encoded!=null&&encoded.getBytes(StandardCharsets.UTF_8).length==expectedBytes);return object(parsed(raw));}
    }
    private static final String PARENT_METADATA="SELECT b.facility_id,b.service_date,b.revision,b.facility_report_id,b.policy_hash,b.semantic_hash,b.data_cutoff_ms,b.published_at_ms,b.storage_kind,b.publication_state,b.semantic_version,OCTET_LENGTH(b.record_json) record_bytes FROM rhv_report_bundle b WHERE b.facility_id=? AND b.service_date=? AND b.revision=? AND b.publication_state='committed'";
    private static final String VISIBLE=" (?=1 OR m.student_id IN (SELECT visible.student_id FROM JSON_TABLE(?, '$[*]' COLUMNS(student_id VARCHAR(128) PATH '$')) visible)) ";
    private record Parent(Map<String,Object> metadata,Map<String,Object> header,BoundedReportPorts.JobSnapshot snapshot){}
    private Parent parent(Budget b,String facility,String date,long revision){var found=b.query(PARENT_METADATA,facility,date,revision);if(found.isEmpty())return null;require(found.size()==1);var metadata=found.getFirst();if(Objects.equals(metadata.get("storage_kind"),"raw-full-v1"))return new Parent(metadata,null,null);require(Objects.equals(metadata.get("storage_kind"),"bounded-manifest-v1")&&Objects.equals(metadata.get("semantic_version"),BoundedReportPreparation.SEMANTIC_VERSION));long size=n(metadata,"record_bytes");b.reserve(size);var stored=b.one("SELECT record_json FROM rhv_report_bundle WHERE facility_id=? AND service_date=? AND revision=? AND storage_kind='bounded-manifest-v1' AND publication_state='committed'",facility,date,revision);var h=BoundedReportRecords.committedManifest(b.body(stored,"record_json",size));var period=object(h.get("period"));
        require(Objects.equals(period.get("facilityId"),facility)&&Objects.equals(period.get("serviceDate"),date)&&n(h,"facilityRevision")==revision&&Objects.equals(h.get("facilityReportId"),metadata.get("facility_report_id"))&&Objects.equals(h.get("policyHash"),metadata.get("policy_hash"))&&Objects.equals(h.get("inputSemanticHash"),metadata.get("semantic_hash"))&&ms(h.get("dataCutoff"))==n(metadata,"data_cutoff_ms")&&ms(h.get("publishedAt"))==n(metadata,"published_at_ms")&&ms(h.get("publishedAt"))<=b.context.now().toEpochMilli());
        var jobMeta=b.one("SELECT job_id,facility_id,service_date,slot,candidate_revision,status,outcome,result_revision,member_count,staged_count,failed_count,limited_count,no_data_count,roster_sealed,semantic_hash,OCTET_LENGTH(snapshot_json) snapshot_bytes FROM rhv_report_publication_job WHERE job_id=?",h.get("jobId"));require(Objects.equals(jobMeta.get("status"),"completed")&&Objects.equals(jobMeta.get("outcome"),"published")&&flag(jobMeta,"roster_sealed")&&Objects.equals(jobMeta.get("facility_id"),facility)&&Objects.equals(jobMeta.get("service_date"),date)&&n(jobMeta,"candidate_revision")==revision&&n(jobMeta,"result_revision")==revision&&Objects.equals(jobMeta.get("slot"),h.get("publicationSlot"))&&Objects.equals(jobMeta.get("semantic_hash"),h.get("inputSemanticHash")));var counts=object(h.get("counts"));require(n(jobMeta,"member_count")==n(counts,"rosterStudents")&&n(jobMeta,"failed_count")==n(counts,"processingFailedStudents")&&n(jobMeta,"limited_count")==n(counts,"limitedStudents")&&n(jobMeta,"no_data_count")==n(counts,"noDataStudents")&&n(jobMeta,"staged_count")+n(jobMeta,"failed_count")==n(jobMeta,"member_count"));
        size=n(jobMeta,"snapshot_bytes");b.reserve(size);var jobBody=b.one("SELECT snapshot_json FROM rhv_report_publication_job WHERE job_id=?",h.get("jobId"));b.body(jobBody,"snapshot_json",size);var complete=new LinkedHashMap<>(jobMeta);complete.put("snapshot_json",jobBody.get("snapshot_json"));var snapshot=MysqlBoundedReportStore.snapshot(complete);require(snapshot.policyHash().equals(h.get("policyHash"))&&snapshot.dataCutoff().equals(h.get("dataCutoff"))&&canonical(snapshot.period()).equals(canonical(period)));require(canonical(BoundedReportRecords.manifest(snapshot,(String)h.get("publishedAt"),counts,(String)h.get("inputSemanticHash"))).equals(canonical(h)));
        var slotMeta=b.one("SELECT OCTET_LENGTH(record_json) record_bytes FROM rhv_report_slot WHERE facility_id=? AND service_date=? AND slot=? AND facility_revision=?",facility,date,h.get("publicationSlot"),revision);size=n(slotMeta,"record_bytes");b.reserve(size);var slotBody=b.one("SELECT record_json FROM rhv_report_slot WHERE facility_id=? AND service_date=? AND slot=? AND facility_revision=?",facility,date,h.get("publicationSlot"),revision);var slot=ReportRecords.slot(b.body(slotBody,"record_json",size));require(Objects.equals(slot.get("outcome"),"published")&&Objects.equals(slot.get("evaluatedAt"),h.get("publishedAt"))&&Objects.equals(slot.get("dataCutoff"),h.get("dataCutoff"))&&Objects.equals(slot.get("policyHash"),h.get("policyHash"))&&Objects.equals(slot.get("inputSemanticHash"),h.get("inputSemanticHash"))&&n(slot,"facilityRevision")==revision);
        return new Parent(metadata,h,snapshot);
    }
    private static Map<String,Object> visibleHeader(Map<String,Object> original,Map<String,Object> counts,boolean publicOnly){var h=new LinkedHashMap<>(original);h.put("counts",BoundedReportRecords.counts(counts));h.put("publicationState",n(counts,"limitedStudents")>0||n(counts,"processingFailedStudents")>0?"limited":"published");if(publicOnly){h.remove("jobId");h.remove("inputSemanticHash");}return copy(h);}
    private static List<String> reasons(Map<String,Object> member){if(member.get("finding_reasons")==null)return List.of();Object raw=parsed(member.get("finding_reasons"));require(raw instanceof List<?>);var result=new ArrayList<String>();for(Object reason:(List<?>)raw){require(Set.of("absence_observed","phone_interaction_observed","desk_resting_observed").contains(reason)&&!result.contains(reason));result.add((String)reason);}return result;}
    private static Map<String,Object> singleCounts(Map<String,Object> member){var reasons=reasons(member);return map("rosterStudents",1,"managementStudents",reasons.isEmpty()?0:1,"limitedStudents",flag(member,"limited")?1:0,"processingFailedStudents",Objects.equals(member.get("member_state"),"failed")?1:0,"noDataStudents",flag(member,"no_data")?1:0,"byReason",map("absence_observed",reasons.contains("absence_observed")?1:0,"phone_interaction_observed",reasons.contains("phone_interaction_observed")?1:0,"desk_resting_observed",reasons.contains("desk_resting_observed")?1:0));}
    private static Map<String,Object> memberTarget(Map<String,Object> member,String facility,String date,long revision){return BoundedReportRecords.target(map("facilityId",facility,"serviceDate",date,"facilityRevision",revision,"studentId",member.get("student_id"),"reportId",member.get("report_id"),"revision",member.get("report_revision")));}
    private static void binding(Map<String,Object> m,Map<String,Object> target){require(Objects.equals(m.get("member_state"),"staged")&&Objects.equals(m.get("stored_report_id"),target.get("reportId"))&&n(m,"stored_revision")==n(target,"revision")&&Objects.equals(m.get("actual_report_id"),target.get("reportId"))&&n(m,"actual_revision")==n(target,"revision")&&Objects.equals(m.get("actual_facility"),target.get("facilityId"))&&Objects.equals(m.get("actual_date"),target.get("serviceDate"))&&Objects.equals(m.get("actual_student"),target.get("studentId"))&&n(m,"actual_facility_revision")==n(target,"facilityRevision")&&Objects.equals(m.get("actual_schema"),BoundedReportPreparation.PAYLOAD_SCHEMA)&&Objects.equals(m.get("actual_source_kind"),m.get("source_kind"))&&Objects.equals(m.get("actual_hash"),m.get("payload_hash"))&&hash(m.get("payload_hash")));}
    private static final String MEMBER_COLUMNS="m.student_id,m.roster_json,m.report_id,m.report_revision,m.supersedes_json,m.member_state,m.stored_report_id,m.stored_revision,m.source_kind,m.payload_hash,m.semantic_hash,m.limited,m.no_data,m.error_code,m.finding_reasons,m.index_hash,r.report_id actual_report_id,r.revision actual_revision,r.facility_id actual_facility,r.service_date actual_date,r.student_id actual_student,r.facility_revision actual_facility_revision,r.payload_schema actual_schema,r.source_kind actual_source_kind,r.payload_hash actual_hash";
    private static final String MEMBER_JOIN=" FROM rhv_report_publication_member m JOIN rhv_report_publication_job j ON j.job_id=m.job_id JOIN rhv_report_bundle b ON b.facility_id=j.facility_id AND b.service_date=j.service_date AND b.revision=j.candidate_revision AND b.publication_state='committed' LEFT JOIN rhv_report_student r ON r.report_id=m.stored_report_id AND r.revision=m.stored_revision ";
    private List<Map<String,Object>> memberPage(Budget budget,Object jobId,Scope scope,String after,int limit,String facility,String date,long revision){
        String predicate=" WHERE m.job_id=? AND (? IS NULL OR m.student_id>?) AND "+VISIBLE+" ORDER BY m.student_id LIMIT ?";
        Object[] args={jobId,after,after,scope.all()?1:0,scope.json(),limit};
        var metadata=budget.query("SELECT m.student_id,OCTET_LENGTH(m.roster_json) roster_bytes,OCTET_LENGTH(m.finding_reasons) reason_bytes,OCTET_LENGTH(m.supersedes_json) supersedes_bytes"+MEMBER_JOIN+predicate,args);
        for(var m:metadata){budget.reserve(n(m,"roster_bytes"));if(m.get("reason_bytes")!=null)budget.reserve(n(m,"reason_bytes"));if(m.get("supersedes_bytes")!=null)budget.reserve(n(m,"supersedes_bytes"));}
        if(metadata.isEmpty())return List.of();var members=budget.query("SELECT "+MEMBER_COLUMNS+MEMBER_JOIN+predicate,args);require(members.size()==metadata.size());var result=new ArrayList<Map<String,Object>>();
        for(int i=0;i<members.size();i++){var m=members.get(i);require(Objects.equals(m.get("student_id"),metadata.get(i).get("student_id"))&&scope.permits(text(m,"student_id")));var roster=verifyIndex(budget,m,metadata.get(i),facility,date,revision);var withRoster=new LinkedHashMap<>(m);withRoster.put("_roster",roster);result.add(withRoster);}return result;
    }
    private Map<String,Object> verifyIndex(Budget budget,Map<String,Object> m,Map<String,Object> meta,String facility,String date,long revision){
        var roster=budget.body(m,"roster_json",n(meta,"roster_bytes"));require(Objects.equals(roster.get("studentId"),m.get("student_id"))&&Objects.equals(roster.get("facilityId"),facility));
        for(String prefix:List.of("reason","supersedes")){String column=prefix.equals("reason")?"finding_reasons":"supersedes_json";if(meta.get(prefix+"_bytes")!=null){Object raw=m.get(column);String encoded=raw instanceof byte[] bytes?new String(bytes,StandardCharsets.UTF_8):(String)raw;require(encoded!=null&&encoded.getBytes(StandardCharsets.UTF_8).length==n(meta,prefix+"_bytes"));}}
        require(hash(m.get("index_hash"))&&BoundedReportRecords.memberIndexHash(m).equals(m.get("index_hash")));var target=memberTarget(m,facility,date,revision);
        if(Objects.equals(m.get("member_state"),"failed"))require(m.get("stored_report_id")==null&&m.get("stored_revision")==null&&!flag(m,"limited")&&!flag(m,"no_data")&&version(m.get("error_code"))&&m.get("source_kind")==null&&m.get("payload_hash")==null&&m.get("finding_reasons")==null);else binding(m,target);return roster;
    }
    private static Map<String,Object> indexItem(Map<String,Object> m,String facility,String date,long revision){var roster=object(m.get("_roster"));boolean failed=Objects.equals(m.get("member_state"),"failed");return map("studentId",m.get("student_id"),"displayName",roster.get("displayName"),"status",failed?"failed":"available","sourceKind",failed?null:m.get("source_kind"),"limited",!failed&&flag(m,"limited"),"reason",failed?m.get("error_code"):Objects.equals(m.get("source_kind"),"mixed-unsupported-v1")?"mixed_source_unsupported":null,"target",failed?null:memberTarget(m,facility,date,revision));}
    private static final class Tally {
        long total,failed,limited,noData,management;final Map<String,Long> byReason=new LinkedHashMap<>();
        Tally(){for(String reason:List.of("absence_observed","phone_interaction_observed","desk_resting_observed"))byReason.put(reason,0L);}
        void add(Map<String,Object> m){total++;if(Objects.equals(m.get("member_state"),"failed"))failed++;if(flag(m,"limited"))limited++;if(flag(m,"no_data"))noData++;var reasons=reasons(m);if(!reasons.isEmpty())management++;for(String r:reasons)byReason.put(r,byReason.get(r)+1);}
        Map<String,Object> counts(){return BoundedReportRecords.counts(map("rosterStudents",total,"managementStudents",management,"limitedStudents",limited,"processingFailedStudents",failed,"noDataStudents",noData,"byReason",byReason));}
    }
    private static boolean valid(String facility,String date){return id(facility)&&date!=null&&date.matches("\\d{4}-\\d{2}-\\d{2}")&&instant(date+"T00:00:00.000Z");}
    public Map<String,Object> index(SessionBoundTransactions.Context c,String facility,String date,Long facilityRevision,String afterStudentId,int limit){var scope=scope(c,facility);try{
        if(!valid(facility,date)||(facilityRevision!=null&&!count(facilityRevision,1))||limit<1||limit>limits.maxPageSize()||afterStudentId!=null&&(!id(afterStudentId)||facilityRevision==null))return map("status","invalid_request");
        if (retention.reportExpired(date, c.now())) return map("status","not_found");
        var budget=new Budget(c);long revision;
        if(facilityRevision==null){var day=budget.query("SELECT latest_revision,roster_unavailable FROM rhv_report_day WHERE facility_id=? AND service_date=?",facility,date);if(day.isEmpty())return map("status","not_found");require(day.size()==1);revision=n(day.getFirst(),"latest_revision");if(revision==0)return map("status",flag(day.getFirst(),"roster_unavailable")?"roster_unavailable":"not_found");}else revision=facilityRevision;
        var parent=parent(budget,facility,date,revision);if(parent==null)return map("status","not_found");if(parent.header()==null)return map("status","legacy");var h=parent.header();Object jobId=h.get("jobId");
        if(afterStudentId!=null){var cursor=budget.query("SELECT m.student_id"+MEMBER_JOIN+" WHERE m.job_id=? AND m.student_id=? AND "+VISIBLE,jobId,afterStudentId,scope.all()?1:0,scope.json());if(cursor.size()!=1)return map("status","invalid_request");}
        var tally=new Tally();var wholeDigest=scope.all()?new BoundedReportPreparation.FacilityDigest(parent.snapshot()):null;var items=new ArrayList<Map<String,Object>>();String scan=null;boolean more=false;
        while(true){var members=memberPage(budget,jobId,scope,scan,limits.maxPageSize(),facility,date,revision);if(members.isEmpty())break;
            for(var m:members){String student=text(m,"student_id");require(scan==null||scan.compareTo(student)<0);scan=student;tally.add(m);if(wholeDigest!=null)wholeDigest.add(student,text(m,"semantic_hash"));
                if(afterStudentId==null||student.compareTo(afterStudentId)>0){if(items.size()<limit)items.add(indexItem(m,facility,date,revision));else more=true;}}
        }
        var counts=tally.counts();if(wholeDigest!=null)require(Objects.equals(wholeDigest.finish(counts),h.get("inputSemanticHash")));
        if (retention.reportExpired(date, c.now())) return map("status","not_found");
        return map("schemaVersion",1,"status","available","header",visibleHeader(h,counts,true),"counts",counts,"items",items,"nextCursor",more?items.getLast().get("studentId"):null);
    }finally{c.requireJdbc(jdbc);c.now();}}
    private static final String STUDENT_REPORT = """
             FROM rhv_report_student r
             JOIN rhv_report_bundle b ON b.facility_id=r.facility_id AND b.service_date=r.service_date
                 AND b.revision=r.facility_revision AND b.publication_state='committed'
             WHERE r.report_id=? AND r.revision=? AND r.facility_id=? AND r.service_date=? AND r.student_id=?
            """;

    public Map<String,Object> detail(SessionBoundTransactions.Context c, String facility, String date,
                                    String student, String reportId, long revision) {
        var scope = scope(c, facility);
        try {
            if (!valid(facility,date) || !id(student) || !id(reportId) || !count(revision,1)) {
                return map("status","invalid_request");
            }
            if (!scope.permits(student)) throw new AccessDeniedException("forbidden");
            if (retention.reportExpired(date, c.now())) return map("status","not_found");

            var budget = new Budget(c);
            Object[] studentKey = {reportId,revision,facility,date,student};
            var found = budget.query("""
                    SELECT r.facility_revision,r.payload_schema,r.source_kind,r.payload_hash,r.summary_hash,
                           r.detail_hash,OCTET_LENGTH(r.record_json) payload_bytes,b.storage_kind
                    """ + STUDENT_REPORT + " FOR SHARE", studentKey);
            if (found.isEmpty()) return map("status","not_found");
            require(found.size() == 1);
            var metadata = found.getFirst();
            if (Objects.equals(metadata.get("storage_kind"),"raw-full-v1")) return map("status","legacy");
            require(Objects.equals(metadata.get("storage_kind"),"bounded-manifest-v1"));
            long facilityRevision = n(metadata,"facility_revision");
            var parent = parent(budget,facility,date,facilityRevision);
            require(parent != null && parent.header() != null);
            var h = parent.header();

            Object[] memberKey = {h.get("jobId"),student,reportId,revision};
            String memberPredicate = MEMBER_JOIN + " WHERE m.job_id=? AND m.student_id=? AND m.report_id=? AND m.report_revision=?";
            var memberMeta = budget.one("""
                    SELECT OCTET_LENGTH(m.roster_json) roster_bytes,
                           OCTET_LENGTH(m.finding_reasons) reason_bytes,OCTET_LENGTH(m.supersedes_json) supersedes_bytes
                    """ + memberPredicate, memberKey);
            budget.reserve(n(memberMeta,"roster_bytes"));
            if (memberMeta.get("reason_bytes") != null) budget.reserve(n(memberMeta,"reason_bytes"));
            if (memberMeta.get("supersedes_bytes") != null) budget.reserve(n(memberMeta,"supersedes_bytes"));
            var member = budget.one("SELECT " + MEMBER_COLUMNS + memberPredicate, memberKey);
            verifyIndex(budget,member,memberMeta,facility,date,facilityRevision);
            var target = memberTarget(member,facility,date,facilityRevision);
            binding(member,target);
            require(Objects.equals(member.get("actual_schema"),metadata.get("payload_schema"))
                    && Objects.equals(member.get("actual_source_kind"),metadata.get("source_kind"))
                    && Objects.equals(member.get("actual_hash"),metadata.get("payload_hash")));

            boolean split = metadata.get("summary_hash") != null;
            require(split ? hash(metadata.get("summary_hash")) && hash(metadata.get("detail_hash"))
                    : metadata.get("detail_hash") == null);
            var applicableRetention = split ? APPLIED_RETENTION : retention;
            var now = c.now();
            if (applicableRetention.reportExpired(date, now)) return map("status","not_found");
            boolean expired = applicableRetention.detailExpired(date, now);
            long size = n(metadata,"payload_bytes");
            budget.reserve(size);
            var stored = budget.one("SELECT r.record_json" + STUDENT_REPORT, studentKey);
            var storedPayload = budget.body(stored,"record_json",size);
            require(manifestHash(storedPayload).equals(metadata.get(split ? "summary_hash" : "payload_hash")));
            var payload = BoundedReportRecords.payload(storedPayload);
            boolean hasDetailedPayload = !split;
            if (split && !expired) {
                var restored = restore(budget,reportId,revision,payload,metadata);
                if (restored != null) {
                    payload = restored;
                    hasDetailedPayload = true;
                } else {
                    // Cleanup may have crossed its deadline while this read waited for the sidecar lock.
                    require(applicableRetention.detailExpired(date, c.now()));
                }
            }
            now = c.now();
            if (applicableRetention.reportExpired(date, now)) return map("status","not_found");
            boolean reachedCutoff = applicableRetention.detailExpired(date, now);
            if (reachedCutoff && hasDetailedPayload) payload = BoundedReportDetailStorage.split(payload).summary();

            var attention = parent.snapshot().aggregationPolicy().get("attention");
            var quality = object(payload.get("facts")).get("quality");
            require(Objects.equals(payload.get("ruleVersion"),attention == null ? null : object(attention).get("version"))
                    && reasons(member).equals(MysqlBoundedReportStore.findingReasons(payload))
                    && Objects.equals(payload.get("sourceKind"),metadata.get("source_kind"))
                    && canonical(payload.get("target")).equals(canonical(target))
                    && Objects.equals(payload.get("supersedes"),member.get("supersedes_json") == null ? null
                            : copy(parsed(member.get("supersedes_json"))))
                    && flag(member,"limited") == !Objects.equals(quality,"sufficient")
                    && flag(member,"no_data") == Objects.equals(quality,"no_data"));
            return BoundedReportRecords.detail(visibleHeader(h,singleCounts(member),false),payload,reachedCutoff);
        } finally {
            c.requireJdbc(jdbc);
            c.now();
        }
    }

    private Map<String,Object> restore(Budget budget, String reportId, long revision, Map<String,Object> summary,
                                       Map<String,Object> metadata) {
        var matches = budget.query("""
                SELECT OCTET_LENGTH(detail_json) detail_bytes FROM rhv_report_student_detail
                WHERE report_id=? AND revision=? FOR SHARE
                """,reportId,revision);
        if (matches.isEmpty()) return null;
        require(matches.size() == 1);
        long size = n(matches.getFirst(),"detail_bytes");
        budget.reserve(size);
        var stored = budget.one("SELECT detail_json FROM rhv_report_student_detail WHERE report_id=? AND revision=?",
                reportId,revision);
        var detail = budget.body(stored,"detail_json",size);
        require(manifestHash(detail).equals(metadata.get("detail_hash")));
        return BoundedReportDetailStorage.restore(summary,detail,text(metadata,"payload_hash"));
    }
}
