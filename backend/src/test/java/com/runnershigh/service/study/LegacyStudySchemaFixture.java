package com.runnershigh.service.study;

import java.time.Instant;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.runnershigh.service.study.StudyWire.*;

/** Seeds a single command in historical schemas predating the session/event merge. */
public final class LegacyStudySchemaFixture {
    private LegacyStudySchemaFixture() {}

    public static void append(JdbcTemplate jdbc, Map<String,Object> state, Map<String,Object> event, Map<String,Object> stored) {
        var command=object(stored.get("command"));
        var receipt=object(stored.get("receipt"));
        jdbc.update("""
                INSERT INTO rhv_study_state (facility_id,student_id,revision,session_id,record_json)
                VALUES (?,?,?,?,?)
                """,state.get("facilityId"),state.get("studentId"),state.get("revision"),object(state.get("session")).get("sessionId"),encode(state));
        jdbc.update("""
                INSERT INTO rhv_session_event_identity (event_id,session_id,sequence,facility_id,student_id,device_id,provenance)
                VALUES (?,?,?,?,?,?,'study_command')
                """,event.get("eventId"),event.get("sessionId"),event.get("sequence"),event.get("facilityId"),event.get("studentId"),event.get("deviceId"));
        jdbc.update("""
                INSERT INTO rhv_session_event_revision (event_id,event_revision,occurred_at_ms,received_at_ms,record_json)
                VALUES (?,1,?,?,?)
                """,event.get("eventId"),Instant.parse(text(event,"occurredAt")).toEpochMilli(),
                Instant.parse(text(event,"receivedAt")).toEpochMilli(),encode(event));
        jdbc.update("""
                INSERT INTO rhv_study_command (command_id,account_id,facility_id,student_id,device_id,applied_revision,event_id,event_revision,record_json)
                VALUES (?,?,?,?,?,?,?,1,?)
                """,command.get("commandId"),stored.get("accountId"),command.get("facilityId"),command.get("studentId"),
                command.get("deviceId"),receipt.get("appliedRevision"),event.get("eventId"),encode(stored));
    }
    public static void assertHistory(JdbcTemplate jdbc,String facility,String student) {
        var row=jdbc.queryForMap("""
                SELECT c.record_json AS command_json,r.record_json AS event_json,s.record_json AS state_json
                FROM rhv_study_command c JOIN rhv_session_event_revision r ON r.event_id=c.event_id AND r.event_revision=c.event_revision
                JOIN rhv_study_state s ON s.facility_id=c.facility_id AND s.student_id=c.student_id
                WHERE c.facility_id=? AND c.student_id=?
                """,facility,student);
        var reconstructed=StudyTransition.reconstruct(null,stored(json((String)row.get("command_json"))),event(json((String)row.get("event_json"))));
        org.junit.jupiter.api.Assertions.assertEquals(state(json((String)row.get("state_json"))),reconstructed);
    }
}
