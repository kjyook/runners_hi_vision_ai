-- A finalized student day and its whole-day totals are committed before the source intervals are removed.
CREATE TABLE rhv_nav_focus_archive (
    facility_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    student_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    study_date DATE NOT NULL,
    focused_frames BIGINT NOT NULL,
    lying_frames BIGINT NOT NULL,
    phone_frames BIGINT NOT NULL,
    absence_frames BIGINT NOT NULL,
    undetermined_frames BIGINT NOT NULL,
    focused_seconds BIGINT NOT NULL,
    camera_net_seconds BIGINT NOT NULL,
    source_as_of TIMESTAMP(3) NULL,
    PRIMARY KEY (facility_id, student_id, study_date),
    CONSTRAINT fk_nav_focus_archive_day FOREIGN KEY (facility_id, student_id, study_date)
        REFERENCES rhv_nav_focus_day(facility_id, student_id, study_date) ON DELETE CASCADE
);

CREATE INDEX ix_nav_focus_hourly_retention ON rhv_nav_focus_hourly(study_date, facility_id, student_id);
