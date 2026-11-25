package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.DayStatsService.DayStats;
import com.runnershigh.service.studentnav.DayStatsService.HourStats;
import com.runnershigh.service.studentnav.DayStatsService.SubjectStats;
import com.runnershigh.service.studentnav.NavModels.Plan;
import com.runnershigh.service.studentnav.NavViews.CalendarDay;
import com.runnershigh.service.studentnav.NavViews.CellView;
import com.runnershigh.service.studentnav.NavViews.DailyReport;
import com.runnershigh.service.studentnav.NavViews.DaySummaryView;
import com.runnershigh.service.studentnav.NavViews.FocusBlock;
import com.runnershigh.service.studentnav.NavViews.HabitView;
import com.runnershigh.service.studentnav.NavViews.HeatCell;
import com.runnershigh.service.studentnav.NavViews.HourView;
import com.runnershigh.service.studentnav.NavViews.MonthlyReport;
import com.runnershigh.service.studentnav.NavViews.PlanCompletion;
import com.runnershigh.service.studentnav.NavViews.SubjectDayView;
import com.runnershigh.service.studentnav.NavViews.SubjectMonthView;
import com.runnershigh.service.studentnav.NavViews.WeekAmount;
import com.runnershigh.service.studentnav.NavViews.WeekDayView;
import com.runnershigh.service.studentnav.NavViews.WeeklyReport;
import com.runnershigh.service.studentnav.StudentNavAccess.Me;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import com.runnershigh.service.supervision.metrics.StudyMetrics.Counts;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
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

/** 학생 일간·주간·월간 리포트와 과거 경향. 원본은 팀 학습 세션과 15분 구간이다(SPEC-018-WI-04). */
@Service
@Transactional
public class ReportService {
    static final List<Integer> BLOCK_HOURS = List.of(6, 8, 10, 12, 14, 16, 18, 20, 22);
    /** 히트맵 셀 표시 조건: 판정 가능 관찰이 5분어치 이상 */
    static final Duration MIN_CELL_OBSERVATION = Duration.ofMinutes(5);

    private final DayStatsService days;
    private final NavRepository repo;
    private final ReflectionService reflections;
    private final RoutineService routines;
    private final TendencyService tendencies;
    private final Clock clock;

    public ReportService(DayStatsService days, NavRepository repo, ReflectionService reflections, RoutineService routines,
                         TendencyService tendencies, Clock clock) {
        this.days = days;
        this.repo = repo;
        this.reflections = reflections;
        this.routines = routines;
        this.tendencies = tendencies;
        this.clock = clock;
    }

    LocalDate today() {
        return LocalDate.now(clock.withZone(StudyMetrics.ZONE));
    }

    public DailyReport daily(Me me, LocalDate date) {
        String f = me.facilityId(), s = me.studentId();
        DayStats d = days.detailed(f, s, date);
        DayStats prev = days.summary(f, s, date.minusDays(1));
        Map<String, String> names = repo.subjectNames(f);
        List<HourView> hourly = new ArrayList<>();
        for (HourStats h : d.hours()) {
            hourly.add(new HourView(h.hour(), h.studySeconds(), h.netSeconds(),
                    d.detailExpired() ? null : rate(h.counts(), h.cameraNetSeconds(), d.cadence()),
                    d.detailExpired() ? 0 : h.counts().determinate(), h.cells() == null ? List.of() : h.cells().stream()
                    .map(c -> new CellView(c.start(), c.state() == null ? null : c.state().name())).toList()));
        }
        List<SubjectDayView> subjects = d.subjects().stream().sorted(Comparator.comparingLong(SubjectStats::netSeconds).reversed())
                .map(x -> new SubjectDayView(x.subjectId(), x.subjectId() == null ? null : names.get(x.subjectId()), x.studySeconds(),
                        x.netSeconds(), d.detailExpired() ? null : rate(x.counts(), x.cameraNetSeconds(), d.cadence()))).toList();
        return new DailyReport(date, StudyMetrics.ZONE.getId(), completion(f, s, date, date), d.studySeconds(), d.breakSeconds(),
                d.netSeconds(), focus(d), d.longestStreakSeconds(), d.absenceCount(), hourly, subjects,
                new DaySummaryView(prev.date(), prev.studySeconds(), prev.netSeconds(), prev.longestStreakSeconds(), prev.absenceCount(),
                        completion(f, s, prev.date(), prev.date())),
                reflections.get(me, date), tendencies.forecast(f, s, date.plusDays(1)), routines.find(me, date).orElse(null),
                d.dataAsOf(), d.detailExpired());
    }

