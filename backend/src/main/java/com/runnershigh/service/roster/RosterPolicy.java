package com.runnershigh.service.roster;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record RosterPolicy(Duration snapshotTtl, int maxSnapshots, int maxRows, int maxJsonBytes) {
    public RosterPolicy(@Value("${rhv.roster.snapshot-ttl}") Duration snapshotTtl,
            @Value("${rhv.roster.max-snapshots}") int maxSnapshots,
            @Value("${rhv.roster.max-rows}") int maxRows,
            @Value("${rhv.roster.max-json-bytes}") int maxJsonBytes) {
        if (snapshotTtl == null || snapshotTtl.isZero() || snapshotTtl.isNegative() || snapshotTtl.compareTo(Duration.ofDays(1)) > 0
                || maxSnapshots < 1 || maxSnapshots > 1000000 || maxRows < 1 || maxRows > 1000
                || maxJsonBytes < 1024 || maxJsonBytes > 16384) throw new IllegalArgumentException("invalid_roster_policy");
        this.snapshotTtl = snapshotTtl; this.maxSnapshots = maxSnapshots; this.maxRows = maxRows; this.maxJsonBytes = maxJsonBytes;
    }
}
