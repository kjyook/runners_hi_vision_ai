package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.devices.DeviceService;
import jakarta.servlet.DispatcherType;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;

/** All new beans and the route require explicit deployment adoption; no budget defaults. */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="rhv.capture-plan-policies",name="enabled",havingValue="true")
public class CapturePlanPolicyConfiguration {
    @Bean CapturePlanPolicyHttpPolicy capturePlanPolicyHttpPolicy(
            @Value("${rhv.capture-plan-policies.max-json-bytes}") int maxJsonBytes,
            @Value("${rhv.capture-plan-policies.max-concurrent-requests}") int maxConcurrentRequests,
            @Value("${rhv.capture-plan-policies.request-timeout}") Duration requestTimeout) {
        return new CapturePlanPolicyHttpPolicy(maxJsonBytes,maxConcurrentRequests,requestTimeout);
    }
    @Bean MysqlCapturePlanPolicyRepository capturePlanPolicyRepository(JdbcTemplate jdbc,
            @Value("${rhv.capture-plan-policies.max-policies}") int maxPolicies,
            @Value("${rhv.capture-plan-policies.max-requests}") int maxRequests) {
        return new MysqlCapturePlanPolicyRepository(jdbc,new MysqlCapturePlanPolicyRepository.Limits(maxPolicies,maxRequests));
    }
    @Bean CapturePlanPolicyService capturePlanPolicyService(SessionBoundTransactions transactions,DeviceService devices,
            MysqlCaptureStreamRepository streams,MysqlCapturePlanPolicyRepository repository,StudentCaptureSettingsRegistry settings) {
        return new CapturePlanPolicyService(transactions,devices,streams,repository,()->settings,()->UUID.randomUUID().toString());
    }
    @Bean CapturePlanPolicyWorkBudget capturePlanPolicyWorkBudget(CapturePlanPolicyHttpPolicy policy) {return new CapturePlanPolicyWorkBudget(policy);}
    @Bean FilterRegistrationBean<CapturePlanPolicyBodyFilter> capturePlanPolicyBodyBoundary(CapturePlanPolicyHttpPolicy policy) {
        var registration=new FilterRegistrationBean<>(new CapturePlanPolicyBodyFilter(policy));registration.setAsyncSupported(true);
        registration.setDispatcherTypes(DispatcherType.REQUEST,DispatcherType.ASYNC);
        registration.addUrlPatterns(CapturePlanPolicyBodyFilter.ROUTE);
        // Existing Spring Security authentication/CSRF executes before body admission.
        registration.setOrder(Ordered.LOWEST_PRECEDENCE-100);return registration;
    }
}