    FocusBlock focus(DayStats d) {
        Counts c = d.counts();
        long expected = StudyMetrics.expectedFrames(d.cameraNetSeconds(), d.cadence());
        Map<String, Long> named = new LinkedHashMap<>();
        if (d.detailed()) d.stateSeconds().forEach((k, v) -> named.put(k.name(), v));
        return new FocusBlock(StudyMetrics.focusRate(c, expected), StudyMetrics.coverage(c, expected), c.determinate(), expected,
                c.undetermined(), d.focusedSeconds(), named);
    }

    static Double rate(Counts c, long cameraNetSeconds, Duration cadence) {
        return StudyMetrics.focusRate(c, StudyMetrics.expectedFrames(cameraNetSeconds, cadence));
    }

    PlanCompletion completion(String f, String s, LocalDate from, LocalDate to) {
        int done = 0, progress = 0, missed = 0, total = 0;
        for (Plan p : repo.plans(f, s, from, to)) {
            total++;
            if ("DONE".equals(p.status())) done++;
            else if ("IN_PROGRESS".equals(p.status())) progress++;
            else missed++;
        }
        return new PlanCompletion(done, progress, missed, total, total == 0 ? null : (double) done / total);
    }

    public WeeklyReport weekly(Me me, LocalDate anyDay) {
        String f = me.facilityId(), s = me.studentId();
        LocalDate start = anyDay.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate end = start.plusDays(6);
        List<DayStats> week = days.summaries(f, s, start, end);
        List<DayStats> prev = days.summaries(f, s, start.minusDays(7), start.minusDays(1));
        long study = sum(week, true), net = sum(week, false), pStudy = sum(prev, true), pNet = sum(prev, false);
        Double ratio = study == 0 ? null : (double) net / study;
        Double pRatio = pStudy == 0 ? null : (double) pNet / pStudy;
        Double self = selfRatio(week), pSelf = selfRatio(prev);
        List<HeatCell> heat = new ArrayList<>();
        List<LearningRules.HourBlock> blocks = new ArrayList<>();
        for (int hour : BLOCK_HOURS) {
            long bf = 0, bd = 0;
            int bdays = 0;
            for (int i = 0; i < 7; i++) {
                Counts c = Counts.EMPTY;
                DayStats day = week.get(i);
                if (!day.detailExpired()) {
                    for (HourStats h : day.hours()) if (h.hour() >= hour && h.hour() < hour + 2) c = c.plus(h.counts());
                }
                long minFrames = Math.max(1, MIN_CELL_OBSERVATION.toMillis() / week.get(i).cadence().toMillis());
                heat.add(new HeatCell(i, hour, c.determinate() >= minFrames ? (double) c.focused() / c.determinate() : null, c.determinate()));
                bf += c.focused();
                bd += c.determinate();
                if (c.determinate() > 0) bdays++;
            }
            blocks.add(new LearningRules.HourBlock(hour, bf, bd, bdays));
        }
        List<WeekDayView> dayViews = week.stream().map(d -> new WeekDayView(d.date(), d.studySeconds(), d.netSeconds(),
                rate(d.counts(), d.cameraNetSeconds(), d.cadence()))).toList();
        int observed = (int) week.stream().filter(d -> d.counts().determinate() > 0).count();
        Counts wc = Counts.EMPTY;
        long expected = 0;
        for (DayStats d : week) {
            wc = wc.plus(d.counts());
            expected += StudyMetrics.expectedFrames(d.cameraNetSeconds(), d.cadence());
        }
        List<HabitView> habits = LearningRules.habits(observed, blocks, median(week), median(prev)).stream()
                .map(h -> new HabitView(h.rule(), h.message(), h.evidence())).toList();
        return new WeeklyReport(start, end, StudyMetrics.ZONE.getId(), ratio, pRatio, diff(ratio, pRatio), completion(f, s, start, end), self,
                pSelf, diff(self, pSelf), BLOCK_HOURS, heat, dayViews, study, net, pStudy, pNet, StudyMetrics.focusRate(wc, expected), habits);
    }

    private static long sum(List<DayStats> ds, boolean study) {
        return ds.stream().mapToLong(d -> study ? d.studySeconds() : d.netSeconds()).sum();
    }

    private static Double selfRatio(List<DayStats> ds) {
        long self = 0, all = 0;
        for (DayStats d : ds) {
            self += d.studyByType().getOrDefault("SELF_STUDY", 0L);
            all += d.studyByType().values().stream().mapToLong(Long::longValue).sum();
        }
        return all == 0 ? null : (double) self / all;
    }

    private static Double diff(Double a, Double b) {
        return a == null || b == null ? null : a - b;
    }

    static Long median(List<DayStats> ds) {
        List<Long> v = ds.stream().map(DayStats::longestStreakSeconds).filter(x -> x > 0).sorted().toList();
        if (v.isEmpty()) return null;
        return v.size() % 2 == 1 ? v.get(v.size() / 2) : (v.get(v.size() / 2 - 1) + v.get(v.size() / 2)) / 2;
    }

