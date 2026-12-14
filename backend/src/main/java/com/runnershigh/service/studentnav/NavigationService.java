package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.DayStatsService.DayStats;
import com.runnershigh.service.studentnav.LearningRules.BreakTrigger;
import com.runnershigh.service.studentnav.LearningRules.Eta;
import com.runnershigh.service.studentnav.NavModels.Plan;
import com.runnershigh.service.studentnav.NavModels.SessionSpan;
import com.runnershigh.service.studentnav.NavModels.Span;
import com.runnershigh.service.studentnav.NavViews.BreakRuleView;
import com.runnershigh.service.studentnav.NavViews.BreakSuggestionView;
import com.runnershigh.service.studentnav.NavViews.BudgetItem;
import com.runnershigh.service.studentnav.NavViews.BudgetView;
import com.runnershigh.service.studentnav.NavViews.CurrentFocusView;
import com.runnershigh.service.studentnav.NavViews.EtaView;
import com.runnershigh.service.studentnav.NavViews.NavigationResponse;
import com.runnershigh.service.studentnav.NavViews.PlanWithEta;
import com.runnershigh.service.studentnav.NavViews.ProgressView;
import com.runnershigh.service.studentnav.NavViews.StudyPlanView;
import com.runnershigh.service.studentnav.NavViews.StudySessionView;
import com.runnershigh.service.studentnav.NavViews.TotalEtaView;
import com.runnershigh.service.studentnav.StudentNavAccess.Me;
import com.runnershigh.service.supervision.SupervisionRepository;
import com.runnershigh.service.supervision.SupervisionRepository.Sample;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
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
 * 학생 홈 한 번 조회: 진척률·예상 완료·오늘 경로·집중력 가계부·현재 몰입·휴식 제안.
 * 현재 몰입은 1분 최신 상태 보고(rhv_supervision_status_sample)로 계산한다(SPEC-018 Q-05). 휴식은 학생이 고른다(자동 휴식 없음).
 */
@Service
@Transactional
public class NavigationService {
    static final Duration RECENT = Duration.ofMinutes(20);
    static final Duration MIN_BASE = Duration.ofMinutes(10);
    static final Duration LIVE_INTERVAL = Duration.ofMinutes(1);

    private final NavRepository repo;
    private final PlanService plans;
    private final SessionService sessions;
    private final DayStatsService days;
    private final EtaService etas;
    private final RoutineService routines;
    private final SupervisionRepository live;
    private final Clock clock;

    public NavigationService(NavRepository repo, PlanService plans, SessionService sessions, DayStatsService days, EtaService etas,
                             RoutineService routines, SupervisionRepository live, Clock clock) {
        this.repo = repo;
        this.plans = plans;
        this.sessions = sessions;
        this.days = days;
        this.etas = etas;
        this.routines = routines;
        this.live = live;
        this.clock = clock;
    }

