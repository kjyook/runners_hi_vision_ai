-- Only the current receipt for a student/day has a projection body.
RENAME TABLE rhv_study_recent_receipt TO rhv_study_recent;
ALTER TABLE rhv_study_recent
    ADD COLUMN as_of_ms BIGINT NULL,
    ADD COLUMN window_start_ms BIGINT NULL,
    ADD COLUMN window_end_ms BIGINT NULL,
    ADD COLUMN canonical_bytes INT NULL,
    ADD COLUMN packed_payload MEDIUMBLOB NULL,
    ADD COLUMN stale BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN current_payload TINYINT GENERATED ALWAYS AS
        (CASE WHEN packed_payload IS NOT NULL THEN 1 END) STORED,
    ADD UNIQUE KEY uq_study_recent_current (facility_id, student_id, service_date, current_payload),
    ADD CONSTRAINT chk_study_recent_payload CHECK (
        (packed_payload IS NULL AND as_of_ms IS NULL AND window_start_ms IS NULL
            AND window_end_ms IS NULL AND canonical_bytes IS NULL AND stale=FALSE)
        OR
        (packed_payload IS NOT NULL AND as_of_ms IS NOT NULL AND window_start_ms IS NOT NULL
            AND window_end_ms IS NOT NULL AND canonical_bytes IS NOT NULL
            AND window_start_ms < window_end_ms AND as_of_ms = window_end_ms
            AND canonical_bytes BETWEEN 1 AND 1048576 AND OCTET_LENGTH(packed_payload) BETWEEN 1 AND 1049600)
    );

UPDATE rhv_study_recent r
JOIN rhv_study_recent_projection p USING (snapshot_id, facility_id, student_id, service_date)
SET r.as_of_ms=p.as_of_ms,
    r.window_start_ms=p.window_start_ms,
    r.window_end_ms=p.window_end_ms,
    r.canonical_bytes=p.canonical_bytes,
    r.packed_payload=p.packed_payload,
    r.stale=p.stale;

-- A cache with no authentic receipt cannot be read. Existing receipts are retained.
DROP TABLE rhv_study_recent_projection;
