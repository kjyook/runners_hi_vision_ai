package com.runnershigh.supervisor.vision;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.CurrentPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.monitoring.FrameDispatcher;
import com.runnershigh.supervisor.monitoring.LaneResult;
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
import org.springframework.web.util.UriComponentsBuilder;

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

    /** 세션 상태 조회. 변경 요청이 202(IN_PROGRESS)·503 으로 끝났을 때 실제 상태를 확인한다. */
    @GetMapping("/sessions/{sessionId}")
    public SessionStatusResponse session(@CurrentPrincipal AuthPrincipal principal, @PathVariable String sessionId) {
        return monitoring.sessionStatus(principal, sessionId);
    }

    /**
     * 세션 휴식·재개·종료. 같은 학생의 프레임 처리와 순서가 섞이지 않도록 판정 레인에서 실행한다.
     * <ul>
     *   <li>200: 반영됨(change=APPLIED) 또는 이미 그 상태(UNCHANGED). 목표 상태 지정이라 반복해도 안전하다.</li>
     *   <li>202: 대기 시간을 넘겼지만 실행 중이라 끝까지 반영된다. Location 의 GET 으로 결과를 확인한다.</li>
     *   <li>503 SESSION_CHANGE_NOT_APPLIED: 시작 전에 취소되어 반영되지 않았다. 같은 요청을 다시 보내면 된다.</li>
     * </ul>
     */
    @PatchMapping("/sessions/{sessionId}")
    public ResponseEntity<SessionStatusResponse> updateSession(@CurrentPrincipal AuthPrincipal principal,
                                                               @PathVariable String sessionId,
                                                               @Valid @RequestBody SessionUpdateRequest request) {
        long studentId = monitoring.studentIdOfSession(sessionId);
        LaneResult<SessionStatusResponse> result = dispatcher.runInLane(studentId,
                () -> monitoring.changeSessionState(principal, sessionId, request.state()));
        return switch (result.status()) {
            case COMPLETED -> ResponseEntity.ok(result.value());
            case STILL_RUNNING -> ResponseEntity.accepted()
                    .location(UriComponentsBuilder.fromPath("/api/vision/sessions/{id}")
                            .buildAndExpand(sessionId).encode().toUri())
                    .body(new SessionStatusResponse(sessionId, request.state(), null,
                            SessionStatusResponse.Change.IN_PROGRESS));
            case CANCELLED_NOT_STARTED -> throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "SESSION_CHANGE_NOT_APPLIED", "처리가 지연되어 세션 변경을 반영하지 않았습니다. 다시 시도하세요.");
        };
    }

    private ResponseEntity<IngestResponse> accepted(AuthPrincipal principal, VisionResultRequest request, byte[] image) {
        IngestResponse response;
        try {
            response = ingest.accept(principal, request, image);
        } catch (DataIntegrityViolationException e) {
            // 같은 frameId 가 동시에 들어와 먼저 커밋된 쪽이 있는 경우만 중복 규칙으로 판단한다.
            // 다른 제약 위반은 DUPLICATE 로 감추지 않고 실패시킨다.
            response = ingest.resolveAfterConstraintViolation(principal, request, image, e);
        }
        HttpStatus status = response.result() == IngestResponse.Result.ACCEPTED ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).body(response);
    }
}
