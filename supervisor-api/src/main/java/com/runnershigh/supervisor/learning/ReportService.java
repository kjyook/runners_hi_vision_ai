package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.learning.DayStatsService.DayStats;
import com.runnershigh.supervisor.learning.DayStatsService.HourStats;
import com.runnershigh.supervisor.learning.DayStatsService.SubjectStats;
import com.runnershigh.supervisor.learning.LearningEnums.PlanStatus;
import com.runnershigh.supervisor.learning.LearningEnums.SessionType;
import com.runnershigh.supervisor.learning.ReportViews.CalendarDay;
import com.runnershigh.supervisor.learning.ReportViews.CellView;
import com.runnershigh.supervisor.learning.ReportViews.DailyReport;
import com.runnershigh.supervisor.learning.ReportViews.DaySummaryView;
import com.runnershigh.supervisor.learning.ReportViews.FocusBlock;
import com.runnershigh.supervisor.learning.ReportViews.ForecastView;
import com.runnershigh.supervisor.learning.ReportViews.HabitView;
import com.runnershigh.supervisor.learning.ReportViews.HeatCell;
import com.runnershigh.supervisor.learning.ReportViews.HourView;
import com.runnershigh.supervisor.learning.ReportViews.MonthlyReport;
import com.runnershigh.supervisor.learning.ReportViews.PlanCompletion;
import com.runnershigh.supervisor.learning.ReportViews.SubjectDayView;
import com.runnershigh.supervisor.learning.ReportViews.SubjectMonthView;
import com.runnershigh.supervisor.learning.ReportViews.TendencyHour;
import com.runnershigh.supervisor.learning.ReportViews.WeekAmount;
import com.runnershigh.supervisor.learning.ReportViews.WeekDayView;
import com.runnershigh.supervisor.learning.ReportViews.WeeklyReport;
import com.runnershigh.supervisor.metrics.FocusMetrics.FrameState;
import com.runnershigh.supervisor.metrics.StudyMetrics;
import com.runnershigh.supervisor.metrics.StudyMetrics.Counts;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 학생 일간·주간·월간 리포트와 과거 경향(SPEC-005 WI-07·08, 데이터·알고리즘 설계 §5·§6.1·§7.4). */
@Service
@Transactional
public class ReportService {

    /** 히트맵·습관 카드의 2시간 블록(06~24시) */
    static final List<Integer> BLOCK_HOURS = List.of(6, 8, 10, 12, 14, 16, 18, 20, 22);
    /** 셀 표시 조건: 판정 가능 프레임 15장(5분) 이상 */
    static final long MIN_CELL_FRAMES = 15;

    private final DayStatsService days;
    private final StudyPlanRepository plans;
    private final StudyPlanService planService;
    private final ReflectionService reflections;
    private final RoutineService routines;
    private final TendencyService tendencies;
    private final Clock clock;

    public ReportService(DayStatsService days, StudyPlanRepository plans, StudyPlanService planService,
                         ReflectionService reflections, RoutineService routines, TendencyService tendencies,
                         Clock clock) {
        this.days = days;
        this.plans = plans;
        this.planService = planService;
        this.reflections = reflections;
        this.routines = routines;
        this.tendencies = tendencies;
        this.clock = clock;
    }

    LocalDate today() {
        return LocalDate.now(clock.withZone(StudyMetrics.ZONE));
    }

    // ------------------------------------------------------------------ 일간

    public DailyReport daily(AuthPrincipal p, LocalDate date) {
        long me = LearningAccess.studentId(p);
        DayStats d = days.detailed(me, date);
        DayStats prev = days.summary(me, date.minusDays(1));
        Map<Long, String> names = planService.subjectNames(p);
        List<HourView> hourly = new ArrayList<>();
        for (HourStats h : d.hours()) {
            hourly.add(new HourView(h.hour(), h.studySeconds(), h.netSeconds(), rate(h.counts(), h.cameraNetSeconds()),
                    h.counts().determinate(), h.cells() == null ? List.of() : h.cells().stream()
                    .map(c -> new CellView(c.start(), c.state() == null ? null : c.state().name())).toList()));
        }
        List<SubjectDayView> subjects = d.subjects().stream()
                .sorted(Comparator.comparingLong(SubjectStats::netSeconds).reversed())
                .map(s -> new SubjectDayView(s.subjectId(), s.subjectId() == null ? null : names.get(s.subjectId()),
                        s.studySeconds(), s.netSeconds(), rate(s.counts(), s.cameraNetSeconds()))).toList();
        return new DailyReport(date, StudyMetrics.ZONE.getId(), completion(me, date, date), d.studySeconds(),
                d.breakSeconds(), d.netSeconds(), focus(d), d.longestStreakSeconds(), d.absenceCount(), hourly, subjects,
                new DaySummaryView(prev.date(), prev.studySeconds(), prev.netSeconds(), prev.longestStreakSeconds(),
                        prev.absenceCount(), completion(me, prev.date(), prev.date())),
                reflections.get(p, date), tendencies.forecast(me, date.plusDays(1)), routines.find(p, date).orElse(null));
    }

