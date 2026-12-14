package com.runnershigh.service.evidence;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static com.runnershigh.service.evidence.FileEvidenceBlobStoreTest.*;
import static org.junit.jupiter.api.Assertions.*;

class StagedEvidenceRecoveryTest {
    private static final Duration RETENTION=Duration.ofDays(7);
    @TempDir Path temporary;

    @Test void killedWriterLeavesVerifiedBytesThatExpireAtTheOriginalStageDeadline() throws Exception {
        for(String checkpoint:List.of("after_data_force","before_publish")){
            var root=temporary.toRealPath().resolve(checkpoint);
            var clock=new MutableClock();
            var store=new FileEvidenceBlobStore(root,clock,100000);
            var writer=startWriter(root,checkpoint);
            try {
                Path stage=stage(root);
                Path image=stage.resolve("payload/image.bin");
                assertArrayEquals(PNG,Files.readAllBytes(image));
                assertTrue(Files.isRegularFile(stage.resolve("stage.json")));
                clock.instant=START.plus(RETENTION).minusMillis(1);
                assertEquals(0,scan(store,clock,"facility").stagesDeleted());
                clock.instant=START.plus(RETENTION);
                var busy=scan(store,clock,"facility");
                assertEquals(1,busy.retry());
                assertTrue(Files.isRegularFile(image));
                stop(writer);
                assertNull(store.inspect(binding(PNG)));
                clock.instant=START.plus(RETENTION).minusMillis(1);
                assertEquals(0,scan(store,clock,"facility").stagesDeleted());
                assertTrue(Files.isRegularFile(image));
                clock.instant=START.plus(RETENTION);
                var deleted=scan(store,clock,"facility");
                assertEquals(1,deleted.stagesDeleted());
                assertTrue(deleted.expired().isEmpty());
                assertFalse(Files.exists(stage));
            } finally {
                if(writer.isAlive())stop(writer);
            }
        }
    }

    @Test void aRetryBeforeStageExpirySetsItsOwnFirstDurableReceipt() throws Exception {
        var root=temporary.toRealPath().resolve("retry");
        var clock=new MutableClock();
        var store=new FileEvidenceBlobStore(root,clock,100000);
        var writer=startWriter(root,"after_data_force");
        stop(writer);
        Path abandoned=stage(root);
        clock.instant=START.plus(Duration.ofDays(3));
        var receipt=store.put(binding(PNG),"image/png",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS);
        assertEquals(clock.instant,java.time.Instant.parse(receipt.storedAt()));
        assertEquals(clock.instant.plus(RETENTION),java.time.Instant.parse(receipt.serverExpiresAt()));
        clock.instant=START.plus(RETENTION);
        assertEquals(1,scan(store,clock,"facility").stagesDeleted());
        assertFalse(Files.exists(abandoned));
        assertEquals(receipt,store.inspect(binding(PNG)));
        try(var lease=store.open(receipt)){assertArrayEquals(PNG,lease.bytes());}
    }

    @Test void deathDuringImageOrReceiptWriteLeavesOnlyRecognizedPartialPaths() throws Exception {
        for(String checkpoint:List.of("during_image_write","during_receipt_write")){
            var root=temporary.toRealPath().resolve(checkpoint);
            var clock=new MutableClock();
            var store=new FileEvidenceBlobStore(root,clock,100000);
            var writer=startWriter(root,checkpoint);
            try {
                Path stage=stage(root),payload=stage.resolve("payload");
                Path image=payload.resolve("image.bin");
                boolean imageIncomplete=checkpoint.equals("during_image_write");
                Path partial=payload.resolve(imageIncomplete?"image.partial":"receipt.partial");
                long completedLength=imageIncomplete?PNG.length:Files.size(stage.resolve("stage.json"));
                assertTrue(Files.size(partial)>0&&Files.size(partial)<completedLength);
                assertFalse(Files.exists(payload.resolve("receipt.json")));
                if(imageIncomplete)assertFalse(Files.exists(image));
                else assertArrayEquals(PNG,Files.readAllBytes(image));
                clock.instant=START.plus(RETENTION);
                assertEquals(1,scan(store,clock,"facility").retry());
                assertTrue(Files.isRegularFile(partial));
                stop(writer);
                clock.instant=START.plus(RETENTION).minusMillis(1);
                assertEquals(0,scan(store,clock,"facility").stagesDeleted());
                assertTrue(Files.size(partial)>0);
                clock.instant=START.plus(RETENTION);
                assertEquals(1,scan(store,clock,"facility").stagesDeleted());
                assertFalse(Files.exists(partial));
                assertFalse(Files.exists(image));
                assertFalse(Files.exists(stage));
                assertNull(store.inspect(binding(PNG)));
            } finally {
                if(writer.isAlive())stop(writer);
            }
        }
    }

