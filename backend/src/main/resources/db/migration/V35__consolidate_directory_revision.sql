-- Revision zero is the single directory lock and is excluded from immutable history reads.
ALTER TABLE rhv_report_roster_history
    DROP CHECK chk_report_roster_revision,
    MODIFY COLUMN captured_at_ms BIGINT NULL,
    MODIFY COLUMN content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    MODIFY COLUMN chain_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    MODIFY COLUMN record_json JSON NULL,
    ADD COLUMN current_revision BIGINT NULL INVISIBLE,
    ADD CONSTRAINT chk_report_roster_revision CHECK (
        (directory_revision = 0 AND current_revision IS NOT NULL AND current_revision > 0
            AND captured_at_ms IS NULL AND previous_revision IS NULL AND previous_hash IS NULL
            AND content_hash IS NULL AND chain_hash IS NULL AND record_json IS NULL)
        OR (directory_revision BETWEEN 1 AND 9007199254740991 AND current_revision IS NULL
            AND captured_at_ms IS NOT NULL AND content_hash IS NOT NULL AND chain_hash IS NOT NULL
            AND record_json IS NOT NULL)
    );

INSERT INTO rhv_report_roster_history (directory_revision, current_revision)
VALUES (0, (SELECT revision FROM rhv_directory_version WHERE singleton = 1));

DROP TABLE rhv_directory_version;
