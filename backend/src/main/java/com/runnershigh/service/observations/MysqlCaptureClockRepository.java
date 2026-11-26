package com.runnershigh.service.observations;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.shared.ServiceTime;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Append-only clock results, inside the caller's real authority/JDBC transaction. */
@Repository
public class MysqlCaptureClockRepository {
    private static final String RECEIPT_SELECT="""
            SELECT account_id,consumed_request_id AS request_id,challenge_id,capture_stream_id,facility_id,student_id,
                   device_id,binding_revision,policy_version,receipt_auth_session_key AS auth_session_key,outcome,
                   consumed_at_ms AS assessed_at_ms,binding_end_at_assessment_ms,clock_sync_id,base_at_ms,uncertainty_ms,
                   valid_from_ms,valid_until_ms,received_mono_ms,max_drift_ppm,receipt_record_json AS record_json,
                   receipt_payload_account_id AS payload_account_id,receipt_payload_request_id AS payload_request_id,
                   receipt_payload_challenge_id AS payload_challenge_id,receipt_payload_clock_sync_id AS payload_clock_sync_id
            FROM rhv_capture_clock_exchange WHERE receipt_record_json IS NOT NULL AND
            """;
    private final JdbcTemplate jdbc;
    private final MysqlCaptureStreamRepository streams;
    private final Consumer<String> checkpoint;
    @org.springframework.beans.factory.annotation.Autowired
    public MysqlCaptureClockRepository(JdbcTemplate jdbc,MysqlCaptureStreamRepository streams) {this(jdbc,streams,ignored->{});}
    MysqlCaptureClockRepository(JdbcTemplate jdbc,MysqlCaptureStreamRepository streams,Consumer<String> checkpoint) {
        this.jdbc=Objects.requireNonNull(jdbc);this.streams=Objects.requireNonNull(streams);this.checkpoint=Objects.requireNonNull(checkpoint);
    }
    private static IllegalStateException failure() {return new IllegalStateException("dependency_failure");}
    private static void require(boolean value) {if(!value)throw failure();}
    private static String text(Map<String,Object> row,String field) {Object value=row.get(field);require(value instanceof String);return (String)value;}
    private static long number(Map<String,Object> row,String field) {Object value=row.get(field);require(value instanceof Number);return ((Number)value).longValue();}
    private static String identifier(String input) {require(id(input));return input;}
    private static long epoch(Object value) {require(instant(value));return Instant.parse((String)value).toEpochMilli();}
    private static boolean equalNumber(Object a,Object b) {return a instanceof Number x&&b instanceof Number y&&Double.compare(x.doubleValue(),y.doubleValue())==0;}

    private static Map<String,Object> challengeStorage(Map<String,Object> record, boolean writing) {
        if (writing) return ObservationStoredNumbers.encode(
                ObservationStoredNumbers.encode(record,"request","clientSentMonoMs"),"policy","maxDriftPpm");
        return ObservationStoredNumbers.decode(
                ObservationStoredNumbers.decode(record,"request","clientSentMonoMs"),"policy","maxDriftPpm");
    }
    private static Map<String,Object> receiptStorage(Map<String,Object> record, boolean writing) {
        if (writing) return ObservationStoredNumbers.encode(
                ObservationStoredNumbers.encode(record,"request","clientReceivedMonoMs"),"measurement","clientReceivedMonoMs","maxDriftPpm");
        return ObservationStoredNumbers.decode(
                ObservationStoredNumbers.decode(record,"request","clientReceivedMonoMs"),"measurement","clientReceivedMonoMs","maxDriftPpm");
    }