    @Test void foreignLegacyAlteredAndUnverifiedBytesArePreserved() throws Exception {
        var root=temporary.toRealPath().resolve("protection");
        var clock=new MutableClock();
        var store=new FileEvidenceBlobStore(root,clock,100000);
        stop(startWriter(root,"after_data_force"));
        Path stage=stage(root);
        Path payload=stage.resolve("payload");
        Path image=payload.resolve("image.bin");
        var mode=PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        var legacy=Files.createDirectory(root.resolve(".stage-44891b20-6c12-413d-a1ef-61df3579bdea"),mode);
        Files.write(legacy.resolve("image.bin"),PNG);
        clock.instant=START.plus(RETENTION);
        var foreign=scan(store,clock,"foreign-facility");
        assertEquals(0,foreign.stagesDeleted());
        assertEquals(1,foreign.stagesUnowned());

        Path extra=Files.createDirectory(payload.resolve("unknown"),mode);
        assertEquals(1,scan(store,clock,"facility").failed());
        assertTrue(Files.isRegularFile(image));
        Files.delete(extra);
        Path impossiblePart=payload.resolve("image.partial");
        Files.createSymbolicLink(impossiblePart,legacy.resolve("image.bin"));
        assertEquals(1,scan(store,clock,"facility").failed());
        assertTrue(Files.isSymbolicLink(impossiblePart));
        assertArrayEquals(PNG,Files.readAllBytes(image));
        Files.delete(impossiblePart);
        var altered=PNG.clone();
        altered[altered.length-1]^=1;
        Files.write(image,altered);
        assertEquals(1,scan(store,clock,"facility").failed());
        assertArrayEquals(altered,Files.readAllBytes(image));
        Files.write(image,new byte[]{PNG[0]});
        assertEquals(1,scan(store,clock,"facility").failed());
        assertTrue(Files.isRegularFile(image));
        Files.write(image,PNG);
        var marker=stage.resolve("stage.json");
        Files.writeString(marker,Files.readString(marker).replace("retention-v1","retention-v2"));
        var tampered=scan(store,clock,"facility");
        assertEquals(1,tampered.failed());
        assertEquals(1,tampered.stagesUnowned());
        assertArrayEquals(PNG,Files.readAllBytes(image));
        assertArrayEquals(PNG,Files.readAllBytes(legacy.resolve("image.bin")));
    }

    private FileEvidenceBlobStore.ReceiptPage scan(FileEvidenceBlobStore store,Clock clock,String facility){
        try(var inventory=store.receiptInventory()){return inventory.page(facility,clock.instant(),20);}
    }

    private static Path stage(Path root)throws Exception {
        try(var children=Files.list(root)){
            var paths=children.filter(path->path.getFileName().toString().startsWith(".stage-")).toList();
            assertEquals(1,paths.size());
            return paths.getFirst();
        }
    }

    private static Process startWriter(Path root,String checkpoint)throws Exception {
        String classpath=String.join(File.pathSeparator,List.of(classPath(Writer.class),classPath(FileEvidenceBlobStore.class),
                classPath(tools.jackson.core.json.JsonFactory.class),classPath(tools.jackson.databind.ObjectMapper.class),
                classPath(com.fasterxml.jackson.annotation.JsonProperty.class)));
        var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",classpath,Writer.class.getName(),root.toString(),checkpoint)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            while(process.isAlive()&&process.getInputStream().available()==0&&System.nanoTime()<deadline)Thread.sleep(10);
            assertTrue(process.isAlive(),"writer did not reach checkpoint");
            assertTrue(process.getInputStream().available()>0,"writer checkpoint timeout");
            assertEquals(1,process.getInputStream().read());
            return process;
        } catch(Exception|AssertionError failure){
            stop(process);
            throw failure;
        }
    }

    private static String classPath(Class<?> type)throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static void stop(Process writer)throws Exception {
        writer.destroyForcibly();
        assertTrue(writer.waitFor(10,TimeUnit.SECONDS));
        assertNotEquals(0,writer.exitValue());
    }

    public static final class Writer {
        public static void main(String[] args)throws Exception {
            var clock=Clock.fixed(START,ZoneOffset.UTC);
            var store=new FileEvidenceBlobStore(Path.of(args[0]),clock,100000,point->{
                if(point.equals(args[1])){
                    System.out.write(1);
                    System.out.flush();
                    try{new CountDownLatch(1).await();}
                    catch(InterruptedException failure){throw new IllegalStateException(failure);}
                }
            });
            store.put(binding(PNG),"image/png",PNG,"retention-v1",EvidenceBlobStore.SEVEN_DAYS_MS);
        }
    }
}
