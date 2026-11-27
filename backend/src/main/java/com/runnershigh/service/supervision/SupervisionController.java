package com.runnershigh.service.supervision;

import com.runnershigh.service.auth.AccountPrincipal;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 감독관 실시간 API(SPEC-018-WI-03). 인증은 팀 세션·CSRF(ADR-0007), 권한은 팀 AccessService.
 * 감독관 화면은 15초마다 조회한다(WebSocket 없음, ADR-0011 결정 14).
 */
@RestController
public class SupervisionController {

    private final LiveStatusService live;
    private final ObjectProvider<LiveStatusQueue> liveQueue;
    private final SupervisionQueryService query;
    private final ClassroomService classrooms;
    private final AlertAckService alerts;

    public SupervisionController(LiveStatusService live, SupervisionQueryService query, ClassroomService classrooms,
                                 AlertAckService alerts, ObjectProvider<LiveStatusQueue> liveQueue) {
        this.live = live;
        this.liveQueue = liveQueue;
        this.query = query;
        this.classrooms = classrooms;
        this.alerts = alerts;
    }

    /** 학생 기기 1분 최신 상태 보고 */
    @PostMapping("/api/supervision/live-status")
    public ResponseEntity<?> report(@AuthenticationPrincipal AccountPrincipal actor, @RequestBody Map<String, Object> body) {
        var queue = liveQueue.getIfAvailable();
        return http(queue == null ? live.report(actor.accountId(), body) : queue.submit(actor, body));
    }

    @GetMapping("/api/supervision/{facilityId}/classrooms")
    public ResponseEntity<?> classrooms(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId) {
        return http(query.classrooms(actor.accountId(), facilityId));
    }

    @GetMapping("/api/supervision/{facilityId}/classrooms/{classroomId}")
    public ResponseEntity<?> classroom(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                       @PathVariable String classroomId) {
        return http(query.classroom(actor.accountId(), facilityId, classroomId));
    }

    @GetMapping("/api/supervision/{facilityId}/students/{studentId}")
    public ResponseEntity<?> student(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                     @PathVariable String studentId) {
        return http(query.student(actor.accountId(), facilityId, studentId));
    }

    @GetMapping("/api/supervision/{facilityId}/students/{studentId}/report")
    public ResponseEntity<?> report(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                    @PathVariable String studentId, @RequestParam(defaultValue = "60") int minutes) {
        return http(query.report(actor.accountId(), facilityId, studentId, minutes));
    }

    @GetMapping("/api/supervision/{facilityId}/alerts")
    public ResponseEntity<?> alerts(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                    @RequestParam(defaultValue = "open") String status,
                                    @RequestParam(defaultValue = "50") int limit) {
        return http(query.alerts(actor.accountId(), facilityId, status, limit));
    }

    @PostMapping("/api/supervision/{facilityId}/alerts/{alertId}/acknowledge")
    public ResponseEntity<?> acknowledge(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                         @PathVariable String alertId) {
        return http(alerts.acknowledge(actor.accountId(), facilityId, alertId));
    }

    // ------------------------------------------------------------------ 반 관리(학습관 관리자)

    @PostMapping("/api/supervision/{facilityId}/classrooms")
    public ResponseEntity<?> create(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                    @RequestBody Map<String, Object> body) {
        return http(classrooms.create(actor.accountId(), facilityId, body));
    }

    @PostMapping("/api/supervision/{facilityId}/classrooms/{classroomId}")
    public ResponseEntity<?> update(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                    @PathVariable String classroomId, @RequestBody Map<String, Object> body) {
        return http(classrooms.update(actor.accountId(), facilityId, classroomId, body));
    }

    @GetMapping("/api/supervision/{facilityId}/classrooms/{classroomId}/members")
    public ResponseEntity<?> members(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                     @PathVariable String classroomId) {
        return http(classrooms.members(actor.accountId(), facilityId, classroomId));
    }

    @PutMapping("/api/supervision/{facilityId}/classrooms/{classroomId}/students")
    public ResponseEntity<?> students(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                      @PathVariable String classroomId, @RequestBody Map<String, Object> body) {
        return http(classrooms.replaceStudents(actor.accountId(), facilityId, classroomId, body));
    }

    @PutMapping("/api/supervision/{facilityId}/classrooms/{classroomId}/teachers")
    public ResponseEntity<?> teachers(@AuthenticationPrincipal AccountPrincipal actor, @PathVariable String facilityId,
                                      @PathVariable String classroomId, @RequestBody Map<String, Object> body) {
        return http(classrooms.replaceTeachers(actor.accountId(), facilityId, classroomId, body));
    }

    private static ResponseEntity<?> http(SupervisionResult r) {
        return ResponseEntity.status(r.httpStatus()).header("Cache-Control", "private, no-store").body(r.body());
    }
}
