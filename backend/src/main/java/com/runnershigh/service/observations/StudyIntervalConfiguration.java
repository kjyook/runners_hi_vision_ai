package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.messaging.ObservationMessageBroker;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import jakarta.servlet.DispatcherType;
import java.time.Duration;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;

/** Explicit adoption only. No operating-day, quality or retention number is inferred. */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="rhv.study-intervals",name="enabled",havingValue="true")
public class StudyIntervalConfiguration {
    @Bean StudyIntervalPolicyRegistry studyIntervalPolicyRegistry(@Value("${rhv.study-intervals.policy-registry-json}")String json){return new StudyIntervalPolicyRegistry(json);}
    @Bean MysqlStudyIntervalRepository studyIntervalRepository(JdbcTemplate jdbc,ObjectProvider<StudyInputModeGuard> modes,StudyIntervalPolicyRegistry registry,StudyRetentionPolicy retention,
            @Value("${rhv.study-intervals.max-intervals-per-day}")int intervals,@Value("${rhv.study-intervals.max-revisions-per-interval}")int revisions,
            @Value("${rhv.study-intervals.max-stored-bytes-per-day}")long stored,@Value("${rhv.study-intervals.max-read-rows}")int rows,
            @Value("${rhv.study-intervals.max-read-bytes}")long bytes,@Value("${rhv.study-intervals.max-recent-receipts-per-day}")int recent,
            @Value("${rhv.end-report.enabled:false}") boolean endReportsEnabled){
        var repository=new MysqlStudyIntervalRepository(jdbc,new MysqlStudyIntervalRepository.Limits(intervals,revisions,stored,rows,bytes,recent),modes.getIfAvailable(),retention,endReportsEnabled);
        registry.facilities().forEach(repository::initializeFacility);return repository;
    }
    @Bean StudyIntervalService studyIntervalService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyIntervalRepository repository,
            MysqlCaptureStreamRepository streams,MysqlCapturePlanPolicyRepository policies,MysqlCaptureClockRepository clocks,
            MysqlCapturePlanEventRepository events,ObservationIntakePolicy intake,StudyIntervalPolicyRegistry registry,StudyRetentionPolicy retention){
        return new StudyIntervalService(transactions,devices,repository,streams,policies,clocks,events,intake,registry,retention);
    }
    @Bean
    StudyIntervalDeliveryRepository studyIntervalDeliveries(JdbcTemplate jdbc) {
        return new StudyIntervalDeliveryRepository(jdbc);
    }

    @Bean
    @DependsOnDatabaseInitialization
    IntervalDeliveryExpiry intervalDeliveryExpiry(StudyIntervalDeliveryRepository deliveries, JdbcTemplate jdbc, Clock clock) {
        // Older Flyway targets remain available to migration verification fixtures.
        boolean supported = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM information_schema.columns
                    WHERE table_schema=DATABASE() AND table_name='rhv_study_interval'
                      AND column_name='delivery_recovery_expires_ms')
                """, Boolean.class));
        return new IntervalDeliveryExpiry(deliveries, clock, supported);
    }

    @Bean
    @ConditionalOnProperty(prefix="rhv.messaging",name="enabled",havingValue="true")
    StudyIntervalQueue studyIntervalQueue(ObservationMessageBroker broker, StudyIntervalDeliveryRepository deliveries,
            SessionBoundTransactions transactions, DeviceService devices, StudyIntervalService service,
            StudyRetentionPolicy retention, Clock clock) {
        return new StudyIntervalQueue(broker, deliveries, transactions, devices, service,
                retention, clock);
    }
    @Bean StudyIntervalHttpPolicy studyIntervalHttpPolicy(@Value("${rhv.study-intervals.max-json-bytes}")int bytes,
            @Value("${rhv.study-intervals.max-concurrent-requests}")int requests,@Value("${rhv.study-intervals.request-timeout}")Duration timeout){return new StudyIntervalHttpPolicy(bytes,requests,timeout);}
    @Bean StudyIntervalWorkBudget studyIntervalWorkBudget(StudyIntervalHttpPolicy policy,
            @Value("${rhv.messaging.enabled}") boolean messaging,
            @Value("${rhv.study-intervals.mq.max-in-flight}") int submissionLimit,
            @Value("${rhv.study-intervals.mq.admission-workers}") int admissionWorkers,
            @Value("${rhv.messaging.publish-concurrency}") int publishConcurrency) {
        if (!messaging) return new StudyIntervalWorkBudget(policy, 0, 0);
        if (submissionLimit < 1 || admissionWorkers < 1) {
            throw new IllegalArgumentException("invalid_study_interval_submission_budget");
        }
        int workers = Math.min(admissionWorkers, Math.min(submissionLimit, publishConcurrency));
        return new StudyIntervalWorkBudget(policy, submissionLimit, workers);
    }
    @Bean FilterRegistrationBean<StudyIntervalBodyFilter> studyIntervalBodyBoundary(StudyIntervalHttpPolicy policy,
            StudyIntervalWorkBudget work) {
        var registration=new FilterRegistrationBean<>(new StudyIntervalBodyFilter(policy,work.submissionLimit()));registration.setAsyncSupported(true);
        registration.setDispatcherTypes(DispatcherType.REQUEST,DispatcherType.ASYNC);registration.addUrlPatterns("/api/study-intervals","/api/study-intervals/sync","/api/study-intervals/prepare");
        registration.setOrder(Ordered.LOWEST_PRECEDENCE-100);return registration;
    }
}
