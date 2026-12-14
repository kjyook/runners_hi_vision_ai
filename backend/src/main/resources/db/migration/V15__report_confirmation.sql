-- The immutable student report revision owns the facility and student binding.
CREATE TABLE rhv_report_confirmation (
    report_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    report_revision BIGINT NOT NULL,
    confirmed_by_account_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    confirmation_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    confirmed_at_ms BIGINT NOT NULL,
    PRIMARY KEY (report_id, report_revision, confirmed_by_account_id),
    UNIQUE KEY uq_report_confirmation_id (confirmation_id),
    FOREIGN KEY (report_id, report_revision) REFERENCES rhv_report_student (report_id, revision),
    FOREIGN KEY (confirmed_by_account_id) REFERENCES rhv_account (account_id),
    CONSTRAINT chk_report_confirmation_revision CHECK (report_revision BETWEEN 1 AND 9007199254740991)
);
