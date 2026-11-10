package com.runnershigh.supervisor.supervisor;

import com.runnershigh.supervisor.alert.AlertService;
import com.runnershigh.supervisor.alert.AlertView;
import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.CurrentPrincipal;
import com.runnershigh.supervisor.image.StoredImage;
import com.runnershigh.supervisor.monitoring.engine.EvidenceType;
import com.runnershigh.supervisor.supervisor.SupervisorViews.EventView;
import com.runnershigh.supervisor.supervisor.SupervisorViews.EvidenceImageView;
import com.runnershigh.supervisor.supervisor.SupervisorViews.MeResponse;
import com.runnershigh.supervisor.supervisor.SupervisorViews.StudentDetailResponse;
import com.runnershigh.supervisor.supervisor.SupervisorViews.StudentListResponse;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 감독관 대시보드 API. 인증 주체의 기관 범위로만 응답한다. */
@RestController
@RequestMapping("/api/supervisor")
public class SupervisorController {

    private final SupervisorQueryService query;
    private final AlertService alerts;

    public SupervisorController(SupervisorQueryService query, AlertService alerts) {
        this.query = query;
        this.alerts = alerts;
    }

    @GetMapping("/me")
    public MeResponse me(@CurrentPrincipal AuthPrincipal p) {
        return query.me(p);
    }

    @GetMapping("/students")
    public StudentListResponse students(@CurrentPrincipal AuthPrincipal p) {
        return query.listStudents(p);
    }

    @GetMapping("/students/{studentId}")
    public StudentDetailResponse student(@CurrentPrincipal AuthPrincipal p, @PathVariable long studentId) {
        return query.detail(p, studentId);
    }

    /** 학생 카메라 캡처 원본 확인(권한 검증 후 바이트로만, 캐시 금지) */
    @GetMapping("/students/{studentId}/images/{imageRef}")
    public ResponseEntity<byte[]> studentImage(@CurrentPrincipal AuthPrincipal p, @PathVariable long studentId,
                                               @PathVariable String imageRef) {
        return imageResponse(query.studentImage(p, studentId, imageRef));
    }

    @GetMapping("/students/{studentId}/events")
    public List<EventView> events(@CurrentPrincipal AuthPrincipal p, @PathVariable long studentId,
                                  @RequestParam(defaultValue = "50") int limit) {
        return query.studentEvents(p, studentId, limit);
    }

    @GetMapping("/alerts")
    public List<AlertView> alerts(@CurrentPrincipal AuthPrincipal p,
                                  @RequestParam(defaultValue = "ALL") AlertService.StatusFilter status,
                                  @RequestParam(defaultValue = "100") int limit) {
        return alerts.list(p, status, limit);
    }

    @PatchMapping("/alerts/{alertId}/acknowledge")
    public AlertView acknowledge(@CurrentPrincipal AuthPrincipal p, @PathVariable long alertId) {
        return alerts.acknowledge(p, alertId);
    }

    @GetMapping("/events/{eventId}/images")
    public List<EvidenceImageView> images(@CurrentPrincipal AuthPrincipal p, @PathVariable long eventId) {
        return query.eventImages(p, eventId);
    }

    /** 원본 이미지는 권한 검증 후 바이트로만 전달한다(공개 URL 노출 금지, 캐시 금지). */
    @GetMapping("/events/{eventId}/images/{selectionType}")
    public ResponseEntity<byte[]> image(@CurrentPrincipal AuthPrincipal p, @PathVariable long eventId,
                                        @PathVariable EvidenceType selectionType) {
        return imageResponse(query.eventImage(p, eventId, selectionType));
    }

    private static ResponseEntity<byte[]> imageResponse(StoredImage img) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(img.contentType()))
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(img.bytes());
    }
}
