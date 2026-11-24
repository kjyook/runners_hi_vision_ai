CREATE TABLE rhv_device_connection_renewal (
    connection_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    from_revision BIGINT NOT NULL,
    to_revision BIGINT NOT NULL,
    renewed_at_ms BIGINT NOT NULL,
    PRIMARY KEY (connection_id,from_revision),
    KEY ix_device_connection_renewal_age (renewed_at_ms),
    CONSTRAINT fk_device_renewal_previous_epoch
        FOREIGN KEY (connection_id,from_revision)
        REFERENCES rhv_device_connection_epoch (connection_id,revision) ON DELETE CASCADE,
    CONSTRAINT chk_device_connection_renewal_step CHECK (
        from_revision BETWEEN 1 AND 9007199254740990 AND to_revision = from_revision + 1
    )
);
