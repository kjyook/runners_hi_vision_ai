package com.runnershigh.service.reports;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpSession;
import java.util.*;
import java.util.function.Function;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Current interactive report.read boundary. All lookups run under the live session grant. */
public final class SessionReportReadService {
    interface Access {
        AccessDecision.Allowed authorization();
        Map<String,Object> latest(String date);
        Map<String,Object> revision(String date,long revision);
        default boolean rosterUnavailable(String date) { return false; }
        default List<Map<String,Object>> evidenceAvailability(String date,Map<String,Object> bundle,
                List<Map<String,Object>> visibleReports) {
            return List.of();
        }
        Map<String,Object> studentRevision(String date,String reportId,long revision);
    }
    interface Boundary {<T>T execute(AccountPrincipal actor,HttpSession session,String facilityId,String studentId,Function<Access,T> operation);}
    interface EvidenceAvailability {
        List<Map<String,Object>> read(SessionBoundTransactions.Context context, String facility,
                String date, Map<String,Object> bundle, List<Map<String,Object>> visibleReports);
    }
    private final Boundary boundary;
    SessionReportReadService(SessionBoundTransactions transactions, MysqlReportPublicationRepository repository,
            EvidenceAvailability evidence){
        Objects.requireNonNull(transactions);Objects.requireNonNull(repository);Objects.requireNonNull(evidence);boundary=new Boundary(){
            public <T>T execute(AccountPrincipal actor,HttpSession session,String facility,String student,Function<Access,T> operation){return transactions.execute(actor,session,"report.read",facility,student,ctx->operation.apply(new Access(){
                public AccessDecision.Allowed authorization(){return ctx.authorization();}
                public Map<String,Object> latest(String date){return repository.readLatest(ctx,facility,date);}
                public Map<String,Object> revision(String date,long revision){return repository.readRevision(ctx,facility,date,revision);}
                public boolean rosterUnavailable(String date){return repository.readRosterUnavailable(ctx,facility,date);}
                public List<Map<String,Object>> evidenceAvailability(String date,Map<String,Object> bundle,
                        List<Map<String,Object>> visibleReports) {
                    return evidence.read(ctx,facility,date,bundle,visibleReports);
                }
                public Map<String,Object> studentRevision(String date,String reportId,long revision){
                    return repository.readStudentRevision(ctx,facility,date,student,reportId,revision);
                }
            }));}
        };
    }
    /** Orchestration seam only; actual constructor above always uses live SessionBoundTransactions. */
    SessionReportReadService(Boundary boundary){this.boundary=Objects.requireNonNull(boundary);}
    static boolean validRequest(Object raw){if(!keys(raw,"facilityId","serviceDate","studentId","revision"))return false;var r=object(raw);return id(r.get("facilityId"))&&nullableId(r.get("studentId"))&&r.get("serviceDate") instanceof String date&&date.matches("\\d{4}-\\d{2}-\\d{2}")&&instant(date+"T00:00:00.000Z")&&(r.get("revision")==null||count(r.get("revision"),1));}
    public Map<String,Object> read(AccountPrincipal actor,HttpSession session,Object raw){
        if(!validRequest(raw))return map("status","invalid_request");
        var query=copy(raw);
        return read(actor,session,query,access->query.get("revision")==null
                ?access.latest((String)query.get("serviceDate"))
                :access.revision((String)query.get("serviceDate"),countValue(query.get("revision"))),
                query.get("studentId")==null && query.get("revision")==null);
    }
    public Map<String,Object> readStudentRevision(AccountPrincipal actor,HttpSession session,
            String facility,String date,String student,String reportId,Long revision){
        var query=map("facilityId",facility,"serviceDate",date,"studentId",student,"revision",null);
        if(!validRequest(query)||!id(student)||!id(reportId)||!count(revision,1))return map("status","invalid_request");
        return read(actor,session,query,access->access.studentRevision(date,reportId,revision),false);
    }
    private Map<String,Object> read(AccountPrincipal actor,HttpSession session,Map<String,Object> query,
            Function<Access,Map<String,Object>> lookup,boolean latestFacility){
        if(actor==null||session==null)return map("status","forbidden","reason","unauthenticated");
        try{return boundary.execute(actor,session,(String)query.get("facilityId"),(String)query.get("studentId"),access->{
            var grant=access.authorization();requireScope(grant.scope(),query);var result=lookup.apply(access);
            if (result==null) return map("status",latestFacility && access.rosterUnavailable((String)query.get("serviceDate"))
                    ? "roster_unavailable" : "not_found");
            var projected = project(result,grant,query);
            if (!"available".equals(projected.get("status")) || object(result.get("metadata")).get("evidencePolicy") == null) {
                return projected;
            }
            var report = new LinkedHashMap<>(object(projected.get("report")));
            report.put("evidenceAvailability",access.evidenceAvailability((String)query.get("serviceDate"),
                    result,records(report.get("reports"))));
            return map("status","available","report",copy(report));
        });}catch(AuthenticationException denied){return map("status","forbidden","reason","unauthenticated");}
        catch(AccessDeniedException denied){return map("status","forbidden","reason","forbidden");}
        catch(RuntimeException unavailable){return map("status","retryable_error","reason","dependency_failure");}
    }
    private static void requireScope(AccessDecision.AccessScope grant,Map<String,Object> query){
        boolean allowed=grant instanceof AccessDecision.FacilityScope f&&Objects.equals(f.facilityId(),query.get("facilityId"))
                ||grant instanceof AccessDecision.StudentsScope s&&Objects.equals(s.facilityId(),query.get("facilityId"))&&(query.get("studentId")==null||s.studentIds().contains(query.get("studentId")));
        if(!allowed)throw new AccessDeniedException("forbidden");
    }
    static Map<String,Object> project(Object rawBundle,AccessDecision.Allowed grant,Map<String,Object> query){
        var expired = new HashSet<Object>();
        final Map<String,Object> bundle;
        try {
            var candidate = object(rawBundle);
            var documents = records(candidate.get("reports")).stream().map(report -> {
                if (!LegacyReportDetailStorage.expiredMarker(report.get("timeline"))) return report;
                expired.add(report.get("reportId"));
                var summary = new LinkedHashMap<>(report);
                summary.remove("timeline");
                return copy(summary);
            }).toList();
            var summaryBundle = new LinkedHashMap<>(candidate);
            summaryBundle.put("reports",documents);
            bundle = ReportRecords.bundle(summaryBundle);
        } catch (RuntimeException invalid) {
            return map("status","retryable_error","reason","invalid_stored_report");
        }
        var facility=object(bundle.get("facility"));
        var roster=object(facility.get("roster"));
        var period=object(roster.get("period"));
        if(!Objects.equals(period.get("facilityId"),query.get("facilityId"))||!Objects.equals(period.get("serviceDate"),query.get("serviceDate"))||query.get("revision")!=null&&!Objects.equals(query.get("revision"),facility.get("revision")))return map("status","retryable_error","reason","invalid_stored_report");
        Set<String> allowed=grant.scope() instanceof AccessDecision.StudentsScope scope?new HashSet<>(scope.studentIds()):null;
        java.util.function.Predicate<Object> visible=id->(allowed==null||allowed.contains(id))&&(query.get("studentId")==null||Objects.equals(query.get("studentId"),id));
        var students=records(facility.get("students")).stream().filter(s->visible.test(s.get("studentId"))).toList();
        if (query.get("studentId")!=null && students.isEmpty()) return map("status","not_found");
        var visibleStudentIds=new HashSet<String>();
        for (var student : students) visibleStudentIds.add((String) student.get("studentId"));
        var studentLabels=new LinkedHashMap<String,String>();
        for (var student : records(roster.get("students"))) {
            var studentId=(String) student.get("studentId");
            if (visibleStudentIds.contains(studentId) && student.get("displayName") instanceof String name && !name.isBlank()) {
                studentLabels.put(studentId,name);
            }
        }
        var reports=records(bundle.get("reports")).stream().filter(r->visible.test(object(r.get("facts")).get("studentId"))).toList();var byReason=new LinkedHashMap<String,Object>();for(String reason:new String[]{"absence_observed","phone_interaction_observed","desk_resting_observed"})byReason.put(reason,0L);
        long management=0,limited=0;
        for(var report:reports){var facts=object(report.get("facts"));if(!Objects.equals(facts.get("quality"),"sufficient"))limited++;var reasons=new HashSet<String>();
            for(var finding:records(report.get("findings")))if(member(finding.get("kind"),"repeated_across_periods","single_prolonged"))for(String episodeId:strings(finding.get("episodeIds"))){var episode=records(facts.get("episodes")).stream().filter(e->Objects.equals(e.get("episodeId"),episodeId)).findFirst().orElse(null);
                if(episode==null||!Objects.equals(episode.get("facilityId"),query.get("facilityId"))||!Objects.equals(episode.get("studentId"),facts.get("studentId"))||!byReason.containsKey(episode.get("reason")))return map("status","retryable_error","reason","invalid_stored_report");reasons.add((String)episode.get("reason"));}
            if(!reasons.isEmpty())management++;for(String reason:reasons)byReason.put(reason,countValue(byReason.get(reason))+1);
        }
        long failed = students.stream().filter(s -> Objects.equals(s.get("status"), "failed")).count();
        var counts = map("rosterStudents", students.size(), "managementStudents", management,
                "limitedStudents", limited, "processingFailedStudents", failed, "byReason", byReason);
        boolean wholeFacility = query.get("studentId") == null && allowed == null;
        String visibleState = limited > 0 || failed > 0 ? "limited" : "published";
        var metadata = object(bundle.get("metadata"));
        var selections = records(bundle.get("evidenceSelections")).stream()
                .filter(s -> visible.test(s.get("studentId"))).toList();
        var documents = reports.stream().map(report -> {
            if (report.containsKey("timeline")) return report;
            var legacy = new LinkedHashMap<>(report);
            legacy.put("timeline",expired.contains(report.get("reportId"))
                    ? LegacyReportDetailStorage.expiredTimeline() : map("schemaVersion",1,"status","not_stored"));
            return copy(legacy);
        }).toList();
        return map("status", "available", "report", map(
                "facilityId", query.get("facilityId"), "serviceDate", query.get("serviceDate"),
                "facilityReportId", facility.get("facilityReportId"), "revision", facility.get("revision"),
                "period", period, "publicationState", wholeFacility ? facility.get("publicationState") : visibleState,
                "supersedes", metadata.get("supersedes"), "publicationSlot", facility.get("publicationSlot"),
                "publicationKind", metadata.get("publicationKind"), "publishedAt", facility.get("publishedAt"),
                "dataCutoff", facility.get("dataCutoff"),
                "scope", query.get("studentId") != null ? "student" : wholeFacility ? "facility" : "assigned_students",
                "counts", counts, "students", students, "studentLabels", studentLabels,
                "reports", documents, "evidenceSelections", selections));
    }
}
