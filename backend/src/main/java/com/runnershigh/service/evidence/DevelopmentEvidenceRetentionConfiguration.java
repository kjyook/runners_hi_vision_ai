package com.runnershigh.service.evidence;

import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicitly enabled only in the local development profile. */
@Configuration(proxyBeanMethods = false)
@LegacyStorageFixtureOnly
@Profile("local")
@ConditionalOnProperty(prefix = "rhv.evidence-retention", name = "enabled", havingValue = "true")
@EnableScheduling
class DevelopmentEvidenceRetentionConfiguration {
    @Bean MysqlEvidenceRetentionRepository evidenceRetentionMetadata(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        return new MysqlEvidenceRetentionRepository(jdbc, manager);
    }

    // This holder keeps the local cleanup store separate from interactive EvidenceBlobStore injection.
    record RetentionStorage(FileEvidenceBlobStore store) {}

    @Bean RetentionStorage retentionStorage(Clock clock,
            @Value("${rhv.evidence.private-root}") String privateRoot,
            @Value("${rhv.evidence.max-image-bytes}") int maxImageBytes) {
        return new RetentionStorage(FileEvidenceBlobStore.fromConfiguredRoot(privateRoot, clock, maxImageBytes));
    }

    @Bean EvidenceRetentionService evidenceRetentionService(MysqlEvidenceRetentionRepository metadata, RetentionStorage storage,
            Clock clock, @Value("${rhv.evidence-retention.facility-id}") String facilityId,
            @Value("${rhv.evidence-retention.batch-size}") int batchSize) {
        return new EvidenceRetentionService(metadata, storage.store(), clock, facilityId, batchSize);
    }

    @Bean EvidenceOrphanReconciliation evidenceOrphanReconciliation(MysqlEvidenceRetentionRepository metadata,
            RetentionStorage storage, Clock clock, @Value("${rhv.evidence-retention.facility-id}") String facilityId,
            @Value("${rhv.evidence-retention.batch-size}") int batchSize) {
        return new EvidenceOrphanReconciliation(storage.store(), metadata, clock, facilityId, batchSize);
    }

    @Bean RetentionBatch retentionBatch(EvidenceRetentionService service, EvidenceOrphanReconciliation orphans,
            @Value("${rhv.evidence-retention.interval-ms}") long intervalMs) {
        if (intervalMs <= 0) throw new IllegalArgumentException("invalid_evidence_retention_interval");
        return new RetentionBatch(service, orphans);
    }

    static final class RetentionBatch {
        private static final Logger LOG = LoggerFactory.getLogger(RetentionBatch.class);
        private final EvidenceRetentionService service;
        private final EvidenceOrphanReconciliation orphans;

        RetentionBatch(EvidenceRetentionService service,EvidenceOrphanReconciliation orphans) {
            this.service = service;
            this.orphans = orphans;
        }

        @Scheduled(fixedDelayString = "${rhv.evidence-retention.interval-ms}",
                initialDelayString = "${rhv.evidence-retention.interval-ms}")
        public void run() {
            try {
                var result = service.runOnce();
                if (result.scanned() > 0) LOG.info(
                        "evidence_retention_batch scanned={} deleted={} skipped={} retry={} failed={}",
                        result.scanned(), result.deleted(), result.skipped(), result.retry(), result.failed());
            } catch (RuntimeException unavailable) {
                LOG.warn("evidence_retention_batch_unavailable");
            }
            try {
                var result = orphans.runOnce();
                if (result.deleted() + result.retry() + result.failed() + result.stagesDeleted() + result.stagesUnowned() > 0) LOG.info(
                        "evidence_orphan_batch examined={} deleted={} tracked={} retry={} failed={} stages_deleted={} stages_unowned={}",
                        result.examined(), result.deleted(), result.tracked(), result.retry(), result.failed(),
                        result.stagesDeleted(), result.stagesUnowned());
            } catch (RuntimeException unavailable) {
                LOG.warn("evidence_orphan_batch_unavailable");
            }
        }
    }
}
