package com.runnershigh.service.teacherobservations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.observations.StudyIntervalPolicyRegistry;
import com.runnershigh.service.observations.ObservationIntakePolicy;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="rhv.study-intervals",name="enabled",havingValue="true")
class StudyIntervalReadConfiguration {
    @Bean SessionStudyIntervalReadService studyIntervalReadService(SessionBoundTransactions sessions,JdbcTemplate jdbc,
            MysqlStudyIntervalRepository intervals,StudyIntervalPolicyRegistry policies,ObservationIntakePolicy intake,StudyRetentionPolicy retention,
            @Value("${rhv.study-intervals.max-read-rows}")int rows,@Value("${rhv.study-intervals.max-read-bytes}")long bytes) {
        return new SessionStudyIntervalReadService(sessions,jdbc,intervals,policies,new SessionStudyIntervalReadService.ReadLimits(rows,bytes),intake,retention);
    }
}