    public <T>T access(SessionBoundTransactions.Context context,Function<Access,T> operation) {
        try(var bound=ObservationJdbcBoundary.capture(jdbc)) {
            Objects.requireNonNull(context);require("observation.write".equals(context.action())&&context.authorization().scope() instanceof AccessDecision.StudentsScope);
            var access=new Access(context,bound);
            try {T result=Objects.requireNonNull(operation).apply(access);access.alive();return result;}
            finally {access.active=false;}
        }
    }
    public final class Access {
        private final SessionBoundTransactions.Context context;
        private final ObservationJdbcBoundary.Bound bound;
        private final String account,now,sessionHash;
        private boolean active=true;
        private Access(SessionBoundTransactions.Context context,ObservationJdbcBoundary.Bound bound) {
            this.context=context;this.bound=bound;account=context.authorization().accountId();now=ServiceTime.format(context.now());sessionHash=context.sessionKeyHash();
            require(id(account)&&instant(now)&&hash(sessionHash));
        }
        private void alive() {require(active);bound.check();require("observation.write".equals(context.action())&&Objects.equals(account,context.authorization().accountId()));context.now();}
        private void scope(Map<String,Object> request) {
            alive();var scope=context.authorization().scope();require(scope instanceof AccessDecision.StudentsScope students
                    &&students.facilityId().equals(request.get("facilityId"))&&students.studentIds().contains(request.get("studentId")));
        }
        private List<Map<String,Object>> rows(String sql,Object... args) {alive();var result=jdbc.queryForList(sql+" FOR UPDATE",args);alive();return result;}
        private Map<String,Object> one(List<Map<String,Object>> rows) {require(rows.size()<=1);return rows.isEmpty()?null:rows.getFirst();}
        private int update(String sql,Object... args) {alive();int changed=jdbc.update(sql,args);alive();return changed;}
        public String accountId() {alive();return account;}
        public String now() {alive();return now;}
        public String authSessionKeyHash() {alive();return sessionHash;}
        private Map<String,Object> challengeRow(String id) {return one(rows("SELECT * FROM rhv_capture_clock_exchange WHERE challenge_id=? OR payload_challenge_id=?",identifier(id),id));}
        private Map<String,Object> receiptRow(String id) {return one(rows(RECEIPT_SELECT+"(challenge_id=? OR receipt_payload_challenge_id=?)",identifier(id),id));}

