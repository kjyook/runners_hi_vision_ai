package com.runnershigh.service.reports;

import com.runnershigh.service.observations.*;
import com.runnershigh.service.roster.MysqlBoundedRosterHistory;
import com.runnershigh.service.reports.bounded.*;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.shared.ServiceTime;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.*;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.bounded.BoundedReportPorts.*;

/** Explicit development adoption. Durable job rows own recovery; no HTTP/JDBC capability crosses a turn. */
@Configuration(proxyBeanMethods=false)
@Profile("interval-report-development & !report-development & !report-publication-development")
@ConditionalOnProperty(prefix="rhv.interval-report-publication",name="enabled",havingValue="true")
@ConditionalOnProperty(prefix="rhv.end-report",name="enabled",havingValue="false",matchIfMissing=true)
@EnableScheduling
public class IntervalReportDevelopmentJob {
    private record Entry(Request first,Request supplement){}
    private final Clock clock;private final ReportJobRegistry registry;private final BoundedReportPublication publisher;
    private final List<Entry> entries;private final int maxPages;
    public IntervalReportDevelopmentJob(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            MysqlObservationRepository observations, MysqlStudyIntervalRepository intervals, MysqlCapturePlanEventRepository plans,
            StudyIntervalPolicyRegistry intervalPolicies, Clock clock, String raw, Duration pollDelay) {
        this(jdbc, transactions, observations, intervals, plans, intervalPolicies, clock, raw, pollDelay,
                StudyRetentionPolicy.disabled());
    }

    @Autowired
    public IntervalReportDevelopmentJob(JdbcTemplate jdbc,PlatformTransactionManager transactions,
            ObjectProvider<MysqlObservationRepository> observations,MysqlStudyIntervalRepository intervals,MysqlCapturePlanEventRepository plans,
            StudyIntervalPolicyRegistry intervalPolicies,Clock clock,
            @Value("${rhv.interval-report-publication.jobs-json}")String raw,
            @Value("${rhv.interval-report-publication.poll-delay}")Duration pollDelay, StudyRetentionPolicy retention){
        this(jdbc,transactions,observations.getIfAvailable(),intervals,plans,intervalPolicies,clock,raw,pollDelay,retention);
    }

