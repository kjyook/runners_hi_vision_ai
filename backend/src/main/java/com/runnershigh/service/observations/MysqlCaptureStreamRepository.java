package com.runnershigh.service.observations;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.shared.ServiceTime;
import com.runnershigh.service.study.MysqlStudyRepository;
import com.runnershigh.service.study.StudyWire;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Stream receipts and historical connection epochs, in the caller's authority transaction only. */
@Repository
public class MysqlCaptureStreamRepository {
    private final JdbcTemplate jdbc;
    private final Consumer<String> checkpoint;
    @org.springframework.beans.factory.annotation.Autowired
    public MysqlCaptureStreamRepository(JdbcTemplate jdbc){this(jdbc,ignored->{});}
    MysqlCaptureStreamRepository(JdbcTemplate jdbc,Consumer<String> checkpoint){this.jdbc=Objects.requireNonNull(jdbc);this.checkpoint=Objects.requireNonNull(checkpoint);}
    private static IllegalStateException failure(){return new IllegalStateException("dependency_failure");}
    private static void require(boolean condition){if(!condition)throw failure();}
    private static String text(Map<String,Object> row,String key){Object value=row.get(key);require(value instanceof String);return (String)value;}
    private static long number(Map<String,Object> row,String key){Object value=row.get(key);require(value instanceof Number);return ((Number)value).longValue();}
    private static String identifier(String value){require(id(value));return value;}
    private static long epoch(Object value){require(instant(value));return Instant.parse((String)value).toEpochMilli();}
    private static String formatted(long value){String result=ServiceTime.format(Instant.ofEpochMilli(value));require(instant(result));return result;}
    private static String time(Map<String,Object> row,String key){Object value=row.get(key);require(value instanceof Timestamp);return formatted(((Timestamp)value).toInstant().toEpochMilli());}
    private static String optionalTime(Map<String,Object> row,String key){return row.get(key)==null?null:time(row,key);}
    private static void owner(Map<String,Object> row,String account,String facility,String student){require(Objects.equals(row.get("account_id"),account)&&Objects.equals(row.get("facility_id"),facility)&&Objects.equals(row.get("student_id"),student));}
    private static String minimum(String a,String b){return b==null?a:(a.compareTo(b)<=0?a:b);}

