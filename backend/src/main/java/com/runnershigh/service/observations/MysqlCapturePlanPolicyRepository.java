package com.runnershigh.service.observations;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.shared.ServiceTime;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Immutable server capture-policy companion and request aliases. Uses the caller's genuine
 * writable session transaction; never creates a transaction, bean, operating limit or retention TTL. */
public final class MysqlCapturePlanPolicyRepository {
    public record Limits(int maxPolicies,int maxRequests){public Limits{if(maxPolicies<1||maxRequests<1)throw new IllegalArgumentException("invalid_capture_plan_policy_capacity");}}
    public static final class CapacityExceeded extends IllegalStateException {public CapacityExceeded(){super("capture_plan_policy_capacity_exceeded");}}
    public interface Transaction {
        Map<String,Object> getPolicy(String captureStreamId);
        Map<String,Object> getRequest(String requestId);
        void putPolicy(Map<String,Object> stored);
        void putRequest(Map<String,Object> stored);
    }
    private static final String POLICY_SELECT="""
            SELECT capture_stream_id,policy_receipt_id,account_id,facility_id,student_id,device_id,binding_revision,
                   policy_auth_session_key_hash AS auth_session_key_hash,policy_stream_record_hash AS stream_record_hash,
                   policy_settings_version AS settings_version,policy_hash,policy_issued_at_ms AS issued_at_ms,
                   policy_valid_until_ms AS valid_until_ms,policy_record_json AS record_json,
                   policy_payload_capture_stream_id AS payload_capture_stream_id,policy_payload_receipt_id AS payload_policy_receipt_id,
                   policy_payload_account_id AS payload_account_id
            FROM rhv_capture_stream_binding
            """;
    private final JdbcTemplate jdbc;private final Limits limits;
    public MysqlCapturePlanPolicyRepository(JdbcTemplate jdbc,Limits limits){this.jdbc=Objects.requireNonNull(jdbc);this.limits=Objects.requireNonNull(limits);}
    private static IllegalStateException failure(){return new IllegalStateException("dependency_failure");}
    private static void require(boolean value){if(!value)throw failure();}
    private static String text(Map<String,Object>v,String k){Object value=v.get(k);require(value instanceof String);return (String)value;}
    private static long number(Map<String,Object>v,String k){Object n=v.get(k);require(count(n,0));return countValue(n);}
    private static long millis(Map<String,Object>v,String k){Object n=v.get(k);require(n instanceof Number);double value=((Number)n).doubleValue();require(Double.isFinite(value)&&Math.floor(value)==value&&Math.abs(value)<=MAX);return ((Number)n).longValue();}
    private static long epoch(Object v){require(instant(v));return Instant.parse((String)v).toEpochMilli();}
    private static String identifier(String value){require(id(value));return value;}
    public <T>T access(SessionBoundTransactions.Context context,Function<Transaction,T> operation){
        Objects.requireNonNull(context);Objects.requireNonNull(operation);context.requireJdbc(jdbc);
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){
            var tx=new Tx(context,bound);try{tx.lock();T result=operation.apply(tx);tx.alive();return result;}finally{tx.active=false;}
        }
    }
    /** Immutable policy read for compact intake; never takes the legacy global writer mutexes. */
    public Map<String,Object> readPolicy(SessionBoundTransactions.Context context,String stream){
        Objects.requireNonNull(context);context.requireJdbc(jdbc);
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){
            var tx=new Tx(context,bound,true);
            try{var result=tx.getPolicy(stream);tx.alive();return result;}finally{tx.active=false;}
        }
    }
    private final class Tx implements Transaction {
        final SessionBoundTransactions.Context context;final ObservationJdbcBoundary.Bound bound;final String account,sessionHash;final AccessDecision.StudentsScope grant;final boolean sharedReads;boolean active=true;
        Tx(SessionBoundTransactions.Context context,ObservationJdbcBoundary.Bound bound){
            this(context,bound,false);
        }
        Tx(SessionBoundTransactions.Context context,ObservationJdbcBoundary.Bound bound,boolean sharedReads){
            this.context=context;this.bound=bound;this.sharedReads=sharedReads;require(Objects.equals(context.action(),"observation.write")&&context.authorization().scope() instanceof AccessDecision.StudentsScope);
            grant=(AccessDecision.StudentsScope)context.authorization().scope();account=context.authorization().accountId();sessionHash=context.sessionKeyHash();require(id(account)&&hash(sessionHash));alive();
        }
        void alive(){require(active);bound.check();context.requireJdbc(jdbc);require(Objects.equals(context.action(),"observation.write")&&Objects.equals(context.authorization().accountId(),account)&&Objects.equals(context.authorization().scope(),grant)&&Objects.equals(context.sessionKeyHash(),sessionHash));require(!context.now().isBefore(context.startedAt()));}
        String now(){alive();return ServiceTime.format(context.now());}
        void scope(Map<String,Object>v){alive();require(id(v.get("facilityId"))&&id(v.get("studentId"))&&id(v.get("deviceId"))&&Objects.equals(grant.facilityId(),v.get("facilityId"))&&grant.studentIds().contains(v.get("studentId")));}
        List<Map<String,Object>> rows(String sql,Object...args){alive();var result=jdbc.queryForList(sql+(sharedReads?" FOR SHARE":" FOR UPDATE"),args);alive();return result;}
        int update(String sql,Object...args){alive();require(!sharedReads);int changed=jdbc.update(sql,args);alive();return changed;}
        Map<String,Object> one(List<Map<String,Object>>rows){require(rows.size()<=1);return rows.isEmpty()?null:rows.getFirst();}
        void lock(){
            require(!sharedReads);
            require(rows("""
                    SELECT facility_id FROM rhv_study_sync_control
                    WHERE facility_id='' AND student_id='' AND service_date=''
                    """).size()==1);
        }
        Map<String,Object> checkedPolicy(Map<String,Object>row){
            if(row==null)return null;
            try{
                var stored=CapturePlanPolicyRecords.policy(json(text(row,"record_json")));var p=object(stored.get("policy"));scope(p);require(Objects.equals(account,stored.get("accountId")));
                for(String key:List.of("captureStreamId","policyReceiptId","facilityId","studentId","deviceId","bindingRevision","settingsVersion","policyHash"))require(Objects.equals(p.get(key),row.get(snake(key))));
                require(Objects.equals(row.get("account_id"),stored.get("accountId"))&&Objects.equals(row.get("auth_session_key_hash"),stored.get("authSessionKeyHash"))&&Objects.equals(row.get("stream_record_hash"),stored.get("streamRecordHash"))
                    &&millis(row,"issued_at_ms")==epoch(p.get("issuedAt"))&&millis(row,"valid_until_ms")==epoch(p.get("validUntil"))
                    &&Objects.equals(row.get("payload_capture_stream_id"),p.get("captureStreamId"))&&Objects.equals(row.get("payload_policy_receipt_id"),p.get("policyReceiptId"))&&Objects.equals(row.get("payload_account_id"),stored.get("accountId"))
                    &&compare(p.get("issuedAt"),now())<=0);return stored;
            }catch(RuntimeException bad){throw failure();}
        }
        Map<String,Object> byReceipt(String receipt){identifier(receipt);var value=checkedPolicy(one(rows(POLICY_SELECT+"WHERE policy_receipt_id=? OR policy_payload_receipt_id=?",receipt,receipt)));if(value!=null)require(Objects.equals(object(value.get("policy")).get("policyReceiptId"),receipt));return value;}
        public Map<String,Object> getPolicy(String stream){identifier(stream);var value=checkedPolicy(one(rows(POLICY_SELECT+"WHERE (capture_stream_id=? OR policy_payload_capture_stream_id=?) AND policy_receipt_id IS NOT NULL",stream,stream)));if(value!=null)require(Objects.equals(object(value.get("policy")).get("captureStreamId"),stream));return value;}
        void linked(Map<String,Object>request,Map<String,Object>policy){
            require(policy!=null);CapturePlanPolicyRecords.link(request,policy);
        }
        Map<String,Object> checkedRequest(Map<String,Object>row){
            if(row==null)return null;
            try{
                var stored=CapturePlanPolicyRecords.request(json(text(row,"record_json")));var r=object(stored.get("request"));scope(r);require(Objects.equals(stored.get("accountId"),account));
                for(String k:List.of("requestId","facilityId","studentId","deviceId","captureStreamId"))require(Objects.equals(r.get(k),row.get(snake(k))));
                require(Objects.equals(row.get("account_id"),stored.get("accountId"))&&Objects.equals(row.get("auth_session_key_hash"),stored.get("authSessionKeyHash"))&&Objects.equals(row.get("policy_receipt_id"),stored.get("policyReceiptId"))
                    &&millis(row,"received_at_ms")==epoch(stored.get("receivedAt"))&&Objects.equals(row.get("payload_account_id"),stored.get("accountId"))&&Objects.equals(row.get("payload_request_id"),r.get("requestId"))
                    &&Objects.equals(row.get("payload_capture_stream_id"),r.get("captureStreamId"))&&Objects.equals(row.get("payload_policy_receipt_id"),stored.get("policyReceiptId"))&&compare(stored.get("receivedAt"),now())<=0);
                linked(stored,byReceipt(text(stored,"policyReceiptId")));return stored;
            }catch(RuntimeException bad){throw failure();}
        }
        public Map<String,Object> getRequest(String id){identifier(id);var value=checkedRequest(one(rows("SELECT * FROM rhv_capture_plan_policy_request WHERE (account_id=? AND request_id=?) OR (payload_account_id=? AND payload_request_id=?)",account,id,account,id)));if(value!=null)require(Objects.equals(object(value.get("request")).get("requestId"),id));return value;}
        void capacity(String table,int maximum){var values=rows("SELECT COUNT(*) record_count FROM "+table);require(values.size()==1);if(number(values.getFirst(),"record_count")>=maximum)throw new CapacityExceeded();}
        void newReceipt(String at){require(instant(at)&&compare(at,ServiceTime.format(context.startedAt()))>=0&&compare(at,now())<=0);}
        public void putPolicy(Map<String,Object>input){
            var stored=CapturePlanPolicyRecords.policy(input);var p=object(stored.get("policy"));scope(p);require(Objects.equals(stored.get("accountId"),account));
            var prior=getPolicy(text(p,"captureStreamId"));if(prior!=null){require(prior.equals(stored));return;}
            require(Objects.equals(stored.get("authSessionKeyHash"),sessionHash));newReceipt(text(p,"issuedAt"));require(compare(p.get("validUntil"),now())>0);
            require(byReceipt(text(p,"policyReceiptId"))==null);
            capacity("rhv_capture_stream_binding WHERE policy_receipt_id IS NOT NULL",limits.maxPolicies());
            require(update("""
                    UPDATE rhv_capture_stream_binding SET policy_receipt_id=?,policy_auth_session_key_hash=?,policy_stream_record_hash=?,
                        policy_settings_version=?,policy_hash=?,policy_issued_at_ms=?,policy_valid_until_ms=?,policy_record_json=?
                    WHERE capture_stream_id=? AND account_id=? AND facility_id=? AND student_id=? AND device_id=?
                        AND binding_revision=? AND policy_receipt_id IS NULL
                    """,p.get("policyReceiptId"),stored.get("authSessionKeyHash"),stored.get("streamRecordHash"),
                    p.get("settingsVersion"),p.get("policyHash"),epoch(p.get("issuedAt")),epoch(p.get("validUntil")),encode(stored),
                    p.get("captureStreamId"),account,p.get("facilityId"),p.get("studentId"),p.get("deviceId"),p.get("bindingRevision"))==1);
        }
        public void putRequest(Map<String,Object>input){
            var stored=CapturePlanPolicyRecords.request(input);var r=object(stored.get("request"));scope(r);require(Objects.equals(stored.get("accountId"),account));
            var prior=getRequest(text(r,"requestId"));if(prior!=null){require(prior.equals(stored));return;}
            require(Objects.equals(stored.get("authSessionKeyHash"),sessionHash));newReceipt(text(stored,"receivedAt"));var policy=byReceipt(text(stored,"policyReceiptId"));linked(stored,policy);require(compare(object(policy.get("policy")).get("validUntil"),now())>0);capacity("rhv_capture_plan_policy_request",limits.maxRequests());
            require(update("INSERT INTO rhv_capture_plan_policy_request (account_id,request_id,policy_receipt_id,facility_id,student_id,device_id,capture_stream_id,auth_session_key_hash,received_at_ms,record_json) VALUES (?,?,?,?,?,?,?,?,?,?)",account,r.get("requestId"),stored.get("policyReceiptId"),r.get("facilityId"),r.get("studentId"),r.get("deviceId"),r.get("captureStreamId"),stored.get("authSessionKeyHash"),epoch(stored.get("receivedAt")),encode(stored))==1);
        }
    }
    private static String snake(String key){return switch(key){case "captureStreamId"->"capture_stream_id";case "policyReceiptId"->"policy_receipt_id";case "facilityId"->"facility_id";case "studentId"->"student_id";case "deviceId"->"device_id";case "bindingRevision"->"binding_revision";case "settingsVersion"->"settings_version";case "policyHash"->"policy_hash";case "requestId"->"request_id";default->throw failure();};}
}
