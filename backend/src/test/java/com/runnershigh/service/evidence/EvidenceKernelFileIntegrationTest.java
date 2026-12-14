package com.runnershigh.service.evidence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.evidence.EvidenceAcquisitionKernelTest.*;

/** Actual Java kernel + private NIO store. Authority and metadata transactions are explicit in-memory fixtures. */
class EvidenceKernelFileIntegrationTest {
    static final byte[] PNG=Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aWQAAAABJRU5ErkJggg==");
    Path root()throws Exception {
        String configured=System.getProperty("rhv.evidence.test-root");
        Path parent;
        if(configured==null)parent=Files.createTempDirectory("evidence-kernel-integration-").toRealPath();
        else {Path base=Path.of(configured);Files.createDirectories(base);parent=Files.createDirectory(base.resolve("kernel-"+UUID.randomUUID())).toRealPath();}
        return parent.resolve("private-evidence");
    }
    @Test void actualFileReceiptSurvivesMetadataFailureAndLocalDeletionWithoutExtendingSevenDays()throws Exception {
        var f=new Fixture(PNG);var files=new FileEvidenceBlobStore(root(),f.clock,1000);f.kernel=f.newKernel(files);
        f.register();var request=f.create();f.clock.advance(12345);
        f.repo.beforeAsset=()->{throw new IllegalStateException("synthetic_metadata_commit_failure");};
        no(f.upload(request));assertTrue(f.repo.assets.isEmpty());
        var first=files.inspect(f.binding);assertNotNull(first);assertEquals("available",first.state());
        assertEquals(at(f.clock.instant()),first.storedAt());assertNotEquals(request.get("requestedAt"),first.storedAt());
        f.clock.advance(9876);f.repo.beforeAsset=()->{};
        f.policy=new EvidencePolicy("local-v1","server-later-v2",DAYS,3600000,100,ListHelper.PNG_ONLY);
        f.kernel=f.newKernel(files);var ack=value(f.upload(request));
        assertEquals(first.storedAt(),ack.get("storedAt"));assertEquals(first.serverExpiresAt(),ack.get("serverExpiresAt"));
        assertEquals("server-v1",f.repo.assets.values().iterator().next().asset().get("serverRetentionPolicyVersion"));
        value(f.kernel.registerLocal(edit(f.local(),"localState","deleted","lastConfirmedAt",at(f.clock.instant())),"student"));
        assertEquals("unverified",f.repo.getLocal(f.binding).get("captureTimeTrust"));
        var read=(EvidenceAcquisitionKernel.ReadValue)f.read(ack).get("value");assertNotNull(read);assertArrayEquals(PNG,read.body());
        f.clock.current=Instant.parse(first.serverExpiresAt()).minusMillis(1);assertFalse(files.deleteExpired(first));
        assertEquals("ok",f.read(ack).get("status"));
        f.clock.current=Instant.parse(first.serverExpiresAt());assertTrue(files.deleteExpired(first));
        var deleted=files.inspect(f.binding);assertEquals("deleted",deleted.state());
        assertEquals(first.storedAt(),deleted.storedAt());assertEquals(first.serverExpiresAt(),deleted.serverExpiresAt());
        no(f.read(ack));no(f.kernel.upload(f.scope,(String)request.get("requestId"),null,"student"));
        var repeated=files.put(f.binding,"image/png",PNG,"server-later-v3",DAYS);
        assertEquals(deleted,repeated);assertEquals("deleted",repeated.state());
    }
    @Test void revokeAfterActualFileReadBlocksResponseAndReleasesNativeLease()throws Exception {
        var f=new Fixture(PNG);var files=new FileEvidenceBlobStore(root(),f.clock,1000);f.kernel=f.newKernel(files);
        f.register();var ack=value(f.upload(f.create()));var original=files.inspect(f.binding);
        EvidenceBlobStore revokeAfterRead=new EvidenceBlobStore(){
            public Descriptor put(Map<String,Object>b,String m,byte[]body,String p,long ttl){return files.put(b,m,body,p,ttl);}
            public Descriptor inspect(Map<String,Object>b){return files.inspect(b);}
            public boolean deleteExpired(Descriptor d){return files.deleteExpired(d);}
            public ReadLease open(Descriptor expected){var lease=files.open(expected);return new ReadLease(){
                public Descriptor descriptor(){return lease.descriptor();}
                public byte[] bytes(){byte[] data=lease.bytes();f.auth.teacher=false;return data;}
                public void verify(){lease.verify();}
                public void close(){lease.close();}
            };}
        };
        f.kernel=f.newKernel(revokeAfterRead);var denied=f.read(ack);no(denied);assertFalse(denied.containsKey("body"));
        f.auth.teacher=true;
        try(var lease=files.open(original)){assertArrayEquals(PNG,lease.bytes());lease.verify();}
        assertEquals("available",files.inspect(f.binding).state());assertEquals(1,f.repo.assets.size());
    }
    private static final class ListHelper {static final java.util.List<String> PNG_ONLY=java.util.List.of("image/png");}
}
