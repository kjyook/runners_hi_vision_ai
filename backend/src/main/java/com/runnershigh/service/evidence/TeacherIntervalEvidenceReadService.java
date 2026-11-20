package com.runnershigh.service.evidence;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Pre-report observation photos only. Immutable report/source-manifest authorization is a separate adapter. */
@Service
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.interval-evidence",name="enabled",havingValue="true")
public final class TeacherIntervalEvidenceReadService {
    static final String PROOF_HEADER="X-RHV-Directory-Version";
    static final class Failure extends RuntimeException {
        final int status;final String code;
        Failure(int status,String code){super(code);this.status=status;this.code=code;}
    }
    /** A read slot remains held through the synchronous HTTP response writer's completion. */
    final class Slot implements AutoCloseable {
        final long deadline=System.nanoTime()+limits.timeout().toNanos();private final AtomicBoolean closed=new AtomicBoolean();
        void check(){if(closed.get()||deadline-System.nanoTime()<=0)throw new Failure(503,"dependency_failure");}
        @Override public void close(){if(closed.compareAndSet(false,true))reads.release();}
    }
    private final SessionBoundTransactions transactions;private final StudyIntervalEvidenceService evidence;
    private final EvidenceUploadHttpPolicy limits;private final Clock clock;private final Semaphore reads;
    public TeacherIntervalEvidenceReadService(SessionBoundTransactions transactions,StudyIntervalEvidenceService evidence,EvidenceUploadHttpPolicy limits,Clock clock){
        this.transactions=Objects.requireNonNull(transactions);this.evidence=Objects.requireNonNull(evidence);this.limits=Objects.requireNonNull(limits);this.clock=Objects.requireNonNull(clock);
        // A separate read budget reuses configured numeric limits; upload permits are independent.
        reads=new Semaphore(limits.maxConcurrentUploads());
    }
    Slot admit(){return reads.tryAcquire()?new Slot():null;}
    static Map<String,Object> target(String facility,String date,String student){
        if(!id(facility)||!id(student)||date==null||!date.matches("\\d{4}-\\d{2}-\\d{2}")||!instant(date+"T00:00:00.000Z"))throw new Failure(400,"invalid_request");
        return map("facilityId",facility,"serviceDate",date,"studentId",student);
    }
    private static boolean directoryVersion(String value){return value.matches("directory-v[1-9][0-9]{0,15}")&&Long.parseLong(value.substring(11))<=MAX;}
    Map<String,Object> list(AccountPrincipal actor,HttpSession session,Map<String,Object> target,Slot slot){
        slot.check();String facility=(String)target.get("facilityId"),student=(String)target.get("studentId"),date=(String)target.get("serviceDate");
        return transactions.executeConcurrent(actor,session,"evidence.read",facility,student,ctx->{
            slot.check();var all=evidence.selections(ctx,facility,student,date);if(all.size()>3)throw new Failure(503,"dependency_failure");
            var refs=new ArrayList<Map<String,Object>>();var assets=new HashSet<String>();var physical=new HashSet<String>();
            for(var v:all){
                if(!id(v.get("assetId"))||!id(v.get("evidenceId"))||!hash(v.get("contentHash"))||!instant(v.get("capturedAt"))||!instant(v.get("expiresAt"))||compare(v.get("capturedAt"),v.get("expiresAt"))>=0
                        ||!assets.add((String)v.get("assetId"))||!physical.add(v.get("evidenceId")+":"+v.get("contentHash")))throw new Failure(503,"dependency_failure");
                refs.add(copy(pick(v,"assetId","evidenceId","contentHash","capturedAt","expiresAt")));
            }
            refs.sort(Comparator.comparing((Map<String,Object> v)->(String)v.get("capturedAt")).thenComparing(v->(String)v.get("assetId")));
            if(!directoryVersion(ctx.directoryVersion()))throw new Failure(503,"dependency_failure");
            ctx.beforeCommit(slot::check);
            return map("schemaVersion",1,"status","available","target",target,"directoryVersion",ctx.directoryVersion(),"refs",refs);
        });
    }
    Map<String,Object> read(AccountPrincipal actor,HttpSession session,Map<String,Object> target,String asset,String evidenceId,String hash,Slot slot){
        if(!id(asset)||!id(evidenceId)||!com.runnershigh.service.observations.ObservationValues.hash(hash))throw new Failure(400,"invalid_request");
        var listing=list(actor,session,target,slot);
        var refs=records(listing.get("refs")).stream().filter(r->Objects.equals(r.get("assetId"),asset)&&Objects.equals(r.get("evidenceId"),evidenceId)&&Objects.equals(r.get("contentHash"),hash)).toList();
        if(refs.size()!=1)throw new Failure(404,"not_found");var ref=refs.getFirst();
        if(ms(ref.get("expiresAt"))<=clock.instant().toEpochMilli())throw new Failure(410,"expired");
        slot.check();var result=evidence.readAsset(actor,session,(String)target.get("facilityId"),(String)target.get("studentId"),asset,evidenceId,hash);slot.check();
        if(result.get("value") instanceof EvidenceAcquisitionKernel.ReadValue photo){
            if(photo.byteSize()>limits.maxImageBytes()||!Objects.equals(photo.assetId(),asset)||!Objects.equals(photo.serverExpiresAt(),ref.get("expiresAt"))||!member(photo.mimeType(),"image/jpeg","image/png","image/webp")
                    ||!(result.get("directoryVersion") instanceof String version)||!directoryVersion(version))throw new Failure(503,"dependency_failure");
            return result;
        }
        String code=(String)result.get("code");
        if(Objects.equals(code,"expired")||ms(ref.get("expiresAt"))<=clock.instant().toEpochMilli())throw new Failure(410,"expired");
        if(Objects.equals(code,"not_found")||Objects.equals(code,"asset_unavailable"))throw new Failure(404,"not_found");
        throw new Failure(503,"dependency_failure");
    }
}
