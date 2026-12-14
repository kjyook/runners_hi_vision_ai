package com.runnershigh.service.reports;

import com.runnershigh.service.aggregation.AggregationInput;
import com.runnershigh.service.observations.*;
import com.runnershigh.service.roster.MysqlBoundedRosterHistory;
import com.runnershigh.service.shared.MetadataReadBudget;
import com.runnershigh.service.study.MysqlStudyRepository;
import java.time.Instant;
import com.runnershigh.service.reports.bounded.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.bounded.BoundedReportPorts.*;

/** Genuine server job source adapter. Frozen watermarks and historical roster, one student per read. */
public final class MysqlBoundedReportSources implements SourcePort {
    private final JdbcTemplate jdbc;private final MysqlObservationRepository observations;private final MysqlStudyIntervalRepository intervals;
    private final MysqlBoundedRosterHistory roster;private final MysqlCapturePlanEventRepository plans;
    private final MysqlObservationRepository.BatchLimits rawLimits;private final String catalogCompleteFrom;
    public MysqlBoundedReportSources(JdbcTemplate jdbc,MysqlObservationRepository observations,MysqlStudyIntervalRepository intervals,
            MysqlBoundedRosterHistory roster,MysqlCapturePlanEventRepository plans,MysqlObservationRepository.BatchLimits rawLimits,String catalogCompleteFrom){
        this.jdbc=Objects.requireNonNull(jdbc);this.observations=observations;this.intervals=Objects.requireNonNull(intervals);this.roster=Objects.requireNonNull(roster);this.plans=Objects.requireNonNull(plans);this.rawLimits=Objects.requireNonNull(rawLimits);
        if(catalogCompleteFrom!=null&&!instant(catalogCompleteFrom))throw new IllegalArgumentException("invalid_session_catalog_anchor");this.catalogCompleteFrom=catalogCompleteFrom;
    }
    private static void require(boolean v){if(!v)throw new IllegalStateException("bounded_report_source_unavailable");}
    private long max(String sql,Object...args){Long n=jdbc.queryForObject(sql,Long.class,args);long result=n==null?0:n;require(result>=0&&result<=MAX);return result;}
    @Override public FrozenInput freeze(ReportJobTransactions.Context c,Request r){
        c.requireJdbc(jdbc);var config=r.configuration();require(c.jobId().equals(r.configuredJobId())&&c.policyHash().equals(config.policyHash())&&Objects.equals(config.period().get("facilityId"),c.facilityId())&&Objects.equals(config.period().get("serviceDate"),c.serviceDate()));
        var plan=ReportSchedule.plan(config.schedule(),r.slot(),c.now());require("due".equals(plan.get("status")));String cutoff=(String)plan.get("dataCutoff");
        long raw=observations==null?0:observations.acquireReportCutoff(c),compact=intervals.acquireCutoff(c,config.period());
        long events=max("SELECT MAX(report_source_seq) FROM rhv_study_event"),executions=max("SELECT MAX(report_source_seq) FROM rhv_capture_plan_event");
        var historical=roster.freeze(c,cutoff);c.requireJdbc(jdbc);c.now();return new FrozenInput(raw,compact,events,executions,historical);
    }
    private void requireSnapshot(ReportJobTransactions.Context c,JobSnapshot j){
        c.requireJdbc(jdbc);require(c.jobId().equals(j.configuredJobId())&&c.registryVersion().equals(j.registryVersion())&&c.policyHash().equals(j.policyHash())&&c.facilityId().equals(j.facilityId())&&c.serviceDate().equals(j.serviceDate())&&compare(j.dataCutoff(),c.now())<=0);
        var rows=jdbc.queryForList("SELECT * FROM rhv_report_publication_job WHERE job_id=?",j.jobId());require(rows.size()==1&&MysqlBoundedReportStore.snapshot(rows.getFirst()).equals(j));
    }
    @Override public RosterPage roster(ReportJobTransactions.Context c,JobSnapshot j,String after,int limit){requireSnapshot(c,j);return roster.page(c,j.input().rosterSource(),after,limit);}
    @Override public StudentSources student(ReportJobTransactions.Context c,JobSnapshot j,Map<String,Object> member){
        requireSnapshot(c,j);require(id(member.get("studentId"))&&Objects.equals(member.get("facilityId"),c.facilityId()));String student=(String)member.get("studentId");var frozen=j.input();
        var compact=intervals.asOf(c,j.period(),student,j.dataCutoff(),frozen.intervalMaxRowId());
        // The current writer only reads compact observations. Legacy intake is available in pinned test fixtures.
        var batch=observations==null
                ? new MysqlObservationRepository.BatchSnapshot(0,j.dataCutoff(),List.of(),List.of(),sessionEvents(c,student,j.dataCutoff(),frozen.eventMaxSeq()))
                : observations.batchForJobStudent(c,j.period(),student,j.dataCutoff(),frozen.rawWatermark(),frozen.eventMaxSeq(),rawLimits);
        var config=new ReportInputConfiguration(j.schedule(),j.aggregationPolicy(),j.evidencePolicy());
        var execution=plans.read(c,config,student,j.dataCutoff(),frozen.eventMaxSeq(),frozen.planEventMaxSeq());var scheduled=verifiedPlans(j.period(),student,execution);
        var page=map("status","ready","facilityId",j.facilityId(),"snapshotId","bounded-roster-"+manifestHash(List.of(j.jobId(),student)),"rosterVersion","bounded-roster-v1","scopeKey","bounded-roster-scope-"+manifestHash(j.facilityId()),"effectiveAt",j.dataCutoff(),"generatedAt",j.snapshotAt(),"totalCount",1,"offset",0,"limit",100,"nextOffset",null,"items",List.of(member));
        String complete=catalogCompleteFrom!=null&&compare(catalogCompleteFrom,j.dataCutoff())<=0?catalogCompleteFrom:null;
        var input=map("period",j.period(),"window",pick(j.period(),"start","end"),"dataCutoff",j.dataCutoff(),"rosterPages",List.of(page),"sessions",map("status","available","receivedAt",j.dataCutoff(),"completeFrom",complete,"events",batch.events(),"activeConfirmations",List.of()),"plans",scheduled,"captures",batch.captures(),"observations",batch.observations(),"context",List.of(),"policy",j.aggregationPolicy());
        // Known raw bindings are period-scoped by the bounded JDBC reader; undated/conflicting
        // observations remain conservative inputs. Session history deliberately keeps carry-in.
        var checked=AggregationInput.validate(input);require(Boolean.TRUE.equals(checked.get("ok")));var validated=object(checked.get("value"));boolean rawPresent=!batch.captures().isEmpty()||!batch.observations().isEmpty();var timeline=rawPresent?ReportTimeline.project(validated,student,execution):null;
        var refs=new ArrayList<Map<String,Object>>();
        for(var capture:batch.captures()){var s=object(capture.get("submission"));refs.add(map("sourceKind","raw-capture-v1","captureId",s.get("captureId"),"receivedAt",capture.get("receivedAt"),"contentHash",manifestHash(capture),"watermark",batch.watermark()));}
        for(var observation:batch.observations()){var rev=object(observation.get("revision"));var s=object(rev.get("submission"));refs.add(map("sourceKind","raw-observation-v1","observationId",s.get("observationId"),"captureId",s.get("captureId"),"analysisRevision",s.get("analysisRevision"),"receivedAt",rev.get("receivedAt"),"contentHash",manifestHash(observation),"watermark",batch.watermark()));}
        for(var event:batch.events())refs.add(map("sourceKind","session-event-v1","eventId",event.get("eventId"),"eventRevision",event.get("eventRevision"),"receivedAt",event.get("receivedAt"),"contentHash",manifestHash(event),"maxSequence",frozen.eventMaxSeq()));
        for(var event:execution.events())refs.add(map("sourceKind","capture-execution-v1","receiptId",event.receiptId(),"planId",event.planId(),"kind",event.kind().name(),"receivedAt",event.receivedAt(),"maxSequence",frozen.planEventMaxSeq()));
        c.requireJdbc(jdbc);c.now();return new StudentSources(compact,validated,timeline,refs,rawPresent);
    }
    private List<Map<String,Object>> sessionEvents(ReportJobTransactions.Context context,String student,String cutoff,long maxSequence) {
        context.requireJdbc(jdbc);
        require(compare(cutoff,context.now())<=0);
        String facility=context.facilityId();
        var budget=new MetadataReadBudget(rawLimits.maxJdbcRows());
        var rows=budget.rows(jdbc,"""
                SELECT e.event_id,e.event_revision,e.session_id,e.sequence,e.facility_id,e.student_id,e.device_id,e.provenance,
                       e.occurred_at_ms,e.received_at_ms,e.record_json,e.legacy_intake_account_id,d.account_id AS device_account,
                       d.facility_id AS device_facility,d.student_id AS device_student
                FROM rhv_study_event e LEFT JOIN rhv_device_registration d ON e.device_id=d.device_id
                WHERE e.facility_id=? AND e.student_id=? AND e.received_at_ms<=? AND e.report_source_seq<=?
                ORDER BY e.session_id,e.event_id,e.event_revision
                """,facility,student,Instant.parse(cutoff).toEpochMilli(),maxSequence);
        var sessions=new HashMap<String,String>();
        var result=new ArrayList<Map<String,Object>>();
        for(var row:rows) {
            var event=ObservationWire.event(json((String)row.get("record_json")));
            String session=(String)event.get("sessionId"), provenance=(String)row.get("provenance");
            String previous=sessions.putIfAbsent(session,provenance);
            require(sessions.size()<=rawLimits.maxSessionIds()&&(previous==null||previous.equals(provenance)));
            require(Objects.equals(event.get("eventId"),row.get("event_id"))&&Objects.equals(session,row.get("session_id"))
                    &&Objects.equals(event.get("facilityId"),facility)&&Objects.equals(event.get("studentId"),student)
                    &&Objects.equals(event.get("deviceId"),row.get("device_id"))
                    &&Objects.equals(row.get("device_facility"),facility)&&Objects.equals(row.get("device_student"),student)
                    &&countValue(event.get("sequence"))==((Number)row.get("sequence")).longValue()
                    &&countValue(event.get("eventRevision"))==((Number)row.get("event_revision")).longValue()
                    &&Instant.parse((String)event.get("occurredAt")).toEpochMilli()==((Number)row.get("occurred_at_ms")).longValue()
                    &&Instant.parse((String)event.get("receivedAt")).toEpochMilli()==((Number)row.get("received_at_ms")).longValue()
                    &&(row.get("legacy_intake_account_id")==null || Objects.equals(row.get("legacy_intake_account_id"),row.get("device_account"))));
            result.add(event);
        }
        if(sessions.containsValue("study_command")) {
            var scope=map("facilityId",facility,"studentId",student);
            budget.consume(new MysqlStudyRepository(jdbc).assertHistoryBounded(scope,budget.remaining()));
        }
        context.requireJdbc(jdbc);
        context.now();
        return List.copyOf(result);
    }

    private static List<Map<String,Object>> verifiedPlans(Map<String,Object> period,String student,CapturePlanEventRead.Snapshot executions){
        var result=new ArrayList<Map<String,Object>>();for(var range:executions.scheduledRanges()){var start=range.start();var stop=range.stop();result.add(map("planId",start.planId(),"facilityId",period.get("facilityId"),"studentId",student,"deviceId",start.deviceId(),"sessionId",start.sessionId(),"captureStreamId",start.captureStreamId(),"samplingPolicyVersion",start.samplingPolicyVersion(),"analysisScheduleVersion",start.analysisScheduleVersion(),"receivedAt",compare(start.receivedAt(),stop.receivedAt())>0?start.receivedAt():stop.receivedAt(),"start",start.occurredAt(),"end",stop.occurredAt(),"anchorAt",start.occurredAt(),"cadenceMs",start.cadenceMs(),"slotIdPrefix",start.planId()));}return List.copyOf(result);
    }
}