        private Map<String,Object> streamReference(Map<String,Object> request,String owner,String revision) {
            return streams.access(context,access->{
                var stored=access.byId(text(request,"captureStreamId"));require(stored!=null);var binding=object(stored.get("binding"));
                require(Objects.equals(owner,stored.get("accountId"))&&Objects.equals(revision,binding.get("bindingRevision")));
                for(String field:new String[]{"facilityId","studentId","deviceId","captureStreamId"})require(Objects.equals(request.get(field),binding.get(field)));
                return map("stored",stored,"end",access.effectiveEnd(stored));
            });
        }
        private Map<String,Object> checkedChallengeBase(Map<String,Object> row) {
            try {
                var stored=CaptureClockRecords.challenge(challengeStorage(object(json(text(row,"record_json"))),false));var request=object(stored.get("request"));var challenge=object(stored.get("challenge"));
                require(Objects.equals(row.get("challenge_id"),challenge.get("challengeId"))&&Objects.equals(row.get("payload_challenge_id"),challenge.get("challengeId"))
                        &&Objects.equals(row.get("account_id"),stored.get("accountId"))&&Objects.equals(row.get("payload_account_id"),stored.get("accountId"))
                        &&Objects.equals(row.get("request_id"),request.get("requestId"))&&Objects.equals(row.get("payload_request_id"),request.get("requestId")));
                for(String field:new String[]{"facilityId","studentId","deviceId","captureStreamId","clientClockGeneration"})require(Objects.equals(row.get(snake(field)),request.get(field)));
                require(Objects.equals(row.get("binding_revision"),stored.get("bindingRevision"))&&Objects.equals(row.get("auth_session_key"),stored.get("authSessionKeyHash"))
                        &&Objects.equals(row.get("policy_version"),object(stored.get("policy")).get("version"))&&Objects.equals(row.get("nonce_digest"),CaptureClockRecords.nonceDigest(text(challenge,"nonce")))
                        &&number(row,"server_received_at_ms")==epoch(challenge.get("serverReceivedAt"))&&number(row,"server_sent_at_ms")==epoch(challenge.get("serverSentAt"))&&number(row,"expires_at_ms")==epoch(challenge.get("expiresAt")));
                var stream=object(streamReference(request,text(stored,"accountId"),text(stored,"bindingRevision")).get("stored"));var binding=object(stream.get("binding"));
                require(Objects.equals(stored.get("authSessionKeyHash"),stream.get("authSessionKeyHash"))&&compare(challenge.get("serverReceivedAt"),binding.get("issuedAt"))>=0
                        &&compare(challenge.get("expiresAt"),binding.get("validUntil"))<=0);
                return stored;
            }catch(RuntimeException invalid){throw failure();}
        }
        private void consumption(Map<String,Object> row,Map<String,Object> stored,Map<String,Object> receiptRow) {
            boolean unused=row.get("consumed_request_id")==null;require(unused==(row.get("consumed_at_ms")==null));
            if(unused) {require(receiptRow==null);return;}
            require(receiptRow!=null);var receipt=checkedReceipt(receiptRow,row,stored);
            require(Objects.equals(row.get("consumed_request_id"),object(receipt.get("request")).get("requestId"))&&number(row,"consumed_at_ms")==epoch(receipt.get("serverAssessedAt")));
        }
        private Map<String,Object> checkedChallenge(Map<String,Object> row) {
            var stored=checkedChallengeBase(row);consumption(row,stored,receiptRow(text(object(stored.get("challenge")),"challengeId")));return stored;
        }
        private Map<String,Object> checkedReceipt(Map<String,Object> row,Map<String,Object> challengeRow,Map<String,Object> challenge) {
            try {
                var stored=CaptureClockRecords.receipt(receiptStorage(object(json(text(row,"record_json"))),false));var request=object(stored.get("request"));String id=text(request,"challengeId");
                if(challengeRow==null)challengeRow=challengeRow(id);require(challengeRow!=null);
                if(challenge==null)challenge=checkedChallengeBase(challengeRow);
                stored=CaptureClockRecords.linkedReceipt(stored,challenge);
                require(Objects.equals(row.get("account_id"),stored.get("accountId"))&&Objects.equals(row.get("payload_account_id"),stored.get("accountId"))
                        &&Objects.equals(row.get("request_id"),request.get("requestId"))&&Objects.equals(row.get("payload_request_id"),request.get("requestId"))
                        &&Objects.equals(row.get("challenge_id"),id)&&Objects.equals(row.get("payload_challenge_id"),id));
                for(String field:new String[]{"facilityId","studentId","deviceId","captureStreamId"})require(Objects.equals(row.get(snake(field)),request.get(field)));
                require(Objects.equals(row.get("binding_revision"),stored.get("bindingRevision"))&&Objects.equals(row.get("policy_version"),stored.get("policyVersion"))
                        &&Objects.equals(row.get("auth_session_key"),stored.get("authSessionKeyHash"))&&Objects.equals(row.get("outcome"),stored.get("outcome"))
                        &&number(row,"assessed_at_ms")==epoch(stored.get("serverAssessedAt"))&&number(row,"binding_end_at_assessment_ms")==epoch(stored.get("bindingEndAtAssessment")));
                require(Objects.equals(challengeRow.get("consumed_request_id"),request.get("requestId"))&&challengeRow.get("consumed_at_ms")!=null&&number(challengeRow,"consumed_at_ms")==epoch(stored.get("serverAssessedAt")));
                var stream=object(streamReference(request,text(stored,"accountId"),text(stored,"bindingRevision")).get("stored"));
                require(compare(stored.get("bindingEndAtAssessment"),object(stream.get("binding")).get("validUntil"))<=0);
                if("recorded".equals(stored.get("outcome"))) {
                    var profile=object(stored.get("measurement"));require(Objects.equals(stored.get("authSessionKeyHash"),challenge.get("authSessionKeyHash")));
                    require(Objects.equals(row.get("clock_sync_id"),profile.get("clockSyncId"))&&Objects.equals(row.get("payload_clock_sync_id"),profile.get("clockSyncId"))
                            &&number(row,"base_at_ms")==epoch(profile.get("estimatedServerAtClientReceive"))&&number(row,"uncertainty_ms")==countValue(profile.get("uncertaintyMs"))
                            &&number(row,"valid_from_ms")==epoch(profile.get("validFrom"))&&number(row,"valid_until_ms")==epoch(profile.get("validUntil"))
                            &&equalNumber(row.get("received_mono_ms"),profile.get("clientReceivedMonoMs"))&&equalNumber(row.get("max_drift_ppm"),profile.get("maxDriftPpm")));
                }else for(String field:new String[]{"clock_sync_id","payload_clock_sync_id","base_at_ms","uncertainty_ms","valid_from_ms","valid_until_ms","received_mono_ms","max_drift_ppm"})require(row.get(field)==null);
                return stored;
            }catch(RuntimeException invalid){throw failure();}
        }
        public Map<String,Object> byProbeRequest(String id) {
            identifier(id);var row=one(rows("SELECT * FROM rhv_capture_clock_exchange WHERE (account_id=? AND request_id=?) OR (payload_account_id=? AND payload_request_id=?)",account,id,account,id));
            if(row==null)return null;var stored=checkedChallenge(row);require(Objects.equals(stored.get("accountId"),account)&&Objects.equals(object(stored.get("request")).get("requestId"),id));return stored;
        }
        public Map<String,Object> byChallenge(String id) {
            var row=challengeRow(id);if(row==null){require(receiptRow(id)==null);return null;}return checkedChallenge(row);
        }
        public Map<String,Object> byCommitRequest(String id) {
            identifier(id);var row=one(rows(RECEIPT_SELECT+"((account_id=? AND consumed_request_id=?) OR (receipt_payload_account_id=? AND receipt_payload_request_id=?))",account,id,account,id));
            if(row==null){require(rows("SELECT challenge_id FROM rhv_capture_clock_exchange WHERE account_id=? AND consumed_request_id=?",account,id).isEmpty());return null;}var stored=checkedReceipt(row,null,null);require(Objects.equals(stored.get("accountId"),account)&&Objects.equals(object(stored.get("request")).get("requestId"),id));return stored;
        }
        public Map<String,Object> receiptForChallenge(String id) {
            var challengeRow=challengeRow(id);var row=receiptRow(id);
            if(challengeRow==null){require(row==null);return null;}
            var challenge=checkedChallengeBase(challengeRow);consumption(challengeRow,challenge,row);return row==null?null:checkedReceipt(row,challengeRow,challenge);
        }
        public Map<String,Object> bySyncId(String id) {
            identifier(id);var row=one(rows(RECEIPT_SELECT+"(clock_sync_id=? OR receipt_payload_clock_sync_id=?)",id,id));
            if(row==null)return null;var stored=checkedReceipt(row,null,null);require("recorded".equals(stored.get("outcome"))&&Objects.equals(object(stored.get("measurement")).get("clockSyncId"),id));return stored;
        }
        private void capacity(String table,int maximum) {require(maximum>0);var rows=rows("SELECT COUNT(*) amount FROM "+table);require(rows.size()==1&&number(rows.getFirst(),"amount")<maximum);}
        private void serverTime(Object timestamp) {String current=ServiceTime.format(context.now());require(instant(current)&&instant(timestamp)&&compare(timestamp,now)>=0&&compare(timestamp,current)<=0);}
        public void insertChallenge(Map<String,Object> input,int maximum) {
            alive();var stored=CaptureClockRecords.challenge(input);var request=object(stored.get("request"));var challenge=object(stored.get("challenge"));scope(request);
            require(Objects.equals(stored.get("accountId"),account)&&Objects.equals(stored.get("authSessionKeyHash"),sessionHash)&&Objects.equals(challenge.get("serverReceivedAt"),now));serverTime(challenge.get("serverSentAt"));
            var reference=streamReference(request,account,text(stored,"bindingRevision"));var stream=object(reference.get("stored"));
            require(Objects.equals(stream.get("authSessionKeyHash"),sessionHash)&&compare(challenge.get("expiresAt"),reference.get("end"))<=0&&compare(challenge.get("expiresAt"),ServiceTime.format(context.sessionExpiresAt()))<=0);
            streams.access(context,access->{require(CaptureStreamService.usable(stream,object(stream.get("request")),access.facts(object(stream.get("request"))),access.effectiveEnd(stream),text(challenge,"serverSentAt"),sessionHash));return Boolean.TRUE;});
            require(byProbeRequest(text(request,"requestId"))==null&&byChallenge(text(challenge,"challengeId"))==null);capacity("rhv_capture_clock_exchange",maximum);
            require(update("INSERT INTO rhv_capture_clock_exchange(challenge_id,account_id,request_id,capture_stream_id,facility_id,student_id,device_id,client_clock_generation,binding_revision,policy_version,auth_session_key,nonce_digest,server_received_at_ms,server_sent_at_ms,expires_at_ms,record_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    challenge.get("challengeId"),account,request.get("requestId"),request.get("captureStreamId"),request.get("facilityId"),request.get("studentId"),request.get("deviceId"),request.get("clientClockGeneration"),stored.get("bindingRevision"),object(stored.get("policy")).get("version"),sessionHash,CaptureClockRecords.nonceDigest(text(challenge,"nonce")),epoch(challenge.get("serverReceivedAt")),epoch(challenge.get("serverSentAt")),epoch(challenge.get("expiresAt")),encode(challengeStorage(stored,true)))==1);
            checkpoint.accept("challenge");require(byChallenge(text(challenge,"challengeId")).equals(stored));
        }
        public void insertReceipt(Map<String,Object> input,int maximum) {
            alive();var stored=CaptureClockRecords.receipt(input);var request=object(stored.get("request"));scope(request);
            require(Objects.equals(stored.get("accountId"),account)&&Objects.equals(stored.get("authSessionKeyHash"),sessionHash));serverTime(stored.get("serverAssessedAt"));
            var challenge=byChallenge(text(request,"challengeId"));require(challenge!=null);stored=CaptureClockRecords.linkedReceipt(stored,challenge);
            var reference=streamReference(request,account,text(stored,"bindingRevision"));require(Objects.equals(stored.get("bindingEndAtAssessment"),reference.get("end")));
            require(byCommitRequest(text(request,"requestId"))==null&&receiptForChallenge(text(request,"challengeId"))==null);capacity("rhv_capture_clock_exchange WHERE consumed_request_id IS NOT NULL",maximum);
            boolean recorded="recorded".equals(stored.get("outcome"));var profile=recorded?object(stored.get("measurement")):null;
            if(recorded)require(bySyncId(text(profile,"clockSyncId"))==null&&Objects.equals(stored.get("authSessionKeyHash"),challenge.get("authSessionKeyHash")));
            require(update("""
                    UPDATE rhv_capture_clock_exchange
                    SET consumed_request_id=?,consumed_at_ms=?,receipt_auth_session_key=?,outcome=?,binding_end_at_assessment_ms=?,
                        clock_sync_id=?,base_at_ms=?,uncertainty_ms=?,valid_from_ms=?,valid_until_ms=?,received_mono_ms=?,
                        max_drift_ppm=?,receipt_record_json=?
                    WHERE challenge_id=? AND account_id=? AND consumed_request_id IS NULL AND consumed_at_ms IS NULL
                    """,request.get("requestId"),epoch(stored.get("serverAssessedAt")),sessionHash,stored.get("outcome"),epoch(stored.get("bindingEndAtAssessment")),
                    recorded?profile.get("clockSyncId"):null,recorded?epoch(profile.get("estimatedServerAtClientReceive")):null,
                    recorded?profile.get("uncertaintyMs"):null,recorded?epoch(profile.get("validFrom")):null,recorded?epoch(profile.get("validUntil")):null,
                    recorded?profile.get("clientReceivedMonoMs"):null,recorded?profile.get("maxDriftPpm"):null,encode(receiptStorage(stored,true)),
                    request.get("challengeId"),account)==1);
            checkpoint.accept("receipt");
            checkpoint.accept("consumption");require(byCommitRequest(text(request,"requestId")).equals(stored));
        }
    }
    private static String snake(String field) {return switch(field){case "facilityId"->"facility_id";case "studentId"->"student_id";case "deviceId"->"device_id";case "captureStreamId"->"capture_stream_id";case "clientClockGeneration"->"client_clock_generation";default->throw failure();};}
}
