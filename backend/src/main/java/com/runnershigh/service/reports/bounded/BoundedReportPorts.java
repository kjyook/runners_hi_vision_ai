package com.runnershigh.service.reports.bounded;

import com.runnershigh.service.reports.ReportInputConfiguration;
import com.runnershigh.service.reports.ReportJobTransactions;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository.Stored;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Internal detached data only. Every source call requires a fresh genuine server capability. */
public final class BoundedReportPorts {
    private BoundedReportPorts() {}
    public record Request(String configuredJobId, ReportInputConfiguration configuration, String slot) {
        public Request {
            Objects.requireNonNull(configuration);
            if (!id(configuredJobId)||!member(slot,"first_22","supplement_02")||configuration.aggregationPolicy().get("focus")!=null)
                throw new IllegalArgumentException("invalid_bounded_report_request");
        }
    }
    public record FrozenInput(long rawWatermark,long intervalMaxRowId,long eventMaxSeq,long planEventMaxSeq,Map<String,Object> rosterSource) {
        public FrozenInput {
            for(long n:new long[]{rawWatermark,intervalMaxRowId,eventMaxSeq,planEventMaxSeq})if(n<0||n>MAX)throw new IllegalArgumentException("invalid_report_watermark");
            rosterSource=copy(rosterSource);
        }
    }
    public record JobSnapshot(String jobId,String configuredJobId,String registryVersion,String facilityId,String serviceDate,
            String slot,String policyHash,String dataCutoff,String scheduledAt,String snapshotAt,
            Map<String,Object> schedule,Map<String,Object> aggregationPolicy,Map<String,Object> evidencePolicy,FrozenInput input,
            long expectedLatestRevision,long candidateRevision) {
        public JobSnapshot { schedule=copy(schedule);aggregationPolicy=copy(aggregationPolicy);evidencePolicy=evidencePolicy==null?null:copy(evidencePolicy);Objects.requireNonNull(input); }
        public Map<String,Object> period(){return object(schedule.get("period"));}
    }
    /** items are the authoritative historical roster rows, never inferred from photo senders. */
    public record RosterPage(List<Map<String,Object>> items,String nextStudentId) {
        public RosterPage {items=items.stream().map(com.runnershigh.service.observations.ObservationValues::copy).toList();if(nextStudentId!=null&&!id(nextStudentId))throw new IllegalArgumentException("invalid_roster_cursor");}
    }
    public record StudentSources(List<Stored> intervals,Map<String,Object> rawAggregationInput,Map<String,Object> rawTimeline,
            List<Map<String,Object>> sourceRefs,boolean rawPresent) {
        public StudentSources {intervals=List.copyOf(intervals);rawAggregationInput=rawAggregationInput==null?null:copy(rawAggregationInput);rawTimeline=rawTimeline==null?null:copy(rawTimeline);sourceRefs=sourceRefs.stream().map(com.runnershigh.service.observations.ObservationValues::copy).toList();if(rawPresent&&rawAggregationInput==null)throw new IllegalArgumentException("raw_source_missing");}
    }
    public interface SourcePort {
        /** Metadata/barriers only. No historical roster JSON parse or facility input materialization. */
        FrozenInput freeze(ReportJobTransactions.Context context,Request request);
        RosterPage roster(ReportJobTransactions.Context context,JobSnapshot snapshot,String afterStudentId,int limit);
        StudentSources student(ReportJobTransactions.Context context,JobSnapshot snapshot,Map<String,Object> rosterMember);
    }
    public static final class RosterUnavailable extends RuntimeException {
        private final String reason;
        public RosterUnavailable(String reason){super("report_roster_unavailable");if(!version(reason))throw new IllegalArgumentException("invalid_roster_reason");this.reason=reason;}
        public String reason(){return reason;}
    }
    public record Limits(int pageSize,int maxMembers,int payloadBytes,int maxMemberAttempts,int maxJobAttempts,long leaseMs) {
        public Limits {if(pageSize<1||pageSize>100||maxMembers<1||payloadBytes<1||maxMemberAttempts<1||maxJobAttempts<1||leaseMs<1||leaseMs>MAX)throw new IllegalArgumentException("invalid_bounded_report_limits");}
    }
    public record Lease(JobSnapshot snapshot,String owner,long fence,long leaseUntil) {}
    public record Member(Map<String,Object> roster,String reportId,long revision,Map<String,Object> supersedes) {
        public Member {roster=copy(roster);supersedes=supersedes==null?null:copy(supersedes);}
        public String studentId(){return (String)roster.get("studentId");}
    }
    public record Prepared(Map<String,Object> payload,String payloadHash,String semanticHash,boolean limited,boolean noData) {
        public Prepared {payload=copy(payload);if(!hash(payloadHash)||!hash(semanticHash)||!manifestHash(payload).equals(payloadHash))throw new IllegalArgumentException("invalid_prepared_report");}
    }
    public record Claim(String status,Lease lease,Long resultRevision) {}
}
