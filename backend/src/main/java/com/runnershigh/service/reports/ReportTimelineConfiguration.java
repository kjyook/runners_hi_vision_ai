package com.runnershigh.service.reports;

import com.runnershigh.service.observations.CapturePlanEventRead;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("report-publication-development & !report-development")
@ConditionalOnProperty(prefix = "rhv.capture-plan-events", name = "enabled", havingValue = "true")
class ReportTimelineConfiguration {
    @Bean
    MysqlReportInput.AuxiliarySource reportTimelineSource(CapturePlanEventRead events) {
        return new MysqlReportInput.AuxiliarySource() {
            @Override
            public MysqlReportInput.AuxiliarySnapshot read(ReportJobTransactions.Context context,
                    Map<String,Object> period,String cutoff) {
                // The job reads the full persisted session ledger through the cutoff and fails if the budget is exceeded.
                return new MysqlReportInput.AuxiliarySnapshot(null,List.of(),(String)period.get("start"),List.of());
            }

            @Override
            public CapturePlanEventRead.Snapshot captureExecutions(ReportJobTransactions.Context context,
                    ReportInputConfiguration configuration,String studentId,String cutoff) {
                return events.read(context,configuration,studentId,cutoff);
            }
        };
    }
}
