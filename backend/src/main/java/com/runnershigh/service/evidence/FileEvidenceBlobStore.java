package com.runnershigh.service.evidence;

import com.runnershigh.service.shared.ServiceTime;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/**
 * Private, create-only complete-directory publication with an immutable first-storage receipt.
 * Parents must be operator controlled. Portable NIO cannot lock out a hostile same-UID process
 * renaming ancestors between checks; file keys, no-follow opens and content checks detect ordinary
 * replacement. This adapter is neither authorization nor a public filesystem route.
 */
public final class FileEvidenceBlobStore implements EvidenceBlobStore {
    private static final Set<PosixFilePermission> DIRECTORY_PERMISSIONS=PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> FILE_PERMISSIONS=PosixFilePermissions.fromString("rw-------");
    private static final FileAttribute<Set<PosixFilePermission>> DIRECTORY_MODE=PosixFilePermissions.asFileAttribute(DIRECTORY_PERMISSIONS);
    private static final FileAttribute<Set<PosixFilePermission>> FILE_MODE=PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS);
    private static final long RECEIPT_MAX=16384;
    private final Path root;
    private final Path locks;
    private final Clock clock;
    private final long maxBytes;
    private final Object rootKey;
    private final Object locksKey;
    private final UserPrincipal owner;
    private final java.util.function.Consumer<String> checkpoint;

    public FileEvidenceBlobStore(Path root,Clock clock,long maxBytesPerFile) { this(root,clock,maxBytesPerFile,ignored->{}); }
    /** Package-private deterministic fault boundaries for tests, not an operating/public option. */
    FileEvidenceBlobStore(Path root,Clock clock,long maxBytesPerFile,java.util.function.Consumer<String> checkpoint) {
        try {
            if(root==null||clock==null||!root.isAbsolute()||!root.equals(root.normalize())
                    ||maxBytesPerFile<1||maxBytesPerFile>Integer.MAX_VALUE-8L)throw failure("invalid_input");
            this.root=root;this.clock=clock;this.maxBytes=maxBytesPerFile;this.checkpoint=Objects.requireNonNull(checkpoint);
            checkAncestors(root.getParent());
            this.owner=root.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
            createPrivateDirectory(root);
            this.rootKey=directory(root).fileKey();
            this.locks=root.resolve(".locks");createPrivateDirectory(locks);this.locksKey=directory(locks).fileKey();
            checkRoot();forceDirectory(root);
        } catch(Failure known){throw known;}catch(Exception unsupported){throw failure("storage_unavailable");}
    }
    private static Failure failure(String code){return new Failure(code);}
    private static String digest(byte[] bytes) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(Exception impossible){throw failure("storage_unavailable");}
    }
    private static String key(Map<String,Object> binding) {
        return digest(encode(List.of(binding.get("facilityId"),binding.get("studentId"),binding.get("deviceId"),
                binding.get("captureId"),binding.get("evidenceId"),binding.get("contentHash"))).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private Map<String,Object> binding(Object raw) {
        try{return EvidenceWire.binding(raw);}catch(RuntimeException invalid){throw failure("invalid_input");}
    }
    private static void checkAncestors(Path path)throws IOException {
        if(path==null)throw failure("invalid_input");
        Path current=path.getRoot();
        for(Path part:path){current=current.resolve(part);var a=Files.readAttributes(current,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if(!a.isDirectory()||a.isSymbolicLink())throw failure("file_conflict");}
    }
    private void createPrivateDirectory(Path path)throws IOException {
        try{Files.createDirectory(path,DIRECTORY_MODE);}catch(FileAlreadyExistsException existing){/* Validate, never chmod somebody else's directory. */}
        directory(path);
    }
    private BasicFileAttributes directory(Path path)throws IOException {
        var a=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(!a.isDirectory()||a.isSymbolicLink()||a.fileKey()==null||!Files.getOwner(path,LinkOption.NOFOLLOW_LINKS).equals(owner)
                ||!Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS).equals(DIRECTORY_PERMISSIONS))throw failure("file_conflict");
        return a;
    }
    private void checkRoot()throws IOException {
        checkAncestors(root.getParent());
        if(!Objects.equals(rootKey,directory(root).fileKey())||!Objects.equals(locksKey,directory(locks).fileKey()))throw failure("file_conflict");
    }
    private BasicFileAttributes regular(Path path)throws IOException {
        var a=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(!a.isRegularFile()||a.isSymbolicLink()||a.fileKey()==null||!Files.getOwner(path,LinkOption.NOFOLLOW_LINKS).equals(owner)
                ||!Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS).equals(FILE_PERMISSIONS))throw failure("file_conflict");
        return a;
    }
    private static void forceDirectory(Path path)throws IOException {
        try(var channel=FileChannel.open(path,Set.of(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS))){channel.force(true);}
    }
    private void writeNew(Path path,byte[] bytes)throws IOException {
        try(var channel=FileChannel.open(path,Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),FILE_MODE)) {
            var buffer=ByteBuffer.wrap(bytes);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);
        }
        regular(path);
    }
    private byte[] readBytes(Path path,long maximum)throws IOException {
        var before=regular(path);
        if(before.size()<1||before.size()>maximum||before.size()>Integer.MAX_VALUE-8L)throw failure("file_conflict");
        var bytes=new byte[(int)before.size()];
        try(var channel=FileChannel.open(path,Set.of(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS))) {
            var buffer=ByteBuffer.wrap(bytes);while(buffer.hasRemaining()){if(channel.read(buffer)<0)throw failure("file_conflict");}
            if(channel.read(ByteBuffer.allocate(1))!=-1||channel.size()!=before.size())throw failure("file_conflict");
        }
        var after=regular(path);
        if(!Objects.equals(before.fileKey(),after.fileKey())||before.size()!=after.size())throw failure("file_conflict");
        return bytes;
    }
    private final class Guard implements AutoCloseable {
        private FileChannel channel;private FileLock lock;
        Guard(String storageKey)throws IOException {
            checkRoot();Path path=locks.resolve(storageKey+".lock");
            channel=FileChannel.open(path,Set.of(StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),FILE_MODE);
            try {
                regular(path);
                try{lock=channel.tryLock();}catch(OverlappingFileLockException busy){throw failure("busy");}
                if(lock==null)throw failure("busy");checkRoot();
            } catch(RuntimeException|IOException invalid){close();throw invalid;}
        }
        @Override public void close(){
            var held=lock;lock=null;var opened=channel;channel=null;
            try{if(held!=null)held.release();}catch(IOException ignored){/* Closing channel also releases lock. */}
            try{if(opened!=null)opened.close();}catch(IOException ignored){/* No following operation reuses it. */}
        }
    }
    private Descriptor descriptor(Path dir,Map<String,Object> expected)throws IOException {
        directory(dir);var parsed=copy(json(readBytes(dir.resolve("receipt.json"),RECEIPT_MAX)));
        if(!keys(parsed,"schemaVersion","storageKey","binding","mimeType","byteSize","storedAt","serverExpiresAt","serverRetentionPolicyVersion","state")
                ||!Objects.equals(parsed.get("schemaVersion"),1L)||!count(parsed.get("byteSize"),1))throw failure("file_conflict");
        final Descriptor value;
        try {value=new Descriptor((String)parsed.get("storageKey"),object(parsed.get("binding")),(String)parsed.get("mimeType"),countValue(parsed.get("byteSize")),
                (String)parsed.get("storedAt"),(String)parsed.get("serverExpiresAt"),(String)parsed.get("serverRetentionPolicyVersion"),(String)parsed.get("state"));}
        catch(RuntimeException invalid){throw failure("file_conflict");}
        if(!value.binding().equals(expected)||!value.storageKey().equals(key(expected))||value.byteSize()>maxBytes)throw failure("file_conflict");
        return value;
    }
    private static byte[] receipt(Descriptor d) {
        return encode(map("schemaVersion",1L,"storageKey",d.storageKey(),"binding",d.binding(),"mimeType",d.mimeType(),"byteSize",d.byteSize(),
                "storedAt",d.storedAt(),"serverExpiresAt",d.serverExpiresAt(),"serverRetentionPolicyVersion",d.serverRetentionPolicyVersion(),"state",d.state()))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
    private byte[] checkedImage(Path dir,Descriptor d)throws IOException {
        final byte[] bytes;
        try{bytes=readBytes(dir.resolve("image.bin"),maxBytes);}catch(NoSuchFileException missing){throw failure("missing");}
        if(bytes.length!=d.byteSize()||!digest(bytes).equals(d.binding().get("contentHash"))||!EvidenceImages.matches(bytes,d.mimeType()))throw failure("file_conflict");
        return bytes;
    }
    private Descriptor inspectLocked(Map<String,Object> expected)throws IOException {
        Path dir=root.resolve(key(expected));
        if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))return null;
        Descriptor value=descriptor(dir,expected);
        boolean exists=Files.exists(dir.resolve("image.bin"),LinkOption.NOFOLLOW_LINKS);
        if(value.state().equals("available"))checkedImage(dir,value);
        else if(value.state().equals("deleted")){if(exists)throw failure("file_conflict");}
        else if(exists)checkedImage(dir,value);
        checkRoot();return value;
    }
    private static boolean sameReceipt(Descriptor a,Descriptor b) {
        return a.storageKey().equals(b.storageKey())&&a.binding().equals(b.binding())&&a.mimeType().equals(b.mimeType())&&a.byteSize()==b.byteSize()
                &&a.storedAt().equals(b.storedAt())&&a.serverExpiresAt().equals(b.serverExpiresAt())
                &&a.serverRetentionPolicyVersion().equals(b.serverRetentionPolicyVersion());
    }
    private Descriptor expected(Descriptor input) {
        if(input==null||!key(binding(input.binding())).equals(input.storageKey()))throw failure("invalid_input");return input;
    }
    private void available(Descriptor actual,Descriptor expected) {
        if(actual==null)throw failure("missing");
        if(!sameReceipt(actual,expected))throw failure("file_conflict");
        if(!actual.state().equals("available")||!clock.instant().isBefore(Instant.parse(actual.serverExpiresAt())))throw failure("expired");
    }
    @Override public Descriptor put(Map<String,Object> raw,String mime,byte[] rawBytes,String policy,long retentionMs) {
        Path stage=null;Object stageKey=null;
        try {
            var ownerBinding=binding(raw);
            if(!version(policy)||retentionMs!=SEVEN_DAYS_MS||rawBytes==null||rawBytes.length==0||!member(mime,"image/jpeg","image/png","image/webp"))throw failure("invalid_input");
            if(rawBytes.length>maxBytes)throw failure("resource_limit");
            byte[] bytes=rawBytes.clone();
            if(!digest(bytes).equals(ownerBinding.get("contentHash"))||!EvidenceImages.matches(bytes,mime))throw failure("invalid_input");
            String storageKey=key(ownerBinding);
            try(var guard=new Guard(storageKey)) {
                var existing=inspectLocked(ownerBinding);
                if(existing!=null){forceDirectory(root.resolve(storageKey));forceDirectory(root);return existing;}
                stage=root.resolve(".stage-"+UUID.randomUUID());Files.createDirectory(stage,DIRECTORY_MODE);stageKey=directory(stage).fileKey();
                writeNew(stage.resolve("image.bin"),bytes);checkpoint.accept("after_data_force");
                Instant first=clock.instant().truncatedTo(ChronoUnit.MILLIS);
                Descriptor created=new Descriptor(storageKey,ownerBinding,mime,bytes.length,ServiceTime.format(first),ServiceTime.format(first.plusMillis(SEVEN_DAYS_MS)),policy,"available");
                writeNew(stage.resolve("receipt.json"),receipt(created));forceDirectory(stage);checkRoot();
                Path destination=root.resolve(storageKey);
                if(Files.exists(destination,LinkOption.NOFOLLOW_LINKS))throw failure("file_conflict");
                checkpoint.accept("before_publish");Files.move(stage,destination,StandardCopyOption.ATOMIC_MOVE);stage=null;checkpoint.accept("after_publish");
                forceDirectory(root);var stored=inspectLocked(ownerBinding);
                if(stored==null||!stored.equals(created))throw failure("file_conflict");return stored;
            }
        } catch(Failure known){throw known;}catch(Exception invalid){throw failure("storage_unavailable");}
        finally{if(stage!=null)cleanupStage(stage,stageKey);}
    }
    private void cleanupStage(Path stage,Object expectedKey) {
        try {
            checkRoot();if(!Objects.equals(directory(stage).fileKey(),expectedKey))return;
            // Only the two names created in our uncommitted UUID staging directory; never recursive.
            for(String name:List.of("image.bin","receipt.json")){Path file=stage.resolve(name);if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)){regular(file);Files.delete(file);}}
            Files.delete(stage);forceDirectory(root);
        }catch(Exception ignored){/* A leftover uncommitted stage is not a durable receipt or ACK. */}
    }
    @Override public Descriptor inspect(Map<String,Object> raw) {
        try {var ownerBinding=binding(raw);try(var guard=new Guard(key(ownerBinding))){return inspectLocked(ownerBinding);}}
        catch(Failure known){throw known;}catch(Exception invalid){throw failure("storage_unavailable");}
    }
    private final class Lease implements ReadLease {
        private final Descriptor original;private final byte[] bytes;private Guard guard;private final Object directoryKey;
        Lease(Descriptor original,byte[] bytes,Guard guard,Object directoryKey){this.original=original;this.bytes=bytes;this.guard=guard;this.directoryKey=directoryKey;}
        private void active(){if(guard==null)throw failure("storage_unavailable");}
        @Override public synchronized Descriptor descriptor(){active();return original;}
        @Override public synchronized byte[] bytes(){verify();return bytes.clone();}
        @Override public synchronized void verify(){
            active();try {checkRoot();Path dir=root.resolve(original.storageKey());
                if(!Objects.equals(directoryKey,directory(dir).fileKey()))throw failure("file_conflict");
                Descriptor actual=inspectLocked(original.binding());available(actual,original);
                if(!Arrays.equals(bytes,checkedImage(dir,actual)))throw failure("file_conflict");
            }catch(Failure known){throw known;}catch(Exception invalid){throw failure("storage_unavailable");}
        }
        @Override public synchronized void close(){var held=guard;guard=null;if(held!=null)held.close();}
    }
    @Override public ReadLease open(Descriptor supplied) {
        Guard guard=null;
        try {
            var wanted=expected(supplied);guard=new Guard(wanted.storageKey());Descriptor actual=inspectLocked(wanted.binding());available(actual,wanted);
            Path dir=root.resolve(actual.storageKey());byte[] bytes=checkedImage(dir,actual);var lease=new Lease(actual,bytes,guard,directory(dir).fileKey());guard=null;return lease;
        }catch(Failure known){throw known;}catch(Exception invalid){throw failure("storage_unavailable");}
        finally{if(guard!=null)guard.close();}
    }
    private void changeReceipt(Path dir,Descriptor value)throws IOException {
        Path temporary=dir.resolve(".receipt-"+UUID.randomUUID()+".tmp");
        try{writeNew(temporary,receipt(value));regular(dir.resolve("receipt.json"));Files.move(temporary,dir.resolve("receipt.json"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);forceDirectory(dir);}
        finally{if(Files.exists(temporary,LinkOption.NOFOLLOW_LINKS)){regular(temporary);Files.delete(temporary);}}
    }
    private static Descriptor state(Descriptor original,String state) {
        return new Descriptor(original.storageKey(),original.binding(),original.mimeType(),original.byteSize(),original.storedAt(),original.serverExpiresAt(),original.serverRetentionPolicyVersion(),state);
    }
    @Override public boolean deleteExpired(Descriptor supplied) {
        try {
            var wanted=expected(supplied);
            try(var guard=new Guard(wanted.storageKey())) {
                Descriptor actual=inspectLocked(wanted.binding());if(actual==null)throw failure("missing");
                if(!sameReceipt(actual,wanted))throw failure("file_conflict");
                if(clock.instant().isBefore(Instant.parse(actual.serverExpiresAt())))return false;
                if(actual.state().equals("deleted"))return true;
                Path dir=root.resolve(actual.storageKey());Path image=dir.resolve("image.bin");
                if(Files.exists(image,LinkOption.NOFOLLOW_LINKS))checkedImage(dir,actual);
                Descriptor deleting=state(actual,"deleting");changeReceipt(dir,deleting);checkpoint.accept("after_deleting_intent");checkRoot();
                if(Files.exists(image,LinkOption.NOFOLLOW_LINKS)){checkedImage(dir,deleting);Files.delete(image);}
                checkpoint.accept("after_image_delete");forceDirectory(dir);if(Files.exists(image,LinkOption.NOFOLLOW_LINKS))throw failure("file_conflict");
                changeReceipt(dir,state(actual,"deleted"));checkRoot();return true;
            }
        }catch(Failure known){throw known;}catch(Exception invalid){throw failure("storage_unavailable");}
    }
}
