package com.runnershigh.service.studentnav;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.studentnav.NavViews.MeView;
import com.runnershigh.service.studentnav.StudentNavAccess.Me;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 학생 학습 내비게이션 API(SPEC-017 이식, SPEC-018-WI-04). 팀 세션 로그인·CSRF(ADR-0007),
 * 학생 ID 는 세션 계정의 student 소속에서만 얻는다. 세션 시작·휴식·종료는 팀 /api/study/session/commands 를 쓴다.
 */
@RestController
public class StudentNavController {

    private final StudentNavAccess access;
    private final PlanService plans;
    private final SessionService sessions;
    private final ReflectionService reflections;
    private final NavigationService navigation;
    private final ReportService reports;
    private final RoutineService routines;
    private final NavRepository repo;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public StudentNavController(StudentNavAccess access, PlanService plans, SessionService sessions, ReflectionService reflections,
                                NavigationService navigation, ReportService reports, RoutineService routines, NavRepository repo,
                                JdbcTemplate jdbc, Clock clock) {
        this.access = access;
        this.plans = plans;
        this.sessions = sessions;
        this.reflections = reflections;
        this.navigation = navigation;
        this.reports = reports;
        this.routines = routines;
        this.repo = repo;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    private Me me(AccountPrincipal p) {
        return access.me(p.accountId(), clock.instant());
    }

    private LocalDate date(String raw) {
        return raw == null ? LocalDate.now(clock.withZone(StudyMetrics.ZONE)) : NavInput.date(raw, "date");
    }

    @GetMapping("/api/student-nav/me")
    public MeView meView(@AuthenticationPrincipal AccountPrincipal p) {
        Me me = me(p);
        String name = jdbc.queryForObject("SELECT display_name FROM rhv_student WHERE student_id=? AND facility_id=?", String.class,
                me.studentId(), me.facilityId());
        return new MeView(me.studentId(), name, me.facilityId(), me.facilityName(), StudyMetrics.ZONE.getId());
    }

    @GetMapping("/api/student-nav/subjects")
    public Object subjects(@AuthenticationPrincipal AccountPrincipal p) {
        return plans.subjects(me(p));
    }

    /** 과목 추가(학습관 관리자). facility 단위 과목 */
    @PostMapping("/api/student-nav/facilities/{facilityId}/subjects")
    public Object addSubject(@AuthenticationPrincipal AccountPrincipal p, @PathVariable String facilityId,
                             @RequestBody Map<String, Object> raw) {
        access.requireManager(p.accountId(), facilityId, clock.instant());
        Map<String, Object> b = NavInput.body(raw, Set.of("name", "displayOrder"));
        String name = NavInput.text(b, "name", 50, true);
        Integer order = NavInput.integer(b, "displayOrder", 0, 10_000);
        String id = NavIds.next("subject");
        repo.insertSubject(id, facilityId, name, order == null ? 0 : order, clock.instant());
        return new NavViews.SubjectView(id, name);
    }

    // ---- 계획 ----

    @GetMapping("/api/student-nav/study-plans")
    public Object plans(@AuthenticationPrincipal AccountPrincipal p, @RequestParam(required = false) String date) {
        return plans.list(me(p), date(date));
    }

    @PostMapping("/api/student-nav/study-plans")
    public ResponseEntity<?> createPlan(@AuthenticationPrincipal AccountPrincipal p, @RequestBody Map<String, Object> body) {
        return ResponseEntity.status(201).body(plans.create(me(p), body));
    }

    @PatchMapping("/api/student-nav/study-plans/{planId}")
    public Object updatePlan(@AuthenticationPrincipal AccountPrincipal p, @PathVariable String planId, @RequestBody Map<String, Object> body) {
        return plans.update(me(p), planId, body);
    }

    @DeleteMapping("/api/student-nav/study-plans/{planId}")
    public ResponseEntity<?> deletePlan(@AuthenticationPrincipal AccountPrincipal p, @PathVariable String planId) {
        plans.delete(me(p), planId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/student-nav/study-plans/{planId}/progress")
    public Object progress(@AuthenticationPrincipal AccountPrincipal p, @PathVariable String planId, @RequestBody Map<String, Object> body,
                           @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (key != null && !key.isBlank() && !NavInput.ID.matcher(key.strip()).matches())
            throw NavException.bad("invalid_idempotency_key", "요청 키 형식이 잘못되었습니다.");
        return plans.record(me(p), planId, body, key == null || key.isBlank() ? null : key.strip());
    }

    // ---- 학습 세션(팀 세션 연결) ----

    @GetMapping("/api/student-nav/study-sessions/current")
    public Object current(@AuthenticationPrincipal AccountPrincipal p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("session", sessions.current(me(p)).orElse(null));
        return m;
    }

    @GetMapping("/api/student-nav/study-sessions/{sessionId}")
    public Object session(@AuthenticationPrincipal AccountPrincipal p, @PathVariable String sessionId) {
        return sessions.get(me(p), sessionId);
    }

    @PutMapping("/api/student-nav/study-sessions/{sessionId}/link")
    public Object link(@AuthenticationPrincipal AccountPrincipal p, @PathVariable String sessionId, @RequestBody Map<String, Object> body) {
        return sessions.link(me(p), sessionId, body);
    }

    @PostMapping("/api/student-nav/break-suggestions")
    public ResponseEntity<?> breakDecision(@AuthenticationPrincipal AccountPrincipal p, @RequestBody Map<String, Object> body) {
        routines.recordBreakDecision(me(p), body);
        return ResponseEntity.noContent().build();
    }

    // ---- 하루 메모 ----

    @GetMapping("/api/student-nav/reflections/{date}")
    public Object reflection(@AuthenticationPrincipal AccountPrincipal p, @PathVariable String date) {
        return reflections.get(me(p), NavInput.date(date, "date"));
    }

    @PutMapping("/api/student-nav/reflections/{date}")
    public Object putReflection(@AuthenticationPrincipal AccountPrincipal p, @PathVariable String date, @RequestBody Map<String, Object> body) {
        return reflections.put(me(p), NavInput.date(date, "date"), body);
    }

    // ---- 홈·리포트·루틴 ----

    @GetMapping("/api/student-nav/navigation")
    public Object navigation(@AuthenticationPrincipal AccountPrincipal p) {
        return navigation.home(me(p));
    }

    @GetMapping("/api/student-nav/reports/daily")
    public Object daily(@AuthenticationPrincipal AccountPrincipal p, @RequestParam(required = false) String date) {
        return reports.daily(me(p), date(date));
    }

    @GetMapping("/api/student-nav/reports/weekly")
    public Object weekly(@AuthenticationPrincipal AccountPrincipal p, @RequestParam(required = false) String weekStart) {
        return reports.weekly(me(p), date(weekStart));
    }

    @GetMapping("/api/student-nav/reports/monthly")
    public Object monthly(@AuthenticationPrincipal AccountPrincipal p, @RequestParam(required = false) String month) {
        YearMonth m;
        try {
            m = month == null ? YearMonth.from(LocalDate.now(clock.withZone(StudyMetrics.ZONE))) : YearMonth.parse(month);
        } catch (RuntimeException e) {
            throw NavException.bad("invalid_month", "month 는 YYYY-MM 형식이어야 합니다.");
        }
        return reports.monthly(me(p), m);
    }

    @GetMapping("/api/student-nav/availabilities")
    public Object availabilities(@AuthenticationPrincipal AccountPrincipal p) {
        return routines.availabilities(me(p));
    }

    @PutMapping("/api/student-nav/availabilities")
    public Object putAvailabilities(@AuthenticationPrincipal AccountPrincipal p, @RequestBody Map<String, Object> body) {
        return routines.replaceAvailabilities(me(p), body);
    }

    @GetMapping("/api/student-nav/routines")
    public Object routine(@AuthenticationPrincipal AccountPrincipal p, @RequestParam(required = false) String date) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("routine", routines.find(me(p), date(date)).orElse(null));
        return m;
    }

    @PostMapping("/api/student-nav/routines")
    public Object generateRoutine(@AuthenticationPrincipal AccountPrincipal p, @RequestParam(required = false) String date,
                                  @RequestBody(required = false) Map<String, Object> body) {
        return routines.generate(me(p), date(date), body);
    }

    @PatchMapping("/api/student-nav/routines/blocks/{blockId}")
    public Object updateBlock(@AuthenticationPrincipal AccountPrincipal p, @PathVariable String blockId, @RequestBody Map<String, Object> body) {
        return routines.updateBlock(me(p), blockId, body);
    }

    @ExceptionHandler(NavException.class)
    public ResponseEntity<?> failure(NavException e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", e.status() == 404 ? "not_found" : e.status() == 403 ? "forbidden" : "invalid_request");
        m.put("code", e.code());
        m.put("message", e.getMessage());
        return ResponseEntity.status(e.status()).header("Cache-Control", "private, no-store").body(m);
    }
}
