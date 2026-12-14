-- Bounded disposable pagination cache. Authoritative identities remain in V1 tables.
CREATE TABLE rhv_roster_snapshot (
    snapshot_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    roster_version VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    scope_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    effective_at TIMESTAMP(3) NOT NULL,
    generated_at TIMESTAMP(3) NOT NULL,
    expires_at TIMESTAMP(3) NOT NULL,
    page_limit INT NOT NULL,
    total_count INT NOT NULL,
    FOREIGN KEY (owner_account_id) REFERENCES rhv_account(account_id),
    FOREIGN KEY (facility_id) REFERENCES rhv_facility(facility_id),
    CONSTRAINT chk_roster_snapshot_period CHECK (effective_at <= generated_at AND generated_at < expires_at),
    CONSTRAINT chk_roster_snapshot_counts CHECK (page_limit BETWEEN 1 AND 100 AND total_count BETWEEN 0 AND 1000),
    INDEX ix_roster_snapshot_expiry (expires_at),
    INDEX ix_roster_snapshot_owner (owner_account_id, facility_id)
);
CREATE TABLE rhv_roster_snapshot_row (
    snapshot_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    row_offset INT NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    row_payload JSON NOT NULL,
    PRIMARY KEY (snapshot_id, row_offset),
    UNIQUE KEY uq_roster_snapshot_student (snapshot_id, student_id),
    FOREIGN KEY (snapshot_id) REFERENCES rhv_roster_snapshot(snapshot_id) ON DELETE CASCADE,
    CONSTRAINT chk_roster_row_offset CHECK (row_offset BETWEEN 0 AND 999)
);
