package com.runnershigh.service.evidence;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Actual standard NIO only on our synthetic test roots, never a server, database or real student folder. */
class FileEvidenceBlobStoreTest {
    static final Instant START=Instant.parse("2026-11-04T03:00:00Z");
    static final byte[] PNG=Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aWQAAAABJRU5ErkJggg==");
    static final byte[] JPEG={(byte)255,(byte)216,(byte)255,(byte)217};
    static final byte[] WEBP=new byte[]{82,73,70,70,18,0,0,0,87,69,66,80,86,80,56,76,5,0,0,0,47,0,0,0,0,0};
    static final class MutableClock extends Clock {
        Instant instant=START;
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return instant;}
    }
    static String sha(byte[] bytes)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    static Map<String,Object> binding(byte[] bytes)throws Exception{return map("facilityId","facility","studentId","student","deviceId","device","captureId","capture","evidenceId","evidence","contentHash",sha(bytes));}
    record Fixture(Path parent,Path root,MutableClock clock,FileEvidenceBlobStore store){}
    Fixture fixture()throws Exception {
        Path base=Path.of(System.getProperty("evidence.test.root",System.getProperty("java.io.tmpdir")));
        Files.createDirectories(base);base=base.toRealPath();Path parent=Files.createTempDirectory(base,"blob-").toRealPath();Path root=parent.resolve("private-evidence");
        var clock=new MutableClock();return new Fixture(parent,root,clock,new FileEvidenceBlobStore(root,clock,100000));
    }
    EvidenceBlobStore.Descriptor put(Fixture f)throws Exception{return f.store.put(binding(PNG),"image/png",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS);}
    EvidenceBlobStore.Failure rejected(String code,org.junit.jupiter.api.function.Executable work){var failure=assertThrows(EvidenceBlobStore.Failure.class,work);assertEquals(code,failure.code());assertEquals(code,failure.getMessage());assertNull(failure.getCause());return failure;}
    Path image(Fixture f,EvidenceBlobStore.Descriptor d){return f.root.resolve(d.storageKey()).resolve("image.bin");}
    Path receipt(Fixture f,EvidenceBlobStore.Descriptor d){return f.root.resolve(d.storageKey()).resolve("receipt.json");}
    void rewriteState(Fixture f,EvidenceBlobStore.Descriptor d,String value)throws Exception {
        var fields=new LinkedHashMap<>(object(json(Files.readAllBytes(receipt(f,d)))));fields.put("state",value);Files.writeString(receipt(f,d),encode(fields));
    }
    @Test void firstDurableStorageReceiptHasFixedSevenDaysAndPrivateFiles()throws Exception {
        var f=fixture();var d=put(f);assertEquals("2026-11-04T03:00:00.000Z",d.storedAt());assertEquals("2026-11-11T03:00:00.000Z",d.serverExpiresAt());assertEquals("available",d.state());
        assertEquals(PosixFilePermissions.fromString("rwx------"),Files.getPosixFilePermissions(f.root));
        assertEquals(PosixFilePermissions.fromString("rw-------"),Files.getPosixFilePermissions(image(f,d)));
        assertEquals(PosixFilePermissions.fromString("rw-------"),Files.getPosixFilePermissions(receipt(f,d)));
        try(var lease=f.store.open(d)){assertArrayEquals(PNG,lease.bytes());var copy=lease.bytes();copy[0]=0;assertArrayEquals(PNG,lease.bytes());lease.verify();}
        assertFalse(d.toString().contains(f.root.toString()));assertThrows(UnsupportedOperationException.class,()->d.binding().put("captureId","other"));
    }
    @Test void canonicalBindingKeyIgnoresMapOrderButSeparatesStudentScope()throws Exception {
        var f=fixture();var d=put(f);var ordered=new LinkedHashMap<String,Object>();var fields=new ArrayList<>(binding(PNG).keySet());Collections.reverse(fields);for(String name:fields)ordered.put(name,binding(PNG).get(name));
        assertEquals(d,f.store.put(ordered,"image/png",PNG,"new-policy",EvidenceBlobStore.SEVEN_DAYS_MS));
        var other=new LinkedHashMap<>(binding(PNG));other.put("studentId","other");assertNotEquals(d.storageKey(),f.store.put(other,"image/png",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS).storageKey());
        String fixed=sha(encode(List.of("facility","student","device","capture","evidence",sha(PNG))).getBytes(StandardCharsets.UTF_8));assertEquals(fixed,d.storageKey());
    }
    @Test void retryAfterFinalMetadataFailureReopensOriginalStorageClockAndPolicy()throws Exception {
        var f=fixture();var original=put(f); // The independent DB publication may fail here; it never controls this receipt.
        f.clock.instant=START.plus(Duration.ofDays(3));var reopened=new FileEvidenceBlobStore(f.root,f.clock,100000);
        var duplicate=reopened.put(binding(PNG),"image/png",PNG,"new-policy-after-retry",EvidenceBlobStore.SEVEN_DAYS_MS);
        assertEquals(original,duplicate);assertEquals("retention-v1",duplicate.serverRetentionPolicyVersion());
    }
    @Test void unknownPostPublishFailureHasNoAckButRetryRetainsFirstReceipt()throws Exception {
        var f=fixture();var failing=new FileEvidenceBlobStore(f.root,f.clock,100000,point->{if(point.equals("after_publish"))throw new IllegalStateException("private-fault");});
        rejected("storage_unavailable",()->failing.put(binding(PNG),"image/png",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS));
        f.clock.instant=START.plus(Duration.ofDays(2));var d=put(f);assertEquals("2026-11-04T03:00:00.000Z",d.storedAt());assertEquals("2026-11-11T03:00:00.000Z",d.serverExpiresAt());
    }
    @Test void failuresBeforePublicationLeaveNoReceiptAndOnlyOwnStageIsRemoved()throws Exception {
        for(String boundary:List.of("after_data_force","before_publish")){
            var f=fixture();var unknown=f.root.resolve(".stage-foreign");Files.createDirectory(unknown,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));Files.writeString(unknown.resolve("foreign.txt"),"keep");
            var failing=new FileEvidenceBlobStore(f.root,f.clock,100000,point->{if(point.equals(boundary))throw new IllegalStateException("private");});
            rejected("storage_unavailable",()->failing.put(binding(PNG),"image/png",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS));assertNull(f.store.inspect(binding(PNG)));
            assertEquals("keep",Files.readString(unknown.resolve("foreign.txt")));try(var children=Files.list(f.root)){assertEquals(1,children.filter(p->p.getFileName().toString().startsWith(".stage-")).count());}
        }
    }
    @Test void expiryBoundaryDoesNotDeleteEarlyAndDeletedReceiptPreventsResurrection()throws Exception {
        var f=fixture();var d=put(f);f.clock.instant=Instant.parse(d.serverExpiresAt()).minusMillis(1);assertFalse(f.store.deleteExpired(d));assertTrue(Files.exists(image(f,d)));
        f.clock.instant=Instant.parse(d.serverExpiresAt());rejected("expired",()->f.store.open(d));assertTrue(f.store.deleteExpired(d));assertFalse(Files.exists(image(f,d)));assertTrue(Files.exists(receipt(f,d)));
        assertTrue(f.store.deleteExpired(d));var retry=f.store.put(binding(PNG),"image/png",PNG,"new-policy",EvidenceBlobStore.SEVEN_DAYS_MS);assertEquals("deleted",retry.state());assertEquals(d.storedAt(),retry.storedAt());assertEquals(d.serverExpiresAt(),retry.serverExpiresAt());assertFalse(Files.exists(image(f,d)));
    }
    @Test void readLeaseBlocksOtherInstanceAndChecksExpiryAgainBeforeBytes()throws Exception {
        var f=fixture();var d=put(f);var other=new FileEvidenceBlobStore(f.root,f.clock,100000);var lease=f.store.open(d);
        rejected("busy",()->other.open(d));rejected("busy",()->other.put(binding(PNG),"image/png",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS));
        f.clock.instant=Instant.parse(d.serverExpiresAt());rejected("busy",()->other.deleteExpired(d));rejected("expired",lease::bytes);lease.close();lease.close();rejected("storage_unavailable",lease::verify);assertTrue(other.deleteExpired(d));
    }
    @Test void changedImageIsNotReadOrDeletedAndUnrelatedFilesArePreserved()throws Exception {
        var f=fixture();var d=put(f);var unknown=image(f,d).getParent().resolve("foreign.txt");Files.writeString(unknown,"keep");Files.write(image(f,d),JPEG);
        rejected("file_conflict",()->f.store.inspect(binding(PNG)));rejected("file_conflict",()->f.store.open(d));f.clock.instant=Instant.parse(d.serverExpiresAt());rejected("file_conflict",()->f.store.deleteExpired(d));assertArrayEquals(JPEG,Files.readAllBytes(image(f,d)));assertEquals("keep",Files.readString(unknown));
    }
    @Test void successfulExpiryRemovesOnlyManagedImageNotOtherNames()throws Exception {
        var f=fixture();var d=put(f);var unknown=image(f,d).getParent().resolve("foreign.txt");Files.writeString(unknown,"keep");f.clock.instant=Instant.parse(d.serverExpiresAt());assertTrue(f.store.deleteExpired(d));assertEquals("keep",Files.readString(unknown));assertTrue(Files.exists(receipt(f,d)));
    }
    @Test void imageSymlinkCannotReadOrDeleteItsTarget()throws Exception {
        var f=fixture();var d=put(f);Path outside=f.parent.resolve("outside.png");Files.write(outside,PNG);Files.delete(image(f,d));Files.createSymbolicLink(image(f,d),outside);
        rejected("file_conflict",()->f.store.inspect(binding(PNG)));f.clock.instant=Instant.parse(d.serverExpiresAt());rejected("file_conflict",()->f.store.deleteExpired(d));assertTrue(Files.isSymbolicLink(image(f,d)));assertArrayEquals(PNG,Files.readAllBytes(outside));
    }
    @Test void rootAndAncestorSymlinksAreRefusedWithoutFollowingThem()throws Exception {
        var f=fixture();Path link=f.parent.resolve("linked");Files.createSymbolicLink(link,f.root);
        rejected("file_conflict",()->new FileEvidenceBlobStore(link,f.clock,100000));rejected("file_conflict",()->new FileEvidenceBlobStore(link.resolve("child"),f.clock,100000));assertFalse(Files.exists(f.root.resolve("child")));
    }
    @Test void existingBroadPermissionsAreRefusedWithoutChangingThem()throws Exception {
        var f=fixture();Files.setPosixFilePermissions(f.root,PosixFilePermissions.fromString("rwxr-xr-x"));rejected("file_conflict",()->new FileEvidenceBlobStore(f.root,f.clock,100000));assertEquals(PosixFilePermissions.fromString("rwxr-xr-x"),Files.getPosixFilePermissions(f.root));
    }
    @Test void replacingRootAfterConstructionCannotRedirectAnExistingStore()throws Exception {
        var f=fixture();var d=put(f);Path moved=f.parent.resolve("moved");Files.move(f.root,moved);Files.createDirectory(f.root,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));Files.createDirectory(f.root.resolve(".locks"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        rejected("file_conflict",()->f.store.inspect(binding(PNG)));assertTrue(Files.exists(moved.resolve(d.storageKey()).resolve("image.bin")));assertFalse(Files.exists(f.root.resolve(d.storageKey())));
    }
    @Test void unknownFinalDirectoryOrReceiptIsNeverOverwritten()throws Exception {
        var f=fixture();String key=sha(encode(List.of("facility","student","device","capture","evidence",sha(PNG))).getBytes(StandardCharsets.UTF_8));Path dir=f.root.resolve(key);Files.createDirectory(dir,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));Files.writeString(dir.resolve("foreign.txt"),"keep");
        rejected("storage_unavailable",()->put(f));assertEquals("keep",Files.readString(dir.resolve("foreign.txt")));assertFalse(Files.exists(dir.resolve("image.bin")));
    }
    @Test void invalidReceiptShapesAndChangedExpiryNeverProduceAck()throws Exception {
        var f=fixture();var d=put(f);var original=Files.readAllBytes(receipt(f,d));var parsed=new LinkedHashMap<>(object(json(original)));parsed.put("serverExpiresAt","2026-11-12T03:00:00.000Z");Files.writeString(receipt(f,d),encode(parsed));rejected("file_conflict",()->f.store.inspect(binding(PNG)));
        Files.write(receipt(f,d),original);parsed=new LinkedHashMap<>(object(json(original)));parsed.put("privatePath","do-not-echo");Files.writeString(receipt(f,d),encode(parsed));rejected("file_conflict",()->f.store.inspect(binding(PNG)));
    }
    @Test void sizeHashMimeAndNonSevenDayPolicyFailBeforeAnyPublication()throws Exception {
        var f=fixture();rejected("invalid_input",()->f.store.put(binding(PNG),"image/jpeg",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS));rejected("invalid_input",()->f.store.put(binding(PNG),"image/png",JPEG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS));
        rejected("invalid_input",()->f.store.put(binding(PNG),"image/png",PNG,"retention-v1",86400000));rejected("invalid_input",()->f.store.put(binding(PNG),"image/png",PNG,"bad policy",EvidenceBlobStore.SEVEN_DAYS_MS));
        var tiny=new FileEvidenceBlobStore(f.parent.resolve("tiny"),f.clock,10);rejected("resource_limit",()->tiny.put(binding(PNG),"image/png",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS));assertNull(f.store.inspect(binding(PNG)));
    }
    @Test void acceptedContainerEnvelopesRetainExactBytesWithoutClaimingPixelDecode()throws Exception {
        var f=fixture();for(var entry:Map.of("image/png",PNG,"image/jpeg",JPEG,"image/webp",WEBP).entrySet()){
            var d=f.store.put(binding(entry.getValue()),entry.getKey(),entry.getValue(),"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS);try(var lease=f.store.open(d)){assertArrayEquals(entry.getValue(),lease.bytes());}
        }
    }
    @Test void duplicateConcurrentPublicationUsesOneCompleteReceiptOrBusyThenRetry()throws Exception {
        var f=fixture();var another=new FileEvidenceBlobStore(f.root,f.clock,100000);var executor=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
        try {
            Callable<Object> a=()->{start.await();try{return put(f);}catch(EvidenceBlobStore.Failure busy){assertEquals("busy",busy.code());return busy.code();}};
            Callable<Object> b=()->{start.await();try{return another.put(binding(PNG),"image/png",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS);}catch(EvidenceBlobStore.Failure busy){assertEquals("busy",busy.code());return busy.code();}};
            var one=executor.submit(a);var two=executor.submit(b);start.countDown();Object left=one.get(10,TimeUnit.SECONDS),right=two.get(10,TimeUnit.SECONDS);
            assertTrue(left instanceof EvidenceBlobStore.Descriptor||right instanceof EvidenceBlobStore.Descriptor);assertEquals(put(f),another.put(binding(PNG),"image/png",PNG,"new-policy",EvidenceBlobStore.SEVEN_DAYS_MS));
            try(var files=Files.list(f.root)){assertEquals(1,files.filter(p->p.getFileName().toString().matches("[a-f0-9]{64}")).count());}
        }finally{executor.shutdownNow();assertTrue(executor.awaitTermination(10,TimeUnit.SECONDS));}
    }
    @Test void deletionIntentCrashWithOrWithoutImageRecoversKeepingOriginalClock()throws Exception {
        for(String point:List.of("after_deleting_intent","after_image_delete")){
            var f=fixture();var d=put(f);f.clock.instant=Instant.parse(d.serverExpiresAt());var failing=new FileEvidenceBlobStore(f.root,f.clock,100000,boundary->{if(boundary.equals(point))throw new IllegalStateException("crash");});
            rejected("storage_unavailable",()->failing.deleteExpired(d));assertEquals("deleting",f.store.inspect(binding(PNG)).state());
            assertTrue(f.store.deleteExpired(d));var tombstone=f.store.inspect(binding(PNG));assertEquals("deleted",tombstone.state());assertEquals(d.storedAt(),tombstone.storedAt());assertEquals(d.serverExpiresAt(),tombstone.serverExpiresAt());
        }
    }
    @Test void manuallyRecoveredDeletingMissingImageCannotResurrectOnPut()throws Exception {
        var f=fixture();var d=put(f);rewriteState(f,d,"deleting");Files.delete(image(f,d));f.clock.instant=Instant.parse(d.serverExpiresAt());assertTrue(f.store.deleteExpired(d));assertEquals("deleted",put(f).state());assertFalse(Files.exists(image(f,d)));
    }
    @Test void leasedFreshVerificationDetectsRemovalOrMetadataMutation()throws Exception {
        var f=fixture();var d=put(f);try(var lease=f.store.open(d)){Files.delete(image(f,d));rejected("missing",lease::verify);}
        var second=fixture();var value=put(second);try(var lease=second.store.open(value)){var fields=new LinkedHashMap<>(object(json(Files.readAllBytes(receipt(second,value)))));fields.put("serverRetentionPolicyVersion","changed-version");Files.writeString(receipt(second,value),encode(fields));rejected("file_conflict",lease::bytes);}
    }
    @Test void forgedDescriptorCannotChooseAPathOrDifferentReceipt()throws Exception {
        var f=fixture();var d=put(f);var wrongKey=new EvidenceBlobStore.Descriptor("a".repeat(64),d.binding(),d.mimeType(),d.byteSize(),d.storedAt(),d.serverExpiresAt(),d.serverRetentionPolicyVersion(),d.state());rejected("invalid_input",()->f.store.open(wrongKey));
        var wrongPolicy=new EvidenceBlobStore.Descriptor(d.storageKey(),d.binding(),d.mimeType(),d.byteSize(),d.storedAt(),d.serverExpiresAt(),"other",d.state());rejected("file_conflict",()->f.store.open(wrongPolicy));assertArrayEquals(PNG,Files.readAllBytes(image(f,d)));
    }
    @Test void expiredButNotYetDeletedDuplicateDoesNotRenewItsExpiry()throws Exception {
        var f=fixture();var d=put(f);f.clock.instant=START.plus(Duration.ofDays(20));assertEquals(d,f.store.put(binding(PNG),"image/png",PNG,"other",EvidenceBlobStore.SEVEN_DAYS_MS));rejected("expired",()->f.store.open(d));assertTrue(f.store.deleteExpired(d));
    }
}
