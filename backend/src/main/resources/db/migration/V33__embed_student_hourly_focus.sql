-- Hourly detail and the retained daily summary have independent expiration.
ALTER TABLE rhv_nav_focus_day
    ADD COLUMN hourly_stats JSON NULL,
    ADD INDEX ix_nav_focus_day_retention (study_date, facility_id, student_id),
    ADD CONSTRAINT chk_nav_focus_hours CHECK (hourly_stats IS NULL
        OR (JSON_TYPE(hourly_stats)='OBJECT' AND JSON_LENGTH(hourly_stats) BETWEEN 1 AND 24));

INSERT INTO rhv_nav_focus_day
    (facility_id, student_id, study_date, longest_streak_seconds, absence_count, cadence_ms, computed_at, hourly_stats)
SELECT facility_id, student_id, study_date, 0, 0, 20000, '1970-01-02 00:00:00', JSON_OBJECTAGG(CAST(hour AS CHAR),
    JSON_ARRAY(focused_frames, lying_frames, phone_frames, absence_frames, undetermined_frames,
        focused_seconds, observed_seconds, study_seconds, net_seconds, camera_net_seconds,
        CAST(UNIX_TIMESTAMP(computed_at)*1000 AS SIGNED)))
FROM rhv_nav_focus_hourly
GROUP BY facility_id, student_id, study_date
ON DUPLICATE KEY UPDATE hourly_stats=VALUES(hourly_stats);

DROP TABLE rhv_nav_focus_hourly;
