package com.runnershigh.supervisor.vision;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.PrincipalType;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.image.ImageFormats;
import com.runnershigh.supervisor.image.ImageStore;
import com.runnershigh.supervisor.monitoring.MonitoringEvents;
import com.runnershigh.supervisor.monitoring.MonitoringProperties;
import com.runnershigh.supervisor.monitoring.StudentMonitoringState;
import com.runnershigh.supervisor.monitoring.StudentMonitoringStateRepository;
import com.runnershigh.supervisor.monitoring.engine.Categories;
import com.runnershigh.supervisor.monitoring.engine.FrameStatus;
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 프레임 수신의 동기 구간: 검증 → 권한 → 중복 확인 → 이미지 저장 → PENDING 저장 → 202.
 * 판정은 커밋 후 {@link com.runnershigh.supervisor.monitoring.FrameDispatcher} 가 학생별 순서대로 비동기 처리한다.
 *
 * <h2>frameId 중복</h2>
 * vision_frames.frame_id 는 DB UNIQUE(uk_vision_frames_frame_id)다. 같은 frameId 가 다시 오면 처음 받은 내용과 비교한다.
 * <ul>
 *   <li>다른 학생의 frameId → 409 FRAME_ID_CONFLICT (그 프레임 정보는 알려 주지 않음)</li>
 *   <li>내용(세션·캡처 시각·분석 상태·카테고리·이미지)이 같음 → 200 DUPLICATE (재전송, 멱등)</li>
 *   <li>내용이 다름 → 409 FRAME_ID_CONTENT_MISMATCH. 처음 받은 내용을 유지하고 새 내용은 버린다.</li>
 * </ul>
 * 동시에 같은 frameId 가 들어와 저장 단계에서 제약 위반이 나면 {@link #resolveAfterConstraintViolation} 이 같은 규칙으로
 * 다시 판단한다. frameId 가 아닌 다른 제약 위반은 DUPLICATE 로 바꾸지 않고 그대로 실패시킨다.
 *
 * <h2>이미지와 DB 정합성</h2>
 * 원본을 저장소에 먼저 쓰고 같은 트랜잭션에서 vision_images·vision_frames 를 저장한다. 트랜잭션이 커밋되지 않으면
 * (중복 경합·DB 오류 등) 방금 쓴 원본을 지운다. 그 사이 서버가 죽어 남은 원본은 {@link com.runnershigh.supervisor.image.ImageOrphanCleaner} 가 치운다.
 */
@Service
public class FrameIngestService {

    private static final Logger log = LoggerFactory.getLogger(FrameIngestService.class);

    private final StudentRepository students;
    private final MonitoringSessionRepository sessions;
    private final VisionFrameRepository frames;
    private final VisionImageRepository images;
    private final StudentMonitoringStateRepository states;
    private final ImageStore imageStore;
    private final MonitoringProperties properties;
    private final ApplicationEventPublisher publisher;
    private final Clock clock;
    private final long maxImageBytes;

    public FrameIngestService(StudentRepository students, MonitoringSessionRepository sessions,
                              VisionFrameRepository frames, VisionImageRepository images,
                              StudentMonitoringStateRepository states, ImageStore imageStore,
                              MonitoringProperties properties, ApplicationEventPublisher publisher, Clock clock,
                              @Value("${supervisor.images.max-bytes:2097152}") long maxImageBytes) {
        this.students = students;
        this.sessions = sessions;
        this.frames = frames;
        this.images = images;
        this.states = states;
        this.imageStore = imageStore;
        this.properties = properties;
        this.publisher = publisher;
        this.clock = clock;
        this.maxImageBytes = maxImageBytes;
    }

    /**
     * @param imageBytes 학생 기기가 올린 캡처 원본(없으면 null). 있으면 저장 후 그 참조값을 프레임에 연결한다.
     */
    @Transactional
    public IngestResponse accept(AuthPrincipal principal, VisionResultRequest req, byte[] imageBytes) {
        Instant now = clock.instant();
        Instant capturedAt = req.capturedAt().toInstant();
        if (capturedAt.isAfter(now.plus(properties.effectiveMaxClockSkew()))) {
            throw ApiException.badRequest("CAPTURED_AT_IN_FUTURE", "캡처 시각이 서버 시각보다 미래입니다.");
        }
        FrameStatus frameStatus = req.effectiveStatus();
        if (frameStatus == FrameStatus.OK && req.categories() == null) {
            throw ApiException.badRequest("CATEGORIES_REQUIRED", "분석된 프레임에는 categories 가 필요합니다.");
        }
        if (imageBytes != null && req.imageRef() != null) {
            throw ApiException.badRequest("IMAGE_CONFLICT", "이미지 파일과 imageRef 를 함께 보낼 수 없습니다.");
        }

        Student student = students.findById(req.studentId()).orElseThrow(() -> ApiException.notFound("학생"));
        StudentAccess.check(principal, student);
        sessions.findById(req.sessionId()).ifPresent(s -> {
            if (!s.getStudentId().equals(student.getId())) {
                throw ApiException.conflict("SESSION_STUDENT_MISMATCH", "다른 학생의 세션 ID 입니다.");
            }
        });

        var existing = frames.findByFrameId(req.frameId());
        if (existing.isPresent()) {
            return resolveExisting(existing.get(), student, req, capturedAt, frameStatus, imageBytes);
        }

        // 클라이언트가 지정한 imageRef 는 서버가 소유권을 확인한 경우에만 프레임(→ 근거 이미지)에 연결한다.
        String imageRef = verifiedClientImageRef(principal, student, req.imageRef());
        boolean stored = false;
        if (imageBytes != null) {
            String contentType = validateImage(imageBytes);
            if (imageStore.writable()) {
                imageRef = "img_" + UUID.randomUUID().toString().replace("-", "");
                imageStore.save(imageRef, imageBytes, contentType);
                deleteImageIfNotCommitted(imageRef);
                images.save(new VisionImage(imageRef, student.getId(), req.sessionId(), req.frameId(), contentType,
                        imageBytes.length, sha256(imageBytes), capturedAt, now));
                stored = true;
            } else {
                log.warn("이미지 저장소가 꺼져 있어 원본을 저장하지 않았습니다: frameId={}", req.frameId());
            }
        }

        Categories categories = frameStatus == FrameStatus.OK ? req.categories().toCategories() : null;
        CategoryConfidences confidences = frameStatus == FrameStatus.OK ? req.categories().toConfidences() : null;
        frames.saveAndFlush(new VisionFrame(req.frameId(), student.getId(), req.sessionId(), capturedAt, now,
                frameStatus, categories, confidences, imageRef, FrameOutcome.PENDING));
        publisher.publishEvent(new MonitoringEvents.FramesAccepted(student.getId()));
        return new IngestResponse(req.frameId(), IngestResponse.Result.ACCEPTED, imageRef, imageRef != null);
    }

    /**
     * 저장 단계에서 제약 위반이 났을 때(accept 트랜잭션은 이미 롤백됨) 새 트랜잭션으로 원인을 확인한다.
     * 같은 frameId 가 먼저 커밋되어 있으면 중복 규칙으로 판단하고, 아니면 frameId 와 무관한 위반이므로 그대로 던진다.
     */
    @Transactional(readOnly = true)
    public IngestResponse resolveAfterConstraintViolation(AuthPrincipal principal, VisionResultRequest req,
                                                          byte[] imageBytes, DataIntegrityViolationException cause) {
        VisionFrame existing = frames.findByFrameId(req.frameId()).orElseThrow(() -> cause);
        Student student = students.findById(req.studentId()).orElseThrow(() -> ApiException.notFound("학생"));
        StudentAccess.check(principal, student);
        return resolveExisting(existing, student, req, req.capturedAt().toInstant(), req.effectiveStatus(), imageBytes);
    }

    private IngestResponse resolveExisting(VisionFrame existing, Student student, VisionResultRequest req,
                                           Instant capturedAt, FrameStatus frameStatus, byte[] imageBytes) {
        if (!existing.getStudentId().equals(student.getId())) {
            // 다른 학생의 frameId: 그 프레임의 이미지 참조값을 알려 주지 않는다.
            throw ApiException.conflict("FRAME_ID_CONFLICT", "이미 다른 학생에게 사용된 frameId 입니다.");
        }
        boolean withCategories = frameStatus == FrameStatus.OK && req.categories() != null;
        Categories categories = withCategories ? req.categories().toCategories() : null;
        CategoryConfidences confidences = withCategories ? req.categories().toConfidences() : null;
        boolean same = existing.sameContent(student.getId(), req.sessionId(), capturedAt, frameStatus, categories,
                confidences)
                && sameImage(existing, req.imageRef(), imageBytes);
        if (!same) {
            log.warn("같은 frameId 에 다른 내용이 들어와 거부했습니다: frameId={}", req.frameId());
            throw ApiException.conflict("FRAME_ID_CONTENT_MISMATCH",
                    "같은 frameId 로 다른 내용이 이미 접수되었습니다. 새 프레임은 새 frameId 로 보내세요.");
        }
        return new IngestResponse(req.frameId(), IngestResponse.Result.DUPLICATE, existing.getImageRef(),
                existing.getImageRef() != null);
    }

    /**
     * 재전송의 이미지가 처음 받은 것과 같은지.
     * 업로드 원본은 SHA-256 으로, 클라이언트 지정 imageRef 는 값으로 비교한다.
     * 처음에 저장소가 꺼져 있어 원본을 저장하지 않은 경우(참조 없음)는 저장소가 지금도 꺼져 있을 때만 같은 것으로 본다.
     */
    private boolean sameImage(VisionFrame existing, String clientRef, byte[] imageBytes) {
        String storedRef = existing.getImageRef();
        if (imageBytes != null) {
            if (storedRef == null) {
                return !imageStore.writable();
            }
            return images.findById(storedRef)
                    .map(img -> img.getSha256().equals(sha256(imageBytes)))
                    .orElse(false);
        }
        if (clientRef != null && !clientRef.isBlank()) {
            return clientRef.equals(storedRef);
        }
        return storedRef == null;
    }

    /** 트랜잭션이 커밋되지 않으면(롤백·실패) 방금 저장한 원본을 지워 DB 에 없는 이미지가 남지 않게 한다. */
    private void deleteImageIfNotCommitted(String imageRef) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    return;
                }
                try {
                    imageStore.delete(imageRef);
                } catch (RuntimeException e) {
                    // 지우지 못한 원본은 ImageOrphanCleaner 가 다시 정리한다.
                    log.warn("커밋되지 않은 이미지 원본을 지우지 못했습니다: imageRef={}", imageRef, e);
                }
            }
        });
    }

    /**
     * 클라이언트가 보낸 imageRef 검증.
     * <ul>
     *   <li>학생 기기 토큰: 허용하지 않는다(이미지는 /api/vision/frames 로 함께 올리고 참조값은 서버가 만든다).</li>
     *   <li>수집 서비스 토큰: 이 서버에 저장된 이미지(vision_images)이고 같은 학생 소유일 때만 허용한다.</li>
     * </ul>
     * 존재하지 않는 참조와 남의 참조를 같은 응답으로 거부해 다른 학생 이미지의 존재 여부를 드러내지 않는다.
     */
    String verifiedClientImageRef(AuthPrincipal principal, Student student, String clientRef) {
        if (clientRef == null || clientRef.isBlank()) {
            return null;
        }
        if (principal.type() != PrincipalType.INGEST_SERVICE) {
            throw new ApiException(HttpStatus.FORBIDDEN, "IMAGE_REF_NOT_ALLOWED",
                    "학생 기기는 imageRef 를 직접 지정할 수 없습니다. 이미지는 /api/vision/frames 로 함께 보내세요.");
        }
        return images.findByImageRefAndStudentId(clientRef, student.getId())
                .map(VisionImage::getImageRef)
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "IMAGE_REF_NOT_OWNED",
                        "이 학생의 이미지로 확인되지 않는 imageRef 입니다."));
    }

    @Transactional(readOnly = true)
    public FrameStatusResponse frameStatus(AuthPrincipal principal, String frameId) {
        VisionFrame f = frames.findByFrameId(frameId).orElseThrow(() -> ApiException.notFound("프레임"));
        Student student = students.findById(f.getStudentId()).orElseThrow(() -> ApiException.notFound("프레임"));
        try {
            StudentAccess.check(principal, student);
        } catch (ApiException e) {
            throw ApiException.notFound("프레임");
        }
        var status = states.findById(student.getId())
                .filter(s -> f.getSessionId().equals(s.getSessionId()))
                .map(StudentMonitoringState::getStatus).orElse(null);
        return new FrameStatusResponse(f.getFrameId(), f.getOutcome(), f.getCapturedAt(), f.getReceivedAt(),
                f.getProcessedAt(), f.getImageRef(), status);
    }

    @Transactional(readOnly = true)
    public VisionMeResponse me(AuthPrincipal principal) {
        if (principal.type() == PrincipalType.STUDENT && principal.studentId() != null) {
            Student s = students.findById(principal.studentId()).orElseThrow(() -> ApiException.notFound("학생"));
            return new VisionMeResponse(principal.type(), principal.institutionId(), s.getId(), s.getName(), s.getSeatLabel());
        }
        return new VisionMeResponse(principal.type(), principal.institutionId(), null, null, null);
    }

    private String validateImage(byte[] bytes) {
        if (bytes.length == 0) {
            throw ApiException.badRequest("IMAGE_EMPTY", "이미지가 비어 있습니다.");
        }
        if (bytes.length > maxImageBytes) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "IMAGE_TOO_LARGE",
                    "이미지가 너무 큽니다(최대 " + (maxImageBytes / 1024) + "KB).");
        }
        return ImageFormats.detect(bytes).orElseThrow(() ->
                new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "IMAGE_TYPE_UNSUPPORTED", "JPEG·PNG·WebP 이미지만 받습니다."));
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
