package com.runnershigh.service.evidence;

import java.time.Clock;
import static com.runnershigh.service.evidence.EvidenceMetadata.blob;
import static com.runnershigh.service.evidence.EvidenceMetadata.omit;
import static com.runnershigh.service.evidence.EvidenceRetentionService.requireOutsideTransaction;
import static com.runnershigh.service.observations.ObservationValues.id;

/** Bounded pass over private staging and durable receipts left before asset metadata could commit. */
final class EvidenceOrphanReconciliation implements AutoCloseable {
    record Result(int examined, int deleted, int tracked, int retry, int failed, int stagesDeleted, int stagesUnowned) {}

    private final FileEvidenceBlobStore store;
    private final FileEvidenceBlobStore.ReceiptInventory inventory;
    private final MysqlEvidenceRetentionRepository metadata;
    private final Clock clock;
    private final String facilityId;
    private final int batchSize;
    private boolean closed;

    EvidenceOrphanReconciliation(FileEvidenceBlobStore store, MysqlEvidenceRetentionRepository metadata,
            Clock clock, String facilityId, int batchSize) {
        if (!id(facilityId) || batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException("invalid_evidence_retention_settings");
        }
        this.store = store;
        inventory = store.receiptInventory();
        this.metadata = metadata;
        this.clock = clock;
        this.facilityId = facilityId;
        this.batchSize = batchSize;
    }

    synchronized Result runOnce() {
        requireOutsideTransaction();
        if (closed) throw new IllegalStateException("evidence_orphan_reconciliation_closed");
        var page = inventory.page(facilityId, clock.instant(), batchSize);
        int deleted = 0, tracked = 0, retry = page.retry(), failed = page.failed();
        for (var candidate : page.expired()) {
            try {
                // The evidence mutex orders this check after any upload metadata transaction in flight.
                // Once due, the original receipt can no longer back a newly available asset.
                if (metadata.deletionBelongsToAssetSweep(candidate)) {
                    tracked++;
                    continue;
                }
                requireOutsideTransaction();
                if (!store.deleteExpired(candidate)) {
                    retry++;
                    continue;
                }
                var tombstone = store.inspect(candidate.binding());
                if (tombstone != null && "deleted".equals(tombstone.state())
                        && omit(blob(candidate), "state").equals(omit(blob(tombstone), "state"))) deleted++;
                else failed++;
            } catch (EvidenceBlobStore.Failure failure) {
                if ("busy".equals(failure.code()) || "storage_unavailable".equals(failure.code())) retry++;
                else failed++;
            } catch (org.springframework.dao.TransientDataAccessException unavailable) {
                retry++;
            } catch (RuntimeException invalidOrUnavailable) {
                failed++;
            }
        }
        return new Result(page.examined(), deleted, tracked, retry, failed, page.stagesDeleted(), page.stagesUnowned());
    }

    @Override public synchronized void close() {
        closed = true;
        inventory.close();
    }
}
