package com.runnershigh.service.teacherobservations;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.intervals.StudyIntervalAggregation;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.observations.StudyIntervalPolicyRegistry;
import com.runnershigh.service.observations.ObservationIntakePolicy;
import com.runnershigh.service.observations.ObservationModelRegistry;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Current interactive report.read only. No device callback, report publication, or client computation. */
public final class SessionStudyIntervalReadService {
    public static final int MAX_PAGE=50, MAX_PARTS=1024, MAX_RESPONSE_BYTES=4_194_304;
    // Existing merge capacity (not a new observation policy). One sample can start one episode per reason.
    static final int MAX_DAILY_PERIODS=172_800_000/60_000; // Existing 48h span / supported minimum 1min period.
    static final int MAX_MERGE_SAMPLES=200_000, MAX_DAILY_EPISODES=MAX_MERGE_SAMPLES*StudyIntervalWire.REASONS.length;
    public record ReadLimits(int rows,long bytes) { public ReadLimits { if(rows<1||rows>=Integer.MAX_VALUE||bytes<1||bytes>MAX)throw new IllegalArgumentException("invalid_observation_read_limits"); } }
    private final ReadLimits limits;
    private final ObservationModelRegistry models;
    private final SessionBoundTransactions sessions;
    private final JdbcTemplate jdbc;
    private final MysqlStudyIntervalRepository intervals;
    private final StudyIntervalPolicyRegistry policies;
    private final StudyRetentionPolicy retention;
    public SessionStudyIntervalReadService(SessionBoundTransactions sessions,JdbcTemplate jdbc,
            MysqlStudyIntervalRepository intervals,StudyIntervalPolicyRegistry policies,ReadLimits limits,ObservationIntakePolicy intake) {
        this(sessions, jdbc, intervals, policies, limits, intake, StudyRetentionPolicy.disabled());
    }

