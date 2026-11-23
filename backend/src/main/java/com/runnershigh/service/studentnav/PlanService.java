package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.NavModels.Plan;
import com.runnershigh.service.studentnav.NavModels.Progress;
import com.runnershigh.service.studentnav.NavViews.ProgressResponse;
import com.runnershigh.service.studentnav.NavViews.StudyPlanView;
import com.runnershigh.service.studentnav.NavViews.SubjectView;
import com.runnershigh.service.studentnav.StudentNavAccess.Me;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 과목·학습 계획·진도(SPEC-017 WI-03 이식). 모든 조회·변경은 본인 계획만(다른 학생 계획은 404). */
@Service
@Transactional
public class PlanService {

    static final Duration MAX_FUTURE = Duration.ofMinutes(2);
    static final Set<String> UNITS = Set.of("PROBLEM", "PAGE", "WORD", "PASSAGE", "CHAPTER", "LECTURE", "MINUTE", "ITEM");
    static final Set<String> STATUSES = Set.of("PLANNED", "IN_PROGRESS", "DONE", "SKIPPED");

    private final NavRepository repo;
    private final Clock clock;

    public PlanService(NavRepository repo, Clock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<SubjectView> subjects(Me me) {
        return repo.subjects(me.facilityId()).stream().map(s -> new SubjectView(s.subjectId(), s.name())).toList();
    }

    @Transactional(readOnly = true)
    public List<StudyPlanView> list(Me me, LocalDate date) {
        return views(me, repo.plans(me.facilityId(), me.studentId(), date, date));
    }

    public StudyPlanView create(Me me, Map<String, Object> raw) {
        Map<String, Object> b = NavInput.body(raw, Set.of("title", "subjectId", "planDate", "targetAmount", "unit", "difficulty", "expectedMinutes"));
        String subject = NavInput.id(b, "subjectId");
        checkSubject(me, subject);
        Integer target = NavInput.integer(b, "targetAmount", 1, 100_000);
        String unit = NavInput.member(b, "unit", UNITS);
        if (target != null && unit == null) throw NavException.bad("unit_required", "목표 수량에는 단위가 필요합니다.");
        if (b.get("planDate") == null) throw NavException.bad("invalid_request", "planDate 값이 필요합니다.");
        Plan p = new Plan(NavIds.next("plan"), subject, NavInput.text(b, "title", 100, true), NavInput.date(b.get("planDate"), "planDate"),
                target, unit, NavInput.integer(b, "difficulty", 1, 3), NavInput.integer(b, "expectedMinutes", 1, 1440), "PLANNED", null,
                clock.instant());
        repo.insertPlan(p, me.facilityId(), me.studentId());
        return view(me, p, repo.subjectNames(me.facilityId()), 0);
    }

    /** 보낸 값만 바꾼다 */
    public StudyPlanView update(Me me, String planId, Map<String, Object> raw) {
        Map<String, Object> b = NavInput.body(raw, Set.of("title", "subjectId", "planDate", "targetAmount", "unit", "difficulty",
                "expectedMinutes", "status"));
        Plan p = owned(me, planId, true);
        String subject = b.containsKey("subjectId") ? NavInput.id(b, "subjectId") : p.subjectId();
        checkSubject(me, subject);
        Instant now = clock.instant();
        Plan next = new Plan(p.planId(), subject, b.containsKey("title") ? NavInput.text(b, "title", 100, true) : p.title(),
                b.containsKey("planDate") ? NavInput.date(b.get("planDate"), "planDate") : p.planDate(),
                b.containsKey("targetAmount") ? NavInput.integer(b, "targetAmount", 1, 100_000) : p.targetAmount(),
                b.containsKey("unit") ? NavInput.member(b, "unit", UNITS) : p.unit(),
                b.containsKey("difficulty") ? NavInput.integer(b, "difficulty", 1, 3) : p.difficulty(),
                b.containsKey("expectedMinutes") ? NavInput.integer(b, "expectedMinutes", 1, 1440) : p.expectedMinutes(),
                p.status(), p.completedAt(), now);
        if (next.targetAmount() != null && next.unit() == null) throw NavException.bad("unit_required", "목표 수량에는 단위가 필요합니다.");
        String status = NavInput.member(b, "status", STATUSES);
        if (status != null) next = next.withStatus(status, now);
        repo.updatePlan(next);
        return view(me, next, repo.subjectNames(me.facilityId()), repo.lastCompleted(next.planId()));
    }

    public void delete(Me me, String planId) {
        owned(me, planId, true);
        repo.deletePlan(planId, clock.instant());
    }

    /**
     * 누적 완료 수량 기록. 같은 요청 키 반복은 처음 결과를 돌려주고(1건만 저장), 누적값이 줄면 400.
     * 목표에 닿으면 DONE, 0보다 크면 IN_PROGRESS.
     */
    public ProgressResponse record(Me me, String planId, Map<String, Object> raw, String requestId) {
        Map<String, Object> b = NavInput.body(raw, Set.of("completedAmount", "recordedAt"));
        Plan plan = owned(me, planId, true);
        if (requestId != null) {
            Optional<Progress> prior = repo.progressByRequest(me.facilityId(), me.studentId(), requestId);
            if (prior.isPresent()) {
                if (!prior.get().planId().equals(planId)) throw NavException.conflict("idempotency_key_reused", "이미 다른 요청에 쓴 요청 키입니다.");
                return response(me, plan, prior.get(), true);
            }
        }
        if (plan.targetAmount() == null) throw NavException.bad("plan_has_no_target", "목표 수량이 없는 계획은 진도를 기록할 수 없습니다.");
        Integer amount = NavInput.integer(b, "completedAmount", 0, 100_000);
        if (amount == null) throw NavException.bad("invalid_request", "completedAmount 값이 필요합니다.");
        Instant now = clock.instant();
        Instant at = b.get("recordedAt") == null ? now : NavInput.instant(b.get("recordedAt"), "recordedAt");
        if (at.isAfter(now.plus(MAX_FUTURE))) throw NavException.bad("recorded_at_in_future", "기록 시각이 미래입니다.");
        int last = repo.lastCompleted(planId);
        if (amount < last) throw NavException.bad("progress_decreased", "완료 수량은 줄일 수 없습니다(현재 " + last + "). 잘못 입력했다면 계획을 수정해 주세요.");
        Progress e = new Progress(NavIds.next("prog"), planId, amount, at);
        repo.insertProgress(e, me.facilityId(), me.studentId(), requestId);
        Plan next = plan;
        if (amount >= plan.targetAmount()) next = plan.withStatus("DONE", now);
        else if (amount > 0 && "PLANNED".equals(plan.status())) next = plan.withStatus("IN_PROGRESS", now);
        if (next != plan) repo.updatePlan(next);
        return response(me, next, e, false);
    }

    // ------------------------------------------------------------------

    Plan owned(Me me, String planId, boolean forUpdate) {
        if (planId == null || !NavInput.ID.matcher(planId).matches()) throw NavException.notFound("학습 계획");
        return repo.plan(me.facilityId(), me.studentId(), planId, forUpdate).orElseThrow(() -> NavException.notFound("학습 계획"));
    }

    void checkSubject(Me me, String subjectId) {
        if (subjectId != null && !repo.subjectNames(me.facilityId()).containsKey(subjectId))
            throw NavException.bad("invalid_subject", "사용할 수 없는 과목입니다.");
    }

    List<StudyPlanView> views(Me me, List<Plan> plans) {
        Map<String, String> names = repo.subjectNames(me.facilityId());
        Map<String, Integer> done = repo.lastCompleted(plans.stream().map(Plan::planId).toList());
        return plans.stream().map(p -> view(me, p, names, done.getOrDefault(p.planId(), 0))).toList();
    }

    static StudyPlanView view(Me me, Plan p, Map<String, String> names, int done) {
        Integer remaining = p.targetAmount() == null ? null : Math.max(0, p.targetAmount() - done);
        return new StudyPlanView(p.planId(), p.subjectId(), p.subjectId() == null ? null : names.get(p.subjectId()), p.title(),
                p.planDate(), p.targetAmount(), p.unit(), p.difficulty(), p.expectedMinutes(), p.status(), done, remaining,
                p.completedAt(), p.updatedAt());
    }

    private ProgressResponse response(Me me, Plan plan, Progress e, boolean duplicate) {
        StudyPlanView v = view(me, plan, repo.subjectNames(me.facilityId()), repo.lastCompleted(plan.planId()));
        return new ProgressResponse(v, e.completedAmount(),
                plan.targetAmount() == null ? null : Math.max(0, plan.targetAmount() - e.completedAmount()), e.recordedAt(), duplicate);
    }
}
