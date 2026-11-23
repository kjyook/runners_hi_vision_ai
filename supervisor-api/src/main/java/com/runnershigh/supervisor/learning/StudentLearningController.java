package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.CurrentPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.learning.LearningViews.BreakStartRequest;
import com.runnershigh.supervisor.learning.LearningViews.CurrentSessionResponse;
import com.runnershigh.supervisor.learning.LearningViews.PlanCreateRequest;
import com.runnershigh.supervisor.learning.LearningViews.PlanUpdateRequest;
import com.runnershigh.supervisor.learning.LearningViews.ProgressRequest;
import com.runnershigh.supervisor.learning.LearningViews.ProgressResponse;
import com.runnershigh.supervisor.learning.LearningViews.ReflectionRequest;
import com.runnershigh.supervisor.learning.LearningViews.ReflectionView;
import com.runnershigh.supervisor.learning.LearningViews.SessionStartRequest;
import com.runnershigh.supervisor.learning.LearningViews.StudentMeResponse;
import com.runnershigh.supervisor.learning.LearningViews.StudyBreakView;
import com.runnershigh.supervisor.learning.LearningViews.StudyPlanView;
import com.runnershigh.supervisor.learning.LearningViews.StudySessionView;
import com.runnershigh.supervisor.learning.LearningViews.SubjectView;
import com.runnershigh.supervisor.metrics.StudyMetrics;
import com.runnershigh.supervisor.student.InstitutionRepository;
import com.runnershigh.supervisor.student.Student;
import com.runnershigh.supervisor.student.StudentRepository;
import jakarta.validation.Valid;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 학생 학습 내비게이션 API(SPEC-016). /api/student/** 는 학생 토큰만 허용되고, 학생 ID 는 토큰에서만 얻는다.
 * 감독관 API·화면에는 영향이 없다.
 */
@RestController
@RequestMapping("/api/student")
public class StudentLearningController {

    static final String IDEMPOTENCY_HEADER = "Idempotency-Key";

    private final StudyPlanService plans;
    private final StudySessionService sessions;
    private final ReflectionService reflections;
    private final StudentRepository students;
    private final InstitutionRepository institutions;
    private final Clock clock;
    private String dataSource = "SHARED";

    public StudentLearningController(StudyPlanService plans, StudySessionService sessions, ReflectionService reflections,
                                     StudentRepository students, InstitutionRepository institutions, Clock clock) {
        this.plans = plans;
        this.sessions = sessions;
        this.reflections = reflections;
        this.students = students;
        this.institutions = institutions;
        this.clock = clock;
    }

    @Value("${supervisor.data-source:SHARED}")
    void setDataSource(String dataSource) {
        this.dataSource = dataSource;
    }

    @GetMapping("/me")
    public StudentMeResponse me(@CurrentPrincipal AuthPrincipal p) {
        long me = LearningAccess.studentId(p);
        Student s = students.findByIdAndInstitutionId(me, p.institutionId()).orElseThrow(() -> ApiException.notFound("학생"));
        String institutionName = institutions.findById(s.getInstitutionId()).map(i -> i.getName()).orElse(null);
        return new StudentMeResponse(s.getId(), s.getName(), s.getInstitutionId(), institutionName, dataSource,
                StudyMetrics.ZONE.getId());
    }

    @GetMapping("/subjects")
    public List<SubjectView> subjects(@CurrentPrincipal AuthPrincipal p) {
        return plans.subjects(p);
    }

    // ---- 계획 ----

    @GetMapping("/study-plans")
    public List<StudyPlanView> plans(@CurrentPrincipal AuthPrincipal p,
                                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return plans.list(p, date == null ? today() : date);
    }

    @PostMapping("/study-plans")
    @ResponseStatus(HttpStatus.CREATED)
    public StudyPlanView createPlan(@CurrentPrincipal AuthPrincipal p, @Valid @RequestBody PlanCreateRequest req) {
        return plans.create(p, req);
    }

    @PatchMapping("/study-plans/{planId}")
    public StudyPlanView updatePlan(@CurrentPrincipal AuthPrincipal p, @PathVariable long planId,
                                    @Valid @RequestBody PlanUpdateRequest req) {
        return plans.update(p, planId, req);
    }

    @DeleteMapping("/study-plans/{planId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deletePlan(@CurrentPrincipal AuthPrincipal p, @PathVariable long planId) {
        plans.delete(p, planId);
    }

    @PostMapping("/study-plans/{planId}/progress")
    public ProgressResponse progress(@CurrentPrincipal AuthPrincipal p, @PathVariable long planId,
                                     @Valid @RequestBody ProgressRequest req,
                                     @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String key) {
        return plans.record(p, planId, req, idempotencyKey(key));
    }

    // ---- 세션·휴식 ----

    @GetMapping("/study-sessions/current")
    public CurrentSessionResponse currentSession(@CurrentPrincipal AuthPrincipal p) {
        return new CurrentSessionResponse(sessions.current(p).orElse(null));
    }

    @GetMapping("/study-sessions/{sessionId}")
    public StudySessionView session(@CurrentPrincipal AuthPrincipal p, @PathVariable long sessionId) {
        return sessions.get(p, sessionId);
    }

    @PostMapping("/study-sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public StudySessionView startSession(@CurrentPrincipal AuthPrincipal p, @Valid @RequestBody SessionStartRequest req,
                                         @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String key) {
        return sessions.start(p, req, idempotencyKey(key));
    }

    @PatchMapping("/study-sessions/{sessionId}/finish")
    public StudySessionView finishSession(@CurrentPrincipal AuthPrincipal p, @PathVariable long sessionId) {
        return sessions.finish(p, sessionId);
    }

    @PostMapping("/study-sessions/{sessionId}/breaks")
    @ResponseStatus(HttpStatus.CREATED)
    public StudyBreakView startBreak(@CurrentPrincipal AuthPrincipal p, @PathVariable long sessionId,
                                     @RequestBody(required = false) BreakStartRequest req) {
        return sessions.startBreak(p, sessionId, req == null ? null : req.source());
    }

    @PatchMapping("/breaks/{breakId}/end")
    public StudyBreakView endBreak(@CurrentPrincipal AuthPrincipal p, @PathVariable long breakId) {
        return sessions.endBreak(p, breakId);
    }

    // ---- 하루 메모 ----

    @GetMapping("/reflections/{date}")
    public ReflectionView reflection(@CurrentPrincipal AuthPrincipal p,
                                     @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reflections.get(p, date);
    }

    @PutMapping("/reflections/{date}")
    public ReflectionView putReflection(@CurrentPrincipal AuthPrincipal p,
                                        @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                        @Valid @RequestBody ReflectionRequest req) {
        return reflections.put(p, date, req);
    }

    // ------------------------------------------------------------------

    private LocalDate today() {
        return LocalDate.now(clock.withZone(StudyMetrics.ZONE));
    }

    private static String idempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        if (key.length() > 64) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "요청 키는 64자 이하여야 합니다.");
        }
        return key.strip();
    }
}
