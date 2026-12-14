package com.runnershigh.service.evidence;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.shared.ServiceTime;
import java.util.*;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.evidence.EvidenceMetadata.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Student/day exclusion only. Every operation uses the caller's exact current-authority transaction. */
public final class MysqlIntervalEvidenceRepository {
    public static final int MAX_SELECTIONS_PER_DAY=128; // Retry metadata bound, not a behavioral threshold.
    public record Selection(Map<String,Object> permit,String accountId,String serviceDate,String state,String assetId,String policyVersion){
        public Selection{permit=IntervalEvidenceWire.permit(permit);require(id(accountId)&&member(state,"reserved","uploading","released","succeeded")&&version(policyVersion));}
    }
    private final JdbcTemplate jdbc;
    public MysqlIntervalEvidenceRepository(JdbcTemplate jdbc){this.jdbc=Objects.requireNonNull(jdbc);}
    public <T>T access(SessionBoundTransactions.Context context,String facility,String student,Function<Tx,T> work){
        context.requireJdbc(jdbc);require(member(context.action(),"observation.write","evidence.read","report.read"));var grant=context.authorization().scope();
        require(grant instanceof AccessDecision.StudentsScope s&&s.facilityId().equals(facility)&&s.studentIds().contains(student)||grant instanceof AccessDecision.FacilityScope f&&f.facilityId().equals(facility)&&!context.action().equals("observation.write"));
        try(var bound=new EvidenceJdbcBoundary(jdbc)){var tx=new Tx(context,facility,student,bound);try{return work.apply(tx);}finally{tx.alive();tx.active=false;}}
    }
    public final class Tx {
        private final SessionBoundTransactions.Context context;private final String facility,student;private final EvidenceJdbcBoundary boundary;private boolean active=true;
        private Tx(SessionBoundTransactions.Context context,String facility,String student,EvidenceJdbcBoundary boundary){this.context=context;this.facility=facility;this.student=student;this.boundary=boundary;}
        private void alive(){require(active);context.requireJdbc(jdbc);context.now();boundary.check();}
        private void write(){alive();require(context.action().equals("observation.write"));}
        private List<Map<String,Object>> rows(String sql,Object...args){alive();var result=jdbc.queryForList(sql,args);alive();return result;}
        private void update(String sql,Object...args){write();jdbc.update(sql,args);alive();}
        private void lockDay(String day){
            write();require(day!=null&&day.matches("\\d{4}-\\d{2}-\\d{2}"));
            update("INSERT INTO rhv_interval_evidence_day(facility_id,student_id,service_date) VALUES(?,?,?) ON DUPLICATE KEY UPDATE student_id=student_id",facility,student,day);
            require(rows("SELECT student_id FROM rhv_interval_evidence_day WHERE facility_id=? AND student_id=? AND service_date=? FOR UPDATE",facility,student,day).size()==1);
        }
        private Selection decode(Map<String,Object> row){
            var p=IntervalEvidenceWire.permit(json((String)row.get("permit_json")));
            require(Objects.equals(row.get("facility_id"),facility)&&Objects.equals(row.get("student_id"),student)&&Objects.equals(p.get("facilityId"),facility)&&Objects.equals(p.get("studentId"),student));
            for(String[] pair:new String[][]{{"permit_id","permitId"},{"device_id","deviceId"},{"capture_id","captureId"},{"evidence_id","evidenceId"},{"content_hash","contentHash"},{"reason","reason"}})require(Objects.equals(row.get(pair[0]),p.get(pair[1])));
            require(n(row,"fence")==countValue(p.get("fence"))&&n(row,"expires_at_ms")==ms(p.get("expiresAt"))&&Objects.equals(row.get("episode_hash"),manifestHash(p.get("episodeKey")))&&n(row,"time_bucket")>=0);
            String state=(String)row.get("state"),asset=(String)row.get("asset_id");require(state.equals("succeeded")?id(asset):asset==null);
            return new Selection(p,(String)row.get("account_id"),(String)row.get("service_date"),state,asset,(String)row.get("policy_version"));
        }
        public Selection get(String permitId,boolean lock){require(id(permitId));var found=rows("SELECT * FROM rhv_interval_evidence_selection WHERE facility_id=? AND student_id=? AND permit_id=?"+(lock?" FOR UPDATE":""),facility,student,permitId);require(found.size()<=1);return found.isEmpty()?null:decode(found.getFirst());}
        public List<Selection> day(String day){return rows("SELECT * FROM rhv_interval_evidence_selection WHERE facility_id=? AND student_id=? AND service_date=? ORDER BY permit_id LIMIT ?",facility,student,day,MAX_SELECTIONS_PER_DAY+1).stream().map(this::decode).toList();}
        public List<Selection> expiredUploads(String day){return day(day).stream().filter(s->s.state().equals("uploading")&&ms(s.permit().get("expiresAt"))<=context.now().toEpochMilli()).toList();}
        private Selection locked(String id){var old=get(id,false);if(old==null)return null;lockDay(old.serviceDate());return get(id,true);}
        public Map<String,Object> reserve(List<IntervalEvidenceAuthority.Candidate> candidates,String evidenceId,String permitId){
            write();if(candidates.isEmpty())return IntervalEvidenceWire.unavailable("candidate_unavailable");String day=candidates.getFirst().serviceDate();lockDay(day);var all=day(day);require(all.size()<=MAX_SELECTIONS_PER_DAY);
            for(var old:all)if(old.state().equals("reserved")&&ms(old.permit().get("expiresAt"))<=context.now().toEpochMilli())update("UPDATE rhv_interval_evidence_selection SET state='released' WHERE permit_id=? AND state='reserved' AND fence=?",old.permit().get("permitId"),old.permit().get("fence"));
            all=day(day);var requested=candidates.stream().filter(c->Objects.equals(c.value().get("evidenceId"),evidenceId)).findFirst().orElse(null);if(requested==null)return IntervalEvidenceWire.unavailable("candidate_unavailable");
            var same=all.stream().filter(s->Objects.equals(s.permit().get("captureId"),requested.value().get("captureId"))).findFirst().orElse(null);
            if(same!=null){if(!pick(same.permit(),"deviceId","captureId","evidenceId","contentHash","capturedAt","mimeType","byteSize").equals(pick(requested.value(),"deviceId","captureId","evidenceId","contentHash","capturedAt","mimeType","byteSize")))return map("status","rejected","reason","identity_conflict");
                if(!same.accountId().equals(context.authorization().accountId()))return map("status","rejected","reason","identity_conflict");
                if(same.state().equals("succeeded"))return stored(same);
                if(same.state().equals("reserved"))return map("status","permitted","permit",same.permit());
                if(same.state().equals("uploading"))return IntervalEvidenceWire.unavailable("receipt_pending");
            }
            var active=all.stream().filter(s->!s.state().equals("released")).toList();
            if(active.size()>=3)return IntervalEvidenceWire.unavailable("quota_full");
            if(active.stream().anyMatch(s->Objects.equals(s.permit().get("episodeKey"),requested.value().get("episodeKey"))))return IntervalEvidenceWire.unavailable("episode_selected");
            var reasons=active.stream().map(s->s.permit().get("reason")).toList();var buckets=active.stream().map(s->bucket(s.permit())).toList();
            // Released fences are availability rounds, so a failed file yields to less-attempted alternatives.
            // Equal rounds retain reason/time priority; released candidates remain retryable, never terminal.
            var releasedRounds=new HashMap<Object,Long>();for(var previous:all)if(previous.state().equals("released"))releasedRounds.put(previous.permit().get("captureId"),countValue(previous.permit().get("fence")));
            var eligible=candidates.stream().filter(c->active.stream().noneMatch(s->Objects.equals(s.permit().get("episodeKey"),c.value().get("episodeKey")))).sorted(Comparator.comparingLong((IntervalEvidenceAuthority.Candidate c)->releasedRounds.getOrDefault(c.value().get("captureId"),0L)).thenComparingInt(c->reasons.contains(c.value().get("reason"))?1:0).thenComparingInt(c->buckets.contains(c.timeBucket())?1:0).thenComparing(c->(String)c.value().get("capturedAt")).thenComparing(c->(String)c.value().get("evidenceId"))).toList();
            if(eligible.isEmpty()||!Objects.equals(eligible.getFirst().value().get("evidenceId"),evidenceId))return IntervalEvidenceWire.unavailable("other_candidate_preferred");
            if(same==null&&all.size()>=MAX_SELECTIONS_PER_DAY)return IntervalEvidenceWire.unavailable("quota_full");
            var requestedAt = context.now();
            var p = new LinkedHashMap<>(requested.value());
            p.putAll(map("schemaVersion", 1, "permitId", same == null ? permitId : same.permit().get("permitId"),
                    "fence", same == null ? 1 : countValue(same.permit().get("fence")) + 1,
                    "source", requested.source(), "requestedAt", ServiceTime.format(requestedAt),
                    "expiresAt", ServiceTime.format(requestedAt.plusMillis(IntervalEvidenceWire.RESERVATION_MS))));
            var permit=IntervalEvidenceWire.permit(p);String account=context.authorization().accountId();
            if(same==null)update("INSERT INTO rhv_interval_evidence_selection(permit_id,facility_id,student_id,device_id,account_id,service_date,capture_id,evidence_id,content_hash,episode_hash,reason,time_bucket,fence,expires_at_ms,state,asset_id,permit_json,policy_version) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,'reserved',NULL,?,?)",permit.get("permitId"),facility,student,permit.get("deviceId"),account,day,permit.get("captureId"),permit.get("evidenceId"),permit.get("contentHash"),manifestHash(permit.get("episodeKey")),permit.get("reason"),requested.timeBucket(),permit.get("fence"),ms(permit.get("expiresAt")),encode(permit),requested.policyVersion());
            else update("UPDATE rhv_interval_evidence_selection SET state='reserved',fence=?,expires_at_ms=?,permit_json=?,episode_hash=?,reason=?,time_bucket=?,policy_version=? WHERE permit_id=? AND state='released'",permit.get("fence"),ms(permit.get("expiresAt")),encode(permit),manifestHash(permit.get("episodeKey")),permit.get("reason"),requested.timeBucket(),requested.policyVersion(),permit.get("permitId"));
            return map("status","permitted","permit",permit);
        }
        private long bucket(Map<String,Object> permit){var rows=rows("SELECT time_bucket FROM rhv_interval_evidence_selection WHERE permit_id=?",permit.get("permitId"));require(rows.size()==1);return n(rows.getFirst(),"time_bucket");}
        public Selection owned(Map<String,Object> command,boolean lock){var v=lock?locked((String)command.get("permitId")):get((String)command.get("permitId"),false);if(v==null||!v.accountId().equals(context.authorization().accountId())||!pick(v.permit(),"facilityId","studentId","deviceId").equals(command.get("scope"))||countValue(v.permit().get("fence"))!=countValue(command.get("fence")))return null;return v;}
        public Map<String,Object> receipt(Map<String,Object> command){var v=owned(command,false);if(v==null)return map("status","rejected","reason","identity_conflict");return v.state().equals("succeeded")?stored(v):IntervalEvidenceWire.unavailable(v.state().equals("released")||ms(v.permit().get("expiresAt"))<=context.now().toEpochMilli()?"permit_expired":"receipt_pending");}
        public Selection begin(Map<String,Object> command){var v=owned(command,true);if(v==null||!v.state().equals("reserved")||ms(v.permit().get("expiresAt"))<=context.now().toEpochMilli())return null;update("UPDATE rhv_interval_evidence_selection SET state='uploading' WHERE permit_id=? AND fence=? AND state='reserved'",v.permit().get("permitId"),v.permit().get("fence"));return get((String)v.permit().get("permitId"),false);}
        public Map<String,Object> release(Map<String,Object> command){var v=owned(command,true);if(v==null)return map("status","rejected","reason","identity_conflict");if(v.state().equals("succeeded"))return stored(v);if(v.state().equals("uploading"))return IntervalEvidenceWire.unavailable("receipt_pending");update("UPDATE rhv_interval_evidence_selection SET state='released' WHERE permit_id=? AND fence=?",v.permit().get("permitId"),v.permit().get("fence"));return map("status","released");}
        /** Quota-only recovery of an exact expired unfinished fence, after outside-lock receipt inspection.
         * The current student may use a replacement device; no bytes/receipt/asset are changed here.
         * A concurrently succeeded selection or renewed fence cannot be released or refunded. */
        public boolean releaseExpiredUpload(Selection old){var v=locked((String)old.permit().get("permitId"));if(v==null||!v.equals(old)||!v.state().equals("uploading")||ms(v.permit().get("expiresAt"))>context.now().toEpochMilli())return false;update("UPDATE rhv_interval_evidence_selection SET state='released' WHERE permit_id=? AND fence=? AND state='uploading'",v.permit().get("permitId"),v.permit().get("fence"));return true;}
        public Map<String,Object> commit(Map<String,Object> command,EvidenceBlobStore.Descriptor receipt,String assetId,boolean recovery){
            var v=owned(command,true);if(v==null)return map("status","rejected","reason","identity_conflict");if(v.state().equals("succeeded"))return stored(v);
            if(!v.state().equals("uploading")||ms(receipt.storedAt())>=ms(v.permit().get("expiresAt"))||!recovery&&ms(v.permit().get("expiresAt"))<=context.now().toEpochMilli())return IntervalEvidenceWire.unavailable("permit_expired");
            var p=v.permit();require(binding(p).equals(receipt.binding())&&Objects.equals(p.get("mimeType"),receipt.mimeType())&&countValue(p.get("byteSize"))==receipt.byteSize());
            var usage=map("purpose","attention_evidence","targetRef",map("kind","episode","episodeId",manifestHash(p.get("episodeKey")),"policyVersion",v.policyVersion()));
            var a=new LinkedHashMap<>(binding(p));a.putAll(map("schemaVersion",1,"assetId",assetId,"capturedAt",p.get("capturedAt"),"captureTimeTrust","verified","mimeType",receipt.mimeType(),"byteSize",receipt.byteSize(),"storedAt",receipt.storedAt(),"serverExpiresAt",receipt.serverExpiresAt(),"serverRetentionPolicyVersion",receipt.serverRetentionPolicyVersion(),"storageStatus",receipt.state().equals("deleted")?"deleted":ms(receipt.serverExpiresAt())<=context.now().toEpochMilli()?"expired":"available","usageRefs",List.of(usage)));
            var old=assetForBinding(binding(p));var next=new EvidenceRepository.StoredAsset(a,receipt);assetHistory(old,next);require(old==null||old.equals(next));
            if(old==null)update("INSERT INTO rhv_evidence_asset(binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,asset_id,storage_key,state,expires_at_ms,record_json,blob_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",key(a),facility,student,a.get("deviceId"),a.get("captureId"),a.get("evidenceId"),a.get("contentHash"),assetId,receipt.storageKey(),a.get("storageStatus"),ms(receipt.serverExpiresAt()),encode(a),encode(blob(receipt)));
            update("UPDATE rhv_interval_evidence_selection SET state='succeeded',asset_id=? WHERE permit_id=? AND fence=? AND state='uploading'",assetId,p.get("permitId"),p.get("fence"));
            if(!recovery)context.beforeCommit(()->{context.requireJdbc(jdbc);require(context.now().toEpochMilli()<ms(p.get("expiresAt")));});
            return stored(get((String)p.get("permitId"),false));
        }
        private EvidenceRepository.StoredAsset assetForBinding(Map<String,Object> binding){var found=rows("SELECT * FROM rhv_evidence_asset WHERE binding_key=? FOR UPDATE",key(binding));require(found.size()<=1);return found.isEmpty()?null:asset(found.getFirst());}
        public EvidenceRepository.StoredAsset selectedAsset(String assetId,String evidenceId,String hash){
            require(id(assetId)&&id(evidenceId)&&hash(hash));var found=rows("SELECT s.* FROM rhv_interval_evidence_selection s WHERE s.facility_id=? AND s.student_id=? AND s.asset_id=? AND s.evidence_id=? AND s.content_hash=? AND s.state='succeeded' LIMIT 2",facility,student,assetId,evidenceId,hash);if(found.isEmpty())return null;require(found.size()==1);var selected=decode(found.getFirst());var assets=rows("SELECT * FROM rhv_evidence_asset WHERE asset_id=?",assetId);require(assets.size()==1);var value=asset(assets.getFirst());require(binding(selected.permit()).equals(binding(value.asset())));return value;
        }
        private Map<String,Object> stored(Selection selection){var a=selectedAsset(selection.assetId(),(String)selection.permit().get("evidenceId"),(String)selection.permit().get("contentHash"));require(a!=null);return map("status","stored","ack",map("permitId",selection.permit().get("permitId"),"assetId",selection.assetId(),"evidenceId",selection.permit().get("evidenceId"),"contentHash",selection.permit().get("contentHash"),"storedAt",a.asset().get("storedAt"),"serverExpiresAt",a.asset().get("serverExpiresAt")));}
    }
    private static long n(Map<String,Object> row,String key){require(count(row.get(key),0));return countValue(row.get(key));}
}
