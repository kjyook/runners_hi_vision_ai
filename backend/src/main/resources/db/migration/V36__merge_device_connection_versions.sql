CREATE TABLE rhv_device_connection_version (
    connection_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    auth_version BIGINT NOT NULL,
    connected_at TIMESTAMP(3) NOT NULL,
    expires_at TIMESTAMP(3) NOT NULL,
    disconnected_at TIMESTAMP(3) NULL,
    is_current BOOLEAN NOT NULL DEFAULT TRUE,
    closed_at_ms BIGINT NULL,
    renewed_at_ms BIGINT NULL,
    current_device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (CASE WHEN is_current THEN device_id END) STORED,
    current_session_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (CASE WHEN is_current THEN auth_session_key END) STORED,
    current_connection_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (CASE WHEN is_current THEN connection_id END) STORED,
    PRIMARY KEY (connection_id,revision),
    FOREIGN KEY (current_device_id) REFERENCES rhv_device_registration(device_id),
    UNIQUE KEY uq_current_device_session (current_device_id,current_session_key),
    UNIQUE KEY uq_current_connection_id (current_connection_id),
    KEY ix_current_connection_expiry (is_current,expires_at),
    KEY ix_connection_renewal_age (renewed_at_ms,connection_id,revision),
    CONSTRAINT chk_device_connection_version_number CHECK (revision BETWEEN 1 AND 9007199254740991 AND auth_version>0),
    CONSTRAINT chk_device_connection_version_period CHECK (connected_at<expires_at AND (disconnected_at IS NULL OR disconnected_at>=connected_at)),
    CONSTRAINT chk_device_connection_version_closed CHECK ((is_current AND closed_at_ms IS NULL AND renewed_at_ms IS NULL)
        OR (NOT is_current AND closed_at_ms IS NOT NULL AND (renewed_at_ms IS NULL OR renewed_at_ms=closed_at_ms)))
);

-- Keep the original millisecond boundary. Archival rows deliberately have no
-- registration or auth-session foreign key, so their source history remains durable.
INSERT INTO rhv_device_connection_version
(connection_id,revision,device_id,auth_session_key,auth_version,connected_at,expires_at,disconnected_at,is_current,closed_at_ms,renewed_at_ms)
SELECT e.connection_id,e.revision,e.device_id,e.auth_session_key,e.auth_version,
    FROM_UNIXTIME(e.connected_at_ms / 1000),FROM_UNIXTIME(e.expires_at_ms / 1000),
    FROM_UNIXTIME(e.disconnected_at_ms / 1000),FALSE,e.closed_at_ms,r.renewed_at_ms
FROM rhv_device_connection_epoch e LEFT JOIN rhv_device_connection_renewal r
    ON r.connection_id=e.connection_id AND r.from_revision=e.revision;

INSERT INTO rhv_device_connection_version
(connection_id,revision,device_id,auth_session_key,auth_version,connected_at,expires_at,disconnected_at)
SELECT connection_id,revision,device_id,auth_session_key,auth_version,connected_at,expires_at,disconnected_at
FROM rhv_device_connection;

DROP TABLE rhv_device_connection_renewal;
DROP TABLE rhv_device_connection;
DROP TABLE rhv_device_connection_epoch;