    public SessionStudyIntervalReadService(SessionBoundTransactions sessions,JdbcTemplate jdbc,
            MysqlStudyIntervalRepository intervals,StudyIntervalPolicyRegistry policies,ReadLimits limits,
            ObservationIntakePolicy intake, StudyRetentionPolicy retention) {
        this.retention=Objects.requireNonNull(retention);
        this.sessions=Objects.requireNonNull(sessions);this.jdbc=Objects.requireNonNull(jdbc);
        this.intervals=Objects.requireNonNull(intervals);this.policies=Objects.requireNonNull(policies);this.limits=Objects.requireNonNull(limits);this.models=Objects.requireNonNull(intake).registry();
    }
    static boolean valid(String facility,String date,String student,String after,int limit,String version) {
        return id(facility)&&date!=null&&date.matches("\\d{4}-\\d{2}-\\d{2}")&&instant(date+"T00:00:00.000Z")
                &&nullableId(student)&&nullableId(after)&&limit>=1&&limit<=MAX_PAGE
                &&(version==null||version.matches("directory-v[1-9][0-9]{0,15}"))
                &&(after==null||version!=null)&&(student==null||after==null&&version==null);
    }
    public Map<String,Object> read(AccountPrincipal actor,HttpSession session,String facility,String date,
            String student,String after,int limit,String version) {
        if(!valid(facility,date,student,after,limit,version))return map("status","invalid_request");
        if(actor==null||session==null)return map("status","forbidden","reason","unauthenticated");
        try {
            return sessions.executeConcurrent(actor,session,"report.read",facility,student,ctx->{
                ctx.requireJdbc(jdbc);var grant=ctx.authorization().scope();requireScope(grant,facility,student);
                if(version!=null&&!version.equals(ctx.directoryVersion()))return map("status","scope_changed");
                if (retention.detailExpired(date, ctx.now())) return map("status", "not_found");
                var entry=policies.forFacilityDate(facility,date);
                if(entry==null)return map("status","policy_unavailable");
                String queryAt=iso(ctx.now().toEpochMilli());var period=entry.report().period();
                var rows=roster(ctx,facility,student,after,limit);
                String scope=student!=null?"student":grant instanceof AccessDecision.FacilityScope?"facility":"assigned_students";
                Map<String,Object> result;
                if(student==null) {
                    boolean more=rows.size()>limit;var selected=rows.subList(0,Math.min(rows.size(),limit));
                    result=map("status","available","schemaVersion",1,"queryVersion",1,"mode","interval-v1",
                            "period",period,"queryAt",queryAt,"directoryVersion",ctx.directoryVersion(),"scope",scope,
                            "page",map("after",after,"limit",limit,"nextAfter",more?selected.getLast().get("studentId"):null),"students",selected);
                } else {
                    if(rows.isEmpty())return map("status","not_found");
                    // Query time pins receipt selection. readRecent is independently checked against this exact base set below.
                    long watermark=readBudget(ctx,period,student,queryAt);
                    var base=intervals.asOf(ctx,period,student,queryAt,watermark);
                    if(base.size()>MAX_PARTS)throw new Capacity();
                    var recent=intervals.readRecent(ctx,period,student,queryAt);
                    result=map("status","available","schemaVersion",1,"queryVersion",1,"mode","interval-v1",
                            "period",period,"queryAt",queryAt,"directoryVersion",ctx.directoryVersion(),"scope",scope,
                            "student",rows.getFirst(),"observation",project(period,student,queryAt,base,recent,analysisPolicy(entry,base),recentPolicy(entry,recent,base)));
                }
                requireResponseCapacity(result);
                ctx.requireJdbc(jdbc);return result;
            });
        }catch(AuthenticationException denied){return map("status","forbidden","reason","unauthenticated");}
        catch(AccessDeniedException denied){return map("status","forbidden","reason","forbidden");}
        catch(Capacity exceeded){return map("status","retryable_error","reason","capacity_exceeded");}
        catch(RuntimeException unavailable){return map("status","retryable_error","reason","dependency_failure");}
    }
    private Map<String,Object> analysisPolicy(StudyIntervalPolicyRegistry.Entry entry,List<MysqlStudyIntervalRepository.Stored> base) {
        var policy=new LinkedHashMap<>(entry.recentAnalysisPolicy());
        if(base.stream().anyMatch(s->!s.acceptance().serverPolicyHash().equals(entry.report().policyHash())
                ||object(s.body().get("policy")).get("model")==null
                ||!"compatible".equals(models.assessModel(object(s.body().get("policy")).get("model")).compatibility())))policy.put("qualityApproved",false);
        return copy(policy);
    }
    private Map<String,Object> recentPolicy(StudyIntervalPolicyRegistry.Entry entry,MysqlStudyIntervalRepository.Recent recent,List<MysqlStudyIntervalRepository.Stored> base) {
        if(recent==null)return null;
        var refs=records(recent.snapshot().get("sourceRefs"));
        var selected=base.stream().filter(s->refs.stream().anyMatch(r->Objects.equals(r.get("intervalId"),s.body().get("intervalId"))))
                .max(Comparator.comparing(s->(String)object(s.body().get("window")).get("end"))).orElse(null);
        if(selected==null)return null;
        Object model=object(selected.body().get("policy")).get("model");
        var decision=model==null?new ObservationModelRegistry.Decision((String)models.document().get("registryVersion"),"unverified"):models.assessModel(model);
        var policy=new LinkedHashMap<>(entry.recentAnalysisPolicy());if(!"compatible".equals(decision.compatibility()))policy.put("qualityApproved",false);
        return StudyIntervalSyncWire.preparePolicy(map("scope",recent.snapshot().get("scope"),"period",entry.report().period(),
                "aggregationVersion",entry.report().aggregationPolicy().get("version"),"qualityPeriodMinutes",entry.report().aggregationPolicy().get("periodMinutes"),
                "recentAnalysisPolicy",policy,"modelRegistryVersion",decision.registryVersion(),"model",model,"modelCompatibility",decision.compatibility()));
    }
    /** Select one immutable source cutoff and reject row/byte excess before payload decompression. */
    private long readBudget(SessionBoundTransactions.Context ctx,Map<String,Object> period,String student,String queryAt) {
        ctx.requireJdbc(jdbc);
        Long selected=jdbc.queryForObject("SELECT MAX(row_id) FROM rhv_study_interval_revision WHERE facility_id=? AND student_id=? AND service_date=? AND received_at_ms<=?",Long.class,period.get("facilityId"),student,period.get("serviceDate"),ms(queryAt));
        long watermark=selected==null?0:selected;
        var rows=jdbc.queryForList("""
                SELECT r.canonical_bytes,OCTET_LENGTH(r.packed_payload) packed_bytes FROM rhv_study_interval_revision r
                WHERE r.facility_id=? AND r.student_id=? AND r.service_date=? AND r.row_id<=? AND r.received_at_ms<=?
                AND NOT EXISTS(SELECT 1 FROM rhv_study_interval_revision newer WHERE newer.interval_id=r.interval_id AND newer.interval_revision>r.interval_revision AND newer.row_id<=? AND newer.received_at_ms<=?)
                ORDER BY r.window_start_ms,r.interval_id LIMIT ?
                """,period.get("facilityId"),student,period.get("serviceDate"),watermark,ms(queryAt),watermark,ms(queryAt),Math.min(limits.rows(),MAX_PARTS)+1);
        if(rows.size()>limits.rows()||rows.size()>MAX_PARTS)throw new Capacity();long total=0;
        for(var row:rows){if(!count(row.get("canonical_bytes"),1)||!count(row.get("packed_bytes"),1))throw new IllegalStateException("invalid_stored_size");total=Math.addExact(total,Math.addExact(countValue(row.get("canonical_bytes")),countValue(row.get("packed_bytes"))));if(total>limits.bytes())throw new Capacity();}
        return watermark;
    }
    private static final class Capacity extends RuntimeException {}
    /** Mirror the detached teacher codec's bounded JSON representation, including its unchanged generic limits. */
    static void requireResponseCapacity(Object result) {
        new ResponseBudget().visit(result,List.of(),0);
        // HTTP number formatting may differ from canonical JSON. Both representations must fit.
        if(encode(result).getBytes(StandardCharsets.UTF_8).length>MAX_RESPONSE_BYTES)throw new Capacity();
    }
    private static final class ResponseBudget {
        int nodes;long bytes;
        void charge(long size){bytes+=size;if(bytes>MAX_RESPONSE_BYTES)throw new Capacity();}
        void visit(Object value,List<Object> path,int depth) {
            if(++nodes>500_000||depth>24)throw new Capacity();
            if(value instanceof List<?> list){int max=2048;
                if(path.size()>=3&&"observation".equals(path.get(0))&&"analysis".equals(path.get(1))){
                    if(path.size()==4&&"summary".equals(path.get(2))&&"periodMetrics".equals(path.get(3)))max=MAX_DAILY_PERIODS;
                    if(path.size()==5&&("episodes".equals(path.get(2))||"findings".equals(path.get(2)))&&path.get(3) instanceof Integer&&"periodKeys".equals(path.get(4)))max=MAX_DAILY_PERIODS;
                    if(path.size()==3&&"episodes".equals(path.get(2)))max=MAX_DAILY_EPISODES;
                    if(path.size()==3&&"findings".equals(path.get(2)))max=MAX_DAILY_EPISODES+1;
                    if(path.size()==5&&"findings".equals(path.get(2))&&path.get(3) instanceof Integer&&"episodeKeys".equals(path.get(4)))max=MAX_DAILY_EPISODES;
                }
                if(list.size()>max)throw new Capacity();charge(2L+Math.max(0,list.size()-1));
                for(int i=0;i<list.size();i++)visit(list.get(i),child(path,i),depth+1);
            }else if(value instanceof Map<?,?> fields){
                if(fields.size()>128)throw new Capacity();charge(2L+Math.max(0,fields.size()-1));
                for(var field:fields.entrySet()){if(!(field.getKey() instanceof String key))throw new IllegalStateException("invalid_read_key");charge(canonical(key).getBytes(StandardCharsets.UTF_8).length+1L);visit(field.getValue(),child(path,key),depth+1);}
            }else {
                if(value instanceof String text&&text.length()>2048)throw new Capacity();
                charge(canonical(value).getBytes(StandardCharsets.UTF_8).length);
            }
        }
        List<Object> child(List<Object> path,Object key){var next=new ArrayList<>(path);next.add(key);return next;}
    }
    private static void requireScope(AccessDecision.AccessScope grant,String facility,String student) {
        if(!(grant instanceof AccessDecision.FacilityScope f&&f.facilityId().equals(facility)
                ||grant instanceof AccessDecision.StudentsScope s&&s.facilityId().equals(facility)&&(student==null||s.studentIds().contains(student))))
            throw new AccessDeniedException("forbidden");
    }
    private List<Map<String,Object>> roster(SessionBoundTransactions.Context ctx,String facility,String student,String after,int limit) {
        ctx.requireJdbc(jdbc);requireScope(ctx.authorization().scope(),facility,student);
        Set<String> permitted=ctx.authorization().scope() instanceof AccessDecision.StudentsScope s?Set.copyOf(s.studentIds()):null;
        if(permitted!=null&&permitted.isEmpty())return List.of();
        if(permitted!=null&&permitted.size()>10_000)throw new Capacity();
        var args=new ArrayList<Object>();args.add(facility);var where=new StringBuilder(" WHERE facility_id=?");
        if(student!=null){where.append(" AND student_id=?");args.add(student);}
        else if(after!=null){where.append(" AND student_id>?");args.add(after);}
        if(permitted!=null){where.append(" AND student_id IN (").append(String.join(",",Collections.nCopies(permitted.size(),"?"))).append(")");args.addAll(permitted);}
        args.add(limit+1);
        var rows=jdbc.queryForList("SELECT student_id,display_name,status FROM rhv_student"+where+" ORDER BY student_id LIMIT ?",args.toArray());
        var out=new ArrayList<Map<String,Object>>();
        for(var row:rows){Object name=row.get("display_name");if(!id(row.get("student_id"))||!(name instanceof String text)||text.isBlank()||text.length()>200||text.chars().anyMatch(c->c<32||c==127)||!member(row.get("status"),"active","inactive"))throw new IllegalStateException("invalid_roster");
            out.add(map("studentId",row.get("student_id"),"displayName",name,"status",row.get("status")));}
        return List.copyOf(out);
    }
    private static Map<String,Object> value(Map<String,Object> merged) {
        return copy(pick(merged,"sessionState","quality","limitations","summary","episodes","findings","absence","latestObservedAt","focusValue"));
    }
    /** All parts are retained. Empty basic buckets mean server-not-received, never absent/no/zero-focus. */
    static Map<String,Object> project(Map<String,Object> period,String student,String queryAt,
            List<MysqlStudyIntervalRepository.Stored> base,MysqlStudyIntervalRepository.Recent recent,Map<String,Object> policy) {
        return project(period,student,queryAt,base,recent,policy,null);
    }
    static Map<String,Object> project(Map<String,Object> period,String student,String queryAt,
            List<MysqlStudyIntervalRepository.Stored> base,MysqlStudyIntervalRepository.Recent recent,Map<String,Object> policy,Map<String,Object> preparedRecentPolicy) {
        if(base.size()>MAX_PARTS||ms(period.get("end"))-ms(period.get("start"))>172_800_000)throw new Capacity();
        var batches=base.stream().map(MysqlStudyIntervalRepository.Stored::body).toList();
        long samples=0;for(var batch:batches)for(var run:records(batch.get("runs"))){samples+=countValue(run.get("count"));if(samples>MAX_MERGE_SAMPLES)throw new Capacity();}
        Map<String,Object> analysis=base.isEmpty()?null:value(StudyIntervalAggregation.merge(batches,policy));
        var buckets=new ArrayList<Map<String,Object>>();long start=ms(period.get("start")),end=ms(period.get("end"));
        if(end-start>172_800_000)throw new Capacity();
        var seen=new HashSet<String>();String latestReceived=null;
        for(long at=start;at<end;at+=900_000){long right=Math.min(end,at+900_000);var parts=new ArrayList<Map<String,Object>>();
            for(var source:base){var batch=source.body();var window=object(batch.get("window"));long left=ms(window.get("start"));if(left<at||left>=right)continue;
                if(ms(window.get("end"))>right||!Objects.equals(object(batch.get("scope")).get("studentId"),student)||!canonical(batch.get("period")).equals(canonical(period))||!seen.add((String)batch.get("intervalId")))throw new IllegalStateException("invalid_stored_interval");
                String observed=records(batch.get("runs")).stream().filter(r->Boolean.TRUE.equals(r.get("captured"))).map(StudyIntervalWire::lastAt).max(String::compareTo).orElse(null);
                parts.add(map("source",source.receipt(),"window",window,"summary",batch.get("summary"),"sessionState",batch.get("sessionState"),"limitations",batch.get("limitations"),"latestObservedAt",observed,"candidates",batch.get("candidates")));
                String receipt=(String)source.receipt().get("receivedAt");if(receipt.compareTo(queryAt)>0)throw new IllegalStateException("future_receipt");if(latestReceived==null||receipt.compareTo(latestReceived)>0)latestReceived=receipt;
            }
            buckets.add(map("start",iso(at),"end",iso(right),"status",parts.isEmpty()?(at>=ms(queryAt)?"not_yet_due":"not_received"):"received","parts",parts));
        }
        if(seen.size()!=base.size())throw new IllegalStateException("outside_period");
        Map<String,Object> cache=map("status","not_received");
        if(recent!=null){var snapshot=recent.snapshot();if(!Objects.equals(object(snapshot.get("scope")).get("studentId"),student)||!canonical(snapshot.get("period")).equals(canonical(period))||compare(snapshot.get("asOf"),queryAt)>0||compare(recent.receipt().get("receivedAt"),queryAt)>0)throw new IllegalStateException("invalid_recent");
            var w=object(snapshot.get("window"));var sources=base.stream().filter(s->{var bw=object(s.body().get("window"));return compare(bw.get("start"),w.get("end"))<0&&compare(bw.get("end"),w.get("start"))>0;}).map(s->map("batch",s.body(),"contentHash",s.contentHash())).toList();
            boolean newer=base.stream().anyMatch(s->compare(object(s.body().get("window")).get("end"),snapshot.get("asOf"))>0);
            String expected=preparedRecentPolicy==null?(String)snapshot.get("policyHash"):StudyIntervalSyncWire.policyHash(preparedRecentPolicy);
            Object recentAnalysis=preparedRecentPolicy==null?policy:preparedRecentPolicy.get("recentAnalysisPolicy");
            boolean stale=recent.stale()||newer||!StudyIntervalSyncWire.claimMatches(snapshot,sources,recentAnalysis,expected);
            cache=map("status","available","snapshot",snapshot,"receipt",recent.receipt(),"sourceStale",stale,"ageMs",ms(queryAt)-ms(snapshot.get("asOf")));
        }
        var result=map("baseStatus",base.isEmpty()?"not_received":"received","buckets",buckets,"analysis",analysis,
                "latestObservedAt",analysis==null?null:analysis.get("latestObservedAt"),"latestReceivedAt",latestReceived,"recent",cache,"focusValue",null);
        requireResponseCapacity(map("observation",result));return result;
    }
}