    public IntervalReportDevelopmentJob(JdbcTemplate jdbc,PlatformTransactionManager transactions,
            MysqlObservationRepository observations,MysqlStudyIntervalRepository intervals,MysqlCapturePlanEventRepository plans,
            StudyIntervalPolicyRegistry intervalPolicies,Clock clock,String raw,Duration pollDelay,StudyRetentionPolicy retention){
        this.clock=Objects.requireNonNull(clock);
        if(pollDelay.compareTo(Duration.ofSeconds(1))<0||pollDelay.compareTo(Duration.ofMinutes(5))>0||!pollDelay.equals(Duration.ofMillis(pollDelay.toMillis())))throw new IllegalArgumentException("invalid_interval_report_poll_delay");
        var doc=copy(json(raw));if(!keys(doc,"schemaVersion","version","entries","limits")||!count(doc.get("schemaVersion"),1)||countValue(doc.get("schemaVersion"))!=1||!version(doc.get("version"))||!(doc.get("entries") instanceof List<?> list)||list.isEmpty()||list.size()>32)throw new IllegalArgumentException("invalid_interval_report_jobs");
        var l=object(doc.get("limits"));if(!keys(l,"pageSize","maxMembers","payloadBytes","maxMemberAttempts","maxJobAttempts","leaseMs","maxPagesPerTurn","rosterHistoryRows","rosterEntryBytes","rosterTotalBytes","directoryRows","maxCaptureBindings","maxSessionIds","maxJdbcRows"))throw new IllegalArgumentException("invalid_interval_report_limits");
        var workerLimits=new Limits(integer(l,"pageSize"),integer(l,"maxMembers"),integer(l,"payloadBytes"),integer(l,"maxMemberAttempts"),integer(l,"maxJobAttempts"),number(l,"leaseMs"));
        maxPages=integer(l,"maxPagesPerTurn");if(maxPages>1000)throw new IllegalArgumentException("invalid_interval_report_turn_budget");
        var rosterLimits=new MysqlBoundedRosterHistory.Limits(integer(l,"rosterHistoryRows"),integer(l,"rosterEntryBytes"),number(l,"rosterTotalBytes"),integer(l,"directoryRows"));
        var rawLimits=new MysqlObservationRepository.BatchLimits(integer(l,"maxCaptureBindings"),integer(l,"maxSessionIds"),integer(l,"maxJdbcRows"));
        var requests=new ArrayList<Entry>();var grants=new ArrayList<Map<String,Object>>();var anchors=new HashMap<List<String>,String>();
        for(var entry:records(doc.get("entries"))){
            if(!keys(entry,"jobId","validFrom","validUntil","schedule","aggregationPolicy","evidencePolicy","sessionCatalogCompleteFrom")||!id(entry.get("jobId"))||!instant(entry.get("validFrom"))||!instant(entry.get("validUntil")))throw new IllegalArgumentException("invalid_interval_report_job");
            var config=new ReportInputConfiguration(entry.get("schedule"),entry.get("aggregationPolicy"),entry.get("evidencePolicy"));
            if(!"research".equals(config.aggregationPolicy().get("mode"))||!member(config.aggregationPolicy().get("modelQuality"),"unverified","research_validated")||config.aggregationPolicy().get("focus")!=null)throw new IllegalArgumentException("interval_report_development_only");
            var period=config.period();var accepted=intervalPolicies.forPeriod(period);if(accepted==null||!accepted.report().policyHash().equals(config.policyHash()))throw new IllegalArgumentException("interval_report_policy_mismatch");
            Object anchor=entry.get("sessionCatalogCompleteFrom");if(anchor!=null&&!instant(anchor))throw new IllegalArgumentException("invalid_session_catalog_anchor");
            anchors.put(List.of((String)period.get("facilityId"),(String)period.get("serviceDate")),(String)anchor);
            String jobId=(String)entry.get("jobId");requests.add(new Entry(new Request(jobId,config,"first_22"),new Request(jobId,config,"supplement_02")));
            grants.add(map("jobId",jobId,"facilityId",period.get("facilityId"),"serviceDate",period.get("serviceDate"),"policyHash",config.policyHash(),"validFrom",entry.get("validFrom"),"validUntil",entry.get("validUntil")));
        }
        registry=new ReportJobRegistry((String)doc.get("version"),grants);entries=List.copyOf(requests);
        var boundary=new ReportJobTransactions(jdbc,transactions,clock,()->registry);
        java.util.function.Function<List<String>,MysqlBoundedReportSources> select=key->{
            if(!anchors.containsKey(key))throw new IllegalStateException("interval_report_scope_unavailable");
            return new MysqlBoundedReportSources(jdbc,observations,intervals,new MysqlBoundedRosterHistory(jdbc,rosterLimits),plans,rawLimits,anchors.get(key));
        };
        SourcePort source=new SourcePort(){
            public FrozenInput freeze(ReportJobTransactions.Context c,Request r){return select.apply(List.of(c.facilityId(),c.serviceDate())).freeze(c,r);}
            public RosterPage roster(ReportJobTransactions.Context c,JobSnapshot j,String after,int limit){return select.apply(List.of(j.facilityId(),j.serviceDate())).roster(c,j,after,limit);}
            public StudentSources student(ReportJobTransactions.Context c,JobSnapshot j,Map<String,Object> member){return select.apply(List.of(j.facilityId(),j.serviceDate())).student(c,j,member);}
        };
        publisher=new BoundedReportPublication(new MysqlBoundedReportStore(jdbc,boundary,source,workerLimits,retention));
    }
    private static long number(Map<String,Object> values,String key){if(!count(values.get(key),1))throw new IllegalArgumentException("invalid_interval_report_limits");return countValue(values.get(key));}
    private static int integer(Map<String,Object> values,String key){long n=number(values,key);if(n>=Integer.MAX_VALUE)throw new IllegalArgumentException("invalid_interval_report_limits");return (int)n;}
    // Historical development fixtures may call this explicitly. Product publication
    // now starts from each student's committed END.
    @Scheduled(cron="0 0 2,22 * * *",zone="Asia/Seoul")
    @Scheduled(fixedDelayString="${rhv.interval-report-publication.poll-delay}")
    @EventListener(ApplicationReadyEvent.class)
    public void runScheduled(){runDue();}
    public List<Map<String,Object>> runDue(){
        String now=ServiceTime.format(clock.instant());var outcomes=new ArrayList<Map<String,Object>>();
        for(var entry:entries){var config=entry.first().configuration();var period=config.period();if(registry.select((String)period.get("facilityId"),(String)period.get("serviceDate"),now)==null){outcomes.add(map("status","inactive"));continue;}
            var supplement=ReportSchedule.plan(config.schedule(),"supplement_02",now);var request="due".equals(supplement.get("status"))?entry.supplement():entry.first();
            try{outcomes.add(publisher.run(request,maxPages));}catch(RuntimeException unavailable){outcomes.add(map("status","retryable_error"));}
        }
        return List.copyOf(outcomes);
    }
}
