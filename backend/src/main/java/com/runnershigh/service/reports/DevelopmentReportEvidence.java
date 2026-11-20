package com.runnershigh.service.reports;

import com.runnershigh.service.evidence.LegacyPhotoTransferFixtureOnly;
import com.runnershigh.service.evidence.EvidenceBlobStore;
import com.runnershigh.service.evidence.EvidencePolicy;
import com.runnershigh.service.evidence.JobEvidenceService;
import com.runnershigh.service.evidence.MysqlEvidenceRepository;
import com.runnershigh.service.observations.MysqlObservationRepository;
import java.time.Clock;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("report-publication-development & !report-development")
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix = "rhv.evidence", name = "enabled", havingValue = "true")
final class DevelopmentReportEvidence {
    private final MysqlEvidenceRepository evidence;
    private final EvidenceBlobStore blobs;
    private final Function<String,EvidencePolicy> policies;
    private final Clock clock;

    DevelopmentReportEvidence(MysqlEvidenceRepository evidence, EvidenceBlobStore blobs, Clock clock,
            @Qualifier("evidenceFacilityPolicies") Function<String,EvidencePolicy> policies) {
        this.evidence = evidence;
        this.blobs = blobs;
        this.clock = clock;
        this.policies = policies;
    }

    ReportPublicationEngine.Evidence forReport(String facility, String date, ReportJobTransactions jobs,
            MysqlObservationRepository observations, MysqlReportPublicationRepository reports) {
        var policy = policies.apply(facility);
        if (policy == null) throw new IllegalArgumentException("invalid_development_evidence_policy");
        return new JobEvidenceService(jobs, observations, evidence, reports, clock)
                .forReport(facility, date, policy, blobs, () -> UUID.randomUUID().toString());
    }
}
