package com.runnershigh.service.reports;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.reports.bounded.EndReportStorage;
import com.runnershigh.service.reports.bounded.MysqlBoundedReportQueries;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import jakarta.servlet.http.HttpSession;
import java.util.*;
import java.util.function.Function;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import static com.runnershigh.service.aggregation.AggregationSupport.iso;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Authenticated dispatcher for the paged index and a single immutable student document. */
public final class SessionBoundedReportReadService {
    private final SessionBoundTransactions sessions;private final MysqlBoundedReportQueries queries;
    private final EndReportStorage ended;
    private final StudyRetentionPolicy retention;
    private final DayReportTimeline timeline;
    public SessionBoundedReportReadService(SessionBoundTransactions sessions,MysqlBoundedReportQueries queries){
        this(sessions, queries, null, StudyRetentionPolicy.disabled(), null);
    }
    SessionBoundedReportReadService(SessionBoundTransactions sessions,MysqlBoundedReportQueries queries,
            EndReportStorage ended,StudyRetentionPolicy retention, DayReportTimeline timeline){
        this.sessions=Objects.requireNonNull(sessions);this.queries=Objects.requireNonNull(queries);
        this.ended=ended;this.retention=Objects.requireNonNull(retention);this.timeline=timeline;
    }
    private static boolean day(String facility,String date){return id(facility)&&date!=null&&date.matches("\\d{4}-\\d{2}-\\d{2}")&&instant(date+"T00:00:00.000Z");}
    private Map<String,Object> execute(AccountPrincipal actor,HttpSession session,String facility,String student,Function<SessionBoundTransactions.Context,Map<String,Object>> call){
        if(actor==null||session==null)return map("status","forbidden","reason","unauthenticated");
        try{return sessions.executeConcurrent(actor,session,"report.read",facility,student,c->{var value=new LinkedHashMap<>(call.apply(c));value.put("_directoryVersion",c.directoryVersion());return copy(value);});}
        catch(AuthenticationException e){return map("status","forbidden","reason","unauthenticated");}
        catch(AccessDeniedException e){return map("status","forbidden","reason","forbidden");}
        catch(RuntimeException e){return map("status","retryable_error","reason","dependency_failure");}
    }
    public Map<String,Object> index(AccountPrincipal actor,HttpSession session,String facility,String date,Long revision,String after,int limit){
        if(!day(facility,date)||revision!=null&&!count(revision,1)||after!=null&&!id(after)||limit<1||limit>100||after!=null&&revision==null)return map("status","invalid_request");
        return execute(actor,session,facility,null,c->queries.index(c,facility,date,revision,after,limit));
    }
    public Map<String,Object> detail(AccountPrincipal actor,HttpSession session,String facility,String date,String student,String reportId,Long revision){
        return detail(actor, session, facility, date, student, reportId, revision, false, false);
    }

    Map<String,Object> detail(AccountPrincipal actor, HttpSession session, String facility, String date, String student,
            String reportId, Long revision, boolean dayTimeline, boolean showObservations) {
        if(!day(facility,date)||!id(student)||!id(reportId)||!count(revision,1))return map("status","invalid_request");
        return execute(actor,session,facility,student,c->{
            var result = detail(c, facility, date, student, reportId, revision);
            if (!dayTimeline || !hasTimeline(result)) return result;
            var projected = timeline.read(c, result, student, showObservations);
            if (retention.detailExpired(date, c.now())) return detail(c, facility, date, student, reportId, revision);
            if (projected.isEmpty()) return result;
            var segments = projected.orElseThrow();
            var document = new LinkedHashMap<>(object(result.get("document")));
            var display = new ArrayList<Map<String,Object>>(segments.size());
            for (int i = 0; i < segments.size(); i++) display.add(segments.get(i).wire(i));
            document.put("dayTimeline", List.copyOf(display));
            var withTimeline = new LinkedHashMap<>(result);
            withTimeline.put("document", copy(document));
            return copy(withTimeline);
        });
    }

    public Map<String,Object> photoSegment(AccountPrincipal actor, HttpSession session, String facility,
            String date, String student, String reportId, long revision, long index, long at, boolean observationOnly) {
        if (!day(facility,date) || !id(student) || !id(reportId) || !count(revision,1) || index < 0)
            return map("status","invalid_request");
        return execute(actor, session, facility, student, context -> {
            var report = detail(context, facility, date, student, reportId, revision);
            if (!hasTimeline(report)) {
                return "available".equals(report.get("status")) ? map("status", "not_found") : report;
            }
            // Refine the same projection the caller used because observation splits change segment indices.
            var projected = timeline.read(context, report, student, observationOnly);
            if (projected.isEmpty() || retention.detailExpired(date, context.now())) return map("status", "not_found");
            var segments = projected.orElseThrow();
            if (index >= segments.size()) return map("status", "not_found");
            var segment = segments.get((int) index);
            if (segment.photo() == null || at < segment.start() || at >= segment.end()
                    || (observationOnly && segment.observations().isEmpty())) return map("status", "not_found");
            return map("status", "available", "deviceId", segment.photo().deviceId(), "sessionId", segment.photo().sessionId(),
                    "start", iso(segment.start()), "end", iso(segment.end()));
        });
    }

    private Map<String,Object> detail(SessionBoundTransactions.Context context, String facility,
            String date, String student, String reportId, long revision) {
        if (ended != null) {
            var result = ended.detail(context, retention, facility, date, student, reportId, revision);
            if (!"not_found".equals(result.get("status"))) return result;
        }
        return queries.detail(context, facility, date, student, reportId, revision);
    }

    private boolean hasTimeline(Map<String,Object> result) {
        if (timeline == null || !"available".equals(result.get("status"))) return false;
        var document = object(result.get("document"));
        return !"expired".equals(document.get("timelineStatus"))
                && member(document.get("sourceKind"), "interval-v1", "no-data-v1");
    }

    public Map<String,Object> ended(AccountPrincipal actor,HttpSession session,String facility,String date,String after){
        if(!day(facility,date)||after!=null&&!id(after))return map("status","invalid_request");
        return execute(actor,session,facility,null,c->ended==null ? map("status","not_found","reason","end_report_disabled")
                : ended.index(c,retention,facility,date,after));
    }
}
