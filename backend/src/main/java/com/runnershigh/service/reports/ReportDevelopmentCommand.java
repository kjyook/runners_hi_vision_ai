package com.runnershigh.service.reports;

import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

import static com.runnershigh.service.observations.ObservationValues.*;

@Component
@LegacyStorageFixtureOnly
@Profile("report-development")
final class ReportDevelopmentCommand implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactions;
    private final MysqlObservationRepository observations;
    private final Clock clock;
    private final Environment environment;
    private final StudyRetentionPolicy retention;

    ReportDevelopmentCommand(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            MysqlObservationRepository observations, Clock clock, Environment environment) {
        this(jdbc,transactions,observations,clock,environment,StudyRetentionPolicy.disabled());
    }

    @Autowired
    ReportDevelopmentCommand(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            MysqlObservationRepository observations, Clock clock, Environment environment, StudyRetentionPolicy retention) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.observations = observations;
        this.clock = clock;
        this.environment = environment;
        this.retention = retention;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        var slots = arguments.getOptionValues("report-slot");
        if (slots == null || slots.size() != 1) throw new IllegalArgumentException("report_slot_required");
        var result = execute(slots.getFirst(), environment.getProperty("RHV_REPORT_DEVELOPMENT_JSON"));
        String status = (String) result.get("status");
        if (!Set.of("published", "duplicate", "unchanged", "not_due").contains(status)) {
            throw new IllegalStateException("development_report_" + status);
        }
        LoggerFactory.getLogger(ReportDevelopmentCommand.class).info("Development report result: {}", status);
    }

    static final ReportPublicationEngine.Evidence NO_EVIDENCE = new ReportPublicationEngine.Evidence() {
        public Object resolveMetadata(List<Map<String,Object>> candidates, ReportEvidenceCalls.Cancellation token) {
            throw new IllegalStateException("development_evidence_unconfigured");
        }
        public Object dispatch(List<Map<String,Object>> intents, ReportEvidenceCalls.Cancellation token) {
            throw new IllegalStateException("development_evidence_unconfigured");
        }
    };

    Map<String,Object> execute(String slot, String jsonConfig) {
        if (!member(slot, "first_22", "supplement_02")) throw new IllegalArgumentException("invalid_report_slot");
        var config = configuration(jsonConfig);
        var inputConfig = new ReportInputConfiguration(config.get("schedule"), config.get("aggregationPolicy"), null);
        var period = inputConfig.period();
        if (retention.detailExpired((String)period.get("serviceDate"),clock.instant())) return map("status","not_due");
        var registry = new ReportJobRegistry("report-development-v1", List.of(map(
                "jobId", config.get("jobId"), "facilityId", period.get("facilityId"),
                "serviceDate", period.get("serviceDate"), "policyHash", inputConfig.policyHash(),
                "validFrom", config.get("validFrom"), "validUntil", config.get("validUntil"))));
        var limits = new MysqlObservationRepository.BatchLimits(
                limit(config, "maxCaptureBindings"), limit(config, "maxSessionIds"), limit(config, "maxJdbcRows"));
        var jobs = new ReportJobTransactions(jdbc, transactions, clock, () -> registry);
        var repository = new MysqlReportPublicationRepository(jdbc, jobs, retention);
        var input = new MysqlReportInput(jobs, new MysqlRosterHistoryRepository(jdbc), observations, inputConfig, limits,
                // Missing auxiliary producers stay unknown. Only persisted roster and intake rows are read.
                (context, day, cutoff) -> new MysqlReportInput.AuxiliarySnapshot(null, List.of(), null, List.of()));
        try (var calls = new ReportEvidenceCalls(1)) {
            var engine = new ReportPublicationEngine(new ReportPublicationEngine.Ports(clock, input, repository, NO_EVIDENCE), calls);
            return engine.run(map("schedule", inputConfig.schedule(), "slot", slot, "evidencePolicy", null));
        }
    }

    private static Map<String,Object> configuration(String raw) {
        try {
            var config = object(json(raw));
            if (!keys(config, "schedule", "aggregationPolicy", "jobId", "validFrom", "validUntil",
                    "maxCaptureBindings", "maxSessionIds", "maxJdbcRows")
                    || !keys(config.get("schedule"), "period", "firstDataCutoff", "supplementDataCutoff")) {
                throw new IllegalArgumentException();
            }
            var policy = object(config.get("aggregationPolicy"));
            if (!"research".equals(policy.get("mode")) || !"unverified".equals(policy.get("modelQuality"))
                    || policy.get("focus") != null || policy.get("attention") != null) {
                throw new IllegalArgumentException();
            }
            return config;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("invalid_report_development_config");
        }
    }

    private static int limit(Map<String,Object> config, String name) {
        var value = config.get(name);
        if (!count(value, 1) || countValue(value) > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("invalid_report_development_limit");
        }
        return (int) countValue(value);
    }
}
