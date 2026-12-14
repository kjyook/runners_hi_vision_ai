package com.runnershigh.service.reports;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.reports.bounded.MysqlBoundedReportQueries;
import com.runnershigh.service.reports.bounded.EndReportStorage;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ReportReadConfiguration {
    @Bean
    SessionBoundedReportReadService boundedReportReadService(SessionBoundTransactions sessions,JdbcTemplate jdbc, StudyRetentionPolicy retention,
            ObjectProvider<MysqlStudyIntervalRepository> observations,
            @Value("${rhv.bounded-report-read.max-page-size:100}")int page,
            @Value("${rhv.bounded-report-read.max-rows:100000}")int rows,
            @Value("${rhv.bounded-report-read.max-read-bytes:16777216}")long bytes,
            @Value("${rhv.bounded-report-read.max-scope-ids:100000}")int scopes,
            @Value("${rhv.bounded-report-read.max-scope-bytes:16777216}")int scopeBytes,
            @Value("${rhv.end-report.enabled:false}")boolean endReports,
            @Value("${rhv.study-intervals.enabled:false}")boolean intervals){
        var repository = observations.getIfAvailable();
        return new SessionBoundedReportReadService(sessions,new MysqlBoundedReportQueries(jdbc,
                new MysqlBoundedReportQueries.Limits(page,rows,bytes,scopes,scopeBytes), retention),
                endReports && intervals ? new EndReportStorage(jdbc) : null, retention,
                repository == null ? null : new DayReportTimeline(repository, jdbc));
    }
    @Bean
    SessionReportReadService reportReadService(SessionBoundTransactions sessions,
            MysqlReportPublicationRepository repository,
            ObjectProvider<SessionReportReadService.EvidenceAvailability> evidence) {
        return new SessionReportReadService(sessions, repository,
                evidence.getIfAvailable(() -> (context, facility, date, bundle, visibleReports) -> List.of()));
    }

    @Bean
    @LegacyStorageFixtureOnly
    SessionReportReadService.EvidenceAvailability legacyReportEvidenceAvailability(
            MysqlReportPublicationRepository repository) {
        return repository::readEvidenceAvailability;
    }
}
