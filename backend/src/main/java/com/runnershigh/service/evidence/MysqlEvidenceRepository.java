package com.runnershigh.service.evidence;

import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.reports.ReportJobTransactions;
import java.util.*;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static com.runnershigh.service.evidence.EvidenceRepository.*;
import static com.runnershigh.service.evidence.EvidenceMetadata.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Uses the current authoritative session transaction; never starts, commits or extends it. */
@Repository
@LegacyStorageFixtureOnly
public class MysqlEvidenceRepository {
    private final JdbcTemplate jdbc;
    public MysqlEvidenceRepository(JdbcTemplate jdbc){this.jdbc=Objects.requireNonNull(jdbc);}
    public <T>T access(SessionBoundTransactions.Context context,Function<Transaction,T> operation){
        Objects.requireNonNull(context);Objects.requireNonNull(operation);
        try(var bound=new EvidenceJdbcBoundary(jdbc)){
            require(member(context.action(),"observation.write","evidence.read"));context.now();
            var tx=new Tx(context,bound);
            try{tx.lock();T result=operation.apply(tx);tx.alive();return result;}finally{tx.active=false;}
        }
    }
    /** Resolves the exact report intent's physical binding; the read kernel rechecks selection and current access. */
    StoredAsset findReportAsset(SessionBoundTransactions.Context context,String facilityId,String serviceDate,
            String studentId,String reportId,long revision,String evidenceId,String contentHash){
        context.requireJdbc(jdbc);
        require(context.action().equals("evidence.read")&&id(reportId)&&count(revision,1)&&id(evidenceId)&&hash(contentHash));
        try(var bound=new EvidenceJdbcBoundary(jdbc)){
            var tx=new Tx(context,bound);
            try{
                tx.scope(map("facilityId",facilityId,"studentId",studentId));
                tx.lock();
                return tx.checkedAsset(tx.one(tx.rows("""
                        SELECT a.* FROM rhv_report_evidence_intent i
                        JOIN rhv_evidence_asset a ON a.facility_id=i.facility_id AND a.student_id=i.student_id
                            AND a.device_id=i.device_id AND a.capture_id=i.capture_id
                            AND a.evidence_id=i.evidence_id AND a.content_hash=i.content_hash
                        WHERE i.facility_id=? AND i.service_date=? AND i.student_id=? AND i.report_id=?
                            AND i.report_revision=? AND i.evidence_id=? AND i.content_hash=?
                        LIMIT 2
                        """,facilityId,serviceDate,studentId,reportId,revision,evidenceId,contentHash)));
            }finally{tx.active=false;}
        }
    }
    /** Internal server job only. A public job id or a context from another datasource grants nothing. */
    public <T>T accessJob(ReportJobTransactions.Context context,Function<Transaction,T> operation){
        return accessJob(context,null,operation);
    }
    /** The report adapter validates the persisted intent before opening this transaction and again before commit. */
    <T>T accessReportIntent(ReportJobTransactions.Context context,String intentKey,Function<Transaction,T> operation){
        require(hash(intentKey));return accessJob(context,intentKey,operation);
    }
    private <T>T accessJob(ReportJobTransactions.Context context,String intentKey,Function<Transaction,T> operation){
        Objects.requireNonNull(context);Objects.requireNonNull(operation);context.requireJdbc(jdbc);context.now();
        try(var bound=new EvidenceJdbcBoundary(jdbc)){
            var tx=new Tx(context,bound,intentKey);
            try{tx.lock();T result=operation.apply(tx);tx.alive();return result;}finally{tx.active=false;}
        }
    }
    private final class Tx implements Transaction {
        final SessionBoundTransactions.Context context;final ReportJobTransactions.Context job;final EvidenceJdbcBoundary bound;final String account,facility,serviceDate,jobId,policyHash,registryVersion,intentKey;boolean active=true;
        Tx(SessionBoundTransactions.Context context,EvidenceJdbcBoundary bound){this.context=context;job=null;this.bound=bound;account=context.authorization().accountId();require(id(account));facility=null;serviceDate=null;jobId=null;policyHash=null;registryVersion=null;intentKey=null;}
        Tx(ReportJobTransactions.Context job,EvidenceJdbcBoundary bound,String intentKey){context=null;this.job=job;this.bound=bound;account=null;facility=job.facilityId();serviceDate=job.serviceDate();jobId=job.jobId();policyHash=job.policyHash();registryVersion=job.registryVersion();this.intentKey=intentKey;}
        void alive(){require(active);bound.check();if(job!=null){job.requireJdbc(jdbc);require(Objects.equals(facility,job.facilityId())&&Objects.equals(serviceDate,job.serviceDate())&&Objects.equals(jobId,job.jobId())&&Objects.equals(policyHash,job.policyHash())&&Objects.equals(registryVersion,job.registryVersion()));job.now();}else{require(member(context.action(),"observation.write","evidence.read")&&Objects.equals(account,context.authorization().accountId()));context.now();}}
        void scope(Map<String,Object> record){
            alive();require(id(record.get("facilityId"))&&id(record.get("studentId")));if(job!=null){require(Objects.equals(facility,record.get("facilityId")));return;}var grant=context.authorization().scope();
            require(grant instanceof AccessDecision.FacilityScope f&&Objects.equals(f.facilityId(),record.get("facilityId"))
                ||grant instanceof AccessDecision.StudentsScope s&&Objects.equals(s.facilityId(),record.get("facilityId"))&&s.studentIds().contains(record.get("studentId")));
        }
        List<Map<String,Object>> rows(String sql,Object...args){alive();var result=jdbc.queryForList(sql+" FOR UPDATE",args);alive();return result;}
        int update(String sql,Object...args){alive();int changed=jdbc.update(sql,args);alive();return changed;}
        Map<String,Object> one(List<Map<String,Object>> rows){require(rows.size()<=1);return rows.isEmpty()?null:rows.getFirst();}
        void lock(){var intake=rows("SELECT singleton,revision FROM rhv_intake_revision WHERE singleton=1");require(intake.size()==1&&integer(intake.getFirst(),"singleton")==1);integer(intake.getFirst(),"revision");var markers=rows("SELECT singleton FROM rhv_evidence_mutex WHERE singleton=1");require(markers.size()==1&&integer(markers.getFirst(),"singleton")==1);}
        Map<String,Object> checkedLocal(Map<String,Object> row){if(row==null)return null;var value=local(row);scope(value);return value;}
        StoredRequest checkedRequest(Map<String,Object> row){if(row==null)return null;var value=request(row);scope(value.request());return value;}
        StoredAsset checkedAsset(Map<String,Object> row){if(row==null)return null;var value=asset(row);scope(value.asset());return value;}
        Object[] identityArgs(Map<String,Object> v){var b=binding(v);return new Object[]{key(v),b.get("facilityId"),b.get("studentId"),b.get("deviceId"),b.get("captureId"),b.get("evidenceId"),b.get("contentHash")};}
        Object[] concat(Object[] a,Object...b){Object[] c=Arrays.copyOf(a,a.length+b.length);System.arraycopy(b,0,c,a.length,b.length);return c;}
        public Map<String,Object> getLocal(Map<String,Object> raw){var b=EvidenceWire.binding(raw);scope(b);var value=checkedLocal(one(rows("SELECT * FROM rhv_evidence_local WHERE binding_key=?",key(b))));if(value!=null)require(binding(value).equals(b));return value;}
        public void putLocal(Map<String,Object> raw){
            alive();require(job==null&&"observation.write".equals(context.action()));var v=EvidenceWire.local(raw);scope(v);var old=getLocal(binding(v));localHistory(old,v);
            if(old==null)require(update("INSERT INTO rhv_evidence_local (binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,state,expires_at_ms,record_json) VALUES (?,?,?,?,?,?,?,?,?,?)",concat(identityArgs(v),v.get("localState"),epoch(v.get("localExpiresAt")),encode(v)))==1);
            else if(!old.equals(v))require(update("UPDATE rhv_evidence_local SET state=?,expires_at_ms=?,record_json=? WHERE binding_key=?",v.get("localState"),epoch(v.get("localExpiresAt")),encode(v),key(v))==1);
        }
        public StoredRequest getRequest(String requestId){require(id(requestId));return checkedRequest(one(rows("SELECT * FROM rhv_evidence_request WHERE request_id=?",requestId)));}
        public StoredRequest findRequest(String deduplicationKey){require(hash(deduplicationKey));return checkedRequest(one(rows("SELECT * FROM rhv_evidence_request WHERE deduplication_key=?",deduplicationKey)));}
        public List<StoredRequest> listRequests(Map<String,Object> owner){require(keys(owner,"facilityId","studentId","deviceId")&&owner.values().stream().allMatch(com.runnershigh.service.observations.ObservationValues::id));scope(owner);return rows("SELECT * FROM rhv_evidence_request WHERE facility_id=? AND student_id=? AND device_id=? AND state NOT IN ('ready','expired') ORDER BY request_id",owner.get("facilityId"),owner.get("studentId"),owner.get("deviceId")).stream().map(this::checkedRequest).toList();}
        public void putRequest(StoredRequest value){
            Objects.requireNonNull(value);var v=value.request();scope(v);
            var old=getRequest((String)v.get("requestId"));
            if(job!=null){
                var requester=object(v.get("requesterScope"));
                boolean completesSelectedRequest=old!=null&&Objects.equals(v.get("status"),"ready")
                        &&Objects.equals(intentKey,old.deduplicationKey());
                require(Objects.equals(requester.get("kind"),"service_job")&&Objects.equals(v.get("purpose"),"report_evidence")
                        &&(Objects.equals(requester.get("jobId"),jobId)||completesSelectedRequest));
            }
            requestHistory(old,value);
            var duplicate=findRequest(value.deduplicationKey());require(duplicate==null||Objects.equals(duplicate.request().get("requestId"),v.get("requestId")));
            if(Objects.equals(v.get("status"),"ready")){var linked=getAsset((String)v.get("assetId"));require(linked!=null&&binding(linked.asset()).equals(binding(v))&&Objects.equals(v.get("capturedAt"),linked.asset().get("capturedAt"))&&Objects.equals(v.get("captureTimeTrust"),linked.asset().get("captureTimeTrust"))&&Objects.equals(v.get("mimeType"),linked.asset().get("mimeType"))&&Objects.equals(v.get("byteSize"),linked.asset().get("byteSize"))&&((List<?>)linked.asset().get("usageRefs")).contains(pick(v,"purpose","targetRef")));}
            if(old==null)require(update("INSERT INTO rhv_evidence_request (binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,request_id,deduplication_key,state,expires_at_ms,asset_id,server_retention_ms,server_policy_version,record_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",concat(identityArgs(v),v.get("requestId"),value.deduplicationKey(),v.get("status"),epoch(v.get("expiresAt")),v.get("assetId"),value.serverRetentionMs(),value.serverRetentionPolicyVersion(),encode(v)))==1);
            else if(!old.equals(value))require(update("UPDATE rhv_evidence_request SET state=?,asset_id=?,record_json=? WHERE request_id=?",v.get("status"),v.get("assetId"),encode(v),v.get("requestId"))==1);
        }
        public StoredAsset getAsset(String assetId){require(id(assetId));return checkedAsset(one(rows("SELECT * FROM rhv_evidence_asset WHERE asset_id=?",assetId)));}
        public List<StoredAsset> listAssets(Map<String,Object> raw){var b=EvidenceWire.binding(raw);scope(b);var result=rows("SELECT * FROM rhv_evidence_asset WHERE binding_key=? ORDER BY asset_id",key(b)).stream().map(this::checkedAsset).toList();for(var v:result)require(binding(v.asset()).equals(b));return result;}
        public void putAsset(StoredAsset value){
            Objects.requireNonNull(value);var v=value.asset();scope(v);var old=getAsset((String)v.get("assetId"));if(job!=null)require(old!=null);assetHistory(old,value);
            // A physical binding has one immutable receipt. Reusing it must append usage to the same asset.
            for(var other:listAssets(binding(v)))require(Objects.equals(other.asset().get("assetId"),v.get("assetId")));
            if(old==null)require(update("INSERT INTO rhv_evidence_asset (binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,asset_id,storage_key,state,expires_at_ms,record_json,blob_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",concat(identityArgs(v),v.get("assetId"),value.blob().storageKey(),v.get("storageStatus"),epoch(v.get("serverExpiresAt")),encode(v),encode(blob(value.blob()))))==1);
            else if(!old.equals(value))require(update("UPDATE rhv_evidence_asset SET state=?,record_json=?,blob_json=? WHERE asset_id=?",v.get("storageStatus"),encode(v),encode(blob(value.blob())),v.get("assetId"))==1);
        }
    }
}
