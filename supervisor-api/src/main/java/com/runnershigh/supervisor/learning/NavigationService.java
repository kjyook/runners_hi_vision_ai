package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.learning.DayStatsService.DayStats;
import com.runnershigh.supervisor.learning.LearningEnums.PlanStatus;
import com.runnershigh.supervisor.learning.LearningRules.BreakTrigger;
import com.runnershigh.supervisor.learning.LearningRules.Eta;
import com.runnershigh.supervisor.learning.LearningViews.StudyBreakView;
import com.runnershigh.supervisor.learning.LearningViews.StudyPlanView;
import com.runnershigh.supervisor.learning.LearningViews.StudySessionView;
import com.runnershigh.supervisor.learning.ReportViews.BreakRuleView;
import com.runnershigh.supervisor.learning.ReportViews.BreakSuggestionView;
import com.runnershigh.supervisor.learning.ReportViews.BudgetItem;
import com.runnershigh.supervisor.learning.ReportViews.BudgetView;
import com.runnershigh.supervisor.learning.ReportViews.CurrentFocusView;
import com.runnershigh.supervisor.learning.ReportViews.EtaView;
import com.runnershigh.supervisor.learning.ReportViews.NavigationResponse;
import com.runnershigh.supervisor.learning.ReportViews.PlanWithEta;
import com.runnershigh.supervisor.learning.ReportViews.ProgressView;
import com.runnershigh.supervisor.learning.ReportViews.TotalEtaView;
import com.runnershigh.supervisor.metrics.FocusMetrics.Frame;
import com.runnershigh.supervisor.metrics.FocusMetrics.FrameState;
import com.runnershigh.supervisor.metrics.StudyMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 학생 홈(학습 내비게이션) 한 번 조회(SPEC-017 WI-06). 진척률·예상 완료·오늘 경로·집중력 가계부·현재 집중도·휴식 제안.
 * 휴식 제안은 서버가 판단해 내려 주고(데이터·알고리즘 설계 §7.3), 학생이 수락·건너뛰기를 고른다(자동 휴식 없음).
 */
@Service
@Transactional
public class NavigationService {

    static final Duration RECENT = Duration.ofMinutes(20);
    static final Duration MIN_BASE = Duration.ofMinutes(10);

    private final StudyPlanService plans;
    private final StudyPlanRepository planRepo;
    private final StudySessionService sessions;
    private final StudentFrameService frames;
    private final DayStatsService days;
    private final EtaService etas;
    private final RoutineService routines;
    private final Clock clock;

    public NavigationService(StudyPlanService plans, StudyPlanRepository planRepo, StudySessionService sessions,
                             StudentFrameService frames, DayStatsService days, EtaService etas, RoutineService routines,
                             Clock clock) {
        this.plans = plans;
        this.planRepo = planRepo;
        this.sessions = sessions;
        this.frames = frames;
        this.days = days;
        this.etas = etas;
        this.routines = routines;
        this.clock = clock;
    }

