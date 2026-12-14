package com.runnershigh.service.reports;

import com.runnershigh.service.aggregation.AggregationInput;
import com.runnershigh.service.aggregation.AggregationSupport;
import com.runnershigh.service.aggregation.StudyReadModels;
import com.runnershigh.service.observations.CapturePlanEventRead;
import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import java.util.*;
import java.util.function.Function;
import static com.runnershigh.service.observations.ObservationValues.*;

/** One authoritative job transaction materializes historical roster + observation/event receipts.
 * Not a bean/endpoint/scheduler. Auxiliary sources must read persisted metadata on this same job
 * transaction, never remote I/O. Missing producers must be an explicit source decision, not fallback
 * after an exception. No photograph, device epoch or current settings fabricate plans/continuity. */
public final class MysqlReportInput implements ReportPublicationEngine.Input {
    public record AuxiliarySnapshot(List<Map<String,Object>> plans,List<Map<String,Object>> activeConfirmations,String completeFrom,List<Map<String,Object>> context){
        public AuxiliarySnapshot {plans=plans==null?null:plans.stream().map(com.runnershigh.service.observations.ObservationValues::copy).toList();activeConfirmations=activeConfirmations.stream().map(com.runnershigh.service.observations.ObservationValues::copy).toList();context=context.stream().map(com.runnershigh.service.observations.ObservationValues::copy).toList();if(completeFrom!=null&&!instant(completeFrom))throw new IllegalArgumentException("invalid_session_catalog_anchor");}
    }
    @FunctionalInterface public interface AuxiliarySource {
        AuxiliarySnapshot read(ReportJobTransactions.Context context,Map<String,Object> period,String cutoff);
        default CapturePlanEventRead.Snapshot captureExecutions(ReportJobTransactions.Context context,
                ReportInputConfiguration configuration,String studentId,String cutoff) { return null; }
    }
    interface Boundary {<T>T execute(String facility,String date,Function<Access,T> operation);}
    interface Access {
        String now();String policyHash();
        List<Map<String,Object>> roster(String cutoff);
        MysqlObservationRepository.BatchSnapshot observations(String cutoff,MysqlObservationRepository.BatchLimits limits);
        AuxiliarySnapshot auxiliary(Map<String,Object> period,String cutoff);
        default CapturePlanEventRead.Snapshot captureExecutions(String studentId,String cutoff) { return null; }
    }
    private final Boundary boundary;
    private final ReportInputConfiguration configuration;
    private final MysqlObservationRepository.BatchLimits limits;
    public MysqlReportInput(ReportJobTransactions jobs,MysqlRosterHistoryRepository roster,MysqlObservationRepository observations,
            ReportInputConfiguration configuration,MysqlObservationRepository.BatchLimits limits,AuxiliarySource auxiliary){
        this.configuration=Objects.requireNonNull(configuration);this.limits=Objects.requireNonNull(limits);Objects.requireNonNull(jobs);Objects.requireNonNull(roster);Objects.requireNonNull(observations);Objects.requireNonNull(auxiliary);
        boundary=new Boundary(){public <T>T execute(String facility,String date,Function<Access,T>f){return jobs.execute(facility,date,ctx->f.apply(new Access(){
            public String now(){return ctx.now();}public String policyHash(){return ctx.policyHash();}
            public List<Map<String,Object>> roster(String cutoff){return roster.readPagesForJob(ctx,cutoff);}
            public MysqlObservationRepository.BatchSnapshot observations(String cutoff,MysqlObservationRepository.BatchLimits budget){return observations.batchForJob(ctx,cutoff,null,budget);}
            public AuxiliarySnapshot auxiliary(Map<String,Object> period,String cutoff){return auxiliary.read(ctx,period,cutoff);}
            public CapturePlanEventRead.Snapshot captureExecutions(String studentId,String cutoff) {
                return auxiliary.captureExecutions(ctx,configuration,studentId,cutoff);
            }
        }));}};
    }
    /** Orchestration-only seam; does not authenticate a DTO or prove JDBC. */
    MysqlReportInput(Boundary boundary,ReportInputConfiguration configuration,MysqlObservationRepository.BatchLimits limits){this.boundary=Objects.requireNonNull(boundary);this.configuration=Objects.requireNonNull(configuration);this.limits=Objects.requireNonNull(limits);}
    @Override public Object read(Map<String,Object> raw) {
        return read(raw,false).aggregation();
    }
    @Override public ReportPublicationEngine.InputSnapshot readSnapshot(Map<String,Object> raw) {
        return read(raw,true);
    }
    private ReportPublicationEngine.InputSnapshot read(Map<String,Object> raw,boolean includeTimeline) {
        var query=copy(raw);configuration.requireRequest(query);var period=configuration.period();String cutoff=(String)query.get("dataCutoff");
        return boundary.execute((String)period.get("facilityId"),(String)period.get("serviceDate"),a->{
            if(!configuration.policyHash().equals(a.policyHash())||compare(cutoff,a.now())>0)throw new IllegalStateException("report_input_job_mismatch");
            var pages=a.roster(cutoff);var batch=a.observations(cutoff,limits);if(!cutoff.equals(batch.dataCutoff()))throw new IllegalStateException("report_input_cutoff_mismatch");
            var auxiliary=Objects.requireNonNull(a.auxiliary(period,cutoff));
            var executions=includeTimeline||auxiliary.plans()==null?captureExecutions(pages,period,a,cutoff)
                    :Map.<String,CapturePlanEventRead.Snapshot>of();
            var plans=auxiliary.plans();
            if(plans==null&&!executions.isEmpty()) plans=verifiedPlans(period,executions);
            // Catalog visibility is the as-of boundary of durable receipts.
            var input=map("period",period,"window",pick(period,"start","end"),"dataCutoff",cutoff,"rosterPages",pages,
                "sessions",map("status","available","receivedAt",cutoff,"completeFrom",auxiliary.completeFrom(),"events",batch.events(),"activeConfirmations",auxiliary.activeConfirmations()),
                "plans",plans,"captures",batch.captures(),"observations",batch.observations(),"context",auxiliary.context(),"policy",configuration.aggregationPolicy());
            var checked=AggregationInput.validate(input);if(!Objects.equals(checked.get("ok"),true))throw new IllegalStateException("report_input_dependency_failure");
            if(!configuration.policyHash().equals(a.policyHash())||compare(cutoff,a.now())>0)throw new IllegalStateException("report_input_job_mismatch");
            var validated = object(checked.get("value"));
            var timelines = includeTimeline ? timelines(validated,executions) : Map.<String,Map<String,Object>>of();
            return new ReportPublicationEngine.InputSnapshot(validated,timelines);
        });
    }

