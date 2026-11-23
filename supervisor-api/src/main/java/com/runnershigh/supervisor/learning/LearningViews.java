package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.learning.LearningEnums.BreakSource;
import com.runnershigh.supervisor.learning.LearningEnums.PlanStatus;
import com.runnershigh.supervisor.learning.LearningEnums.PlanUnit;
import com.runnershigh.supervisor.learning.LearningEnums.SessionEndReason;
import com.runnershigh.supervisor.learning.LearningEnums.SessionType;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 학생 API 요청·응답(SPEC-005). 계약 원본은 packages/contracts/src/student.ts 와 같다.
 * 비율 0~1, 시간 초, 시각 ISO-8601(UTC), 학습일은 서울 기준 날짜.
 */
public final class LearningViews {

    private LearningViews() {
    }

    public record StudentMeResponse(long studentId, String name, Long institutionId, String institutionName,
                                    String dataSource, String timezone) {
    }

    public record SubjectView(long subjectId, String name) {
    }

    // ---- 계획 ----

    public record PlanCreateRequest(
            @NotBlank @Size(max = 100) String title,
            Long subjectId,
            @NotNull LocalDate planDate,
            @Min(1) @Max(100000) Integer targetAmount,
            PlanUnit unit,
            @Min(1) @Max(3) Integer difficulty,
            @Min(1) @Max(1440) Integer expectedMinutes) {
    }

    /** null 인 필드는 바꾸지 않는다 */
    public record PlanUpdateRequest(
            @Size(min = 1, max = 100) String title,
            Long subjectId,
            LocalDate planDate,
            @Min(1) @Max(100000) Integer targetAmount,
            PlanUnit unit,
            @Min(1) @Max(3) Integer difficulty,
            @Min(1) @Max(1440) Integer expectedMinutes,
            PlanStatus status) {
    }

    public record StudyPlanView(long planId, Long subjectId, String subjectName, String title, LocalDate planDate,
                                Integer targetAmount, PlanUnit unit, Integer difficulty, Integer expectedMinutes,
                                PlanStatus status, int completedAmount, Integer remainingAmount, Instant completedAt,
                                Instant updatedAt) {
    }

    public record ProgressRequest(@NotNull @Min(0) @Max(100000) Integer completedAmount, Instant recordedAt) {
    }

    public record ProgressResponse(StudyPlanView plan, int completedAmount, Integer remainingAmount, Instant recordedAt,
                                   boolean duplicate) {
    }

    // ---- 세션·휴식 ----

    public record SessionStartRequest(Long planId, Long subjectId, @NotNull SessionType sessionType,
                                      @Size(max = 100) String monitoringSessionId) {
    }

    public record BreakStartRequest(BreakSource source) {
    }

    public record StudyBreakView(long breakId, Instant startedAt, Instant endedAt, BreakSource source) {
    }

    public record StudySessionView(long sessionId, Long planId, Long subjectId, String subjectName, SessionType sessionType,
                                   String monitoringSessionId, Instant startedAt, Instant endedAt,
                                   SessionEndReason endReason, List<StudyBreakView> breaks, StudyBreakView openBreak,
                                   SessionSummary summary) {
    }

    public record CurrentSessionResponse(StudySessionView session) {
    }

    /**
     * 세션 요약(데이터·알고리즘 설계 §4). 카메라 연결이 없으면 focus 는 null.
     * studySeconds = 시작~종료(진행 중이면 현재), netStudySeconds = studySeconds − 휴식.
     */
    public record SessionSummary(long studySeconds, long breakSeconds, long netStudySeconds, FocusSummary focus) {
    }

    /** 카메라(AI 추정) 지표. rate·coverage 는 관측이 부족하면 null */
    public record FocusSummary(Double rate, Double coverage, long determinateFrames, long expectedFrames,
                               long undeterminedFrames, long focusedSeconds, long longestStreakSeconds,
                               int absenceCount, Map<String, Long> stateSeconds) {
    }

    // ---- 하루 메모 ----

    public record ReflectionRequest(@Min(1) @Max(5) Integer satisfaction, @Size(max = 1000) String memo) {
    }

    public record ReflectionView(LocalDate date, Integer satisfaction, String memo, Instant updatedAt) {
    }
}