    FocusBlock focus(DayStats d) {
        Counts c = d.counts();
        long expected = StudyMetrics.expectedFrames(d.cameraNetSeconds(), days.expectedInterval());
        Map<String, Long> named = new LinkedHashMap<>();
        if (d.detailed()) {
            d.stateSeconds().forEach((k, v) -> named.put(k.name(), v));
        }
        return new FocusBlock(StudyMetrics.focusRate(c, expected), StudyMetrics.coverage(c, expected), c.determinate(),
                expected, c.undetermined(), d.focusedSeconds(), named);
    }

    Double rate(Counts c, long cameraNetSeconds) {
        return StudyMetrics.focusRate(c, StudyMetrics.expectedFrames(cameraNetSeconds, days.expectedInterval()));
    }

    PlanCompletion completion(long me, LocalDate from, LocalDate to) {
        int done = 0;
        int progress = 0;
        int missed = 0;
        int total = 0;
        for (StudyPlan plan : plans.findByStudentIdAndPlanDateBetweenAndDeletedAtIsNullOrderByPlanDateAscIdAsc(me, from, to)) {
            total++;
            if (plan.getStatus() == PlanStatus.DONE) {
                done++;
            } else if (plan.getStatus() == PlanStatus.IN_PROGRESS) {
                progress++;
            } else {
                missed++;
            }
        }
        return new PlanCompletion(done, progress, missed, total, total == 0 ? null : (double) done / total);
    }

    // ------------------------------------------------------------------ 주간

    public WeeklyReport weekly(AuthPrincipal p, LocalDate anyDay) {
        long me = LearningAccess.studentId(p);
        LocalDate start = anyDay.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate end = start.plusDays(6);
        List<DayStats> week = days.summaries(me, start, end);
        List<DayStats> prev = days.summaries(me, start.minusDays(7), start.minusDays(1));
        long study = sum(week, true);
        long net = sum(week, false);
        long pStudy = sum(prev, true);
        long pNet = sum(prev, false);
        Double ratio = study == 0 ? null : (double) net / study;
        Double pRatio = pStudy == 0 ? null : (double) pNet / pStudy;
        Double self = selfRatio(week);
        Double pSelf = selfRatio(prev);

        List<HeatCell> heat = new ArrayList<>();
        List<LearningRules.HourBlock> blocks = new ArrayList<>();
        for (int hour : BLOCK_HOURS) {
            long bf = 0;
            long bd = 0;
            int bdays = 0;
            for (int i = 0; i < 7; i++) {
                Counts c = Counts.EMPTY;
                for (HourStats h : week.get(i).hours()) {
                    if (h.hour() >= hour && h.hour() < hour + 2) {
                        c = c.plus(h.counts());
                    }
                }
                heat.add(new HeatCell(i, hour, c.determinate() >= MIN_CELL_FRAMES ? (double) c.focused() / c.determinate() : null,
                        c.determinate()));
                bf += c.focused();
                bd += c.determinate();
                if (c.determinate() > 0) {
                    bdays++;
                }
            }
            blocks.add(new LearningRules.HourBlock(hour, bf, bd, bdays));
        }
        List<WeekDayView> dayViews = week.stream().map(d -> new WeekDayView(d.date(), d.studySeconds(), d.netSeconds(),
                rate(d.counts(), d.cameraNetSeconds()))).toList();
        int observed = (int) week.stream().filter(d -> d.counts().determinate() > 0).count();
        Counts wc = Counts.EMPTY;
        long cam = 0;
        for (DayStats d : week) {
            wc = wc.plus(d.counts());
            cam += d.cameraNetSeconds();
        }
        List<HabitView> habits = LearningRules.habits(observed, blocks, median(week), median(prev)).stream()
                .map(h -> new HabitView(h.rule(), h.message(), h.evidence())).toList();
        return new WeeklyReport(start, end, StudyMetrics.ZONE.getId(), ratio, pRatio, diff(ratio, pRatio),
                completion(me, start, end), self, pSelf, diff(self, pSelf), BLOCK_HOURS, heat, dayViews, study, net, pStudy,
                pNet, rate(wc, cam), habits);
    }

    private static long sum(List<DayStats> ds, boolean study) {
        return ds.stream().mapToLong(d -> study ? d.studySeconds() : d.netSeconds()).sum();
    }

    private static Double selfRatio(List<DayStats> ds) {
        long self = 0;
        long all = 0;
        for (DayStats d : ds) {
            self += d.studyByType().getOrDefault(SessionType.SELF_STUDY, 0L);
            all += d.studyByType().values().stream().mapToLong(Long::longValue).sum();
        }
        return all == 0 ? null : (double) self / all;
    }

    private static Double diff(Double a, Double b) {
        return a == null || b == null ? null : a - b;
    }

