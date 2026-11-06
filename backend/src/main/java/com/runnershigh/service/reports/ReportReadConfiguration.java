package com.runnershigh.service.reports;

import com.runnershigh.service.access.SessionBoundTransactions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ReportReadConfiguration {
    @Bean
    SessionReportReadService reportReadService(SessionBoundTransactions sessions,
            MysqlReportPublicationRepository repository) {
        return new SessionReportReadService(sessions, repository);
    }
}
