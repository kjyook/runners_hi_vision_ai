-- An unavailable roster is a failed publication attempt, not a report revision.
ALTER TABLE rhv_report_day
    ADD COLUMN roster_unavailable BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT chk_report_day_roster_unavailable
        CHECK (roster_unavailable IN (FALSE, TRUE) AND (latest_revision = 0 OR roster_unavailable = FALSE));
