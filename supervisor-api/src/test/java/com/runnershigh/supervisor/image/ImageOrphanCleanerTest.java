package com.runnershigh.supervisor.image;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.runnershigh.supervisor.vision.VisionImage;
import com.runnershigh.supervisor.vision.VisionImageRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** DB(vision_images)에 없는 원본만, 그리고 여유 시간이 지난 것만 지운다. */
class ImageOrphanCleanerTest {

    static final Instant NOW = Instant.parse("2026-11-09T01:00:00Z");
    static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1};

    @TempDir
    Path dir;

    private void age(String fileName, Duration age) throws IOException {
        Files.setLastModifiedTime(dir.resolve(fileName), FileTime.from(NOW.minus(age)));
    }

    @Test
    void DB에_없고_오래된_원본과_임시파일만_지운다() throws IOException {
        LocalDirectoryImageStore store = new LocalDirectoryImageStore(dir);
        store.save("img_known", JPEG, "image/jpeg");
        store.save("img_orphan", JPEG, "image/jpeg");
        store.save("img_fresh", JPEG, "image/jpeg");
        Files.write(dir.resolve(".upload-123.tmp"), JPEG);
        Files.write(dir.resolve("notes.txt"), JPEG); // 저장소 형식이 아닌 파일은 건드리지 않는다
        age("img_known.jpg", Duration.ofHours(2));
        age("img_orphan.jpg", Duration.ofHours(2));
        age("img_fresh.jpg", Duration.ofMinutes(1)); // 아직 커밋 전일 수 있음
        age(".upload-123.tmp", Duration.ofHours(2));
        age("notes.txt", Duration.ofHours(2));

        VisionImageRepository images = mock(VisionImageRepository.class);
        when(images.findAllById(any())).thenReturn(List.of(new VisionImage("img_known", 101L, "s", "f", "image/jpeg",
                JPEG.length, "x", NOW, NOW)));
        ImageOrphanCleaner cleaner = new ImageOrphanCleaner(store, images, Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofMinutes(10));

        assertEquals(2, cleaner.sweepOnce());
        assertTrue(Files.exists(dir.resolve("img_known.jpg")));
        assertFalse(Files.exists(dir.resolve("img_orphan.jpg")));
        assertTrue(Files.exists(dir.resolve("img_fresh.jpg")));
        assertFalse(Files.exists(dir.resolve(".upload-123.tmp")));
        assertTrue(Files.exists(dir.resolve("notes.txt")));
    }

    @Test
    void 저장소가_꺼져_있으면_아무것도_하지_않는다() {
        ImageOrphanCleaner cleaner = new ImageOrphanCleaner(new UnavailableImageStore(), mock(VisionImageRepository.class),
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(10));
        assertEquals(0, cleaner.sweepOnce());
    }
}
