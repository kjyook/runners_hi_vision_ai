package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.learning.LearningViews.ReflectionView;
import com.runnershigh.supervisor.learning.LearningViews.StudyPlanView;
import com.runnershigh.supervisor.learning.LearningViews.StudySessionView;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

/**
 * 학생 리포트·내비게이션 응답(SPEC-016 WI-06~08). 비율 0~1, 시간 초, 시각 ISO-8601(UTC), 날짜·시간대는 서울.
 * 관측이 부족한 값은 null 이다(0% 로 만들지 않음). 계약 원본은 packages/contracts/src/student.ts.
 */
public final class ReportViews {

    private ReportViews() {
    }

    public record PlanCompletion(int done, int inProgress, int missed, int total, Double rate) {
    }

    /** AI 추정(카메라) 지표 묶음 */
    public record FocusBlock(Double rate, Double coverage, long determinateFrames, long expectedFrames,
                             long undeterminedFrames, long focusedSeconds, Map<String, Long> stateSeconds) {
    }

    public record CellView(Instant start, String state) {
    }

    public record HourView(int hour, long studySeconds, long netStudySeconds, Double focusRate, long determinateFrames,
                           List<CellView> cells) {
    }

    public record SubjectDayView(Long subjectId, String name, long studySeconds, long netStudySeconds, Double focusRate) {
    }

    public record DaySummaryView(LocalDate date, long studySeconds, long netStudySeconds, long longestStreakSeconds,
                                 int absenceCount, PlanCompletion planCompletion) {
    }

    /** 과거 경향(확률 아님). value = 축소 추정 몰입률, observedDays = 그 시간대 관측한 날 수 */
    public record TendencyHour(int hour, double value, long determinateFrames, int observedDays) {
    }

    public record ForecastView(LocalDate date, Double overall, List<TendencyHour> hours, TendencyHour best,
                               TendencyHour worst, String basis) {
    }

    public record DailyReport(LocalDate date, String timezone, PlanCompletion planCompletion, long studySeconds,
                              long breakSeconds, long netStudySeconds, FocusBlock focus, long longestStreakSeconds,
                              int absenceCount, List<HourView> hourly, List<SubjectDayView> subjects,
                              DaySummaryView previous, ReflectionView reflection, ForecastView forecast,
                              RoutineView routine) {
    }

    // ---- 주간 ----

    public record HeatCell(int dayIndex, int hour, Double focusRate, long determinateFrames) {
    }

    public record WeekDayView(LocalDate date, long studySeconds, long netStudySeconds, Double focusRate) {
    }

    public record HabitView(String rule, String message, String evidence) {
    }

    public record WeeklyReport(LocalDate weekStart, LocalDate weekEnd, String timezone, Double netStudyRatio,
                               Double previousNetStudyRatio, Double netStudyRatioDelta, PlanCompletion planCompletion,
                               Double selfStudyRatio, Double previousSelfStudyRatio, Double selfStudyRatioDelta,
                               List<Integer> heatmapHours, List<HeatCell> heatmap, List<WeekDayView> days,
                               long studySeconds, long netStudySeconds, long previousStudySeconds,
                               long previousNetStudySeconds, Double focusRate, List<HabitView> habits) {
    }

    // ---- 월간 ----

    public record CalendarDay(LocalDate date, long studySeconds, long netStudySeconds, int plansDone, int plansTotal,
                              Double focusRate) {
    }

    public record WeekAmount(LocalDate weekStart, long netStudySeconds) {
    }

    public record SubjectMonthView(Long subjectId, String name, long studySeconds, long netStudySeconds, Double share,
                                   long plannedSeconds, Double targetRatio, Double focusRate, List<WeekAmount> weekly) {
    }

    public record MonthlyReport(String month, String timezone, List<CalendarDay> calendar, List<SubjectMonthView> subjects,
                                long studySeconds, long netStudySeconds, int plansDone, int plansTotal, Double focusRate,
                                int studyDays) {
    }

    // ---- 내비게이션(홈) ----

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

    public record CurrentFocusView(long sessionId, int windowMinutes, Double rate, Double coverage, Double baseRate) {
    }

    public record BreakSuggestionView(String trigger, String message, Instant suggestedAt) {
    }

    public record BreakRuleView(int blockMinutes, int breakMinutes, long netSinceBreakSeconds,
                                BreakSuggestionView suggestion) {
    }

    public record NavigationResponse(LocalDate date, Instant serverTime, ProgressView progress, TotalEtaView eta,
                                     List<PlanWithEta> plans, RoutineView routine, BudgetView budget,
                                     CurrentFocusView currentFocus, StudySessionView session, BreakRuleView breakRule) {
    }

    // ---- 루틴 ----

    public record RoutineBlockView(long blockId, Long planId, String planTitle, Long subjectId, String subjectName,
                                   Instant startsAt, Instant endsAt, String type, String label, String status) {
    }

    public record RoutineView(long routineId, LocalDate date, String generatedBy, String algorithmVersion,
                              List<RoutineBlockView> blocks) {
    }

    public record AvailabilityWindow(int weekday, LocalTime start, LocalTime end) {
    }

    public record AvailabilityRequest(List<AvailabilityWindow> windows) {
    }

    public record RoutineGenerateRequest(List<AvailabilityWindow> windows) {
    }

    public record BlockUpdateRequest(Instant startsAt, Instant endsAt, String status) {
    }

    public record BreakDecisionRequest(long sessionId, String trigger, String decision) {
    }
}
