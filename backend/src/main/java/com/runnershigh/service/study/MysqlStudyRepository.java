package com.runnershigh.service.study;

import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.runnershigh.service.shared.MetadataReadBudget;
import static com.runnershigh.service.study.StudyWire.*;

/** Uses the caller's authority transaction. Never opens a nested/independent transaction. */
@Repository
public class MysqlStudyRepository {
    private final JdbcTemplate jdbc;
    private final Consumer<String> checkpoint;
    @org.springframework.beans.factory.annotation.Autowired
    public MysqlStudyRepository(JdbcTemplate jdbc) { this(jdbc,ignored->{}); }
    MysqlStudyRepository(JdbcTemplate jdbc,Consumer<String> checkpoint) { this.jdbc=jdbc;this.checkpoint=checkpoint; }
    private void transaction() { if(!TransactionSynchronizationManager.isActualTransactionActive())throw StudyFailure.dependency(); }
    private static void require(boolean value) { if(!value)throw StudyFailure.dependency(); }
    private Map<String,Object> rawState(Map<String,Object> scope) {
        return rawState(scope,null);
    }
    private <T>List<T> query(MetadataReadBudget budget,String sql,RowMapper<T> mapper,Object...args){return budget==null?jdbc.query(sql,mapper,args):budget.query(jdbc,sql,mapper,args);}
    private Map<String,Object> rawState(Map<String,Object> scope,MetadataReadBudget budget) {
        return query(budget,"SELECT * FROM rhv_study_state WHERE facility_id=? AND student_id=? FOR UPDATE",(row,n)->{
            try {
                var value=state(json(row.getString("record_json")));
                require(row.getString("facility_id").equals(value.get("facilityId"))&&row.getString("student_id").equals(value.get("studentId"))
                        &&row.getLong("revision")==count(value.get("revision"),1)&&row.getString("session_id").equals(object(value.get("session")).get("sessionId")));
                return value;
            }catch(RuntimeException failure){throw StudyFailure.dependency();}
        },scope.get("facilityId"),scope.get("studentId")).stream().findFirst().orElse(null);
    }
    private final RowMapper<Map<String,Object>> commandRow=(row,n)->{
        try {
            var value=stored(json(row.getString("record_json")));var c=object(value.get("command"));var r=object(value.get("receipt"));
            require(row.getString("command_id").equals(c.get("commandId"))&&row.getString("account_id").equals(value.get("accountId"))
                    &&row.getString("facility_id").equals(c.get("facilityId"))&&row.getString("student_id").equals(c.get("studentId"))
                    &&row.getString("device_id").equals(c.get("deviceId"))&&row.getLong("applied_revision")==count(r.get("appliedRevision"),1)
                    &&row.getString("event_id").equals(r.get("eventId"))&&row.getLong("event_revision")==1);
            require(Objects.equals(row.getString("device_account"),value.get("accountId"))&&Objects.equals(row.getString("device_facility"),c.get("facilityId"))&&Objects.equals(row.getString("device_student"),c.get("studentId")));
            return value;
        }catch(RuntimeException failure){throw StudyFailure.dependency();}
    };
    private static final String COMMAND_SELECT="SELECT c.*,d.account_id device_account,d.facility_id device_facility,d.student_id device_student FROM rhv_study_command c LEFT JOIN rhv_device_registration d ON d.device_id=c.device_id ";
    private final RowMapper<Map<String,Object>> eventRow=(row,n)->{
        try {
            var e=event(json(row.getString("record_json")));
            require(row.getString("event_id").equals(e.get("eventId"))&&row.getString("session_id").equals(e.get("sessionId"))
                    &&row.getLong("sequence")==count(e.get("sequence"),1)&&row.getString("facility_id").equals(e.get("facilityId"))
                    &&row.getString("student_id").equals(e.get("studentId"))&&row.getString("device_id").equals(e.get("deviceId"))
                    &&row.getString("provenance").equals("study_command")&&row.getLong("event_revision")==1&&count(e.get("eventRevision"),1)==1
                    &&row.getLong("occurred_at_ms")==Instant.parse(text(e,"occurredAt")).toEpochMilli()&&row.getLong("received_at_ms")==Instant.parse(text(e,"receivedAt")).toEpochMilli());
            require(Objects.equals(row.getString("device_facility"),e.get("facilityId"))&&Objects.equals(row.getString("device_student"),e.get("studentId")));
            return e;
        }catch(RuntimeException failure){throw StudyFailure.dependency();}
    };
    private static final String EVENT_SELECT="SELECT i.*,r.event_revision,r.occurred_at_ms,r.received_at_ms,r.record_json,d.facility_id device_facility,d.student_id device_student FROM rhv_session_event_identity i LEFT JOIN rhv_session_event_revision r ON r.event_id=i.event_id AND r.event_revision=1 LEFT JOIN rhv_device_registration d ON d.device_id=i.device_id ";
    public Map<String,Object> readState(Map<String,Object> scope) { transaction();assertHistory(scope);return rawState(scope); }
    public Map<String,Object> readCommand(String commandId) {
        transaction();var row=jdbc.query(COMMAND_SELECT+"WHERE c.command_id=? FOR UPDATE",commandRow,id(commandId)).stream().findFirst().orElse(null);
        if(row!=null)assertHistory(scope(object(row.get("command"))));return row;
    }
    /** Checks all owned events, all prior ended sessions, index columns and final state bidirectionally. */
    public void assertHistory(Map<String,Object> input) {
        assertHistory(input,null);
    }
    /** Same complete command reconstruction with a shared caller row allowance, not an intake watermark. */
    public int assertHistoryBounded(Map<String,Object> input,int maxRows){var budget=new MetadataReadBudget(maxRows);assertHistory(input,budget);return budget.consumed();}
    private void assertHistory(Map<String,Object> input,MetadataReadBudget budget) {
        transaction();var scope=scope(input);
        var commands=query(budget,COMMAND_SELECT+"WHERE c.facility_id=? AND c.student_id=? ORDER BY c.applied_revision FOR UPDATE",commandRow,scope.get("facilityId"),scope.get("studentId"));
        var events=query(budget,EVENT_SELECT+"WHERE i.facility_id=? AND i.student_id=? AND i.provenance='study_command' FOR UPDATE",eventRow,scope.get("facilityId"),scope.get("studentId"));
        require(commands.size()==events.size());var byId=new HashMap<String,Map<String,Object>>();
        for(var event:events)require(byId.put(text(event,"eventId"),event)==null);
        var started=new HashSet<String>();Map<String,Object> expected=null;
        for(var command:commands) {
            var receipt=object(command.get("receipt"));var event=byId.get(text(receipt,"eventId"));require(event!=null);
            if(event.get("kind").equals("start"))require(started.add(text(event,"sessionId")));
            expected=StudyTransition.reconstruct(expected,command,event);
        }
        require(Objects.equals(expected,rawState(scope,budget)));
        // A command-owned event cannot acquire a new revision behind the producer's immutable chain.
        if(budget==null){Long corrections=jdbc.queryForObject("SELECT COUNT(*) FROM rhv_session_event_identity i JOIN rhv_session_event_revision r ON r.event_id=i.event_id WHERE i.facility_id=? AND i.student_id=? AND i.provenance='study_command' AND r.event_revision<>1",Long.class,scope.get("facilityId"),scope.get("studentId"));require(corrections!=null&&corrections==0);}
        else require(budget.rows(jdbc,"SELECT i.event_id FROM rhv_session_event_identity i JOIN rhv_session_event_revision r ON r.event_id=i.event_id WHERE i.facility_id=? AND i.student_id=? AND i.provenance='study_command' AND r.event_revision<>1",scope.get("facilityId"),scope.get("studentId")).isEmpty());
    }
    public void append(Map<String,Object> stateInput,Map<String,Object> eventInput,Map<String,Object> storedInput) {
        transaction();var state=state(stateInput);var event=event(eventInput);var stored=stored(storedInput);var command=object(stored.get("command"));var receipt=object(stored.get("receipt"));
        var prior=rawState(scope(state));var reconstructed=StudyTransition.reconstruct(prior,stored,event);require(state.equals(reconstructed));
        jdbc.update("INSERT INTO rhv_study_state (facility_id,student_id,revision,session_id,record_json) VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE revision=VALUES(revision),session_id=VALUES(session_id),record_json=VALUES(record_json)",state.get("facilityId"),state.get("studentId"),state.get("revision"),object(state.get("session")).get("sessionId"),encode(state));
        checkpoint.accept("state");
        jdbc.update("INSERT INTO rhv_session_event_identity (event_id,session_id,sequence,facility_id,student_id,device_id,provenance) VALUES (?,?,?,?,?,?,'study_command')",event.get("eventId"),event.get("sessionId"),event.get("sequence"),event.get("facilityId"),event.get("studentId"),event.get("deviceId"));
        checkpoint.accept("event_identity");
        jdbc.update("INSERT INTO rhv_session_event_revision (event_id,event_revision,occurred_at_ms,received_at_ms,record_json) VALUES (?,1,?,?,?)",event.get("eventId"),Instant.parse(text(event,"occurredAt")).toEpochMilli(),Instant.parse(text(event,"receivedAt")).toEpochMilli(),encode(event));
        checkpoint.accept("event_revision");
        jdbc.update("INSERT INTO rhv_study_command (command_id,account_id,facility_id,student_id,device_id,applied_revision,event_id,event_revision,record_json) VALUES (?,?,?,?,?,?,?,1,?)",command.get("commandId"),stored.get("accountId"),command.get("facilityId"),command.get("studentId"),command.get("deviceId"),receipt.get("appliedRevision"),event.get("eventId"),encode(stored));
        checkpoint.accept("command");assertHistory(scope(state));
    }
}