    public <T>T access(SessionBoundTransactions.Context context,Function<Access,T> operation){
        Objects.requireNonNull(context);context.requireJdbc(jdbc);
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){
            Objects.requireNonNull(context);require("observation.write".equals(context.action()));
            require(context.authorization().scope() instanceof AccessDecision.StudentsScope);
            var access=new Access(context,bound);
            try {T result=Objects.requireNonNull(operation).apply(access);access.alive();return result;}
            finally {access.active=false;}
        }
    }
    public final class Access {
        private final SessionBoundTransactions.Context context;
        private final ObservationJdbcBoundary.Bound bound;
        private final String account,now,version,sessionHash;
        private boolean active=true;
        private final Set<List<String>> histories=new HashSet<>();
        private Access(SessionBoundTransactions.Context context,ObservationJdbcBoundary.Bound bound){
            this.context=context;this.bound=bound;account=context.authorization().accountId();now=ServiceTime.format(context.now());version=context.directoryVersion();sessionHash=context.sessionKeyHash();
            require(id(account)&&instant(now)&&hash(sessionHash));
        }
        private void alive(){require(active);bound.check();context.requireJdbc(jdbc);require("observation.write".equals(context.action())&&Objects.equals(account,context.authorization().accountId()));context.now();}
        private void scope(String facility,String student){
            alive();var scope=context.authorization().scope();
            require(scope instanceof AccessDecision.StudentsScope students&&students.facilityId().equals(facility)&&students.studentIds().contains(student));
        }
        private List<Map<String,Object>> rows(String sql,Object... arguments){alive();var result=jdbc.queryForList(sql+" FOR UPDATE",arguments);alive();return result;}
        private Map<String,Object> one(List<Map<String,Object>> values){require(values.size()<=1);return values.isEmpty()?null:values.getFirst();}
        private int update(String sql,Object... arguments){alive();int result=jdbc.update(sql,arguments);alive();return result;}
        private void history(String facility,String student){
            alive();var key=List.of(facility,student);if(!histories.contains(key)){new MysqlStudyRepository(jdbc).assertHistory(map("facilityId",facility,"studentId",student));alive();histories.add(key);}
        }
        public String accountId(){alive();return account;}
        public String now(){alive();return now;}
        public String directoryVersion(){alive();return version;}
        public String authSessionKeyHash(){alive();return sessionHash;}
        public Map<String,Object> byRequest(String requestId){
            identifier(requestId);var row=one(rows("SELECT * FROM rhv_capture_stream_binding WHERE (account_id=? AND request_id=?) OR (payload_account_id=? AND payload_request_id=?)",account,requestId,account,requestId));
            if(row==null)return null;var stored=checked(row);require(Objects.equals(stored.get("accountId"),account)&&Objects.equals(object(stored.get("request")).get("requestId"),requestId));return stored;
        }
        public Map<String,Object> byId(String captureStreamId){
            identifier(captureStreamId);var row=one(rows("SELECT * FROM rhv_capture_stream_binding WHERE capture_stream_id=? OR payload_stream_id=?",captureStreamId,captureStreamId));
            if(row==null)return null;var stored=checked(row);require(Objects.equals(object(stored.get("binding")).get("captureStreamId"),captureStreamId));return stored;
        }
        private Map<String,Object> checked(Map<String,Object> row){
            try {
                var stored=CaptureStreamRecords.stored(json(text(row,"record_json")));var binding=object(stored.get("binding"));var request=object(stored.get("request"));
                require(Objects.equals(row.get("capture_stream_id"),binding.get("captureStreamId"))&&Objects.equals(row.get("payload_stream_id"),binding.get("captureStreamId"))
                        &&Objects.equals(row.get("binding_revision"),binding.get("bindingRevision"))&&Objects.equals(row.get("account_id"),stored.get("accountId"))
                        &&Objects.equals(row.get("payload_account_id"),stored.get("accountId"))&&Objects.equals(row.get("request_id"),request.get("requestId"))&&Objects.equals(row.get("payload_request_id"),request.get("requestId")));
                for(String field:new String[]{"facilityId","studentId","deviceId","sessionId"})require(Objects.equals(binding.get(field),row.get(snake(field))));
                require(number(row,"session_revision")==countValue(binding.get("sessionRevision"))&&number(row,"connection_revision")==countValue(stored.get("connectionRevision"))
                        &&number(row,"opening_event_revision")==1&&number(row,"issued_at_ms")==epoch(binding.get("issuedAt"))&&number(row,"valid_until_ms")==epoch(binding.get("validUntil")));
                for(String field:new String[]{"membershipId","connectionId","openingCommandId","openingEventId"})require(Objects.equals(stored.get(field),row.get(snake(field))));
                references(stored);connectionEnd(stored);return stored;
            }catch(RuntimeException bad){throw failure();}
        }
        private Map<String,Object> references(Map<String,Object> stored){
            var binding=object(stored.get("binding"));String facility=text(binding,"facilityId"),student=text(binding,"studentId"),ownerAccount=text(stored,"accountId");
            var membership=one(rows("SELECT * FROM rhv_membership WHERE membership_id=?",stored.get("membershipId")));require(membership!=null);
            owner(membership,ownerAccount,facility,student);require(Objects.equals(membership.get("role"),"student")&&Objects.equals(time(membership,"valid_from"),stored.get("membershipValidFrom")));
            String membershipUntil=optionalTime(membership,"valid_until");require(membershipUntil==null||time(membership,"valid_from").compareTo(membershipUntil)<0);
            var registration=one(rows("SELECT * FROM rhv_device_registration WHERE device_id=?",binding.get("deviceId")));require(registration!=null);owner(registration,ownerAccount,facility,student);
            require(count(number(registration,"revision"),1)&&number(registration,"revision")>=countValue(stored.get("registrationRevision"))
                    &&Objects.equals(time(registration,"registered_at"),stored.get("registrationRegisteredAt"))&&Objects.equals(time(registration,"expires_at"),stored.get("registrationExpiresAt")));
            String revoked=optionalTime(registration,"revoked_at");require(revoked==null||revoked.compareTo(time(registration,"registered_at"))>=0);
            history(facility,student);var opening=opening(facility,student,countValue(binding.get("sessionRevision")));
            require(Objects.equals(opening.get("accountId"),ownerAccount)&&Objects.equals(opening.get("deviceId"),binding.get("deviceId"))
                    &&Objects.equals(opening.get("sessionId"),binding.get("sessionId"))&&Objects.equals(opening.get("clientInstanceId"),binding.get("clientInstanceId"))
                    &&Objects.equals(opening.get("commandId"),stored.get("openingCommandId"))&&Objects.equals(opening.get("eventId"),stored.get("openingEventId"))
                    &&Objects.equals(opening.get("sequence"),stored.get("openingSequence"))&&text(opening,"occurredAt").compareTo(text(binding,"issuedAt"))<=0);
            return map("membershipUntil",membershipUntil,"registrationEnd",minimum(time(registration,"expires_at"),revoked));
        }
        private Map<String,Object> opening(String facility,String student,long revision){
            var row=one(rows("SELECT c.record_json command_json,r.record_json event_json FROM rhv_study_command c JOIN rhv_session_event_revision r ON r.event_id=c.event_id AND r.event_revision=c.event_revision WHERE c.facility_id=? AND c.student_id=? AND c.applied_revision=?",facility,student,revision));require(row!=null);
            var stored=StudyWire.stored(json(text(row,"command_json")));var command=object(stored.get("command"));var receipt=object(stored.get("receipt"));var event=StudyWire.event(json(text(row,"event_json")));
            require(member(command.get("kind"),"start","resume")&&Objects.equals(command.get("facilityId"),facility)&&Objects.equals(command.get("studentId"),student)
                    &&countValue(receipt.get("appliedRevision"))==revision&&Objects.equals(receipt.get("eventId"),event.get("eventId"))&&countValue(event.get("eventRevision"))==1);
            return map("accountId",stored.get("accountId"),"deviceId",command.get("deviceId"),"sessionId",receipt.get("sessionId"),"clientInstanceId",command.get("clientInstanceId"),
                    "commandId",command.get("commandId"),"eventId",event.get("eventId"),"eventRevision",1L,"sequence",event.get("sequence"),"occurredAt",event.get("occurredAt"));
        }
        public Map<String,Object> facts(Map<String,Object> input){
            var request=ObservationCaptureStreamWire.request(input);String facility=text(request,"facilityId"),student=text(request,"studentId"),device=text(request,"deviceId");scope(facility,student);
            var memberships=rows("SELECT * FROM rhv_membership WHERE account_id=? AND facility_id=? AND student_id=? AND role='student' AND valid_from<=? AND (valid_until IS NULL OR valid_until>?) ORDER BY valid_from DESC,membership_id",account,facility,student,Timestamp.from(Instant.parse(now)),Timestamp.from(Instant.parse(now)));
            require(!memberships.isEmpty());var membership=memberships.getFirst();owner(membership,account,facility,student);
            String memberFrom=time(membership,"valid_from"),memberUntil=optionalTime(membership,"valid_until");require(memberFrom.compareTo(now)<=0&&(memberUntil==null||now.compareTo(memberUntil)<0));
            var registration=one(rows("SELECT * FROM rhv_device_registration WHERE device_id=?",device));require(registration!=null);owner(registration,account,facility,student);
            String registered=time(registration,"registered_at"),registrationEnd=time(registration,"expires_at");require(registered.compareTo(now)<=0&&now.compareTo(registrationEnd)<0&&registration.get("revoked_at")==null&&count(number(registration,"revision"),1));
            var connection=one(rows("SELECT * FROM rhv_device_connection WHERE device_id=? AND auth_session_key=?",device,sessionHash));require(connection!=null);
            String connected=time(connection,"connected_at"),connectionEnd=time(connection,"expires_at");
            require(connected.compareTo(now)<=0&&registered.compareTo(connected)<=0&&now.compareTo(connectionEnd)<0&&connectionEnd.compareTo(registrationEnd)<=0
                    &&connection.get("disconnected_at")==null&&count(number(connection,"revision"),1)&&number(connection,"auth_version")>0);
            history(facility,student);bound.check();var state=new MysqlStudyRepository(jdbc).readState(map("facilityId",facility,"studentId",student));bound.check();
            if(state==null)state=StudyWire.initial(request);Map<String,Object> opening=null;
            if(state.get("session")!=null){var session=object(state.get("session"));require(text(session,"updatedAt").compareTo(now)<=0);
                if(Objects.equals(session.get("state"),"active")){var evidence=opening(facility,student,countValue(state.get("revision")));
                    require(Objects.equals(evidence.get("deviceId"),session.get("deviceId"))&&Objects.equals(evidence.get("sessionId"),session.get("sessionId"))&&Objects.equals(evidence.get("clientInstanceId"),session.get("writerInstanceId"))&&Objects.equals(evidence.get("sequence"),session.get("lastSequence")));
                    opening=pick(evidence,"commandId","eventId","eventRevision","sequence");}}
            return map("studyState",state,"membership",map("membershipId",membership.get("membership_id"),"validFrom",memberFrom,"validUntil",memberUntil),
                    "registration",map("revision",number(registration,"revision"),"registeredAt",registered,"expiresAt",registrationEnd),
                    "connection",map("connectionId",connection.get("connection_id"),"revision",number(connection,"revision"),"authVersion",Long.toString(number(connection,"auth_version")),"connectedAt",connected,"expiresAt",connectionEnd),"opening",opening);
        }
        private String connectionEnd(Map<String,Object> stored){
            var binding=object(stored.get("binding"));String connectionId=text(stored,"connectionId");long revision=countValue(stored.get("connectionRevision"));
            var archived=one(rows("SELECT * FROM rhv_device_connection_epoch WHERE connection_id=? AND revision=?",connectionId,revision));
            var live=one(rows("SELECT * FROM rhv_device_connection WHERE connection_id=?",connectionId));
            if(live!=null)require(Objects.equals(live.get("device_id"),binding.get("deviceId"))&&Objects.equals(live.get("auth_session_key"),stored.get("authSessionKeyHash"))&&number(live,"revision")>=revision);
            if(archived!=null){
                require(Objects.equals(archived.get("connection_id"),connectionId)&&number(archived,"revision")==revision&&Objects.equals(archived.get("device_id"),binding.get("deviceId"))
                        &&Objects.equals(archived.get("auth_session_key"),stored.get("authSessionKeyHash"))&&Long.toString(number(archived,"auth_version")).equals(stored.get("connectionAuthVersion"))
                        &&number(archived,"connected_at_ms")==epoch(stored.get("connectionConnectedAt"))&&number(archived,"expires_at_ms")==epoch(stored.get("connectionExpiresAt"))&&archived.get("disconnected_at_ms")==null);
                long closed=number(archived,"closed_at_ms");require(closed>=number(archived,"connected_at_ms")&&closed<=number(archived,"expires_at_ms"));return formatted(closed);
            }
            require(live!=null&&number(live,"revision")==revision&&live.get("disconnected_at")==null
                    &&Long.toString(number(live,"auth_version")).equals(stored.get("connectionAuthVersion"))&&Objects.equals(time(live,"connected_at"),stored.get("connectionConnectedAt"))&&Objects.equals(time(live,"expires_at"),stored.get("connectionExpiresAt")));
            return time(live,"expires_at");
        }
        /** Verifies the server-marked rotation against the two immutable epochs. */
        Long automaticRenewalAt(Map<String,Object> previous,Map<String,Object> current){
            alive();
            var binding=object(current.get("binding"));scope(text(binding,"facilityId"),text(binding,"studentId"));
            String connection=text(previous,"connectionId");
            long from=countValue(previous.get("connectionRevision")),to=countValue(current.get("connectionRevision"));
            if(!connection.equals(current.get("connectionId"))||to!=from+1)return null;
            var marker=one(rows("""
                    SELECT to_revision,renewed_at_ms FROM rhv_device_connection_renewal
                    WHERE connection_id=? AND from_revision=?
                    """,connection,from));
            if(marker==null)return null;
            long time=number(marker,"renewed_at_ms");
            require(number(marker,"to_revision")==to&&time==epoch(current.get("connectionConnectedAt"))
                    &&time==epoch(connectionEnd(previous))&&time<epoch(previous.get("connectionExpiresAt")));
            return time;
        }
        public String effectiveEnd(Map<String,Object> input){
            alive();var stored=CaptureStreamRecords.stored(input);var binding=object(stored.get("binding"));var evidence=references(stored);
            String end=text(binding,"validUntil");end=minimum(end,(String)evidence.get("membershipUntil"));end=minimum(end,text(evidence,"registrationEnd"));end=minimum(end,connectionEnd(stored));
            var next=rows("SELECT r.occurred_at_ms FROM rhv_study_command c JOIN rhv_session_event_revision r ON r.event_id=c.event_id AND r.event_revision=c.event_revision WHERE c.facility_id=? AND c.student_id=? AND c.applied_revision>? ORDER BY c.applied_revision LIMIT 1",binding.get("facilityId"),binding.get("studentId"),binding.get("sessionRevision"));
            if(!next.isEmpty())end=minimum(end,formatted(number(next.getFirst(),"occurred_at_ms")));return end;
        }
        public void insert(Map<String,Object> input,int maxRecords){
            alive();require(maxRecords>0);var stored=CaptureStreamRecords.stored(input);var binding=object(stored.get("binding"));var request=object(stored.get("request"));
            scope(text(binding,"facilityId"),text(binding,"studentId"));require(Objects.equals(stored.get("accountId"),account)&&Objects.equals(stored.get("authSessionKeyHash"),sessionHash)&&Objects.equals(stored.get("directoryVersion"),version)&&Objects.equals(binding.get("issuedAt"),now));
            var current=facts(request);var state=object(current.get("studyState"));require(state.get("session")!=null);var session=object(state.get("session"));var connection=object(current.get("connection"));var membership=object(current.get("membership"));var registration=object(current.get("registration"));
            require(Objects.equals(state.get("revision"),binding.get("sessionRevision"))&&Objects.equals(session.get("state"),"active")&&Objects.equals(session.get("sessionId"),binding.get("sessionId"))
                    &&Objects.equals(session.get("deviceId"),binding.get("deviceId"))&&Objects.equals(session.get("writerInstanceId"),binding.get("clientInstanceId"))
                    &&Objects.equals(connection.get("connectionId"),stored.get("connectionId"))&&Objects.equals(connection.get("revision"),stored.get("connectionRevision"))&&Objects.equals(connection.get("authVersion"),stored.get("connectionAuthVersion"))
                    &&Objects.equals(connection.get("connectedAt"),stored.get("connectionConnectedAt"))&&Objects.equals(connection.get("expiresAt"),stored.get("connectionExpiresAt"))
                    &&Objects.equals(membership.get("membershipId"),stored.get("membershipId"))&&Objects.equals(membership.get("validFrom"),stored.get("membershipValidFrom"))&&Objects.equals(membership.get("validUntil"),stored.get("membershipValidUntil"))
                    &&Objects.equals(registration.get("revision"),stored.get("registrationRevision"))&&Objects.equals(registration.get("registeredAt"),stored.get("registrationRegisteredAt"))&&Objects.equals(registration.get("expiresAt"),stored.get("registrationExpiresAt"))
                    &&text(binding,"validUntil").compareTo(ServiceTime.format(context.sessionExpiresAt()))<=0);
            require(byRequest(text(request,"requestId"))==null&&byId(text(binding,"captureStreamId"))==null);references(stored);require(now.compareTo(connectionEnd(stored))<0);
            // The real Context holds the outer directory row lock; do not rely on aggregate row-lock semantics.
            alive();var countRows=jdbc.queryForList("SELECT COUNT(*) amount FROM rhv_capture_stream_binding");alive();require(countRows.size()==1&&number(countRows.getFirst(),"amount")<maxRecords);
            int changed=update("INSERT INTO rhv_capture_stream_binding(capture_stream_id,binding_revision,account_id,request_id,facility_id,student_id,device_id,session_id,session_revision,membership_id,connection_id,connection_revision,opening_command_id,opening_event_id,opening_event_revision,issued_at_ms,valid_until_ms,record_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    binding.get("captureStreamId"),binding.get("bindingRevision"),account,request.get("requestId"),binding.get("facilityId"),binding.get("studentId"),binding.get("deviceId"),binding.get("sessionId"),binding.get("sessionRevision"),stored.get("membershipId"),stored.get("connectionId"),stored.get("connectionRevision"),stored.get("openingCommandId"),stored.get("openingEventId"),1L,epoch(binding.get("issuedAt")),epoch(binding.get("validUntil")),encode(stored));
            require(changed==1);checkpoint.accept("binding");require(byId(text(binding,"captureStreamId")).equals(stored));
        }
    }
    private static String snake(String field){return switch(field){case "facilityId"->"facility_id";case "studentId"->"student_id";case "deviceId"->"device_id";case "sessionId"->"session_id";case "membershipId"->"membership_id";case "connectionId"->"connection_id";case "openingCommandId"->"opening_command_id";case "openingEventId"->"opening_event_id";default->throw failure();};}
}
