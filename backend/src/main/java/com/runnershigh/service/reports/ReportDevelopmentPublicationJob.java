package com.runnershigh.service.reports;

import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import com.runnershigh.service.shared.ServiceTime;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;

import static com.runnershigh.service.observations.ObservationValues.*;

@Configuration(proxyBeanMethods = false)
@LegacyStorageFixtureOnly
@Profile("report-publication-development & !report-development")
@ConditionalOnProperty(prefix = "rhv.report-publication-development", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "rhv.end-report", name = "enabled", havingValue = "false", matchIfMissing = true)
@EnableScheduling
class ReportDevelopmentPublicationJob {
    private static final Logger LOG = LoggerFactory.getLogger(ReportDevelopmentPublicationJob.class);
    private final Clock clock;
    private final StudyRetentionPolicy retention;
    private final ReportInputConfiguration inputConfig;
    private final ReportJobRegistry registry;
    private final String facility;
    private final String date;
    private final MysqlReportInput input;
    private final MysqlReportPublicationRepository repository;
    private final ReportPublicationEngine.Evidence evidence;

    ReportDevelopmentPublicationJob(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            MysqlObservationRepository observations, Optional<DevelopmentReportEvidence> evidenceProvider,
            ObjectProvider<MysqlReportInput.AuxiliarySource> auxiliarySource, Clock clock, Environment environment,
            String raw, Duration retryDelay) {
        this(jdbc,transactions,observations,evidenceProvider,auxiliarySource,clock,environment,raw,retryDelay,
                StudyRetentionPolicy.disabled());
    }

    @Autowired
    ReportDevelopmentPublicationJob(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            MysqlObservationRepository observations, Optional<DevelopmentReportEvidence> evidenceProvider,
            ObjectProvider<MysqlReportInput.AuxiliarySource> auxiliarySource, Clock clock, Environment environment,
            @Value("${rhv.report-publication-development.job-json}") String raw,
            @Value("${rhv.report-publication-development.retry-delay}") Duration retryDelay,
            StudyRetentionPolicy retention) {
        if (retryDelay.compareTo(Duration.ofSeconds(1)) < 0 || retryDelay.compareTo(Duration.ofMinutes(5)) > 0
                || !retryDelay.equals(Duration.ofMillis(retryDelay.toMillis()))) {
            throw new IllegalArgumentException("invalid_report_publication_development_retry_delay");
        }
        this.clock = clock;
        this.retention = retention;
        var config = configuration(raw, environment.acceptsProfiles(Profiles.of("report-focus-research")));
        var evidencePolicy = evidenceProvider.isPresent() ? config.get("evidencePolicy") : null;
        inputConfig = new ReportInputConfiguration(config.get("schedule"), config.get("aggregationPolicy"), evidencePolicy);
        facility = (String) inputConfig.period().get("facilityId");
        date = (String) inputConfig.period().get("serviceDate");
        registry = new ReportJobRegistry("report-publication-development-v1", List.of(map(
                "jobId", config.get("jobId"), "facilityId", facility, "serviceDate", date,
                "policyHash", inputConfig.policyHash(), "validFrom", config.get("validFrom"),
                "validUntil", config.get("validUntil"))));
        var jobs = new ReportJobTransactions(jdbc, transactions, clock, () -> registry);
        repository = new MysqlReportPublicationRepository(jdbc, jobs, retention);
        var limits = new MysqlObservationRepository.BatchLimits(limit(config, "maxCaptureBindings"),
                limit(config, "maxSessionIds"), limit(config, "maxJdbcRows"));
        input = new MysqlReportInput(jobs, new MysqlRosterHistoryRepository(jdbc), observations, inputConfig, limits,
                auxiliarySource.getIfAvailable(() -> (ctx, period, cutoff) ->
                        new MysqlReportInput.AuxiliarySnapshot(null, List.of(), null, List.of())));

        evidence = evidencePolicy == null ? ReportDevelopmentCommand.NO_EVIDENCE
                : evidenceProvider.orElseThrow().forReport(facility, date, jobs, observations, repository);
    }

    @Scheduled(cron = "0 0 2,22 * * *", zone = "Asia/Seoul")
    @Scheduled(fixedDelayString = "${rhv.report-publication-development.retry-delay}")
    @EventListener(ApplicationReadyEvent.class)
    public void runScheduled() {
        var status = runDue().get("status");
        if ("published".equals(status)) {
            LOG.info("Development report job result: {}", status);
        } else if (!member(status, "inactive", "not_due", "duplicate", "unchanged", "slot_locked")) {
            LOG.warn("Development report job result: {}", status);
        }
    }

    Map<String,Object> runDue() {
        var at = clock.instant();
        String now = ServiceTime.format(at);
        if (retention.detailExpired(date,at) || registry.select(facility, date, now) == null) return map("status", "inactive");

        var schedule = inputConfig.schedule();
        var supplement = ReportSchedule.plan(schedule, "supplement_02", now);
        String slot = "due".equals(supplement.get("status")) ? "supplement_02" : "first_22";
        var plan = ReportSchedule.plan(schedule, slot, now);
        if (!"due".equals(plan.get("status"))) return plan;
        final Map<String,Object> completed;
        try {
            completed = repository.completedSlot(facility, date, slot);
        } catch (RuntimeException unavailable) {
            return map("status", "retryable_error");
        }
        try (var calls = new ReportEvidenceCalls(1)) {
            var engine = new ReportPublicationEngine(
                    new ReportPublicationEngine.Ports(clock, input, repository, evidence), calls);
            if (completed != null) {
                if (!inputConfig.policyHash().equals(completed.get("policyHash"))) {
                    return map("status", "policy_change_requires_command");
                }
                var policy = inputConfig.evidencePolicy();
                if (policy != null) engine.dispatchPending(facility, date, countValue(policy.get("dispatchTimeoutMs")), true);
                return map("status", "unchanged".equals(completed.get("outcome")) ? "unchanged" : "duplicate");
            }
            return engine.run(map("schedule", schedule, "slot", slot, "evidencePolicy", inputConfig.evidencePolicy()));
        }
    }

    private static Map<String,Object> configuration(String raw, boolean focusResearch) {
        try {
            var config = object(json(raw));
            if (!keys(config, "schedule", "aggregationPolicy", "evidencePolicy", "jobId", "validFrom", "validUntil",
                    "maxCaptureBindings", "maxSessionIds", "maxJdbcRows")
                    || !keys(config.get("schedule"), "period", "firstDataCutoff", "supplementDataCutoff")) {
                throw new IllegalArgumentException();
            }
            var policy = object(config.get("aggregationPolicy"));
            if (!"research".equals(policy.get("mode"))
                    || !member(policy.get("modelQuality"), "unverified", "research_validated")
                    || (policy.get("focus") != null && !focusResearch)) {
                throw new IllegalArgumentException();
            }
            return config;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("invalid_report_publication_development_config");
        }
    }

    private static int limit(Map<String,Object> config, String name) {
        var value = config.get(name);
        if (!count(value, 1) || countValue(value) > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("invalid_report_publication_development_limit");
        }
        return (int) countValue(value);
    }
}
