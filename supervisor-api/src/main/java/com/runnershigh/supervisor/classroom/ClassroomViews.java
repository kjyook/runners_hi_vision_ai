package com.runnershigh.supervisor.classroom;

import com.runnershigh.supervisor.monitoring.engine.Behavior;
import com.runnershigh.supervisor.monitoring.engine.MonitoringStatus;
import java.time.Instant;
import java.util.List;

/**
 * 감독관 화면 개편(SPEC-004) 응답 형태. packages/contracts/src/supervisor.ts 와 같은 계약이다.
 * 몰입률은 0~1 비율이며, 데이터가 부족하면 null(화면에서 "데이터 부족")이다. 결측을 0 으로 만들지 않는다.
 */
public final class ClassroomViews {

    private ClassroomViews() {
    }

    public record ClassroomSummary(long classroomId, String name, int studentCount, int activeCount, Double focusRate10m) {
    }

    public record OverviewSummary(int activeStudents, int totalStudents, Double focusRate10m, int attentionCount,
                                  Long avgCurrentStreakSeconds) {
    }

    /**
     * @param label 화면 상태 라벨: FOCUSED·LYING_DOWN·PHONE_USAGE·ABSENCE·CHECK_NEEDED·INACTIVE(세션 없음·휴식), 측정 전이면 null
     * @param attention 주의 학생(학습 중이고 판정이 SUSPECTED·NON_FOCUSED·CHECK_REQUIRED)
     */
    public record StudentRow(long studentId, String name, String seatLabel, String sessionState, String label,
                             boolean attention, MonitoringStatus status, Behavior reason, Double focusRate10m,
                             Instant lastFrameAt, long currentStreakSeconds, long studyTodaySeconds,
                             int absenceCountToday, Long openAlertId) {
    }

    public record TrendPoint(int hour, Double focusRate) {
    }

    public record ClassroomOverviewResponse(Instant serverTime, ClassroomSummary classroom, OverviewSummary summary,
                                            List<ClassroomSummary> comparison, List<StudentRow> students,
                                            List<TrendPoint> hourlyTrend) {
    }

    /** @param state FOCUSED·LYING_DOWN·PHONE_USAGE·ABSENCE·UNDETERMINED, 프레임이 없으면 null(결측) */
    public record TimelineCell(Instant start, String state) {
    }

    public record StudentReportResponse(Instant serverTime, long studentId, String name, int minutes, Double focusRate,
                                        long focusedSeconds, long longestStreakSeconds, int absenceCount,
                                        List<TimelineCell> timeline) {
    }
}
