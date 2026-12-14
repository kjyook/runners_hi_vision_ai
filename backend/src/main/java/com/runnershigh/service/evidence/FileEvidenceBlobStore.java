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
    private static final String STAGE_PREFIX=".stage-";
    private static final String STAGE_MARKER="stage.json";
    private static final String STAGE_PAYLOAD="payload";
    private static final String IMAGE_PART="image.partial";
    private static final String RECEIPT_PART="receipt.partial";
    private static final Set<String> STAGE_FILES=Set.of(IMAGE_PART,"image.bin",RECEIPT_PART,"receipt.json");
    private static final java.util.regex.Pattern STAGE_NAME=java.util.regex.Pattern.compile(
            "\\.stage-([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})-([0-9a-f]{64})");
    private final Path root;
    private final Path locks;
    private final Clock clock;
    private final long maxBytes;
    private final Object rootKey;
    private final Object locksKey;
    private final UserPrincipal owner;
    private final java.util.function.Consumer<String> checkpoint;

    static FileEvidenceBlobStore fromConfiguredRoot(String configuredRoot,Clock clock,long maxBytesPerFile) {
        final Path root;
        try {
            root=Path.of(configuredRoot);
        } catch(InvalidPathException invalid) {
            // InvalidPathException includes the configured path in its message.
            throw new IllegalArgumentException("invalid_evidence_private_root");
        }
        return new FileEvidenceBlobStore(root,clock,maxBytesPerFile);
    }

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
        writeNew(path,bytes,null);
    }
    private void writeNew(Path path,byte[] bytes,String partialCheckpoint)throws IOException {
        try(var channel=FileChannel.open(path,Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),FILE_MODE)) {
            var buffer=ByteBuffer.wrap(bytes);
            if(partialCheckpoint!=null&&bytes.length>1){
                buffer.limit(Math.min(bytes.length-1,64*1024));
                while(buffer.hasRemaining())channel.write(buffer);
                checkpoint.accept(partialCheckpoint);
                buffer.limit(bytes.length);
            }
            while(buffer.hasRemaining())channel.write(buffer);
            channel.force(true);
        }
        regular(path);
    }
    private void prepareStageFile(Path payload,String partial,String complete,byte[] bytes,String partialCheckpoint)throws IOException {
        var writing=payload.resolve(partial);
        writeNew(writing,bytes,partialCheckpoint);
        Files.move(writing,payload.resolve(complete),StandardCopyOption.ATOMIC_MOVE);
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
    private Descriptor descriptor(Path dir)throws IOException {
        directory(dir);
        var value=parseDescriptor(readBytes(dir.resolve("receipt.json"),RECEIPT_MAX));
        if(!value.storageKey().equals(dir.getFileName().toString()))throw failure("file_conflict");
        return value;
    }
    private Descriptor parseDescriptor(byte[] bytes) {
        var parsed=copy(json(bytes));
        if(!keys(parsed,"schemaVersion","storageKey","binding","mimeType","byteSize","storedAt","serverExpiresAt","serverRetentionPolicyVersion","state")
                ||!Objects.equals(parsed.get("schemaVersion"),1L)||!count(parsed.get("byteSize"),1))throw failure("file_conflict");
        final Descriptor value;
        try {value=new Descriptor((String)parsed.get("storageKey"),object(parsed.get("binding")),(String)parsed.get("mimeType"),countValue(parsed.get("byteSize")),
                (String)parsed.get("storedAt"),(String)parsed.get("serverExpiresAt"),(String)parsed.get("serverRetentionPolicyVersion"),(String)parsed.get("state"));}
        catch(RuntimeException invalid){throw failure("file_conflict");}
        if(!value.storageKey().equals(key(value.binding()))||value.byteSize()>maxBytes)throw failure("file_conflict");
        return value;
    }
    private Descriptor descriptor(Path dir,Map<String,Object> expected)throws IOException {
        var value=descriptor(dir);
        if(!value.binding().equals(expected))throw failure("file_conflict");
        return value;
    }

    /** Internal metadata-only cursor over direct children of the verified store. */
    record ReceiptPage(int examined,List<Descriptor> expired,int retry,int failed,int stagesDeleted,int stagesUnowned) {}

    ReceiptInventory receiptInventory(){return new ReceiptInventory();}

    final class ReceiptInventory implements AutoCloseable {
        private DirectoryStream<Path> stream;
        private Iterator<Path> entries;

        synchronized ReceiptPage page(String facilityId,Instant cutoff,int limit) {
            if(!id(facilityId)||limit<1||limit>1000)throw failure("invalid_input");
            try{
                checkRoot();
                if(entries==null){
                    stream=Files.newDirectoryStream(root);
                    entries=stream.iterator();
                    checkRoot();
                }
                var expired=new ArrayList<Descriptor>();
                int examined=0,retry=0,failed=0,stagesDeleted=0,stagesUnowned=0;
                while(examined<limit){
                    if(!entries.hasNext()){
                        close();
                        break;
                    }
                    var dir=entries.next();
                    examined++;
                    String name=dir.getFileName().toString();
                    if(!root.equals(dir.getParent()))continue;
                    try{
                        if(name.startsWith(STAGE_PREFIX)){
                            var stage=readStage(dir);
                            if(stage==null)stagesUnowned++;
                            else if(facilityId.equals(stage.binding().get("facilityId"))
                                    && !cutoff.isBefore(Instant.parse(stage.serverExpiresAt()))
                                    && deleteStage(dir,stage))stagesDeleted++;
                            continue;
                        }
                        if(!hash(name))continue;
                        directory(dir);
                        // No lease or image access is needed to discard a receipt from another facility.
                        var candidate=descriptor(dir);
                        if(!facilityId.equals(candidate.binding().get("facilityId"))
                                ||cutoff.isBefore(Instant.parse(candidate.serverExpiresAt())))continue;
                        var image=dir.resolve("image.bin");
                        if("deleted".equals(candidate.state())&&!Files.exists(image,LinkOption.NOFOLLOW_LINKS))continue;
                        // Re-read under the same file guard used for publication/deletion.
                        try(var guard=new Guard(name)){
                            var current=descriptor(dir,candidate.binding());
                            if(!sameReceipt(current,candidate))throw failure("file_conflict");
                            if(!"deleted".equals(current.state())||Files.exists(image,LinkOption.NOFOLLOW_LINKS))expired.add(current);
                        }
                    }catch(Failure failure){
                        if("busy".equals(failure.code())||"storage_unavailable".equals(failure.code()))retry++;
                        else failed++;
                    }catch(IOException|RuntimeException invalid){
                        failed++;
                    }
                }
                checkRoot();
                return new ReceiptPage(examined,List.copyOf(expired),retry,failed,stagesDeleted,stagesUnowned);
            }catch(Failure known){close();throw known;}
            catch(IOException|RuntimeException unavailable){close();throw failure("storage_unavailable");}
        }

        @Override public synchronized void close(){
            var opened=stream;
            stream=null;
            entries=null;
            if(opened!=null)try{opened.close();}catch(IOException ignored){/* No further read reuses the cursor. */}
        }
    }

    private static byte[] receipt(Descriptor d) {
        return encode(map("schemaVersion",1L,"storageKey",d.storageKey(),"binding",d.binding(),"mimeType",d.mimeType(),"byteSize",d.byteSize(),
                "storedAt",d.storedAt(),"serverExpiresAt",d.serverExpiresAt(),"serverRetentionPolicyVersion",d.serverRetentionPolicyVersion(),"state",d.state()))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
    private static String stageDigest(String nonce,byte[] marker) {
        var prefix=nonce.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return digest(ByteBuffer.allocate(prefix.length+marker.length).put(prefix).put(marker).array());
    }
    private Descriptor readStage(Path stage)throws IOException {
        var name=STAGE_NAME.matcher(stage.getFileName().toString());
        if(!name.matches())return null;
        directory(stage);
        byte[] marker;
        try{marker=readBytes(stage.resolve(STAGE_MARKER),RECEIPT_MAX);}
        catch(NoSuchFileException unowned){return null;}
        if(!name.group(2).equals(stageDigest(name.group(1),marker)))throw failure("file_conflict");
        var candidate=parseDescriptor(marker);
        if(!"available".equals(candidate.state()))throw failure("file_conflict");
        return candidate;
    }
    private boolean deleteStage(Path stage,Descriptor expected)throws IOException {
        try(var guard=new Guard(expected.storageKey())){
            var stageKey=directory(stage).fileKey();
            if(!expected.equals(readStage(stage)))throw failure("file_conflict");
            if(clock.instant().isBefore(Instant.parse(expected.serverExpiresAt())))return false;
            var payload=stage.resolve(STAGE_PAYLOAD);
            var image=payload.resolve("image.bin");
            var pendingReceipt=payload.resolve("receipt.json");
            requireOnly(stage,Set.of(STAGE_MARKER,STAGE_PAYLOAD));
            boolean hasPayload=Files.exists(payload,LinkOption.NOFOLLOW_LINKS);
            if(hasPayload){
                directory(payload);
                requireOnly(payload,STAGE_FILES);
                var imagePart=payload.resolve(IMAGE_PART);
                var receiptPart=payload.resolve(RECEIPT_PART);
                boolean hasImage=Files.exists(image,LinkOption.NOFOLLOW_LINKS);
                boolean hasReceipt=Files.exists(pendingReceipt,LinkOption.NOFOLLOW_LINKS);
                boolean hasReceiptPart=Files.exists(receiptPart,LinkOption.NOFOLLOW_LINKS);
                if(Files.exists(imagePart,LinkOption.NOFOLLOW_LINKS)
                        &&(hasImage||hasReceipt||hasReceiptPart||regular(imagePart).size()>expected.byteSize()))throw failure("file_conflict");
                if(hasReceiptPart&&(hasReceipt||regular(receiptPart).size()>RECEIPT_MAX))throw failure("file_conflict");
                if(hasImage)checkedImage(payload,expected);
                if(hasReceipt){
                    var prepared=parseDescriptor(readBytes(pendingReceipt,RECEIPT_MAX));
                    if(!prepared.equals(stateAt(expected,Instant.parse(prepared.storedAt()))))throw failure("file_conflict");
                }
            }
            removeStage(stage,stageKey);
            return true;
        }
    }
    private static void requireOnly(Path dir,Set<String> names)throws IOException {
        try(var children=Files.newDirectoryStream(dir)){
            for(var child:children)if(!names.contains(child.getFileName().toString()))throw failure("file_conflict");
        }
    }
    private static Descriptor stateAt(Descriptor sample,Instant first) {
        return new Descriptor(sample.storageKey(),sample.binding(),sample.mimeType(),sample.byteSize(),ServiceTime.format(first),
                ServiceTime.format(first.plusMillis(SEVEN_DAYS_MS)),sample.serverRetentionPolicyVersion(),"available");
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
                Instant started=clock.instant().truncatedTo(ChronoUnit.MILLIS);
                Descriptor provisional=new Descriptor(storageKey,ownerBinding,mime,bytes.length,ServiceTime.format(started),
                        ServiceTime.format(started.plusMillis(SEVEN_DAYS_MS)),policy,"available");
                byte[] marker=receipt(provisional);
                String nonce=UUID.randomUUID().toString();
                Path stage=root.resolve(STAGE_PREFIX+nonce+"-"+stageDigest(nonce,marker));
                Files.createDirectory(stage,DIRECTORY_MODE);
                var stageKey=directory(stage).fileKey();
                try {
                    writeNew(stage.resolve(STAGE_MARKER),marker);
                    Path payload=Files.createDirectory(stage.resolve(STAGE_PAYLOAD),DIRECTORY_MODE);
                    forceDirectory(stage);forceDirectory(root);
                    prepareStageFile(payload,IMAGE_PART,"image.bin",bytes,"during_image_write");
                    checkpoint.accept("after_data_force");
                    Descriptor created=stateAt(provisional,clock.instant().truncatedTo(ChronoUnit.MILLIS));
                    prepareStageFile(payload,RECEIPT_PART,"receipt.json",receipt(created),"during_receipt_write");
                    forceDirectory(payload);checkRoot();
                    Path destination=root.resolve(storageKey);
                    if(Files.exists(destination,LinkOption.NOFOLLOW_LINKS))throw failure("file_conflict");
                    checkpoint.accept("before_publish");Files.move(payload,destination,StandardCopyOption.ATOMIC_MOVE);
                    checkpoint.accept("after_publish");
                    forceDirectory(root);forceDirectory(stage);var stored=inspectLocked(ownerBinding);
                    if(stored==null||!stored.equals(created))throw failure("file_conflict");return stored;
                }finally{
                    try{removeStage(stage,stageKey);}
                    catch(IOException|RuntimeException ignored){/* Recover from the private stage under the same guard. */}
                }
            }
        } catch(Failure known){throw known;}catch(Exception invalid){throw failure("storage_unavailable");}
    }
    private void removeStage(Path stage,Object expectedKey)throws IOException {
        checkRoot();
        if(!Objects.equals(directory(stage).fileKey(),expectedKey))throw failure("file_conflict");
        requireOnly(stage,Set.of(STAGE_MARKER,STAGE_PAYLOAD));
        var payload=stage.resolve(STAGE_PAYLOAD);
        if(Files.exists(payload,LinkOption.NOFOLLOW_LINKS)){
            directory(payload);
            requireOnly(payload,STAGE_FILES);
            for(String name:STAGE_FILES){
                Path file=payload.resolve(name);
                if(Files.exists(file,LinkOption.NOFOLLOW_LINKS))regular(file);
            }
            unlinkPrivate(payload.resolve("image.bin"));
            unlinkPrivate(payload.resolve(IMAGE_PART));
            unlinkPrivate(payload.resolve("receipt.json"));
            unlinkPrivate(payload.resolve(RECEIPT_PART));
            Files.delete(payload);
        }
        unlinkPrivate(stage.resolve(STAGE_MARKER));
        Files.delete(stage);forceDirectory(root);
    }
    private void unlinkPrivate(Path file)throws IOException {
        if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)){regular(file);Files.delete(file);}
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
                Path dir=root.resolve(wanted.storageKey());
                if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))throw failure("missing");
                var actual=descriptor(dir,wanted.binding());
                if(!sameReceipt(actual,wanted))throw failure("file_conflict");
                var image=dir.resolve("image.bin");
                boolean imageExists=Files.exists(image,LinkOption.NOFOLLOW_LINKS);
                boolean tombstone=actual.state().equals("deleted");
                if(actual.state().equals("available")||imageExists)checkedImage(dir,actual);
                checkRoot();
                if(clock.instant().isBefore(Instant.parse(actual.serverExpiresAt())))return false;
                if(tombstone&&!imageExists)return true;
                // A restored image can sit beside an existing tombstone. Keep the tombstone in place.
                if(!tombstone){
                    changeReceipt(dir,state(actual,"deleting"));
                    checkpoint.accept("after_deleting_intent");
                    checkRoot();
                }
                if(Files.exists(image,LinkOption.NOFOLLOW_LINKS)){checkedImage(dir,actual);Files.delete(image);}
                checkpoint.accept("after_image_delete");forceDirectory(dir);if(Files.exists(image,LinkOption.NOFOLLOW_LINKS))throw failure("file_conflict");
                if(!tombstone)changeReceipt(dir,state(actual,"deleted"));
                checkRoot();return true;
            }
        }catch(Failure known){throw known;}catch(Exception invalid){throw failure("storage_unavailable");}
    }
}