    public MonthlyReport monthly(Me me, YearMonth month) {
        String f = me.facilityId(), s = me.studentId();
        LocalDate first = month.atDay(1), last = month.atEndOfMonth(), today = today();
        LocalDate until = last.isAfter(today) ? today : last;
        List<DayStats> ds = new ArrayList<>();
        for (LocalDate d = first; !d.isAfter(until); d = d.plusDays(1)) ds.add(days.withSubjects(f, s, d));
        Map<LocalDate, int[]> planByDay = new HashMap<>();
        Map<String, Long> plannedBySubject = new HashMap<>();
        for (Plan p : repo.plans(f, s, first, last)) {
            int[] c = planByDay.computeIfAbsent(p.planDate(), k -> new int[2]);
            c[1]++;
            if ("DONE".equals(p.status())) c[0]++;
            if (p.expectedMinutes() != null) plannedBySubject.merge(p.subjectId() == null ? "" : p.subjectId(), p.expectedMinutes() * 60L, Long::sum);
        }
        List<CalendarDay> cal = new ArrayList<>();
        Map<String, long[]> subj = new LinkedHashMap<>();
        Map<String, Long> subjExpected = new HashMap<>();
        Map<String, Map<LocalDate, Long>> subjWeeks = new HashMap<>();
        Map<String, Counts> subjCounts = new HashMap<>();
        Counts total = Counts.EMPTY;
        long expectedAll = 0;
        int studyDays = 0;
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            int idx = (int) (d.toEpochDay() - first.toEpochDay());
            DayStats st = idx < ds.size() ? ds.get(idx) : null;
            int[] pc = planByDay.getOrDefault(d, new int[2]);
            if (st == null) {
                cal.add(new CalendarDay(d, 0, 0, pc[0], pc[1], null));
                continue;
            }
            cal.add(new CalendarDay(d, st.studySeconds(), st.netSeconds(), pc[0], pc[1], rate(st.counts(), st.cameraNetSeconds(), st.cadence())));
            if (st.studySeconds() > 0) studyDays++;
            total = total.plus(st.counts());
            expectedAll += StudyMetrics.expectedFrames(st.cameraNetSeconds(), st.cadence());
            LocalDate wk = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            for (SubjectStats x : st.subjects()) {
                String key = x.subjectId() == null ? "" : x.subjectId();
                long[] a = subj.computeIfAbsent(key, k -> new long[3]);
                a[0] += x.studySeconds();
                a[1] += x.netSeconds();
                if (!st.detailExpired()) {
                    a[2] += x.cameraNetSeconds();
                    subjExpected.merge(key, StudyMetrics.expectedFrames(x.cameraNetSeconds(), st.cadence()), Long::sum);
                    subjCounts.merge(key, x.counts(), Counts::plus);
                }
                subjWeeks.computeIfAbsent(key, k -> new LinkedHashMap<>()).merge(wk, x.netSeconds(), Long::sum);
            }
        }
        long netAll = subj.values().stream().mapToLong(a -> a[1]).sum();
        Map<String, String> names = repo.subjectNames(f);
        List<LocalDate> weeks = new ArrayList<>();
        for (LocalDate w = first.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)); !w.isAfter(last); w = w.plusDays(7)) weeks.add(w);
        List<SubjectMonthView> subjects = new ArrayList<>();
        subj.forEach((k, a) -> {
            long planned = plannedBySubject.getOrDefault(k, 0L);
            Map<LocalDate, Long> wm = subjWeeks.getOrDefault(k, Map.of());
            subjects.add(new SubjectMonthView(k.isEmpty() ? null : k, k.isEmpty() ? null : names.get(k), a[0], a[1],
                    netAll == 0 ? null : (double) a[1] / netAll, planned, planned == 0 ? null : (double) a[1] / planned,
                    StudyMetrics.focusRate(subjCounts.getOrDefault(k, Counts.EMPTY), subjExpected.getOrDefault(k, 0L)),
                    weeks.stream().map(w -> new WeekAmount(w, wm.getOrDefault(w, 0L))).toList()));
        });
        subjects.sort(Comparator.comparingLong(SubjectMonthView::netStudySeconds).reversed());
        int done = planByDay.values().stream().mapToInt(c -> c[0]).sum();
        int all = planByDay.values().stream().mapToInt(c -> c[1]).sum();
        return new MonthlyReport(month.toString(), StudyMetrics.ZONE.getId(), cal, subjects, sum(ds, true), sum(ds, false), done, all,
                StudyMetrics.focusRate(total, expectedAll), studyDays);
    }
}
