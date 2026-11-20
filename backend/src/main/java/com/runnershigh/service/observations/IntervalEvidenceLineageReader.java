package com.runnershigh.service.observations;

import com.runnershigh.service.evidence.LegacyPhotoTransferFixtureOnly;
import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.evidence.IntervalEvidenceWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Bounded historical proof for reusing an older successful photo in one exact frozen interval revision.
 * No latest/day scan, writes, new authority, duplicate codec or mutable receipt/retention is involved. */
@Component
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.interval-evidence",name="enabled",havingValue="true")
public final class IntervalEvidenceLineageReader {
    public record Proof(Map<String,Object> selection,Map<String,Object> frozenSource,Map<String,Object> candidate) {
        public Proof {selection=copy(selection);frozenSource=copy(frozenSource);candidate=copy(candidate);}
    }
    private final JdbcTemplate jdbc;private final int maxRows,maxRevisions;private final long maxBytes;
    public IntervalEvidenceLineageReader(JdbcTemplate jdbc,@Value("${rhv.study-intervals.max-read-rows}")int rows,
            @Value("${rhv.study-intervals.max-read-bytes}")long bytes,@Value("${rhv.study-intervals.max-revisions-per-interval}")int revisions){
        if(rows<1||rows==Integer.MAX_VALUE||bytes<1||bytes>MAX||revisions<1)throw new IllegalArgumentException("interval_evidence_lineage_limits");
        this.jdbc=Objects.requireNonNull(jdbc);maxRows=rows;maxBytes=bytes;maxRevisions=revisions;
    }
    private static void require(boolean valid){if(!valid)throw new IllegalStateException("interval_evidence_lineage_unavailable");}
    private static void capacity(boolean valid){if(!valid)throw new IllegalStateException("interval_evidence_lineage_capacity_exceeded");}
    private static long n(Map<String,Object> row,String key){require(count(row.get(key),0));return countValue(row.get(key));}
    private static String s(Map<String,Object> row,String key){return (String)row.get(key);}
    private static String tuple(Map<String,Object> candidate){return canonical(pick(candidate,"captureId","evidenceId","contentHash","capturedAt","reason","episodeKey","mimeType","byteSize"));}
    private static String identity(Map<String,Object> batch){return manifestHash(pick(batch,"scope","period","window","policy","clock"));}
    private static String locator(Map<String,Object> row){return canonical(map("intervalId",row.get("interval_id"),"revision",row.get("interval_revision"),"batchId",row.get("batch_id"),"contentHash",row.get("content_hash")));}
    private record Range(String interval,long from,long to,Map<String,Object> frozen){}
    public Set<String> compatible(SessionBoundTransactions.Context ctx,Map<String,Object> target,List<Proof> proofs){
        ctx.requireJdbc(jdbc);require(ctx.action().equals("report.read"));var grant=ctx.authorization().scope();
        require(grant instanceof AccessDecision.StudentsScope students&&students.facilityId().equals(target.get("facilityId"))&&students.studentIds().contains(target.get("studentId"))
                ||grant instanceof AccessDecision.FacilityScope facility&&facility.facilityId().equals(target.get("facilityId")));
        capacity(proofs.size()<=3);if(proofs.isEmpty())return Set.of();
        try(var boundary=ObservationJdbcBoundary.capture(jdbc)){try{
            var ranges=new LinkedHashMap<String,Range>();
            for(var proof:proofs){var original=IntervalEvidenceWire.source(object(proof.selection().get("source")));var frozen=proof.frozenSource();String interval=s(original,"intervalId");long from=countValue(original.get("revision")),to=countValue(frozen.get("revision"));
                require(interval.equals(frozen.get("intervalId"))&&from<to&&id(proof.selection().get("assetId"))&&id(proof.selection().get("deviceId")));capacity(to-from+1<=maxRevisions);
                var prior=ranges.get(interval);if(prior!=null){require(canonical(prior.frozen()).equals(canonical(frozen)));from=Math.min(from,prior.from());}
                ranges.put(interval,new Range(interval,from,to,frozen));
            }
            long expected=0;for(var range:ranges.values()){capacity(range.to()-range.from()+1<=maxRevisions);expected+=range.to()-range.from()+1;}capacity(expected<=maxRows);
            // Exactly three bounded queries at most: roots, all metadata, then all admitted payloads.
            var roots=jdbc.queryForList("SELECT * FROM rhv_study_interval_root WHERE interval_id IN ("+String.join(",",Collections.nCopies(ranges.size(),"?"))+") LIMIT 4",ranges.keySet().toArray());require(roots.size()==ranges.size());var rootById=new HashMap<String,Map<String,Object>>();
            for(var root:roots){String interval=s(root,"interval_id");var range=ranges.get(interval);require(range!=null&&Objects.equals(root.get("facility_id"),target.get("facilityId"))&&Objects.equals(root.get("student_id"),target.get("studentId"))&&Objects.equals(root.get("service_date"),target.get("serviceDate"))&&id(root.get("account_id"))&&id(root.get("device_id"))&&id(root.get("session_id"))&&id(root.get("capture_stream_id"))&&id(root.get("plan_id"))&&hash(root.get("identity_hash"))&&hash(root.get("latest_hash"))&&n(root,"latest_revision")>=range.to());require(rootById.put(interval,root)==null);}
            var clauses=new ArrayList<String>();var parameters=new ArrayList<Object>();
            for(var range:ranges.values()){clauses.add("(interval_id=? AND interval_revision BETWEEN ? AND ?)");parameters.add(range.interval());parameters.add(range.from());parameters.add(range.to());}parameters.add(maxRows+1);
            var metadata=jdbc.queryForList("SELECT row_id,interval_id,interval_revision,batch_id,account_id,facility_id,student_id,device_id,capture_stream_id,service_date,window_start_ms,window_end_ms,received_at_ms,content_hash,server_policy_hash,model_registry_version,canonical_bytes,OCTET_LENGTH(packed_payload) packed_bytes FROM rhv_study_interval_revision WHERE "+String.join(" OR ",clauses)+" ORDER BY interval_id,interval_revision LIMIT ?",parameters.toArray());
            capacity(metadata.size()<=maxRows);require(metadata.size()==expected);long bytes=0;var byId=new LinkedHashMap<Long,Map<String,Object>>();var byRevision=new HashMap<String,Map<Long,Map<String,Object>>>();
            for(var row:metadata){var root=rootById.get(s(row,"interval_id"));require(root!=null&&n(row,"row_id")>0&&n(row,"interval_revision")>0&&id(row.get("batch_id"))&&hash(row.get("content_hash"))&&hash(row.get("server_policy_hash"))&&version(row.get("model_registry_version")));
                for(String field:List.of("account_id","facility_id","student_id","device_id","capture_stream_id","service_date","window_start_ms","window_end_ms"))require(Objects.equals(root.get(field),row.get(field)));
                long canonicalBytes=n(row,"canonical_bytes"),packed=n(row,"packed_bytes");capacity(canonicalBytes>=1&&canonicalBytes<=StudyIntervalWire.MAX_BYTES&&packed>=1&&packed<=StudyIntervalWire.MAX_BYTES+1024);bytes=Math.addExact(bytes,canonicalBytes+packed);capacity(bytes<=maxBytes);
                require(byId.put(n(row,"row_id"),row)==null);require(byRevision.computeIfAbsent(s(row,"interval_id"),ignored->new LinkedHashMap<>()).put(n(row,"interval_revision"),row)==null);
            }
            for(var range:ranges.values()){var revisions=byRevision.get(range.interval());long priorId=-1,priorAt=-1;
                for(long revision=range.from();revision<=range.to();revision++){var row=revisions.get(revision);require(row!=null&&n(row,"row_id")>priorId&&n(row,"received_at_ms")>=priorAt);priorId=n(row,"row_id");priorAt=n(row,"received_at_ms");}
                var frozen=revisions.get(range.to());require(locator(frozen).equals(canonical(pick(range.frozen(),"intervalId","revision","batchId","contentHash")))&&n(frozen,"row_id")==countValue(range.frozen().get("rowId"))&&n(frozen,"received_at_ms")==ms(range.frozen().get("receivedAt"))&&Objects.equals(frozen.get("server_policy_hash"),range.frozen().get("serverPolicyHash"))&&Objects.equals(frozen.get("model_registry_version"),range.frozen().get("modelRegistryVersion")));
            }
            for(var proof:proofs){var source=object(proof.selection().get("source"));var root=rootById.get(s(source,"intervalId"));var original=byRevision.get(s(source,"intervalId")).get(countValue(source.get("revision")));require(original!=null&&locator(original).equals(canonical(source))&&Objects.equals(root.get("device_id"),proof.selection().get("deviceId")));}
            ctx.requireJdbc(jdbc);boundary.check();
            // No packed body is fetched until the aggregate metadata budget for every range passes.
            var payloads=jdbc.queryForList("SELECT row_id,canonical_bytes,content_hash,packed_payload FROM rhv_study_interval_revision WHERE row_id IN ("+String.join(",",Collections.nCopies(byId.size(),"?"))+") ORDER BY row_id",byId.keySet().toArray());require(payloads.size()==byId.size());var bodies=new HashMap<Long,Map<String,Object>>();
            for(var payload:payloads){long rowId=n(payload,"row_id");var row=byId.get(rowId);require(row!=null&&n(payload,"canonical_bytes")==n(row,"canonical_bytes")&&Objects.equals(payload.get("content_hash"),row.get("content_hash"))&&payload.get("packed_payload") instanceof byte[]);
                byte[] packed=(byte[])payload.get("packed_payload");require(packed.length==n(row,"packed_bytes"));var body=StudyIntervalWire.batch(StudyIntervalPayload.unpack(packed,(int)n(row,"canonical_bytes"),StudyIntervalWire.MAX_BYTES,s(row,"content_hash")));var root=rootById.get(s(row,"interval_id"));var scope=object(body.get("scope"));var period=object(body.get("period"));var window=object(body.get("window"));
                require(Objects.equals(body.get("intervalId"),row.get("interval_id"))&&Objects.equals(body.get("batchId"),row.get("batch_id"))&&countValue(body.get("revision"))==n(row,"interval_revision")&&identity(body).equals(root.get("identity_hash")));
                for(var field:Map.of("facilityId","facility_id","studentId","student_id","deviceId","device_id","sessionId","session_id","captureStreamId","capture_stream_id","planId","plan_id").entrySet())require(Objects.equals(scope.get(field.getKey()),root.get(field.getValue())));
                require(Objects.equals(period.get("serviceDate"),target.get("serviceDate"))&&Objects.equals(period.get("facilityId"),target.get("facilityId"))&&ms(window.get("start"))==n(root,"window_start_ms")&&ms(window.get("end"))==n(root,"window_end_ms"));if(n(root,"latest_revision")==n(row,"interval_revision"))require(Objects.equals(root.get("latest_hash"),row.get("content_hash")));
                require(bodies.put(rowId,body)==null);
            }
            for(var range:ranges.values()){var revisions=byRevision.get(range.interval());String previous=null;Map<String,Object> first=null;
                for(long revision=range.from();revision<=range.to();revision++){var row=revisions.get(revision);var body=bodies.get(n(row,"row_id"));if(previous!=null)require(Objects.equals(body.get("previousRevisionHash"),previous));if(first!=null)require(canonical(first.get("scope")).equals(canonical(body.get("scope"))));else first=body;previous=s(row,"content_hash");}
                require(canonical(bodies.get(n(revisions.get(range.to()),"row_id")).get("candidates")).equals(canonical(range.frozen().get("candidates"))));
            }
            var allowed=new HashSet<String>();for(var proof:proofs){var source=object(proof.selection().get("source"));var original=byRevision.get(s(source,"intervalId")).get(countValue(source.get("revision")));var body=bodies.get(n(original,"row_id"));String candidate=tuple(proof.candidate());
                if(records(body.get("candidates")).stream().anyMatch(value->tuple(value).equals(candidate)))allowed.add(s(proof.selection(),"assetId"));
            }
            ctx.requireJdbc(jdbc);boundary.check();return Set.copyOf(allowed);
        }finally{boundary.check();}}
    }
}
