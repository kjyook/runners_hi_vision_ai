package com.runnershigh.service.evidence;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.observations.IntervalEvidenceLineageReader;
import com.runnershigh.service.reports.SessionBoundedReportReadService;
import com.runnershigh.service.reports.bounded.BoundedReportRecords;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Exact frozen report provenance intersected with sparse successful assets, never latest day photos. */
@Service
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.interval-evidence",name="enabled",havingValue="true")
public final class ReportIntervalEvidenceReadService {
    private final SessionBoundTransactions transactions;private final SessionBoundedReportReadService reports;
    private final StudyIntervalEvidenceService evidence;private final TeacherIntervalEvidenceReadService physical;private final Clock clock;private final IntervalEvidenceLineageReader lineage;
    public ReportIntervalEvidenceReadService(SessionBoundTransactions transactions,SessionBoundedReportReadService reports,
            StudyIntervalEvidenceService evidence,TeacherIntervalEvidenceReadService physical,Clock clock,IntervalEvidenceLineageReader lineage){
        this.transactions=Objects.requireNonNull(transactions);this.reports=Objects.requireNonNull(reports);this.evidence=Objects.requireNonNull(evidence);this.physical=Objects.requireNonNull(physical);this.clock=Objects.requireNonNull(clock);this.lineage=Objects.requireNonNull(lineage);
    }
    static Map<String,Object> target(Object raw){try{return BoundedReportRecords.target(raw);}catch(RuntimeException invalid){throw failure(400,"invalid_request");}}
    private static TeacherIntervalEvidenceReadService.Failure failure(int status,String code){return new TeacherIntervalEvidenceReadService.Failure(status,code);}
    private static void require(boolean valid){if(!valid)throw failure(503,"dependency_failure");}
    private static String s(Map<String,Object> value,String key){return (String)value.get(key);}
    private Map<String,Object> document(AccountPrincipal actor,HttpSession session,Map<String,Object> target,TeacherIntervalEvidenceReadService.Slot slot){
        slot.check();
        // This dispatcher invokes MysqlBoundedReportQueries.detail with a genuine current report.read context.
        // It loads one bounded immutable student payload, not a facility bundle or current interval history.
        var result=reports.detail(actor,session,s(target,"facilityId"),s(target,"serviceDate"),s(target,"studentId"),s(target,"reportId"),countValue(target.get("revision")));
        slot.check();switch(s(result,"status")){
            case "available" -> {if(!canonical(target).equals(canonical(result.get("target"))))throw failure(404,"not_found");return object(result.get("document"));}
            case "invalid_request" -> throw failure(400,"invalid_request");
            case "forbidden" -> throw failure(Objects.equals(result.get("reason"),"unauthenticated")?401:403,Objects.equals(result.get("reason"),"unauthenticated")?"unauthenticated":"forbidden");
            case "not_found","legacy" -> throw failure(404,"not_found");
            default -> throw failure(503,"dependency_failure");
        }
    }
    private record Frozen(Map<String,Object> source,Map<String,Map<String,Object>> candidates){}
    private static Map<String,Frozen> frozenCandidates(Map<String,Object> document){
        var out=new HashMap<String,Frozen>();var intervals=new HashSet<Object>();if(!Objects.equals(document.get("sourceKind"),"interval-v1"))return out;
        var manifest=object(document.get("sourceManifest"));String cutoff=s(manifest,"dataCutoff");require(instant(cutoff));
        for(var source:records(manifest.get("selected"))){
            if(!Objects.equals(source.get("sourceKind"),"interval-v1"))continue;
            require(keys(source,"sourceKind","rowId","intervalId","batchId","revision","contentHash","serverPolicyHash","modelRegistryVersion","receivedAt","candidates")
                    &&count(source.get("rowId"),1)&&id(source.get("intervalId"))&&id(source.get("batchId"))&&count(source.get("revision"),1)&&hash(source.get("contentHash"))&&hash(source.get("serverPolicyHash"))&&version(source.get("modelRegistryVersion"))&&instant(source.get("receivedAt"))&&compare(source.get("receivedAt"),cutoff)<=0
                    &&source.get("candidates") instanceof List<?> list&&list.size()<=StudyIntervalWire.MAX_CANDIDATES);
            var candidates=new HashMap<String,Map<String,Object>>();var captures=new HashSet<String>();
            for(var candidate:records(source.get("candidates"))){
                require(keys(candidate,"captureId","evidenceId","contentHash","capturedAt","reason","episodeKey","mimeType","byteSize")
                        &&id(candidate.get("captureId"))&&id(candidate.get("evidenceId"))&&hash(candidate.get("contentHash"))&&instant(candidate.get("capturedAt"))&&member(candidate.get("reason"),StudyIntervalWire.REASONS)
                        &&Objects.equals(candidate.get("mimeType"),"image/jpeg")&&count(candidate.get("byteSize"),1)&&countValue(candidate.get("byteSize"))<=16777216
                        &&candidate.get("episodeKey") instanceof String episode&&!episode.isEmpty()&&episode.length()<=1024&&episode.chars().noneMatch(c->c<32||c==127)
                        &&captures.add(candidate.get("captureId")+":"+candidate.get("contentHash")));
                require(candidates.put(candidateTuple(candidate),candidate)==null);
            }
            require(intervals.add(source.get("intervalId"))&&out.put(canonical(pick(source,"intervalId","batchId","revision","contentHash")),new Frozen(source,Map.copyOf(candidates)))==null);
        }
        return out;
    }
    private static String candidateTuple(Map<String,Object> candidate){return canonical(pick(candidate,"captureId","evidenceId","contentHash","capturedAt","reason","episodeKey"));}
    Map<String,Object> list(AccountPrincipal actor,HttpSession session,Map<String,Object> rawTarget,TeacherIntervalEvidenceReadService.Slot slot){
        var target=target(rawTarget);var selected=frozenCandidates(document(actor,session,target,slot));
        return transactions.executeConcurrent(actor,session,"report.read",s(target,"facilityId"),s(target,"studentId"),ctx->{
            slot.check();var refs=new ArrayList<Map<String,Object>>();
            if(!selected.isEmpty()){
                var all=evidence.selections(ctx,s(target,"facilityId"),s(target,"studentId"),s(target,"serviceDate"));require(all.size()<=3);var assets=new HashSet<String>();var ids=new HashSet<String>();
                var admitted=new HashSet<String>();var proofs=new ArrayList<IntervalEvidenceLineageReader.Proof>();var byInterval=new HashMap<Object,Frozen>();selected.values().forEach(value->byInterval.put(value.source().get("intervalId"),value));
                for(var value:all){String tuple=candidateTuple(value);var source=object(value.get("source"));var exact=selected.get(canonical(source));
                    if(exact!=null&&exact.candidates().containsKey(tuple)){admitted.add(s(value,"assetId"));continue;}
                    var frozen=byInterval.get(source.get("intervalId"));
                    if(frozen!=null&&countValue(source.get("revision"))<countValue(frozen.source().get("revision"))&&frozen.candidates().containsKey(tuple))proofs.add(new IntervalEvidenceLineageReader.Proof(value,frozen.source(),frozen.candidates().get(tuple)));
                }
                // Exact candidate identity alone cannot turn unrelated or newer day photos into report evidence.
                admitted.addAll(lineage.compatible(ctx,target,proofs));
                for(var value:all){if(!admitted.contains(s(value,"assetId")))continue;
                    require(id(value.get("assetId"))&&id(value.get("evidenceId"))&&hash(value.get("contentHash"))&&instant(value.get("capturedAt"))&&instant(value.get("expiresAt"))&&compare(value.get("capturedAt"),value.get("expiresAt"))<0&&assets.add(s(value,"assetId"))&&ids.add(value.get("evidenceId")+":"+value.get("contentHash")));
                    refs.add(copy(pick(value,"assetId","evidenceId","contentHash","capturedAt","expiresAt")));
                }
            }
            refs.sort(Comparator.comparing((Map<String,Object> value)->s(value,"capturedAt")).thenComparing(value->s(value,"assetId")));
            String proof=ctx.directoryVersion();require(proof.matches("directory-v[1-9][0-9]{0,15}")&&Long.parseLong(proof.substring(11))<=MAX);ctx.beforeCommit(slot::check);
            return map("schemaVersion",1,"status","available","target",target,"directoryVersion",proof,"refs",refs);
        });
    }
    Map<String,Object> read(AccountPrincipal actor,HttpSession session,Map<String,Object> rawTarget,String asset,String evidenceId,String hash,TeacherIntervalEvidenceReadService.Slot slot){
        var target=target(rawTarget);if(!id(asset)||!id(evidenceId)||!com.runnershigh.service.observations.ObservationValues.hash(hash))throw failure(400,"invalid_request");
        var listing=list(actor,session,target,slot);var ref=matching(listing,asset,evidenceId,hash);if(ref==null)throw failure(404,"not_found");
        if(ms(ref.get("expiresAt"))<=clock.instant().toEpochMilli())throw failure(410,"expired");
        var basic=TeacherIntervalEvidenceReadService.target(s(target,"facilityId"),s(target,"serviceDate"),s(target,"studentId"));
        var result=physical.read(actor,session,basic,asset,evidenceId,hash,slot);
        // Recheck the exact persisted full target and current report.read authority after file I/O too.
        var current=list(actor,session,target,slot);var confirmed=matching(current,asset,evidenceId,hash);
        if(confirmed==null||!canonical(ref).equals(canonical(confirmed)))throw failure(404,"not_found");
        if(ms(confirmed.get("expiresAt"))<=clock.instant().toEpochMilli())throw failure(410,"expired");slot.check();
        return Map.of("status","ok","directoryVersion",current.get("directoryVersion"),"value",result.get("value"));
    }
    private static Map<String,Object> matching(Map<String,Object> listing,String asset,String evidenceId,String hash){return records(listing.get("refs")).stream().filter(r->Objects.equals(r.get("assetId"),asset)&&Objects.equals(r.get("evidenceId"),evidenceId)&&Objects.equals(r.get("contentHash"),hash)).findFirst().orElse(null);}
}
