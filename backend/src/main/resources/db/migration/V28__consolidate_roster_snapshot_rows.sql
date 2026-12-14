ALTER TABLE rhv_roster_snapshot ADD COLUMN snapshot_rows JSON;

-- Offset is the key so SQL's JSON aggregation order cannot change pagination.
UPDATE rhv_roster_snapshot AS snapshot
LEFT JOIN (
    SELECT snapshot_id,
           JSON_OBJECTAGG(row_offset, JSON_OBJECT('studentId', student_id, 'payload', row_payload)) AS rows_json
    FROM rhv_roster_snapshot_row
    GROUP BY snapshot_id
) AS legacy ON legacy.snapshot_id = snapshot.snapshot_id
SET snapshot.snapshot_rows = CASE WHEN legacy.snapshot_id IS NULL THEN JSON_OBJECT() ELSE legacy.rows_json END;

ALTER TABLE rhv_roster_snapshot MODIFY COLUMN snapshot_rows JSON NOT NULL;
DROP TABLE rhv_roster_snapshot_row;
