package com.runnershigh.service.reports;

import java.time.Clock;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods=false)
class ReportSelectionAuthorityConfiguration {
    /** Interactive report reads and evidence selection share the same durable ledger. */
    @Bean
    MysqlReportPublicationRepository reportPublicationRepository(JdbcTemplate jdbc,
            PlatformTransactionManager transactions, Clock clock, StudyRetentionPolicy retention) {
        var deniedJobs=new ReportJobRegistry("report-read-only",List.of());
        var jobs=new ReportJobTransactions(jdbc,transactions,clock,()->deniedJobs);
        return new MysqlReportPublicationRepository(jdbc,jobs,retention);
    }
}