    /** 하루 최장 연속 몰입의 중앙값(관측 있는 날만) */
    static Long median(List<DayStats> ds) {
        List<Long> v = ds.stream().map(DayStats::longestStreakSeconds).filter(x -> x > 0).sorted().toList();
        if (v.isEmpty()) {
            return null;
        }
        return v.size() % 2 == 1 ? v.get(v.size() / 2) : (v.get(v.size() / 2 - 1) + v.get(v.size() / 2)) / 2;
    }

    // ------------------------------------------------------------------ 월간

    public MonthlyReport monthly(AuthPrincipal p, YearMonth month) {
        long me = LearningAccess.studentId(p);
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        LocalDate today = today();
        LocalDate until = last.isAfter(today) ? today : last;
        List<DayStats> ds = new ArrayList<>();
        for (LocalDate d = first; !d.isAfter(until); d = d.plusDays(1)) {
            ds.add(days.withSubjects(me, d));
        }
        Map<LocalDate, int[]> planByDay = new HashMap<>();
        Map<Long, Long> plannedBySubject = new HashMap<>();
        for (StudyPlan plan : plans.findByStudentIdAndPlanDateBetweenAndDeletedAtIsNullOrderByPlanDateAscIdAsc(me, first, last)) {
            int[] c = planByDay.computeIfAbsent(plan.getPlanDate(), k -> new int[2]);
            c[1]++;
            if (plan.getStatus() == PlanStatus.DONE) {
                c[0]++;
            }
            if (plan.getExpectedMinutes() != null) {
                plannedBySubject.merge(plan.getSubjectId() == null ? -1L : plan.getSubjectId(), plan.getExpectedMinutes() * 60L,
                        Long::sum);
            }
        }
        List<CalendarDay> cal = new ArrayList<>();
        Map<Long, long[]> subj = new LinkedHashMap<>(); // study, net, camNet, focused, determinate
        Map<Long, Map<LocalDate, Long>> subjWeeks = new HashMap<>();
        Map<Long, Counts> subjCounts = new HashMap<>();
        Counts total = Counts.EMPTY;
        long cam = 0;
        int studyDays = 0;
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            int idx = (int) (d.toEpochDay() - first.toEpochDay());
            DayStats st = idx < ds.size() ? ds.get(idx) : null;
            int[] pc = planByDay.getOrDefault(d, new int[2]);
            if (st == null) {
                cal.add(new CalendarDay(d, 0, 0, pc[0], pc[1], null));
                continue;
            }
            cal.add(new CalendarDay(d, st.studySeconds(), st.netSeconds(), pc[0], pc[1], rate(st.counts(), st.cameraNetSeconds())));
            if (st.studySeconds() > 0) {
                studyDays++;
            }
            total = total.plus(st.counts());
            cam += st.cameraNetSeconds();
            LocalDate wk = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            for (SubjectStats s : st.subjects()) {
                long key = s.subjectId() == null ? -1L : s.subjectId();
                long[] a = subj.computeIfAbsent(key, k -> new long[3]);
                a[0] += s.studySeconds();
                a[1] += s.netSeconds();
                a[2] += s.cameraNetSeconds();
                subjCounts.merge(key, s.counts(), Counts::plus);
                subjWeeks.computeIfAbsent(key, k -> new LinkedHashMap<>()).merge(wk, s.netSeconds(), Long::sum);
            }
        }
        long netAll = subj.values().stream().mapToLong(a -> a[1]).sum();
        Map<Long, String> names = planService.subjectNames(p);
        List<LocalDate> weeks = new ArrayList<>();
        for (LocalDate w = first.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)); !w.isAfter(last); w = w.plusDays(7)) {
            weeks.add(w);
        }
        List<SubjectMonthView> subjects = new ArrayList<>();
        subj.forEach((k, a) -> {
            long planned = plannedBySubject.getOrDefault(k, 0L);
            Map<LocalDate, Long> wm = subjWeeks.getOrDefault(k, Map.of());
            subjects.add(new SubjectMonthView(k == -1L ? null : k, k == -1L ? null : names.get(k), a[0], a[1],
                    netAll == 0 ? null : (double) a[1] / netAll, planned, planned == 0 ? null : (double) a[1] / planned,
                    rate(subjCounts.getOrDefault(k, Counts.EMPTY), a[2]), weeks.stream().map(w -> new WeekAmount(w, wm.getOrDefault(w, 0L))).toList()));
        });
        subjects.sort(Comparator.comparingLong(SubjectMonthView::netStudySeconds).reversed());
        int done = planByDay.values().stream().mapToInt(c -> c[0]).sum();
        int all = planByDay.values().stream().mapToInt(c -> c[1]).sum();
        return new MonthlyReport(month.toString(), StudyMetrics.ZONE.getId(), cal, subjects, sum(ds, true), sum(ds, false),
                done, all, rate(total, cam), studyDays);
    }

    /** 상태별 시간(가계부용) — 키는 상태 이름 */
    static Map<String, Long> named(Map<FrameState, Long> m) {
        Map<String, Long> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(k.name(), v));
        return out;
    }
}
