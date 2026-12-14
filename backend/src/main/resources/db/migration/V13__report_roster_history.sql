-- Immutable roster-only source history. Initial anchor is captured by an authorized transaction,
-- never synthesized by migration or backdated. No passwords/login IDs/photo paths or retention TTL.
CREATE TABLE rhv_report_roster_history (
    directory_revision BIGINT NOT NULL PRIMARY KEY,
    captured_at_ms BIGINT NOT NULL,
    previous_revision BIGINT NULL,
    previous_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    chain_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    record_json JSON NOT NULL,
    CONSTRAINT chk_report_roster_revision CHECK (directory_revision BETWEEN 1 AND 9007199254740991),
    CONSTRAINT chk_report_roster_parent CHECK ((previous_revision IS NULL AND previous_hash IS NULL) OR
      (previous_revision IS NOT NULL AND previous_hash IS NOT NULL AND previous_revision >= 1 AND previous_revision + 1 = directory_revision)),
    INDEX ix_report_roster_cutoff (captured_at_ms, directory_revision)
);
