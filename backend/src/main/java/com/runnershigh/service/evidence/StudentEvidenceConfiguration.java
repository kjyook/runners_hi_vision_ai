package com.runnershigh.service.evidence;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.devices.DevicePolicy;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.observations.MysqlObservationRepository;
import com.runnershigh.service.observations.StudentCaptureSettingsRegistry;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import static com.runnershigh.service.observations.ObservationValues.*;

@Configuration(proxyBeanMethods=false)
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.evidence", name="enabled", havingValue="true")
public class StudentEvidenceConfiguration {
    @Bean SessionEvidenceService sessionEvidenceService(SessionBoundTransactions transactions, DeviceService devices,
            MysqlObservationRepository observations, MysqlEvidenceRepository evidence, Clock clock,
            EvidenceSelectionAuthority selections) {
        return new SessionEvidenceService(transactions,devices,observations,evidence,clock,selections);
    }

    @Bean EvidenceUploadHttpPolicy evidenceUploadHttpPolicy(
            @Value("${rhv.evidence.max-image-bytes}") int maxImageBytes,
            @Value("${rhv.evidence.max-concurrent-uploads}") int maxConcurrentUploads,
            @Value("${rhv.evidence.request-timeout}") Duration timeout) {
        return new EvidenceUploadHttpPolicy(maxImageBytes,maxConcurrentUploads,timeout);
    }

    @Bean EvidenceBlobStore studentEvidenceBlobStore(Clock clock,EvidenceUploadHttpPolicy limits,
            @Value("${rhv.evidence.private-root}") String privateRoot) {
        return FileEvidenceBlobStore.fromConfiguredRoot(privateRoot,clock,limits.maxImageBytes());
    }

    @Bean Function<String,EvidencePolicy> evidenceFacilityPolicies(
            StudentCaptureSettingsRegistry settings,EvidenceUploadHttpPolicy limits,
            @Value("${rhv.evidence.server-retention-policy-version}") String retentionVersion,
            @Value("${rhv.evidence.request-ttl}") Duration requestTtl) {
        long ttl=requestTtl.toMillis();
        if(!version(retentionVersion)||ttl<1||ttl>MAX||!requestTtl.equals(Duration.ofMillis(ttl)))
            throw new IllegalArgumentException("invalid_evidence_policy");
        return facilityId->{
            var facility=settings.select(facilityId);
            if(facility==null)return null;
            var storage=object(facility.get("storage"));
            if(countValue(storage.get("retentionDays"))!=7)return null;
            var capture=object(facility.get("capture"));
            return new EvidencePolicy((String)storage.get("version"),retentionVersion,EvidenceBlobStore.SEVEN_DAYS_MS,
                    ttl,limits.maxImageBytes(),List.of((String)capture.get("mimeType")));
        };
    }

    @Bean SessionEvidenceUploadAdmission studentEvidenceAdmission(SessionEvidenceService service,DevicePolicy devices,
            @Qualifier("evidenceFacilityPolicies") Function<String,EvidencePolicy> policies) {
        return new SessionEvidenceUploadAdmission(service,devices,policies);
    }

    @Bean EvidenceUploadBodyFilter studentEvidenceUploadFilter(EvidenceUploadHttpPolicy limits,
            SessionEvidenceUploadAdmission admission,Clock clock) {
        return new EvidenceUploadBodyFilter(limits,admission,clock);
    }

    @Bean FilterRegistrationBean<EvidenceUploadBodyFilter> studentEvidenceUploadBoundary(EvidenceUploadBodyFilter filter) {
        return register(filter,EvidenceUploadBodyFilter.ROUTE);
    }

    @Bean FilterRegistrationBean<EvidenceMetadataBodyFilter> studentEvidenceMetadataBoundary(EvidenceUploadHttpPolicy upload,
            @Value("${rhv.evidence.max-metadata-bytes}") int maxMetadataBytes,
            @Value("${rhv.evidence.max-concurrent-metadata-requests}") int maxConcurrentMetadata) {
        var limits=new EvidenceUploadHttpPolicy(maxMetadataBytes,maxConcurrentMetadata,upload.timeout());
        if(maxMetadataBytes>65536)throw new IllegalArgumentException("invalid_evidence_metadata_budget");
        return register(new EvidenceMetadataBodyFilter(limits),EvidenceMetadataBodyFilter.LOCAL,
                EvidenceMetadataBodyFilter.REQUESTS,EvidenceMetadataBodyFilter.RECEIPT);
    }

    private static <T extends Filter> FilterRegistrationBean<T> register(T filter,String... paths) {
        var registration=new FilterRegistrationBean<>(filter);
        registration.setAsyncSupported(true);
        registration.setDispatcherTypes(DispatcherType.REQUEST,DispatcherType.ASYNC);
        registration.addUrlPatterns(paths);
        // The current account filter and Spring Security CSRF run before reading a body.
        registration.setOrder(Ordered.LOWEST_PRECEDENCE-100);
        return registration;
    }
}
