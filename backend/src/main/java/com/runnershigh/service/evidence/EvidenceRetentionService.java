package com.runnershigh.service.evidence;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static com.runnershigh.service.observations.ObservationValues.id;

/** Server-side cleanup only. File access must take place between committed metadata phases. */
final class EvidenceRetentionService {
    record Candidate(String assetId, long expiresAtMs) {}

    interface Metadata {
        List<Candidate> due(String facilityId, Instant cutoff, Candidate after, int limit, boolean reconcile);
        EvidenceRepository.StoredAsset closeDue(String facilityId, Candidate candidate, Instant now, boolean reconcile);
        boolean recordDeletion(String facilityId, String assetId, EvidenceBlobStore.Descriptor receipt);
    }

    /** deleted counts newly committed DB transitions. Recovery may scrub bytes behind an existing tombstone. */
    record Result(int scanned, int deleted, int skipped, int retry, int failed) {}

    private final Metadata metadata;
    private final EvidenceBlobStore blobs;
    private final Clock clock;
    private final String facilityId;
    private final int batchSize;
    private Candidate cursor;
    private Candidate recoveryCursor;

    EvidenceRetentionService(Metadata metadata, EvidenceBlobStore blobs, Clock clock, String facilityId, int batchSize) {
        if (!id(facilityId) || batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException("invalid_evidence_retention_settings");
        }
        this.metadata = Objects.requireNonNull(metadata);
        this.blobs = Objects.requireNonNull(blobs);
        this.clock = Objects.requireNonNull(clock);
        this.facilityId = facilityId;
        this.batchSize = batchSize;
    }

    synchronized Result runOnce() {
        return sweep(false);
    }

    /** Includes existing DB tombstones. An empty page finishes this pass and resets the recovery cursor. */
    synchronized Result reconcileOnce() {
        return sweep(true);
    }

    private Result sweep(boolean reconcile) {
        requireOutsideTransaction();
        var cutoff = clock.instant();
        var after = reconcile ? recoveryCursor : cursor;
        var candidates = metadata.due(facilityId, cutoff, after, batchSize, reconcile);
        if (!reconcile && candidates.isEmpty() && after != null) {
            candidates = metadata.due(facilityId, cutoff, null, batchSize, reconcile);
        }
        var next = candidates.isEmpty() ? null : candidates.getLast();
        if (reconcile) recoveryCursor = next;
        else cursor = next;

        int deleted = 0, skipped = 0, retry = 0, failed = 0;
        for (var candidate : candidates) {
            try {
                var asset = metadata.closeDue(facilityId, candidate, clock.instant(), reconcile);
                if (asset == null) {
                    skipped++;
                    continue;
                }
                requireOutsideTransaction();
                if (!blobs.deleteExpired(asset.blob())) {
                    retry++;
                    continue;
                }
                var receipt = blobs.inspect(asset.blob().binding());
                if (receipt == null || !"deleted".equals(receipt.state())) {
                    failed++;
                    continue;
                }
                if (metadata.recordDeletion(facilityId, candidate.assetId(), receipt)) deleted++;
                else skipped++;
            } catch (EvidenceBlobStore.Failure failure) {
                if ("busy".equals(failure.code()) || "storage_unavailable".equals(failure.code())) retry++;
                else failed++;
            } catch (org.springframework.dao.TransientDataAccessException unavailable) {
                retry++;
            } catch (RuntimeException invalidOrUnavailable) {
                // Continue the page. Logs and counters never include storage keys, bindings or paths.
                failed++;
            }
        }
        return new Result(candidates.size(), deleted, skipped, retry, failed);
    }

    static void requireOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("evidence_retention_requires_outermost_call");
        }
    }
}