    private static Map<String,CapturePlanEventRead.Snapshot> captureExecutions(List<Map<String,Object>> pages,
            Map<String,Object> period,Access access,String cutoff) {
        var loaded=StudyReadModels.roster(pages,period);
        if(!Boolean.TRUE.equals(loaded.get("ok"))) return Map.of();
        var roster=object(loaded.get("value"));
        if(!"ready".equals(roster.get("status"))) return Map.of();
        var executions=new TreeMap<String,CapturePlanEventRead.Snapshot>();
        for(var student:AggregationSupport.records(roster.get("students"))) {
            String id=(String)student.get("studentId");
            var snapshot=access.captureExecutions(id,cutoff);
            if(snapshot!=null) executions.put(id,snapshot);
        }
        return executions;
    }

    private static List<Map<String,Object>> verifiedPlans(Map<String,Object> period,
            Map<String,CapturePlanEventRead.Snapshot> executions) {
        var plans=new ArrayList<Map<String,Object>>();
        executions.forEach((student,snapshot)->{
            for(var range:snapshot.scheduledRanges()) {
                var start=range.start();
                var stop=range.stop();
                plans.add(map("planId",start.planId(),"facilityId",period.get("facilityId"),"studentId",student,
                        "deviceId",start.deviceId(),"sessionId",start.sessionId(),"captureStreamId",start.captureStreamId(),
                        "samplingPolicyVersion",start.samplingPolicyVersion(),"analysisScheduleVersion",start.analysisScheduleVersion(),
                        "receivedAt",compare(start.receivedAt(),stop.receivedAt())>0?start.receivedAt():stop.receivedAt(),
                        "start",start.occurredAt(),"end",stop.occurredAt(),"anchorAt",start.occurredAt(),
                        "cadenceMs",start.cadenceMs(),"slotIdPrefix",start.planId()));
            }
        });
        return plans;
    }

    private static Map<String,Map<String,Object>> timelines(Map<String,Object> input,
            Map<String,CapturePlanEventRead.Snapshot> executions) {
        var timelines=new TreeMap<String,Map<String,Object>>();
        executions.forEach((student,snapshot)->timelines.put(student,ReportTimeline.project(input,student,snapshot)));
        return Collections.unmodifiableMap(timelines);
    }
}
