package com.runnershigh.supervisor.image;

import com.runnershigh.supervisor.vision.VisionImageRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 이미지 저장소와 DB(vision_images)의 정합성 점검.
 * 수신 트랜잭션이 롤백되면 원본은 바로 지워지지만(FrameIngestService), 원본 저장과 커밋 사이에 서버가 멈추면
 * DB 에 없는 원본이 남을 수 있다. 저장한 지 grace 이상 지났는데 vision_images 에 없는 원본을 지운다.
 * grace 는 저장 중인(아직 커밋 전) 원본을 지우지 않기 위한 여유 시간이다.
 */
@Component
public class ImageOrphanCleaner {

    private static final Logger log = LoggerFactory.getLogger(ImageOrphanCleaner.class);
    static final int BATCH = 500;

    private final ImageStore store;
    private final VisionImageRepository images;
    private final Clock clock;
    private final Duration grace;

    public ImageOrphanCleaner(ImageStore store, VisionImageRepository images, Clock clock,
                              @Value("${supervisor.images.orphan-grace:PT10M}") Duration grace) {
        this.store = store;
        this.images = images;
        this.clock = clock;
        this.grace = grace;
    }

    @Scheduled(fixedDelayString = "${supervisor.images.orphan-sweep-interval:PT1H}",
            initialDelayString = "${supervisor.images.orphan-sweep-interval:PT1H}")
    public void sweep() {
        try {
            int removed = sweepOnce();
            if (removed > 0) {
                log.info("DB 에 없는 이미지 원본 {}개를 정리했습니다.", removed);
            }
        } catch (RuntimeException e) {
            log.warn("이미지 정합성 점검 실패(다음 주기에 다시 시도)", e);
        }
    }

    /** @return 지운 원본·임시 파일 수 */
    public int sweepOnce() {
        if (!store.writable()) {
            return 0;
        }
        Instant cutoff = clock.instant().minus(grace);
        int removed = store.purgeTempFilesBefore(cutoff);
        List<String> candidates = store.listStoredBefore(cutoff, BATCH);
        if (candidates.isEmpty()) {
            return removed;
        }
        Set<String> known = new HashSet<>();
        images.findAllById(candidates).forEach(img -> known.add(img.getImageRef()));
        for (String ref : candidates) {
            if (!known.contains(ref)) {
                store.delete(ref);
                removed++;
            }
        }
        return removed;
    }
}
