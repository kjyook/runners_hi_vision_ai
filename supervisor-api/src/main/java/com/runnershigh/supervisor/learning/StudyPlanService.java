package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.learning.LearningEnums.PlanStatus;
import com.runnershigh.supervisor.learning.LearningViews.PlanCreateRequest;
import com.runnershigh.supervisor.learning.LearningViews.PlanUpdateRequest;
import com.runnershigh.supervisor.learning.LearningViews.ProgressRequest;
import com.runnershigh.supervisor.learning.LearningViews.ProgressResponse;
import com.runnershigh.supervisor.learning.LearningViews.StudyPlanView;
import com.runnershigh.supervisor.learning.LearningViews.SubjectView;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 과목·학습 계획·진도(SPEC-005 WI-03). 모든 조회는 토큰의 학생으로 제한한다(다른 학생 계획은 404). */
@Service
@Transactional
public class StudyPlanService {

    /** 진도 기록 시각이 서버보다 이만큼 넘게 미래면 거부 */
    static final Duration MAX_FUTURE = Duration.ofMinutes(2);

    private final StudyPlanRepository plans;
    private final ProgressEventRepository progress;
    private final NavSubjectRepository subjects;
    private final Clock clock;

    public StudyPlanService(StudyPlanRepository plans, ProgressEventRepository progress, NavSubjectRepository subjects,
                            Clock clock) {
        this.plans = plans;
        this.progress = progress;
        this.subjects = subjects;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<SubjectView> subjects(AuthPrincipal p) {
        LearningAccess.studentId(p);
        return subjects.findVisible(p.institutionId()).stream().map(s -> new SubjectView(s.getId(), s.getName())).toList();
    }

    @Transactional(readOnly = true)
    public List<StudyPlanView> list(AuthPrincipal p, LocalDate date) {
        long me = LearningAccess.studentId(p);
        Map<Long, String> names = subjectNames(p);
        return plans.findByStudentIdAndPlanDateAndDeletedAtIsNullOrderByIdAsc(me, date).stream()
                .map(plan -> view(plan, names)).toList();
    }

    public StudyPlanView create(AuthPrincipal p, PlanCreateRequest req) {
        long me = LearningAccess.studentId(p);
        checkSubject(p, req.subjectId());
        checkUnit(req.targetAmount(), req.unit());
        StudyPlan plan = plans.save(new StudyPlan(me, req.subjectId(), req.title().strip(), req.planDate(),
                req.targetAmount(), req.unit(), req.difficulty(), req.expectedMinutes(), clock.instant()));
        return view(plan, subjectNames(p));
    }

    public StudyPlanView update(AuthPrincipal p, long planId, PlanUpdateRequest req) {
        StudyPlan plan = owned(p, planId);
        checkSubject(p, req.subjectId());
        Instant now = clock.instant();
        plan.update(req.subjectId(), req.title() == null ? null : req.title().strip(), req.planDate(), req.targetAmount(),
                req.unit(), req.difficulty(), req.expectedMinutes(), now);
        checkUnit(plan.getTargetAmount(), plan.getUnit());
        if (req.status() != null) {
            plan.changeStatus(req.status(), now);
        }
        return view(plan, subjectNames(p));
    }

    public void delete(AuthPrincipal p, long planId) {
        owned(p, planId).delete(clock.instant());
    }

    /**
     * 누적 완료 수량 기록. 같은 Idempotency-Key 반복은 처음 결과를 돌려주고(1건만 저장), 누적값이 줄어들면 400.
     * 목표에 닿으면 완료(DONE), 0 보다 크면 진행 중(IN_PROGRESS)으로 바꾼다.
     */
    public ProgressResponse record(AuthPrincipal p, long planId, ProgressRequest req, String requestId) {
        long me = LearningAccess.studentId(p);
        StudyPlan plan = owned(p, planId);
        if (requestId != null) {
            Optional<ProgressEvent> prior = progress.findByRequestId(requestId);
            if (prior.isPresent()) {
                ProgressEvent e = prior.get();
                if (!e.getPlanId().equals(plan.getId()) || !e.getStudentId().equals(me)) {
                    throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED", "이미 다른 요청에 쓴 요청 키입니다.");
                }
                return response(p, plan, e, true);
            }
        }
        if (plan.getTargetAmount() == null) {
            throw ApiException.badRequest("PLAN_HAS_NO_TARGET", "목표 수량이 없는 계획은 진도를 기록할 수 없습니다.");
        }
        Instant now = clock.instant();
        Instant at = req.recordedAt() == null ? now : req.recordedAt();
        if (at.isAfter(now.plus(MAX_FUTURE))) {
            throw ApiException.badRequest("RECORDED_AT_IN_FUTURE", "기록 시각이 미래입니다.");
        }
        int last = progress.findFirstByPlanIdOrderByRecordedAtDescIdDesc(plan.getId())
                .map(ProgressEvent::getCompletedAmount).orElse(0);
        if (req.completedAmount() < last) {
            throw ApiException.badRequest("PROGRESS_DECREASED",
                    "완료 수량은 줄일 수 없습니다(현재 " + last + "). 잘못 입력했다면 계획을 수정해 주세요.");
        }
        ProgressEvent saved = progress.save(new ProgressEvent(plan.getId(), me, req.completedAmount(), at, requestId));
        if (req.completedAmount() >= plan.getTargetAmount()) {
            plan.changeStatus(PlanStatus.DONE, now);
        } else if (req.completedAmount() > 0 && plan.getStatus() == PlanStatus.PLANNED) {
            plan.changeStatus(PlanStatus.IN_PROGRESS, now);
        }
        return response(p, plan, saved, false);
    }

    // ------------------------------------------------------------------

    StudyPlan owned(AuthPrincipal p, long planId) {
        long me = LearningAccess.studentId(p);
        return plans.findByIdAndStudentIdAndDeletedAtIsNull(planId, me).orElseThrow(() -> ApiException.notFound("학습 계획"));
    }

    void checkSubject(AuthPrincipal p, Long subjectId) {
        if (subjectId == null) {
            return;
        }
        NavSubject s = subjects.findById(subjectId).orElse(null);
        if (s == null || !s.visibleTo(p.institutionId())) {
            throw ApiException.badRequest("INVALID_SUBJECT", "사용할 수 없는 과목입니다.");
        }
    }

    private static void checkUnit(Integer target, LearningEnums.PlanUnit unit) {
        if (target != null && unit == null) {
            throw ApiException.badRequest("UNIT_REQUIRED", "목표 수량에는 단위가 필요합니다.");
        }
    }

    Map<Long, String> subjectNames(AuthPrincipal p) {
        return subjects.findVisible(p.institutionId()).stream()
                .collect(Collectors.toMap(NavSubject::getId, NavSubject::getName, (a, b) -> a));
    }

    StudyPlanView view(StudyPlan plan, Map<Long, String> names) {
        int done = plan.getId() == null ? 0 : progress.findFirstByPlanIdOrderByRecordedAtDescIdDesc(plan.getId())
                .map(ProgressEvent::getCompletedAmount).orElse(0);
        Integer remaining = plan.getTargetAmount() == null ? null : Math.max(0, plan.getTargetAmount() - done);
        return new StudyPlanView(plan.getId(), plan.getSubjectId(),
                plan.getSubjectId() == null ? null : names.get(plan.getSubjectId()), plan.getTitle(), plan.getPlanDate(),
                plan.getTargetAmount(), plan.getUnit(), plan.getDifficulty(), plan.getExpectedMinutes(), plan.getStatus(),
                done, remaining, plan.getCompletedAt(), plan.getUpdatedAt());
    }

    private ProgressResponse response(AuthPrincipal p, StudyPlan plan, ProgressEvent e, boolean duplicate) {
        StudyPlanView v = view(plan, subjectNames(p));
        return new ProgressResponse(v, e.getCompletedAmount(),
                plan.getTargetAmount() == null ? null : Math.max(0, plan.getTargetAmount() - e.getCompletedAmount()),
                e.getRecordedAt(), duplicate);
    }
}
