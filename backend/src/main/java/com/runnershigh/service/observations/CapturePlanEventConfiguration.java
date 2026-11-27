package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.devices.DeviceService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "rhv.capture-plan-events", name = "enabled", havingValue = "true")
class CapturePlanEventConfiguration {
    @Bean MysqlCapturePlanEventRepository capturePlanEventRepository(JdbcTemplate jdbc,
            @Value("${rhv.capture-plan-events.max-records}") int maxRecords,
            @Value("${rhv.capture-plan-events.max-report-rows}") int maxReadRows,
            @Value("${rhv.end-report.enabled:false}") boolean endReportTracking) {
        return new MysqlCapturePlanEventRepository(jdbc, maxRecords, maxReadRows, endReportTracking);
    }

    @Bean CapturePlanEventService capturePlanEventService(SessionBoundTransactions transactions, DeviceService devices,
            MysqlCaptureStreamRepository streams, MysqlCapturePlanPolicyRepository policies, MysqlCaptureClockRepository clocks,
            MysqlCapturePlanEventRepository events, ObservationIntakePolicy limits) {
        return new CapturePlanEventService(transactions, devices, streams, policies, clocks, events, limits);
    }
}
