-- Preserve the completed daily snapshot in the same row as the daily counters.
ALTER TABLE rhv_nav_focus_day
    ADD COLUMN archived BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN focused_frames BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN lying_frames BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN phone_frames BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN absence_frames BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN undetermined_frames BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN focused_seconds BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN camera_net_seconds BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN source_as_of TIMESTAMP(3) NULL;

UPDATE rhv_nav_focus_day d
JOIN rhv_nav_focus_archive a USING (facility_id, student_id, study_date)
SET d.archived = TRUE,
    d.focused_frames = a.focused_frames,
    d.lying_frames = a.lying_frames,
    d.phone_frames = a.phone_frames,
    d.absence_frames = a.absence_frames,
    d.undetermined_frames = a.undetermined_frames,
    d.focused_seconds = a.focused_seconds,
    d.camera_net_seconds = a.camera_net_seconds,
    d.source_as_of = a.source_as_of;

DROP TABLE rhv_nav_focus_archive;