    public NavigationResponse home(Me me) {
        String f = me.facilityId(), s = me.studentId();
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, StudyMetrics.ZONE);
        List<Plan> todays = repo.plans(f, s, today, today);
        List<StudyPlanView> views = plans.views(me, todays);
        Map<String, Integer> done = new HashMap<>();
        views.forEach(v -> done.put(v.planId(), v.completedAmount()));
        List<Plan> open = todays.stream().filter(p -> !"DONE".equals(p.status()) && !"SKIPPED".equals(p.status())).toList();
        Map<String, Eta> e = etas.etas(f, s, open, done);
        int[] lb = etas.blockAndBreak(f, s);
        List<PlanWithEta> withEta = new ArrayList<>();
        long sum = 0, lo = 0, hi = 0;
        int estimated = 0, unestimated = 0, counted = 0, plansDone = 0;
        double progressSum = 0;
        for (StudyPlanView v : views) {
            Eta eta = e.get(v.planId());
            withEta.add(new PlanWithEta(v, eta == null ? null : new EtaView(eta.basis().name(), eta.seconds(), eta.lowSeconds(), eta.highSeconds())));
            if ("DONE".equals(v.status())) plansDone++;
            if (!"SKIPPED".equals(v.status())) {
                counted++;
                progressSum += "DONE".equals(v.status()) ? 1.0 : v.targetAmount() == null ? 0.0 : Math.min(1.0, (double) v.completedAmount() / v.targetAmount());
            }
            if (eta != null) {
                if (eta.seconds() == null) unestimated++;
                else {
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

        DayStats d = days.detailed(f, s, today);
        Map<FrameState, Long> st = d.stateSeconds();
        long observed = st.values().stream().mapToLong(Long::longValue).sum();
        long missing = Math.max(0, d.cameraNetSeconds() - observed);
        BudgetView budget = new BudgetView(List.of(new BudgetItem("FOCUSED", st.get(FrameState.FOCUSED)),
                new BudgetItem("BREAK", d.breakSeconds()), new BudgetItem("PHONE_USAGE", st.get(FrameState.PHONE_USAGE)),
                new BudgetItem("LYING_DOWN", st.get(FrameState.LYING_DOWN)), new BudgetItem("ABSENCE", st.get(FrameState.ABSENCE)),
                new BudgetItem("UNDETERMINED", st.get(FrameState.UNDETERMINED)), new BudgetItem("MISSING", missing)),
                d.cameraNetSeconds(), observed, missing);

        Optional<StudySessionView> current = sessions.current(me);
        CurrentFocusView focus = null;
        BreakRuleView rule = new BreakRuleView(lb[0], lb[1], 0, null);
        if (current.isPresent()) {
            StudySessionView v = current.get();
            SessionSpan span = sessions.find(me, v.sessionId(), now).orElseThrow();
            Instant windowStart = v.startedAt().isAfter(now.minus(RECENT)) ? v.startedAt() : now.minus(RECENT);
            double[] r = window(me, span, windowStart, now);
            Double recentRate = Double.isNaN(r[0]) ? null : r[0];
            Double recentCov = Double.isNaN(r[1]) ? null : r[1];
            Double baseRate = null;
            if (Duration.between(v.startedAt(), windowStart).compareTo(MIN_BASE) >= 0) {
                double[] b = window(me, span, v.startedAt(), windowStart);
                baseRate = Double.isNaN(b[0]) ? null : b[0];
            }
            focus = new CurrentFocusView(v.sessionId(), (int) RECENT.toMinutes(), recentRate, recentCov, baseRate);
            Instant since = v.startedAt();
            for (Span p : span.pauses()) if (p.to().isAfter(since) && !p.to().isAfter(now)) since = p.to();
            boolean onBreak = "paused".equals(v.state());
            long netSince = onBreak ? 0 : Math.max(0, Duration.between(since, now).toSeconds());
            Optional<BreakTrigger> trig = LearningRules.breakSuggestion(onBreak, netSince, lb[0], recentRate, recentCov, baseRate,
                    Duration.between(v.startedAt(), now).toSeconds(), repo.lastDecisionAt(v.sessionId()), now);
            BreakSuggestionView suggestion = trig.map(t -> new BreakSuggestionView(t.name(), t == BreakTrigger.TIME
                    ? String.format("%d분 넘게 공부했어요. %d분 정도 쉬어 갈까요?", lb[0], lb[1])
                    : "최근 20분 몰입도가 떨어졌어요. 5~10분 정도 쉬고 다시 집중해 보세요.", now)).orElse(null);
            rule = new BreakRuleView(lb[0], lb[1], netSince, suggestion);
        }
        return new NavigationResponse(today, now, progress, total, withEta, routines.find(me, today).orElse(null), budget, focus,
                current.orElse(null), rule);
    }

    /** [from, to) 몰입률·커버리지(휴식 제외, 1분 보고 기준). 관측 부족이면 NaN */
    private double[] window(Me me, SessionSpan span, Instant from, Instant to) {
        List<Frame> fs = live.appliedSamples(me.facilityId(), me.studentId(), from, to).stream()
                .filter(x -> x.sessionId().equals(span.sessionId()) && x.capturedAt().isBefore(to) && !span.paused(x.capturedAt()))
                .map(Sample::scoringFrame).toList();
        long breakSec = 0;
        for (Span p : span.pauses()) breakSec += StudyMetrics.overlapSeconds(p.from(), p.to(), from, to);
        long net = Math.max(0, Duration.between(from, to).toSeconds() - breakSec);
        StudyMetrics.Counts c = StudyMetrics.count(fs);
        long expected = StudyMetrics.expectedFrames(net, LIVE_INTERVAL);
        Double rate = StudyMetrics.focusRate(c, expected), cov = StudyMetrics.coverage(c, expected);
        return new double[] {rate == null ? Double.NaN : rate, cov == null ? Double.NaN : cov};
    }
}
