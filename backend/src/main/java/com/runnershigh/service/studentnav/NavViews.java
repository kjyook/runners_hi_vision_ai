package com.runnershigh.service.studentnav;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

/**
 * 학생 학습 내비게이션 응답(SPEC-017·SPEC-018-WI-04). 비율 0~1, 시간 초, 시각 ISO-8601(UTC), 날짜·시간대는 서울.
 * 관측이 부족한 값은 null(0 으로 만들지 않음). 수치 이름은 화면에서 "몰입 관찰 비율(AI 추정)"(ADR-0011 결정 8).
 */
public final class NavViews {
    private NavViews() {
    }

    public record MeView(String studentId, String name, String facilityId, String facilityName, String timezone) {
    }

    public record SubjectView(String subjectId, String name) {
    }

    public record StudyPlanView(String planId, String subjectId, String subjectName, String title, LocalDate planDate,
                                Integer targetAmount, String unit, Integer difficulty, Integer expectedMinutes, String status,
                                int completedAmount, Integer remainingAmount, Instant completedAt, Instant updatedAt) {
    }

    public record ProgressResponse(StudyPlanView plan, int completedAmount, Integer remainingAmount, Instant recordedAt,
                                   boolean duplicate) {
    }

    public record BreakView(Instant startedAt, Instant endedAt) {
    }

    /** 카메라(AI 추정) 지표. rate·coverage 는 관측이 부족하면 null */
    public record FocusSummary(Double rate, Double coverage, long determinateFrames, long expectedFrames, long undeterminedFrames,
                               long focusedSeconds, long longestStreakSeconds, int absenceCount, Map<String, Long> stateSeconds) {
    }

    public record SessionSummary(long studySeconds, long breakSeconds, long netStudySeconds, FocusSummary focus) {
    }

    /** 팀 학습 세션 + 연결 정보. state = active·paused·ended */
    public record StudySessionView(String sessionId, String planId, String subjectId, String subjectName, String sessionType,
                                   String state, Instant startedAt, Instant endedAt, List<BreakView> breaks, BreakView openBreak,
                                   SessionSummary summary) {
    }

    public record ReflectionView(LocalDate date, Integer satisfaction, String memo, Instant updatedAt) {
    }

    // ---- 리포트 ----

    public record PlanCompletion(int done, int inProgress, int missed, int total, Double rate) {
    }

    public record FocusBlock(Double rate, Double coverage, long determinateFrames, long expectedFrames, long undeterminedFrames,
                             long focusedSeconds, Map<String, Long> stateSeconds) {
    }

    public record CellView(Instant start, String state) {
    }

    public record HourView(int hour, long studySeconds, long netStudySeconds, Double focusRate, long determinateFrames,
                           List<CellView> cells) {
    }

    public record SubjectDayView(String subjectId, String name, long studySeconds, long netStudySeconds, Double focusRate) {
    }

    public record DaySummaryView(LocalDate date, long studySeconds, long netStudySeconds, long longestStreakSeconds, int absenceCount,
                                 PlanCompletion planCompletion) {
    }

    public record TendencyHour(int hour, double value, long determinateFrames, int observedDays) {
    }

    public record ForecastView(LocalDate date, Double overall, List<TendencyHour> hours, TendencyHour best, TendencyHour worst,
                               String basis) {
    }

    /**
     * @param dataAsOf     보고에 반영된 마지막 15분 구간 끝 시각(없으면 null). 오늘은 최근 15분이 늦게 반영된다(SPEC-018 Q-05)
     * @param detailExpired 관찰 상세 보관 기간(30일)이 지나 칸별 상세가 없는 날
     */
    public record DailyReport(LocalDate date, String timezone, PlanCompletion planCompletion, long studySeconds, long breakSeconds,
                              long netStudySeconds, FocusBlock focus, long longestStreakSeconds, int absenceCount,
                              List<HourView> hourly, List<SubjectDayView> subjects, DaySummaryView previous,
                              ReflectionView reflection, ForecastView forecast, RoutineView routine, Instant dataAsOf,
                              boolean detailExpired) {
    }

    public record HeatCell(int dayIndex, int hour, Double focusRate, long determinateFrames) {
    }

    public record WeekDayView(LocalDate date, long studySeconds, long netStudySeconds, Double focusRate) {
    }

    public record HabitView(String rule, String message, String evidence) {
    }

    public record WeeklyReport(LocalDate weekStart, LocalDate weekEnd, String timezone, Double netStudyRatio,
                               Double previousNetStudyRatio, Double netStudyRatioDelta, PlanCompletion planCompletion,
                               Double selfStudyRatio, Double previousSelfStudyRatio, Double selfStudyRatioDelta,
                               List<Integer> heatmapHours, List<HeatCell> heatmap, List<WeekDayView> days, long studySeconds,
                               long netStudySeconds, long previousStudySeconds, long previousNetStudySeconds, Double focusRate,
                               List<HabitView> habits) {
    }

    public record CalendarDay(LocalDate date, long studySeconds, long netStudySeconds, int plansDone, int plansTotal,
                              Double focusRate) {
    }

    public record WeekAmount(LocalDate weekStart, long netStudySeconds) {
    }

    public record SubjectMonthView(String subjectId, String name, long studySeconds, long netStudySeconds, Double share,
                                   long plannedSeconds, Double targetRatio, Double focusRate, List<WeekAmount> weekly) {
    }

    public record MonthlyReport(String month, String timezone, List<CalendarDay> calendar, List<SubjectMonthView> subjects,
                                long studySeconds, long netStudySeconds, int plansDone, int plansTotal, Double focusRate,
                                int studyDays) {
    }

    // ---- 홈(내비게이션) ----

    public record EtaView(String basis, Long seconds, Long lowSeconds, Long highSeconds) {
    }

    public record PlanWithEta(StudyPlanView plan, EtaView eta) {
    }

    public record ProgressView(Double rate, int plansDone, int plansTotal, int remainingPlans) {
    }

    public record TotalEtaView(Long seconds, Long lowSeconds, Long highSeconds, long plannedBreakSeconds, Instant finishAt,
                               int estimatedPlans, int unestimatedPlans) {
    }

    public record BudgetItem(String key, long seconds) {
    }

    public record BudgetView(List<BudgetItem> items, long cameraNetSeconds, long observedSeconds, long missingSeconds) {
    }

    /** 현재 몰입(1분 최신 상태 보고 기준, SPEC-018 Q-05) */
    public record CurrentFocusView(String sessionId, int windowMinutes, Double rate, Double coverage, Double baseRate) {
    }

    public record BreakSuggestionView(String trigger, String message, Instant suggestedAt) {
    }

    public record BreakRuleView(int blockMinutes, int breakMinutes, long netSinceBreakSeconds, BreakSuggestionView suggestion) {
    }

    public record NavigationResponse(LocalDate date, Instant serverTime, ProgressView progress, TotalEtaView eta,
                                     List<PlanWithEta> plans, RoutineView routine, BudgetView budget, CurrentFocusView currentFocus,
                                     StudySessionView session, BreakRuleView breakRule) {
    }

    // ---- 루틴 ----

    public record RoutineBlockView(String blockId, String planId, String planTitle, String subjectId, String subjectName,
                                   Instant startsAt, Instant endsAt, String type, String label, String status) {
    }

    public record RoutineView(String routineId, LocalDate date, String generatedBy, String algorithmVersion,
                              List<RoutineBlockView> blocks) {
    }

    public record AvailabilityWindow(int weekday, LocalTime start, LocalTime end) {
    }
}
