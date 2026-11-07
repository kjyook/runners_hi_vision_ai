package com.runnershigh.service.evidence;

import com.runnershigh.service.shared.ServiceTime;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.evidence.EvidenceRepository.*;

/** Decision regressions with explicitly fake authority/storage. This is not Spring/MySQL/auth integration proof. */
class EvidenceAcquisitionKernelTest {
    static final long DAYS=EvidenceBlobStore.SEVEN_DAYS_MS;
    static final Instant BASE=Instant.parse("2026-11-01T00:00:00Z");
    static String at(Instant value){return ServiceTime.format(value);}
    static Map<String,Object> edit(Map<String,Object> value,Object... pairs){var v=new LinkedHashMap<>(value);for(int i=0;i<pairs.length;i+=2)v.put((String)pairs[i],pairs[i+1]);return copy(v);}
    static Map<String,Object> value(Map<String,Object> response){assertEquals("ok",response.get("status"),response.toString());return object(response.get("value"));}
    static void no(Map<String,Object> response){assertNotEquals("ok",response.get("status"),response.toString());assertFalse(response.containsKey("value"));}
    static class MutableClock extends Clock {
        Instant current=BASE.plusSeconds(3600);
        public ZoneId getZone(){return ZoneOffset.UTC;} public Clock withZone(ZoneId ignored){return this;} public Instant instant(){return current;}
        void advance(long millis){current=current.plusMillis(millis);}
    }
    /** Package-visible fixture is reusable by the parent's actual file-store integration probe. */
    static class MemoryRepository implements EvidenceRepository,Transaction {
        Map<String,Map<String,Object>> locals=new LinkedHashMap<>();Map<String,StoredRequest> requests=new LinkedHashMap<>();Map<String,StoredAsset> assets=new LinkedHashMap<>();
        Runnable beforeAsset=()->{};boolean inside;
        static String key(Map<String,Object> binding){return EvidenceWire.binding(pick(binding,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash")).toString();}
        public <T>T transaction(Function<Transaction,T> op){assertFalse(inside,"nested transaction");var l=new LinkedHashMap<>(locals);var r=new LinkedHashMap<>(requests);var a=new LinkedHashMap<>(assets);inside=true;try{return op.apply(this);}catch(RuntimeException|AssertionError error){locals=l;requests=r;assets=a;throw error;}finally{inside=false;}}
        public Map<String,Object> getLocal(Map<String,Object>b){return locals.get(key(b));}public void putLocal(Map<String,Object>r){locals.put(key(r),r);}
        public StoredRequest getRequest(String id){return requests.get(id);}public StoredRequest findRequest(String key){return requests.values().stream().filter(r->r.deduplicationKey().equals(key)).findFirst().orElse(null);}
        public List<StoredRequest> listRequests(Map<String,Object>s){return requests.values().stream().filter(r->pick(r.request(),"facilityId","studentId","deviceId").equals(s)).toList();}public void putRequest(StoredRequest r){requests.put((String)r.request().get("requestId"),r);}
        public StoredAsset getAsset(String id){return assets.get(id);}public List<StoredAsset> listAssets(Map<String,Object>b){return assets.values().stream().filter(a->key(a.asset()).equals(key(b))).toList();}
        public void putAsset(StoredAsset a){beforeAsset.run();assets.put((String)a.asset().get("assetId"),a);}
    }
    static class FakeAuthority implements EvidenceAcquisitionKernel.Authority {
        final Fixture f;boolean student=true,teacher=true,device=true,selection=true,job=true;String trust="verified",captureId="capture";Runnable afterCapture=()->{},afterSelected=()->{};
        FakeAuthority(Fixture fixture){f=fixture;}
        void outside(){assertFalse(f.repo.inside,"authority inside metadata transaction");}
        public String access(Object credential,String action,Map<String,Object>s,String checkedAt){outside();if(action.equals("observation.write"))return student&&Objects.equals(credential,"student")?"student_account":null;return teacher&&Objects.equals(credential,"teacher")?"teacher_account":null;}
        public boolean device(Object c,Map<String,Object>s,String a,String checkedAt){outside();return device;}
        public boolean selected(Map<String,Object>b,Map<String,Object>u,String at){outside();boolean answer=selection;afterSelected.run();return answer;}
        public boolean job(Object c,String id,Map<String,Object>command,String at){outside();return job&&c==f.jobCapability;}
        public Map<String,Object> capture(Object c,String action,Map<String,Object>b,String checkedAt){outside();var result=map("submission",map("schemaVersion",1L,"captureId",captureId,"deviceId","device","captureSequence",1L,"facilityId","facility","studentId","student","sessionId","session","capturedAt",at(BASE),"captureStreamId","stream","capturePurpose","study_analysis","samplingPolicyVersion","sampling-v1","analysisScheduleVersion","schedule-v1","analysisSlotId","slot","analysisEligibility","eligible","clockSyncId","sync","clockUncertaintyMs",1L,"targetScope","assigned_study_place","imageRef",pick(f.binding,"evidenceId","contentHash")),"receivedAt",at(BASE.plusSeconds(1)),"associationStatus","matched","assignmentRevision","assignment-v1","timeTrust",trust);afterCapture.run();return result;}
    }
    static class FakeBlob implements EvidenceBlobStore {
        final Fixture f;Descriptor receipt;byte[] content;int puts;Runnable afterPut=()->{},afterBytes=()->{},onVerify=()->{};boolean missing;
        FakeBlob(Fixture fixture){f=fixture;}
        void outside(){assertFalse(f.repo.inside,"file IO inside metadata transaction");}
        public Descriptor put(Map<String,Object>b,String mime,byte[] bytes,String policy,long retention){outside();puts++;if(receipt==null){String start=at(f.clock.instant());receipt=new Descriptor("a".repeat(64),b,mime,bytes.length,start,at(f.clock.instant().plusMillis(retention)),policy,"available");content=bytes.clone();}afterPut.run();return receipt;}
        public Descriptor inspect(Map<String,Object>b){outside();return receipt;}
        void check(Descriptor expected){if(missing||receipt==null||!receipt.equals(expected))throw new Failure("missing");if(!receipt.state().equals("available")||!Instant.parse(receipt.serverExpiresAt()).isAfter(f.clock.instant()))throw new Failure("expired");}
        public ReadLease open(Descriptor d){outside();check(d);return new ReadLease(){public Descriptor descriptor(){return d;}public byte[] bytes(){outside();check(d);byte[] b=content.clone();afterBytes.run();return b;}public void verify(){outside();onVerify.run();check(d);}public void close(){outside();}};}
        public boolean deleteExpired(Descriptor d){outside();return !Instant.parse(d.serverExpiresAt()).isAfter(f.clock.instant());}
    }
    static class Fixture {
        final MutableClock clock=new MutableClock();final MemoryRepository repo=new MemoryRepository();final Object jobCapability=new Object();
        final Map<String,Object> binding;final Map<String,Object> scope;final byte[] bytes;
        Fixture(){this(new byte[]{1,2,3});}
        Fixture(byte[] actualBytes){bytes=actualBytes.clone();String hash;try{hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));}catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
            binding=map("facilityId","facility","studentId","student","deviceId","device","captureId","capture","evidenceId","photo","contentHash",hash);scope=pick(binding,"facilityId","studentId","deviceId");}

        final FakeAuthority auth=new FakeAuthority(this);final FakeBlob blob=new FakeBlob(this);int seq;
        EvidencePolicy policy=new EvidencePolicy("local-v1","server-v1",DAYS,3600000,100,List.of("image/png"));
        EvidenceAcquisitionKernel kernel=newKernel(blob);
        EvidenceAcquisitionKernel newKernel(EvidenceBlobStore store){return new EvidenceAcquisitionKernel(new EvidenceAcquisitionKernel.Ports(clock,auth,repo,store,policy,()->"item_"+(++seq)));}
        Map<String,Object> local(){var v=new LinkedHashMap<>(binding);v.putAll(map("schemaVersion",1L,"capturedAt",at(BASE),"captureTimeTrust","unverified","retentionAnchor",map("startedAt",at(BASE),"basis","device_storage","reason","unverified_capture_time"),"mimeType","image/png","byteSize",(long)bytes.length,"localState","stored","localExpiresAt",at(BASE.plusMillis(DAYS)),"lastConfirmedAt",at(BASE),"retentionPolicyVersion","local-v1"));return copy(v);}
        Map<String,Object> usage(long revision,String purpose){return map("purpose",purpose,"targetRef",map("kind","report","reportId","report","revision",revision));}
        Map<String,Object> command(String key,long rev,String purpose){return map("requestKey",key,"binding",binding,"usage",usage(rev,purpose));}
        void register(){value(kernel.registerLocal(local(),"student"));}
        Map<String,Object> create(){return value(kernel.createForTeacher(command("key",1,"teacher_evidence"),"teacher"));}
        Map<String,Object> upload(Map<String,Object>request){return kernel.upload(scope,(String)request.get("requestId"),bytes,"student");}
        Map<String,Object> ready(){register();return value(upload(create()));}
        Map<String,Object> read(Map<String,Object>ack){return kernel.read(map("binding",binding,"usage",usage(1,"teacher_evidence")),(String)ack.get("assetId"),"teacher");}
    }
    @Test void policyRequiresSevenDays(){assertThrows(IllegalArgumentException.class,()->new EvidencePolicy("local-v1","server-v1",1,10,10,List.of("image/png")));}
    @Test void policyRequiresVersions(){assertThrows(IllegalArgumentException.class,()->new EvidencePolicy(null,"server-v1",DAYS,10,10,List.of("image/png")));}
    @Test void conservativeLocalTrustKeepsOriginalAnchor(){var f=new Fixture();f.register();var local=f.repo.getLocal(f.binding);assertEquals("unverified",local.get("captureTimeTrust"));assertEquals(at(BASE),object(local.get("retentionAnchor")).get("startedAt"));assertEquals("verified",f.create().get("captureTimeTrust"));}
    @Test void forgedVerifiedLocalTrustRejected(){var f=new Fixture();f.auth.trust="unverified";var local=edit(f.local(),"captureTimeTrust","verified","retentionAnchor",map("startedAt",at(BASE),"basis","verified_capture","reason","verified_capture_time"));no(f.kernel.registerLocal(local,"student"));assertTrue(f.repo.locals.isEmpty());}
    @Test void conservativeQuarantineAllowed(){var f=new Fixture();value(f.kernel.registerLocal(edit(f.local(),"captureTimeTrust","quarantined","retentionAnchor",map("startedAt",at(BASE),"basis","device_storage","reason","quarantined_capture_time")),"student"));}
    @Test void localWrongCaptureIdRejectedR1(){var f=new Fixture();f.auth.captureId="other_capture";no(f.kernel.registerLocal(f.local(),"student"));assertTrue(f.repo.locals.isEmpty());}
    @Test void localWrongCaptureTimeRejected(){var f=new Fixture();no(f.kernel.registerLocal(edit(f.local(),"capturedAt",at(BASE.plusSeconds(1))),"student"));}
    @Test void localExpiryMustBeSevenDays(){var f=new Fixture();no(f.kernel.registerLocal(edit(f.local(),"localExpiresAt",at(BASE.plusMillis(DAYS+1))),"student"));}
    @Test void localPolicyMustMatchFacilitySnapshot(){var f=new Fixture();no(f.kernel.registerLocal(edit(f.local(),"retentionPolicyVersion","another-facility"),"student"));}
    @Test void localCannotResetRetentionAnchor(){var f=new Fixture();f.register();no(f.kernel.registerLocal(edit(f.local(),"retentionAnchor",map("startedAt",at(BASE.plusSeconds(1)),"basis","device_storage","reason","unverified_capture_time"),"localExpiresAt",at(BASE.plusMillis(DAYS+1000)),"lastConfirmedAt",at(BASE.plusSeconds(1))),"student"));}
    @Test void deletedLocalCannotResurrect(){var f=new Fixture();f.register();value(f.kernel.registerLocal(edit(f.local(),"localState","deleted","lastConfirmedAt",at(BASE.plusSeconds(1))),"student"));no(f.kernel.registerLocal(edit(f.local(),"lastConfirmedAt",at(BASE.plusSeconds(2))),"student"));}
    @Test void staleLocalConfirmationDoesNotRegress(){var f=new Fixture();value(f.kernel.registerLocal(edit(f.local(),"localState","missing","lastConfirmedAt",at(BASE.plusSeconds(2))),"student"));assertEquals("missing",value(f.kernel.registerLocal(f.local(),"student")).get("localState"));}
    @Test void studentAndDeviceAuthorityRequired(){var f=new Fixture();f.auth.device=false;no(f.kernel.registerLocal(f.local(),"student"));assertTrue(f.repo.locals.isEmpty());}
    @Test void teacherRequesterIsResolved(){var f=new Fixture();f.register();assertEquals("teacher_account",object(f.create().get("requesterScope")).get("accountId"));}
    @Test void teacherCannotCreatePrivateJob(){var f=new Fixture();f.register();no(f.kernel.createForJob(f.command("job",1,"report_evidence"),"job","teacher"));assertTrue(f.repo.requests.isEmpty());}
    @Test void privateJobCapabilityCreatesRequest(){var f=new Fixture();f.register();assertEquals("service_job",object(value(f.kernel.createForJob(f.command("job",1,"report_evidence"),"job",f.jobCapability)).get("requesterScope")).get("kind"));}
    @Test void unselectedPhotoCannotCreateRequest(){var f=new Fixture();f.register();f.auth.selection=false;no(f.kernel.createForTeacher(f.command("key",1,"teacher_evidence"),"teacher"));assertTrue(f.repo.requests.isEmpty());}
    @Test void repeatedCommandPreservesRequestAndExpiry(){var f=new Fixture();f.register();var r=f.create();f.clock.advance(1000);assertEquals(r,f.create());assertEquals(1,f.repo.requests.size());}
    @Test void reusedKeyForOtherRevisionConflicts(){var f=new Fixture();f.register();f.create();assertEquals("conflict",f.kernel.createForTeacher(f.command("key",2,"teacher_evidence"),"teacher").get("status"));}
    @Test void missingLocalSourceCannotCreateRequest(){var f=new Fixture();no(f.kernel.createForTeacher(f.command("key",1,"teacher_evidence"),"teacher"));}
    @Test void pollDeduplicatesPhysicalPhoto(){var f=new Fixture();f.register();f.create();value(f.kernel.createForTeacher(f.command("other",2,"teacher_evidence"),"teacher"));var response=f.kernel.poll(f.scope,"student");assertEquals("ok",response.get("status"));assertEquals(1,((List<?>)response.get("value")).size());}
    @Test void pollExcludesRevokedSelection(){var f=new Fixture();f.register();f.create();f.auth.selection=false;assertEquals(List.of(),f.kernel.poll(f.scope,"student").get("value"));}
    @Test void serverTtlStartsAtFirstDurableStorage(){var f=new Fixture();f.register();var r=f.create();f.clock.advance(12345);var ack=value(f.upload(r));assertEquals(at(f.clock.instant()),ack.get("storedAt"));assertEquals(at(f.clock.instant().plusMillis(DAYS)),ack.get("serverExpiresAt"));assertNotEquals(r.get("requestedAt"),ack.get("storedAt"));}
    @Test void readyRetryDoesNotRequireBodyOrExtendTtl(){var f=new Fixture();var ack=f.ready();var request=f.repo.requests.values().iterator().next().request();f.clock.advance(3600001);assertEquals(ack,value(f.kernel.upload(f.scope,(String)request.get("requestId"),null,"student")));assertEquals(1,f.blob.puts);}
    @Test void receiptRecoversReadyAckWithoutUploadAndExpiresAtOriginalServerDeadline(){
        var f=new Fixture();f.register();var request=f.create();String id=(String)request.get("requestId");
        assertEquals("receipt_pending",f.kernel.receipt(f.scope,id,"student").get("reason"));
        var ack=value(f.upload(request));f.clock.advance(3600001);
        assertEquals(ack,value(f.kernel.receipt(f.scope,id,"student")));assertEquals(1,f.blob.puts);
        f.clock.current=Instant.parse((String)ack.get("serverExpiresAt"));
        assertEquals("asset_unavailable",f.kernel.receipt(f.scope,id,"student").get("reason"));
    }
    @Test void wrongHashCannotObtainAckEvenAfterAnotherUploadCommits(){
        var f=new Fixture();f.register();var request=f.create();value(f.upload(request));
        byte[] forged=f.bytes.clone();forged[0]^=1;
        assertEquals("invalid_image",f.kernel.upload(f.scope,(String)request.get("requestId"),forged,"student").get("reason"));
        assertEquals(1,f.blob.puts);
    }
    @Test void metadataFailureLeavesFirstReceiptAndRetryUsesOriginalDeadline(){var f=new Fixture();f.register();var r=f.create();f.repo.beforeAsset=()->{throw new IllegalStateException("simulated_commit_failure");};no(f.upload(r));assertNotNull(f.blob.receipt);assertTrue(f.repo.assets.isEmpty());var original=f.blob.receipt;f.repo.beforeAsset=()->{};f.clock.advance(12345);var ack=value(f.upload(r));assertEquals(original.storedAt(),ack.get("storedAt"));assertEquals(original.serverExpiresAt(),ack.get("serverExpiresAt"));}
    @Test void reuseAcrossRevisionsDoesNotUploadOrDuplicateAsset(){var f=new Fixture();var ack=f.ready();f.clock.advance(1000);var r=value(f.kernel.createForTeacher(f.command("rev2",2,"teacher_evidence"),"teacher"));assertEquals("ready",r.get("status"));assertEquals(ack.get("assetId"),r.get("assetId"));assertEquals(1,f.blob.puts);assertEquals(1,f.repo.assets.size());assertEquals(2,((List<?>)f.repo.assets.values().iterator().next().asset().get("usageRefs")).size());}
    @Test void invalidUploadSizeCannotStoreFile(){var f=new Fixture();f.register();var r=f.create();no(f.kernel.upload(f.scope,(String)r.get("requestId"),new byte[]{1},"student"));assertNull(f.blob.receipt);}
    @Test void expiredRequestCannotStoreFile(){var f=new Fixture();f.register();var r=f.create();f.clock.advance(3600000);no(f.upload(r));assertNull(f.blob.receipt);}
    @Test void expiryDuringFilePutLeavesOrphanWithoutAckR3(){var f=new Fixture();f.register();var r=f.create();f.blob.afterPut=()->f.clock.advance(3600000);no(f.upload(r));assertNotNull(f.blob.receipt);assertTrue(f.repo.assets.isEmpty());}
    @Test void revokeDuringFilePutLeavesOrphanWithoutAck(){var f=new Fixture();f.register();var r=f.create();f.blob.afterPut=()->f.auth.student=false;no(f.upload(r));assertNotNull(f.blob.receipt);assertTrue(f.repo.assets.isEmpty());}
    @Test void readyMissingFileNeverAcknowledged(){var f=new Fixture();f.ready();f.blob.missing=true;no(f.upload(f.repo.requests.values().iterator().next().request()));}
    @Test void readBinaryIsDefensiveAndPrivate(){var f=new Fixture();var ack=f.ready();var response=f.read(ack);assertEquals("ok",response.get("status"));var read=(EvidenceAcquisitionKernel.ReadValue)response.get("value");assertArrayEquals(f.bytes,read.body());read.body()[0]=42;assertArrayEquals(f.bytes,read.body());assertFalse(read.toString().contains("storageKey"));assertFalse(ack.containsKey("storageKey"));}
    @Test void assetRemovalAfterActualReadBlocksReturnR2(){var f=new Fixture();var ack=f.ready();f.blob.afterBytes=()->f.repo.assets.clear();no(f.read(ack));}
    @Test void authorityRevocationAfterActualReadBlocksReturn(){var f=new Fixture();var ack=f.ready();f.blob.afterBytes=()->f.auth.teacher=false;no(f.read(ack));}
    @Test void selectionRevocationAfterActualReadBlocksReturn(){var f=new Fixture();var ack=f.ready();f.blob.afterBytes=()->f.auth.selection=false;no(f.read(ack));}
    @Test void assetExpiryDuringReadBlocksReturnR3(){var f=new Fixture();var ack=f.ready();f.blob.afterBytes=()->f.clock.advance(DAYS);no(f.read(ack));}
    @Test void wrongScopeUploadCannotAcquireFile(){var f=new Fixture();f.register();var r=f.create();no(f.kernel.upload(edit(f.scope,"deviceId","foreign_device"),(String)r.get("requestId"),f.bytes,"student"));assertNull(f.blob.receipt);}
    @Test void canonicalCaptureMismatchOnReuseBlocksAck(){var f=new Fixture();f.ready();f.auth.captureId="different";no(f.upload(f.repo.requests.values().iterator().next().request()));}
    @Test void readyReadDoesNotApproveDifferentReportRevision(){var f=new Fixture();var ack=f.ready();no(f.kernel.read(map("binding",f.binding,"usage",f.usage(2,"teacher_evidence")),(String)ack.get("assetId"),"teacher"));}
    @Test void metadataFailureRollbackIsAtomic(){var f=new Fixture();f.register();var r=f.create();f.repo.beforeAsset=()->{throw new IllegalStateException();};no(f.upload(r));assertTrue(f.repo.assets.isEmpty());assertEquals("storing",f.repo.requests.get(r.get("requestId")).request().get("status"));}
    @Test void canonicalTrustChangesOnUploadBlocksAck(){var f=new Fixture();f.register();var r=f.create();f.auth.trust="unverified";no(f.upload(r));assertNull(f.blob.receipt);}
    @Test void readyTrustChangesBlockRead(){var f=new Fixture();var ack=f.ready();f.auth.trust="unverified";no(f.read(ack));}
    @Test void finalLocalValidationUsesLatestCanonicalTrust(){var f=new Fixture();var local=edit(f.local(),"captureTimeTrust","verified","retentionAnchor",map("startedAt",at(BASE),"basis","verified_capture","reason","verified_capture_time"));f.auth.afterCapture=()->f.auth.trust="unverified";no(f.kernel.registerLocal(local,"student"));assertTrue(f.repo.locals.isEmpty());}
    @Test void serverAssetReuseOutlivesLocalPhotoExpiry(){var f=new Fixture();f.register();f.clock.current=BASE.plusMillis(DAYS-60000);var r=f.create();var ack=value(f.upload(r));f.clock.advance(120000);var next=value(f.kernel.createForTeacher(f.command("later",2,"teacher_evidence"),"teacher"));assertEquals("ready",next.get("status"));assertEquals(ack.get("assetId"),next.get("assetId"));assertEquals(1,f.blob.puts);}
    @Test void orphanReceiptKeepsOriginalPolicyAfterSnapshotChange(){var f=new Fixture();f.register();var r=f.create();f.repo.beforeAsset=()->{throw new IllegalStateException();};no(f.upload(r));var original=f.blob.receipt;f.repo.beforeAsset=()->{};f.policy=new EvidencePolicy("local-v1","server-v2",DAYS,3600000,100,List.of("image/png"));f.kernel=f.newKernel(f.blob);var newer=value(f.kernel.createForTeacher(f.command("later",2,"teacher_evidence"),"teacher"));var ack=value(f.upload(newer));assertEquals(original.storedAt(),ack.get("storedAt"));assertEquals("server-v1",f.repo.assets.values().iterator().next().asset().get("serverRetentionPolicyVersion"));}
    @Test void assetRemovalDuringReuseVerificationBlocksAckR2(){var f=new Fixture();f.ready();f.blob.onVerify=()->f.repo.assets.clear();no(f.upload(f.repo.requests.values().iterator().next().request()));}
    @Test void pollDoesNotReturnRequestExpiredByLastAuthorityCallR3(){var f=new Fixture();f.register();f.create();f.auth.afterSelected=()->f.clock.advance(3600000);var response=f.kernel.poll(f.scope,"student");assertEquals("ok",response.get("status"));assertEquals(List.of(),response.get("value"));}
    @Test void pendingSecondUsageUploadLinksFreshAssetWithoutResending(){var f=new Fixture();f.register();var first=f.create();var second=value(f.kernel.createForTeacher(f.command("second",2,"teacher_evidence"),"teacher"));var original=value(f.upload(first));var reused=value(f.kernel.upload(f.scope,(String)second.get("requestId"),null,"student"));assertEquals(original.get("assetId"),reused.get("assetId"));assertEquals(1,f.blob.puts);assertEquals(2,((List<?>)f.repo.assets.values().iterator().next().asset().get("usageRefs")).size());}
    @Test void currentMimeWithdrawalBlocksNewBlobAndRetryKeepsOriginalRequest() {
        var f=new Fixture();f.register();var request=f.create();var original=f.policy;
        f.policy=new EvidencePolicy("local-v1","server-v2",DAYS,3600000,100,java.util.List.of("image/jpeg"));f.kernel=f.newKernel(f.blob);
        var denied=f.upload(request);no(denied);assertEquals("invalid_image",denied.get("reason"));assertEquals(0,f.blob.puts);assertTrue(f.repo.assets.isEmpty());
        f.policy=original;f.kernel=f.newKernel(f.blob);var ack=value(f.upload(request));assertEquals(request.get("requestId"),ack.get("requestId"));assertEquals(1,f.blob.puts);
    }

}
