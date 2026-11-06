package com.runnershigh.supervisor.vision;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.CurrentPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.monitoring.FrameDispatcher;
import com.runnershigh.supervisor.monitoring.MonitoringService;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import java.io.IOException;
import java.util.Set;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 학생 측(카메라·Vision AI) 입력 API. 수신은 202 로 즉시 응답하고 판정은 비동기로 처리한다.
 */
@RestController
@RequestMapping("/api/vision")
public class VisionResultController {

    private final FrameIngestService ingest;
    private final MonitoringService monitoring;
    private final FrameDispatcher dispatcher;
    private final ObjectMapper objectMapper;
    private final Validator validator;

    public VisionResultController(FrameIngestService ingest, MonitoringService monitoring, FrameDispatcher dispatcher,
                                  ObjectMapper objectMapper, Validator validator) {
        this.ingest = ingest;
        this.monitoring = monitoring;
        this.dispatcher = dispatcher;
        this.objectMapper = objectMapper;
        this.validator = validator;
    }

    @GetMapping("/me")
    public VisionMeResponse me(@CurrentPrincipal AuthPrincipal principal) {
        return ingest.me(principal);
    }

    /** 분석 결과만 보낼 때(이미지는 기존 시스템 참조값 imageRef 로 연결) */
    @PostMapping(value = "/results", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<IngestResponse> results(@CurrentPrincipal AuthPrincipal principal,
                                                  @Valid @RequestBody VisionResultRequest request) {
        return accepted(principal, request, null);
    }

    /**
     * 카메라 캡처 이미지 + 분석 결과를 함께 보낼 때(multipart/form-data).
     * 파트: metadata(JSON, VisionResultRequest 와 같은 형식, imageRef 생략) · image(JPEG/PNG/WebP, 선택)
     */
    @PostMapping(value = "/frames", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<IngestResponse> frames(@CurrentPrincipal AuthPrincipal principal,
                                                 @RequestPart("metadata") String metadata,
                                                 @RequestPart(value = "image", required = false) MultipartFile image) {
        VisionResultRequest request;
        try {
            request = objectMapper.readValue(metadata, VisionResultRequest.class);
        } catch (IOException e) {
            throw ApiException.badRequest("INVALID_REQUEST", "metadata 형식이 올바르지 않습니다.");
        }
        Set<ConstraintViolation<VisionResultRequest>> violations = validator.validate(request);
        if (!violations.isEmpty()) {
            ConstraintViolation<VisionResultRequest> v = violations.iterator().next();
            throw ApiException.badRequest("INVALID_REQUEST", v.getPropertyPath() + ": " + v.getMessage());
        }
        byte[] bytes = null;
        if (image != null && !image.isEmpty()) {
            try {
                bytes = image.getBytes();
            } catch (IOException e) {
                throw ApiException.badRequest("IMAGE_UNREADABLE", "이미지를 읽지 못했습니다.");
            }
        }
        return accepted(principal, request, bytes);
    }

    /** 보낸 프레임의 처리 결과 확인(PENDING → APPLIED 등) */
    @GetMapping("/frames/{frameId}")
    public FrameStatusResponse frameStatus(@CurrentPrincipal AuthPrincipal principal, @PathVariable String frameId) {
        return ingest.frameStatus(principal, frameId);
    }

    /** 세션 휴식·재개·종료. 같은 학생의 프레임 처리와 순서가 섞이지 않도록 판정 레인에서 실행한다. */
    @PatchMapping("/sessions/{sessionId}")
    public ResponseEntity<Void> updateSession(@CurrentPrincipal AuthPrincipal principal,
                                              @PathVariable String sessionId,
                                              @Valid @RequestBody SessionUpdateRequest request) {
        long studentId = monitoring.studentIdOfSession(sessionId);
        dispatcher.runInLane(studentId, () -> {
            monitoring.changeSessionState(principal, sessionId, request.state());
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    private ResponseEntity<IngestResponse> accepted(AuthPrincipal principal, VisionResultRequest request, byte[] image) {
        IngestResponse response;
        try {
            response = ingest.accept(principal, request, image);
        } catch (DataIntegrityViolationException e) {
            // 같은 frameId 가 동시에 두 번 들어온 경우: 먼저 저장된 쪽만 처리된다.
            response = new IngestResponse(request.frameId(), IngestResponse.Result.DUPLICATE, null, false);
        }
        HttpStatus status = response.result() == IngestResponse.Result.ACCEPTED ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).body(response);
    }
}
