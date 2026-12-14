package com.runnershigh.service.studentnav;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.studentnav.StudentNavAccess.Me;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 학습 성향 진단·선택과목 추천 API(SPEC-018-WI-07). 학생 본인 계정만, 팀 세션 로그인·CSRF. */
@RestController
public class GuidanceController {
    private final StudentNavAccess access;
    private final GuidanceService guidance;
    private final Clock clock;

    public GuidanceController(StudentNavAccess access, GuidanceService guidance, Clock clock) {
        this.access = access;
        this.guidance = guidance;
        this.clock = clock;
    }

    private Me me(AccountPrincipal p) {
        return access.me(p.accountId(), clock.instant());
    }

    @GetMapping("/api/student-nav/assessment")
    public Object assessment(@AuthenticationPrincipal AccountPrincipal p) {
        return guidance.assessment(me(p));
    }

    @PostMapping("/api/student-nav/assessment/results")
    public Object submit(@AuthenticationPrincipal AccountPrincipal p, @RequestBody Map<String, Object> body) {
        return guidance.submit(me(p), body);
    }

    @GetMapping("/api/student-nav/subject-guidance")
    public Object subjectGuidance(@AuthenticationPrincipal AccountPrincipal p) {
        return guidance.guidance(me(p));
    }

    @PutMapping("/api/student-nav/subject-guidance/self-reports")
    public Object selfReports(@AuthenticationPrincipal AccountPrincipal p, @RequestBody Map<String, Object> body) {
        return guidance.putSelfReports(me(p), body);
    }

    @PutMapping("/api/student-nav/subject-guidance/careers")
    public Object careers(@AuthenticationPrincipal AccountPrincipal p, @RequestBody Map<String, Object> body) {
        return guidance.putCareers(me(p), body);
    }

    @PostMapping("/api/student-nav/subject-guidance/recommendations")
    public Object recommend(@AuthenticationPrincipal AccountPrincipal p, @RequestBody Map<String, Object> body) {
        return guidance.recommend(me(p), body);
    }

    @ExceptionHandler(NavException.class)
    public ResponseEntity<?> failure(NavException e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", e.status() == 404 ? "not_found" : e.status() == 403 ? "forbidden" : e.status() == 409 ? "conflict" : "invalid_request");
        m.put("code", e.code());
        m.put("message", e.getMessage());
        return ResponseEntity.status(e.status()).header("Cache-Control", "private, no-store").body(m);
    }
}
