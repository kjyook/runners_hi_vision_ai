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

/** Current interactive report.read boundary. No publisher/job credentials or automatic HTTP registration. */
public final class SessionReportReadService {
    interface Access {AccessDecision.Allowed authorization();Map<String,Object> latest(String date);Map<String,Object> revision(String date,long revision);}
    interface Boundary {<T>T execute(AccountPrincipal actor,HttpSession session,String facilityId,String studentId,Function<Access,T> operation);}
    private final Boundary boundary;
    public SessionReportReadService(SessionBoundTransactions transactions,MysqlReportPublicationRepository repository){
        Objects.requireNonNull(transactions);Objects.requireNonNull(repository);boundary=new Boundary(){
            public <T>T execute(AccountPrincipal actor,HttpSession session,String facility,String student,Function<Access,T> operation){return transactions.execute(actor,session,"report.read",facility,student,ctx->operation.apply(new Access(){
                public AccessDecision.Allowed authorization(){return ctx.authorization();}
                public Map<String,Object> latest(String date){return repository.readLatest(ctx,facility,date);}
                public Map<String,Object> revision(String date,long revision){return repository.readRevision(ctx,facility,date,revision);}
            }));}
        };
    }
    /** Orchestration seam only; actual constructor above always uses live SessionBoundTransactions. */
    SessionReportReadService(Boundary boundary){this.boundary=Objects.requireNonNull(boundary);}
    static boolean validRequest(Object raw){if(!keys(raw,"facilityId","serviceDate","studentId","revision"))return false;var r=object(raw);return id(r.get("facilityId"))&&nullableId(r.get("studentId"))&&r.get("serviceDate") instanceof String date&&date.matches("\\d{4}-\\d{2}-\\d{2}")&&instant(date+"T00:00:00.000Z")&&(r.get("revision")==null||count(r.get("revision"),1));}
    public Map<String,Object> read(AccountPrincipal actor,HttpSession session,Object raw){
        if(!validRequest(raw))return map("status","invalid_request");var query=copy(raw);
        if(actor==null||session==null)return map("status","forbidden","reason","unauthenticated");
        try{return boundary.execute(actor,session,(String)query.get("facilityId"),(String)query.get("studentId"),access->{
            var grant=access.authorization();requireScope(grant.scope(),query);var result=query.get("revision")==null?access.latest((String)query.get("serviceDate")):access.revision((String)query.get("serviceDate"),countValue(query.get("revision")));
            if(result==null)return map("status","not_found");return project(result,grant,query);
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
        final Map<String,Object> bundle;
        try{bundle=ReportRecords.bundle(rawBundle);}catch(RuntimeException invalid){return map("status","retryable_error","reason","invalid_stored_report");}
        var facility=object(bundle.get("facility"));var period=object(object(facility.get("roster")).get("period"));
        if(!Objects.equals(period.get("facilityId"),query.get("facilityId"))||!Objects.equals(period.get("serviceDate"),query.get("serviceDate"))||query.get("revision")!=null&&!Objects.equals(query.get("revision"),facility.get("revision")))return map("status","retryable_error","reason","invalid_stored_report");
        Set<String> allowed=grant.scope() instanceof AccessDecision.StudentsScope scope?new HashSet<>(scope.studentIds()):null;
        java.util.function.Predicate<Object> visible=id->(allowed==null||allowed.contains(id))&&(query.get("studentId")==null||Objects.equals(query.get("studentId"),id));
        var students=records(facility.get("students")).stream().filter(s->visible.test(s.get("studentId"))).toList();if(query.get("studentId")!=null&&students.isEmpty())return map("status","not_found");
        var reports=records(bundle.get("reports")).stream().filter(r->visible.test(object(r.get("facts")).get("studentId"))).toList();var byReason=new LinkedHashMap<String,Object>();for(String reason:new String[]{"absence_observed","phone_interaction_observed","desk_resting_observed"})byReason.put(reason,0L);
        long management=0,limited=0;
        for(var report:reports){var facts=object(report.get("facts"));if(!Objects.equals(facts.get("quality"),"sufficient"))limited++;var reasons=new HashSet<String>();
            for(var finding:records(report.get("findings")))if(member(finding.get("kind"),"repeated_across_periods","single_prolonged"))for(String episodeId:strings(finding.get("episodeIds"))){var episode=records(facts.get("episodes")).stream().filter(e->Objects.equals(e.get("episodeId"),episodeId)).findFirst().orElse(null);
                if(episode==null||!Objects.equals(episode.get("facilityId"),query.get("facilityId"))||!Objects.equals(episode.get("studentId"),facts.get("studentId"))||!byReason.containsKey(episode.get("reason")))return map("status","retryable_error","reason","invalid_stored_report");reasons.add((String)episode.get("reason"));}
            if(!reasons.isEmpty())management++;for(String reason:reasons)byReason.put(reason,countValue(byReason.get(reason))+1);
        }
        var counts=map("rosterStudents",students.size(),"managementStudents",management,"limitedStudents",limited,"processingFailedStudents",students.stream().filter(s->Objects.equals(s.get("status"),"failed")).count(),"byReason",byReason);
        return map("status","available","report",map("facilityId",query.get("facilityId"),"serviceDate",query.get("serviceDate"),"facilityReportId",facility.get("facilityReportId"),"revision",facility.get("revision"),"publicationSlot",facility.get("publicationSlot"),"publicationKind",object(bundle.get("metadata")).get("publicationKind"),"publishedAt",facility.get("publishedAt"),"dataCutoff",facility.get("dataCutoff"),"scope",query.get("studentId")!=null?"student":allowed==null?"facility":"assigned_students","counts",counts,"students",students,"reports",reports,"evidenceSelections",records(bundle.get("evidenceSelections")).stream().filter(s->visible.test(s.get("studentId"))).toList()));
    }
}
