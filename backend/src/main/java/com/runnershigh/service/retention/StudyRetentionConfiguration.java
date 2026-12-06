package com.runnershigh.service.retention;

import com.runnershigh.service.studentnav.DayStatsService;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
class StudyRetentionConfiguration {
    @Bean
    StudyRetentionPolicy studyRetentionPolicy(@Value("${rhv.study-retention.enabled:false}") boolean enabled) {
        return new StudyRetentionPolicy(enabled);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "rhv.study-retention", name = "enabled", havingValue = "true")
    @EnableScheduling
    static class EnabledCleanup {
        @Bean
        StudyRetentionCleanup studyRetentionCleanup(JdbcTemplate jdbc, DayStatsService studentDays,
                @Value("${rhv.study-retention.batch-size:500}") int batchSize) {
            return new StudyRetentionCleanup(jdbc, batchSize, studentDays);
        }

        @Bean
        StudyRetentionJob studyRetentionJob(StudyRetentionCleanup cleanup, StudyRetentionPolicy policy, Clock clock,
                JdbcTemplate jdbc, PlatformTransactionManager manager,
                @Value("${rhv.study-retention.poll-delay:PT15S}") Duration pollDelay) {
            if (pollDelay.compareTo(Duration.ofSeconds(1)) < 0 || pollDelay.compareTo(Duration.ofDays(1)) > 0) {
                throw new IllegalArgumentException("invalid_study_retention_poll_delay");
            }
            return new StudyRetentionJob(new StudyRetentionQueue(jdbc, manager), cleanup, policy, clock);
        }
    }
}