    public NavigationResponse home(AuthPrincipal p) {
        long me = LearningAccess.studentId(p);
        Instant now = clock.instant();
        LocalDate today = LocalDate.now(clock.withZone(StudyMetrics.ZONE));
        List<StudyPlan> todays = planRepo.findByStudentIdAndPlanDateAndDeletedAtIsNullOrderByIdAsc(me, today);
        Map<Long, String> names = plans.subjectNames(p);
        List<StudyPlanView> views = todays.stream().map(x -> plans.view(x, names)).toList();
        Map<Long, Integer> done = new HashMap<>();
        views.forEach(v -> done.put(v.planId(), v.completedAmount()));
        List<StudyPlan> open = todays.stream()
                .filter(x -> x.getStatus() != PlanStatus.DONE && x.getStatus() != PlanStatus.SKIPPED).toList();
        Map<Long, Eta> e = etas.etas(me, open, done);
        int[] lb = etas.blockAndBreak(me);

        List<PlanWithEta> withEta = new ArrayList<>();
        long sum = 0;
        long lo = 0;
        long hi = 0;
        int estimated = 0;
        int unestimated = 0;
        double progressSum = 0;
        int counted = 0;
        int plansDone = 0;
        for (StudyPlanView v : views) {
            Eta eta = e.get(v.planId());
            withEta.add(new PlanWithEta(v, eta == null ? null : new EtaView(eta.basis().name(), eta.seconds(), eta.lowSeconds(),
                    eta.highSeconds())));
            if (v.status() == PlanStatus.DONE) {
                plansDone++;
            }
            if (v.status() != PlanStatus.SKIPPED) {
                counted++;
                progressSum += v.status() == PlanStatus.DONE ? 1.0
                        : v.targetAmount() == null ? 0.0 : Math.min(1.0, (double) v.completedAmount() / v.targetAmount());
            }
            if (eta != null) {
                if (eta.seconds() == null) {
                    unestimated++;
                } else {
                    estimated++;
                    sum += eta.seconds();
                    lo += eta.lowSeconds();
                    hi += eta.highSeconds();
                }
            }
        }
        long breaksPlanned = LearningRules.plannedBreakSeconds(sum, lb[0], lb[1]);
        TotalEtaView total = estimated == 0 ? new TotalEtaView(null, null, null, 0, null, 0, unestimated)
                : new TotalEtaView(sum, lo, hi, breaksPlanned, now.plusSeconds(sum + breaksPlanned), estimated, unestimated);
        ProgressView progress = new ProgressView(counted == 0 ? null : progressSum / counted, plansDone, views.size(), open.size());

        DayStats d = days.detailed(me, today);
        Map<FrameState, Long> st = d.stateSeconds();
        long observed = st.values().stream().mapToLong(Long::longValue).sum();
        long missing = Math.max(0, d.cameraNetSeconds() - observed);
        BudgetView budget = new BudgetView(List.of(
                new BudgetItem("FOCUSED", st.get(FrameState.FOCUSED)),
                new BudgetItem("BREAK", d.breakSeconds()),
                new BudgetItem("PHONE_USAGE", st.get(FrameState.PHONE_USAGE)),
                new BudgetItem("LYING_DOWN", st.get(FrameState.LYING_DOWN)),
                new BudgetItem("ABSENCE", st.get(FrameState.ABSENCE)),
                new BudgetItem("UNDETERMINED", st.get(FrameState.UNDETERMINED)),
                new BudgetItem("MISSING", missing)), d.cameraNetSeconds(), observed, missing);

        Optional<StudySessionView> current = sessions.current(p);
        CurrentFocusView focus = null;
        BreakRuleView rule = new BreakRuleView(lb[0], lb[1], 0, null);
        if (current.isPresent()) {
            StudySessionView s = current.get();
            List<StudentFrameService.Span> brs = s.breaks().stream()
                    .map(b -> new StudentFrameService.Span(b.startedAt(), b.endedAt() == null ? now : b.endedAt())).toList();
            Double recentRate = null;
            Double recentCov = null;
            Double baseRate = null;
            if (s.monitoringSessionId() != null) {
                Instant windowStart = s.startedAt().isAfter(now.minus(RECENT)) ? s.startedAt() : now.minus(RECENT);
                double[] r = window(me, s.monitoringSessionId(), windowStart, now, brs);
                recentRate = Double.isNaN(r[0]) ? null : r[0];
                recentCov = Double.isNaN(r[1]) ? null : r[1];
                if (Duration.between(s.startedAt(), windowStart).compareTo(MIN_BASE) >= 0) {
                    double[] b = window(me, s.monitoringSessionId(), s.startedAt(), windowStart, brs);
                    baseRate = Double.isNaN(b[0]) ? null : b[0];
                }
                focus = new CurrentFocusView(s.sessionId(), (int) RECENT.toMinutes(), recentRate, recentCov, baseRate);
            }
            Instant since = s.startedAt();
            for (StudyBreakView b : s.breaks()) {
                if (b.endedAt() != null && b.endedAt().isAfter(since)) {
                    since = b.endedAt();
                }
            }
            boolean onBreak = s.openBreak() != null;
            long netSince = onBreak ? 0 : Math.max(0, Duration.between(since, now).toSeconds());
            Optional<BreakTrigger> trig = LearningRules.breakSuggestion(onBreak, netSince, lb[0], recentRate, recentCov, baseRate,
                    Duration.between(s.startedAt(), now).toSeconds(), routines.lastDecisionAt(s.sessionId()), now);
            BreakSuggestionView suggestion = trig.map(t -> new BreakSuggestionView(t.name(), t == BreakTrigger.TIME
                    ? String.format("%d분 넘게 공부했어요. %d분 정도 쉬어 갈까요?", lb[0], lb[1])
                    : "최근 20분 몰입도가 떨어졌어요. 5~10분 정도 쉬고 다시 집중해 보세요.", now)).orElse(null);
            rule = new BreakRuleView(lb[0], lb[1], netSince, suggestion);
        }
        return new NavigationResponse(today, now, progress, total, withEta, routines.find(p, today).orElse(null), budget, focus,
                current.orElse(null), rule);
    }

    /** [from, to) 몰입률·커버리지(휴식 제외). 관측 부족이면 NaN */
    private double[] window(long me, String msid, Instant from, Instant to, List<StudentFrameService.Span> breaks) {
        List<Frame> fs = frames.loadFrames(me, msid, from, to, breaks);
        long breakSec = 0;
        for (StudentFrameService.Span b : breaks) {
            breakSec += StudyMetrics.overlapSeconds(b.from(), b.to(), from, to);
        }
        long net = Math.max(0, Duration.between(from, to).toSeconds() - breakSec);
        StudyMetrics.Counts c = StudyMetrics.count(fs);
        long expected = StudyMetrics.expectedFrames(net, days.expectedInterval());
        Double rate = StudyMetrics.focusRate(c, expected);
        Double cov = StudyMetrics.coverage(c, expected);
        return new double[] {rate == null ? Double.NaN : rate, cov == null ? Double.NaN : cov};
    }
}
