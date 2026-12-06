CREATE TABLE rhv_study_retention_work (
    work_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    -- The only NULL scope handles historical connection markers without a registered device.
    orphan_scope TINYINT NULL,
    CHECK ((facility_id IS NULL AND orphan_scope IS NOT NULL AND orphan_scope=1) OR
           (facility_id IS NOT NULL AND orphan_scope IS NULL)),
    available_at_ms BIGINT NOT NULL DEFAULT 0,
    turns BIGINT NOT NULL DEFAULT 0,
    failures INT NOT NULL DEFAULT 0,
    verified_detail_cutoff DATE NULL,
    UNIQUE KEY uq_study_retention_facility (facility_id),
    UNIQUE KEY uq_study_retention_orphan (orphan_scope),
    KEY ix_study_retention_ready (available_at_ms, turns, orphan_scope, work_id),
    FOREIGN KEY (facility_id) REFERENCES rhv_facility(facility_id) ON DELETE CASCADE
);

-- Install the trigger before the backfill so registration concurrent with migration cannot miss the queue.
CREATE TRIGGER rhv_facility_enqueue_retention AFTER INSERT ON rhv_facility FOR EACH ROW
    INSERT INTO rhv_study_retention_work (facility_id) VALUES (NEW.facility_id);

INSERT INTO rhv_study_retention_work (facility_id)
SELECT facility_id FROM rhv_facility
ON DUPLICATE KEY UPDATE turns=rhv_study_retention_work.turns;
INSERT INTO rhv_study_retention_work (facility_id,orphan_scope) VALUES (NULL,1);
