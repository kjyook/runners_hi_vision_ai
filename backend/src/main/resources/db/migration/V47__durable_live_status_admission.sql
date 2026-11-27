-- A queued report reuses its final sample row so the first receipt survives retries and worker restarts.
ALTER TABLE rhv_supervision_status_sample
    ADD COLUMN delivery_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN delivery_device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN delivery_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN delivery_auth_version BIGINT NULL,
    ADD COLUMN delivery_issued_at TIMESTAMP(3) NULL,
    DROP CHECK chk_supervision_sample_outcome,
    ADD CONSTRAINT chk_supervision_sample_outcome CHECK
        (outcome IN ('queued', 'discarded', 'applied', 'ignored_out_of_order', 'ignored_paused')),
    ADD CONSTRAINT chk_supervision_sample_delivery CHECK (
        (delivery_hash IS NULL AND delivery_device_id IS NULL AND delivery_account_id IS NULL
            AND delivery_auth_version IS NULL AND delivery_issued_at IS NULL AND outcome NOT IN ('queued', 'discarded'))
        OR
        (delivery_hash IS NOT NULL AND delivery_device_id IS NOT NULL AND delivery_account_id IS NOT NULL
            AND delivery_auth_version IS NOT NULL AND delivery_issued_at IS NOT NULL)
    );
