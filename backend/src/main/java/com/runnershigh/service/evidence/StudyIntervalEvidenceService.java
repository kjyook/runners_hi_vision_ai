package com.runnershigh.service.evidence;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.observations.StudyIntervalPolicyRegistry;
import jakarta.servlet.http.HttpSession;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Function;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.evidence.IntervalEvidenceWire.*;

/** ACK-independent sparse photo workflow. No file I/O or byte hashing runs while a DB lock is held. */
public final class StudyIntervalEvidenceService {
    private final SessionBoundTransactions transactions;private final DeviceService devices;private final MysqlStudyIntervalRepository intervals;
    private final MysqlIntervalEvidenceRepository store;private final StudyIntervalPolicyRegistry registry;private final EvidenceBlobStore blobs;
    private final com.runnershigh.service.observations.IntervalEvidenceSourceReader sourceReader;
    private final int maxBytes;private final String retentionVersion;
    public StudyIntervalEvidenceService(SessionBoundTransactions transactions,DeviceService devices,MysqlStudyIntervalRepository intervals,
            MysqlIntervalEvidenceRepository store,StudyIntervalPolicyRegistry registry,EvidenceBlobStore blobs,com.runnershigh.service.observations.IntervalEvidenceSourceReader sourceReader,int maxBytes,String retentionVersion){
        this.transactions=transactions;this.devices=devices;this.intervals=intervals;this.store=store;this.registry=registry;this.blobs=blobs;
        if(maxBytes<1||maxBytes>16777216||!version(retentionVersion))throw new IllegalArgumentException("interval_evidence_policy");this.sourceReader=Objects.requireNonNull(sourceReader);this.maxBytes=maxBytes;this.retentionVersion=retentionVersion;
    }
    private <T>T student(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object> scope,Function<SessionBoundTransactions.Context,T> work){
        return transactions.executeConcurrent(actor,session,"observation.write",s(scope,"facilityId"),s(scope,"studentId"),ctx->{devices.authorizeObservation(ctx,s(scope,"facilityId"),s(scope,"studentId"),s(scope,"deviceId"),proof);return work.apply(ctx);});
    }
    private <T>T metadata(SessionBoundTransactions.Context ctx,Map<String,Object> scope,Function<MysqlIntervalEvidenceRepository.Tx,T> work){return store.access(ctx,s(scope,"facilityId"),s(scope,"studentId"),work);}
    public Map<String,Object> select(AccountPrincipal actor,HttpSession session,String proof,Object raw){
        var input=selection(raw);var scope=object(input.get("scope"));var source=object(input.get("source"));
        // No file inspection occurs inside the current-authority transaction.
        var snapshot=student(actor,session,proof,scope,ctx->{var found=find(ctx,scope,source);if(found==null)return List.<MysqlIntervalEvidenceRepository.Selection>of();return metadata(ctx,scope,tx->tx.expiredUploads((String)object(found.selected().body().get("period")).get("serviceDate")));});
        for(var expired:snapshot){var receipt=blobs.inspect(binding(expired.permit()));
            boolean originalDevice=pick(expired.permit(),"facilityId","studentId","deviceId").equals(scope);
            if(originalDevice&&receipt!=null&&ms(receipt.storedAt())<ms(expired.permit().get("expiresAt")))
                recover(actor,session,proof,scope,expired,receipt);
            else {
                // A replacement device may release the expired, still-uncommitted original fence.
                // A durable orphan is not a failed file: preserve its first receipt and seven-day clock.
                // Fresh current-student/device authority and an exact locked snapshot are required again.
                student(actor,session,proof,scope,ctx->metadata(ctx,scope,tx->tx.releaseExpiredUpload(expired)));
            }
        }
        return student(actor,session,proof,scope,ctx->{var found=find(ctx,scope,source);if(found==null)return unavailable("source_unavailable");var entry=found.entry();
            var candidates=IntervalEvidenceAuthority.candidates(found.all(),source,scope,entry).stream().filter(c->countValue(c.value().get("byteSize"))<=maxBytes&&ms(c.value().get("capturedAt"))+EvidenceBlobStore.SEVEN_DAYS_MS>ctx.now().toEpochMilli()).toList();
            return metadata(ctx,scope,tx->tx.reserve(candidates,s(input,"evidenceId"),UUID.randomUUID().toString()));});
    }
    private record SourceSet(MysqlStudyIntervalRepository.Stored selected,List<MysqlStudyIntervalRepository.Stored> all,StudyIntervalPolicyRegistry.Entry entry){}
    private SourceSet find(SessionBoundTransactions.Context ctx,Map<String,Object> scope,Map<String,Object> source){
        var period=sourceReader.period(ctx,scope,source);if(period==null)return null;
        var entry=registry.forPeriod(period);if(entry==null)return null;
        var all=intervals.latest(ctx,entry.report().period(),s(scope,"studentId"));
        var selected=all.stream().filter(v->Objects.equals(v.body().get("intervalId"),source.get("intervalId"))&&Objects.equals(v.body().get("batchId"),source.get("batchId"))&&countValue(v.body().get("revision"))==countValue(source.get("revision"))&&Objects.equals(v.contentHash(),source.get("contentHash"))).findFirst().orElse(null);
        return selected==null?null:new SourceSet(selected,all,entry);
    }
    public Map<String,Object> receipt(AccountPrincipal actor,HttpSession session,String proof,Object raw){var input=command(raw);var scope=object(input.get("scope"));
        var old=student(actor,session,proof,scope,ctx->metadata(ctx,scope,tx->tx.owned(input,false)));
        if(old!=null&&old.state().equals("uploading")){var receipt=blobs.inspect(binding(old.permit()));if(receipt!=null&&ms(receipt.storedAt())<ms(old.permit().get("expiresAt")))return recover(actor,session,proof,scope,old,receipt);}
        return student(actor,session,proof,scope,ctx->metadata(ctx,scope,tx->tx.receipt(input)));
    }
    public Map<String,Object> release(AccountPrincipal actor,HttpSession session,String proof,Object raw){var input=command(raw);var scope=object(input.get("scope"));return student(actor,session,proof,scope,ctx->metadata(ctx,scope,tx->tx.release(input)));}
    /** Admission is called before the servlet accesses the binary stream. It does not consume a lease yet. */
    public Map<String,Object> authorizeUpload(AccountPrincipal actor,HttpSession session,String proof,Object raw){var input=command(raw);var scope=object(input.get("scope"));return student(actor,session,proof,scope,ctx->metadata(ctx,scope,tx->{var v=tx.owned(input,false);if(v==null)return map("status","rejected","reason","identity_conflict");if(v.state().equals("succeeded"))return tx.receipt(input);if(!v.state().equals("reserved")||ms(v.permit().get("expiresAt"))<=ctx.now().toEpochMilli())return unavailable("permit_expired");return map("status","permitted","permit",v.permit());}));}
    public Map<String,Object> upload(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object> permit,byte[] input){
        permit=IntervalEvidenceWire.permit(permit);var scope=pick(permit,"facilityId","studentId","deviceId");var command=commandFor(permit);byte[] bytes=input.clone();
        if(bytes.length!=countValue(permit.get("byteSize"))||bytes.length>maxBytes||!EvidenceImages.matches(bytes,s(permit,"mimeType"))||!digest(bytes).equals(permit.get("contentHash")))return map("status","rejected","reason","invalid_payload");
        var started=student(actor,session,proof,scope,ctx->metadata(ctx,scope,tx->tx.begin(command)));if(started==null)return receipt(actor,session,proof,command);
        final EvidenceBlobStore.Descriptor stored;
        try{stored=blobs.put(binding(started.permit()),s(started.permit(),"mimeType"),bytes,retentionVersion,EvidenceBlobStore.SEVEN_DAYS_MS);}
        catch(RuntimeException uncertain){return map("status","retryable_error","reason","dependency_failure");}
        // A failed final authorization leaves an uncertain charged reservation, never an unsafe ACK or immediate refund.
        return student(actor,session,proof,scope,ctx->metadata(ctx,scope,tx->tx.commit(command,stored,assetId(started.permit()),false)));
    }
    private Map<String,Object> recover(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object> scope,MysqlIntervalEvidenceRepository.Selection old,EvidenceBlobStore.Descriptor receipt){
        return student(actor,session,proof,scope,ctx->metadata(ctx,scope,tx->tx.commit(commandFor(old.permit()),receipt,assetId(old.permit()),true)));
    }
    /** Single physical asset read boundary for pre-report observations and exact immutable report adapters.
     * An exact-report caller must first verify its own persisted report/source reference. */
    public Map<String,Object> readAsset(AccountPrincipal actor,HttpSession session,String facility,String student,String assetId,String evidenceId,String contentHash){
        if(!id(facility)||!id(student)||!id(assetId)||!id(evidenceId)||!hash(contentHash))return map("code","invalid_request");
        var selected=transactions.executeConcurrent(actor,session,"evidence.read",facility,student,ctx->store.access(ctx,facility,student,tx->tx.selectedAsset(assetId,evidenceId,contentHash)));
        if(selected==null)return map("code","not_found");if(countValue(selected.asset().get("byteSize"))>maxBytes)return map("code","dependency_failure");if(!Objects.equals(selected.asset().get("storageStatus"),"available"))return map("code","asset_unavailable");
        try(var lease=blobs.open(selected.blob())){
            var bytes=lease.bytes();if(!digest(bytes).equals(contentHash)||!EvidenceImages.matches(bytes,(String)selected.asset().get("mimeType"))||bytes.length!=countValue(selected.asset().get("byteSize")))return map("code","asset_unavailable");
            lease.verify();
            return transactions.executeConcurrent(actor,session,"evidence.read",facility,student,ctx->store.access(ctx,facility,student,tx->{var current=tx.selectedAsset(assetId,evidenceId,contentHash);if(current==null||!current.equals(selected)||ms(current.asset().get("serverExpiresAt"))<=ctx.now().toEpochMilli())return map("code","asset_unavailable");ctx.beforeCommit(()->{if(ms(current.asset().get("serverExpiresAt"))<=ctx.now().toEpochMilli())throw new EvidenceBlobStore.Failure("expired");});return Map.of("status","ok","directoryVersion",ctx.directoryVersion(),"value",new EvidenceAcquisitionKernel.ReadValue(assetId,(String)current.asset().get("mimeType"),bytes.length,(String)current.asset().get("serverExpiresAt"),bytes));}));
        }catch(EvidenceBlobStore.Failure unavailable){return map("code",switch(unavailable.code()){case "expired"->"expired";case "busy","storage_unavailable","resource_limit"->"dependency_failure";default->"asset_unavailable";});}
    }
    /** Sparse accepted references; does not create report intents or mutate published facts. */
    public List<Map<String,Object>> selections(SessionBoundTransactions.Context ctx,String facility,String student,String date){
        return store.access(ctx,facility,student,tx->tx.day(date).stream().filter(v->v.state().equals("succeeded")).map(v->{
            var asset=tx.selectedAsset(v.assetId(),s(v.permit(),"evidenceId"),s(v.permit(),"contentHash"));EvidenceMetadata.require(asset!=null);
            return map("assetId",v.assetId(),"source",v.permit().get("source"),"evidenceId",v.permit().get("evidenceId"),"captureId",v.permit().get("captureId"),"deviceId",v.permit().get("deviceId"),"contentHash",v.permit().get("contentHash"),"capturedAt",v.permit().get("capturedAt"),"episodeKey",v.permit().get("episodeKey"),"reason",v.permit().get("reason"),"expiresAt",asset.asset().get("serverExpiresAt"));
        }).toList());
    }
    public static Map<String,Object> commandFor(Map<String,Object> permit){return map("schemaVersion",1,"scope",pick(permit,"facilityId","studentId","deviceId"),"permitId",permit.get("permitId"),"fence",permit.get("fence"));}
    private static String assetId(Map<String,Object> permit){return manifestHash(binding(permit));}
    private static String digest(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException("dependency_failure");}}
    private static String s(Map<String,Object> value,String key){return (String)value.get(key);}
}
