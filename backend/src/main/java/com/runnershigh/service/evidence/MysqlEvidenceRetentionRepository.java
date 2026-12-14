package com.runnershigh.service.evidence;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static com.runnershigh.service.evidence.EvidenceMetadata.*;
import static com.runnershigh.service.observations.ObservationValues.*;

final class MysqlEvidenceRetentionRepository implements EvidenceRetentionService.Metadata {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    MysqlEvidenceRetentionRepository(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = Objects.requireNonNull(jdbc);
        transactions = new TransactionTemplate(Objects.requireNonNull(manager));
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override public List<EvidenceRetentionService.Candidate> due(String facilityId, Instant cutoff,
            EvidenceRetentionService.Candidate after, int limit, boolean reconcile) {
        require(id(facilityId) && limit > 0 && limit <= 1000);
        return transaction(boundary -> {
            String states = reconcile ? "('available','expired','deleted')" : "('available','expired')";
            String query = "SELECT asset_id,expires_at_ms FROM rhv_evidence_asset"
                    + " WHERE facility_id=? AND expires_at_ms<=? AND state IN " + states;
            String order = " ORDER BY expires_at_ms,asset_id LIMIT ?";
            var rows = after == null
                    ? jdbc.queryForList(query + order, facilityId, cutoff.toEpochMilli(), limit)
                    : jdbc.queryForList(query + " AND (expires_at_ms>? OR (expires_at_ms=? AND asset_id>?))" + order,
                            facilityId, cutoff.toEpochMilli(), after.expiresAtMs(), after.expiresAtMs(), after.assetId(), limit);
            return rows.stream().map(row -> new EvidenceRetentionService.Candidate(
                    (String) row.get("asset_id"), timestamp(row, "expires_at_ms"))).toList();
        });
    }

    @Override public EvidenceRepository.StoredAsset closeDue(String facilityId, EvidenceRetentionService.Candidate candidate,
            Instant now, boolean reconcile) {
        return transaction(boundary -> {
            lockMetadata(boundary);
            var old = find(boundary, facilityId, candidate.assetId());
            if (old == null || epoch(old.asset().get("serverExpiresAt")) != candidate.expiresAtMs()
                    || now.toEpochMilli() < candidate.expiresAtMs()) return null;
            if ("deleted".equals(old.asset().get("storageStatus"))) return reconcile ? old : null;
            if ("expired".equals(old.asset().get("storageStatus"))) return old;
            return transition(boundary, old, "expired", old.blob());
        });
    }

    @Override public boolean recordDeletion(String facilityId, String assetId, EvidenceBlobStore.Descriptor receipt) {
        require("deleted".equals(receipt.state()));
        return transaction(boundary -> {
            lockMetadata(boundary);
            var old = find(boundary, facilityId, assetId);
            require(old != null && omit(blob(old.blob()), "state").equals(omit(blob(receipt), "state")));
            if ("deleted".equals(old.asset().get("storageStatus"))) return false;
            require("expired".equals(old.asset().get("storageStatus")));
            transition(boundary, old, "deleted", receipt);
            return true;
        });
    }

    /** The asset sweep owns available and expired rows. Absent and deleted rows can be cleaned from disk. */
    boolean deletionBelongsToAssetSweep(EvidenceBlobStore.Descriptor receipt) {
        return transaction(boundary -> {
            lockMetadata(boundary);
            String bindingKey = key(receipt.binding());
            require(bindingKey.equals(receipt.storageKey()));
            var rows = jdbc.queryForList("SELECT * FROM rhv_evidence_asset WHERE binding_key=? OR storage_key=? FOR UPDATE",
                    bindingKey, receipt.storageKey());
            boundary.check();
            require(rows.size() <= 1);
            if (rows.isEmpty()) return false;
            var tracked = asset(rows.getFirst());
            require(omit(blob(tracked.blob()), "state").equals(omit(blob(receipt), "state")));
            return !"deleted".equals(tracked.asset().get("storageStatus"));
        });
    }

    private <T> T transaction(Function<EvidenceJdbcBoundary,T> operation) {
        EvidenceRetentionService.requireOutsideTransaction();
        return transactions.execute(status -> {
            try (var boundary = new EvidenceJdbcBoundary(jdbc)) {
                T result = operation.apply(boundary);
                boundary.check();
                return result;
            }
        });
    }

    private void lockMetadata(EvidenceJdbcBoundary boundary) {
        var intake = jdbc.queryForList("SELECT singleton,revision FROM rhv_intake_revision WHERE singleton=1 FOR UPDATE");
        require(intake.size() == 1 && integer(intake.getFirst(), "singleton") == 1);
        integer(intake.getFirst(), "revision");
        var evidence = jdbc.queryForList("SELECT singleton FROM rhv_evidence_mutex WHERE singleton=1 FOR UPDATE");
        require(evidence.size() == 1 && integer(evidence.getFirst(), "singleton") == 1);
        boundary.check();
    }

    private EvidenceRepository.StoredAsset find(EvidenceJdbcBoundary boundary, String facilityId, String assetId) {
        require(id(facilityId) && id(assetId));
        var rows = jdbc.queryForList("SELECT * FROM rhv_evidence_asset WHERE facility_id=? AND asset_id=? FOR UPDATE",
                facilityId, assetId);
        boundary.check();
        require(rows.size() <= 1);
        return rows.isEmpty() ? null : asset(rows.getFirst());
    }

    private EvidenceRepository.StoredAsset transition(EvidenceJdbcBoundary boundary, EvidenceRepository.StoredAsset old,
            String state, EvidenceBlobStore.Descriptor receipt) {
        var values = new LinkedHashMap<>(old.asset());
        values.put("storageStatus", state);
        var next = new EvidenceRepository.StoredAsset(values, receipt);
        assetHistory(old, next);
        int changed = jdbc.update("UPDATE rhv_evidence_asset SET state=?,record_json=?,blob_json=?"
                + " WHERE facility_id=? AND asset_id=? AND state=? AND expires_at_ms=?",
                state, encode(next.asset()), encode(blob(receipt)), old.asset().get("facilityId"), old.asset().get("assetId"),
                old.asset().get("storageStatus"), epoch(old.asset().get("serverExpiresAt")));
        boundary.check();
        require(changed == 1);
        return next;
    }
}
