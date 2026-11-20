package com.runnershigh.service.evidence;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.devices.DevicePolicy;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.observations.*;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;

/** Opt-in alongside genuine interval intake and the existing private file store/retention configuration. */
@Configuration(proxyBeanMethods=false)
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.interval-evidence",name="enabled",havingValue="true")
public class IntervalEvidenceConfiguration {
    @Bean MysqlIntervalEvidenceRepository intervalEvidenceRepository(JdbcTemplate jdbc){return new MysqlIntervalEvidenceRepository(jdbc);}
    @Bean StudyIntervalEvidenceService studyIntervalEvidenceService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyIntervalRepository intervals,MysqlIntervalEvidenceRepository metadata,StudyIntervalPolicyRegistry registry,EvidenceBlobStore blobs,JdbcTemplate jdbc,EvidenceUploadHttpPolicy limits,@Value("${rhv.evidence.server-retention-policy-version}")String version){return new StudyIntervalEvidenceService(transactions,devices,intervals,metadata,registry,blobs,new IntervalEvidenceSourceReader(jdbc),limits.maxImageBytes(),version);}
    @Bean IntervalEvidenceAdmission intervalEvidenceAdmission(StudyIntervalEvidenceService service,DevicePolicy devices){return new IntervalEvidenceAdmission(service,devices);}
    @Bean IntervalEvidenceUploadBodyFilter intervalEvidenceUploadFilter(EvidenceUploadHttpPolicy limits,IntervalEvidenceAdmission admission,Clock clock){return new IntervalEvidenceUploadBodyFilter(limits,admission,clock);}
    @Bean FilterRegistrationBean<IntervalEvidenceUploadBodyFilter> intervalEvidenceUploadBoundary(IntervalEvidenceUploadBodyFilter filter){return register(filter,IntervalEvidenceUploadBodyFilter.ROUTE);}
    @Bean FilterRegistrationBean<IntervalEvidenceBodyFilter> intervalEvidenceMetadataBoundary(){return register(new IntervalEvidenceBodyFilter(new StudyIntervalHttpPolicy(8192,8,Duration.ofSeconds(15))),"/api/interval-evidence/select","/api/interval-evidence/receipt","/api/interval-evidence/release");}
    private static <T extends Filter> FilterRegistrationBean<T> register(T filter,String...paths){var registration=new FilterRegistrationBean<>(filter);registration.setAsyncSupported(true);registration.setDispatcherTypes(DispatcherType.REQUEST,DispatcherType.ASYNC);registration.addUrlPatterns(paths);registration.setOrder(Ordered.LOWEST_PRECEDENCE-100);return registration;}
}
