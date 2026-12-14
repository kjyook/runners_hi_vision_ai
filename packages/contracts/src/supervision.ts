// 감독관 실시간 API(/api/supervision/**) 응답 형식(SPEC-018-WI-03·05). 원본은 backend service/supervision.
// 비율 0~1, 시간 초, 시각 ISO-8601(UTC). 데이터가 부족하면 null(0 으로 바꾸지 않음).
// 수치 이름은 "몰입 관찰 비율(AI 추정)"이다(ADR-0011 결정 8).

export type SupervisionStatus = "FOCUSED" | "SUSPECTED" | "NON_FOCUSED" | "CHECK_REQUIRED";
export type SupervisionBehavior = "ABSENCE" | "LYING_DOWN" | "PHONE_USAGE";
export type TeamSessionState = "none" | "active" | "paused" | "ended";
/** 화면 라벨. null = 학습 중이지만 아직 측정 전 */
export type SupervisionLabel = "FOCUSED" | "PRESENT" | "LYING_DOWN" | "PHONE_USAGE" | "ABSENCE" | "CHECK_NEEDED" | "PAUSED" | "INACTIVE";
export type FrameStateName = "FOCUSED" | "LYING_DOWN" | "PHONE_USAGE" | "ABSENCE" | "UNDETERMINED";
export type FactorValue = "yes" | "no" | "unknown";

export interface SupervisionFactors {
  readonly person_visible: FactorValue;
  readonly phone_interaction: FactorValue;
  readonly head_down: FactorValue;
  readonly reading_or_writing: FactorValue;
  readonly desk_resting: FactorValue;
}

export interface SupervisionProgress {
  readonly behavior: SupervisionBehavior;
  readonly durationSeconds: number;
  readonly suspectAfterSeconds: number | null;
  readonly nonFocusAfterSeconds: number | null;
  readonly level: SupervisionStatus;
  readonly inGrace: boolean;
}

export interface SupervisionStudentRow {
  readonly studentId: string;
  readonly displayName: string;
  readonly sessionState: TeamSessionState;
  readonly label: SupervisionLabel | null;
  readonly status: SupervisionStatus | null;
  readonly reason: SupervisionBehavior | null;
  readonly attention: boolean;
  readonly progress: readonly SupervisionProgress[];
  readonly factors: SupervisionFactors | null;
  readonly lastReportAt: string | null;
  readonly openAlertId: string | null;
  readonly focusRate10m: number | null;
  readonly focusRateToday: number | null;
  readonly coverageToday: number | null;
  readonly studySecondsToday: number;
  readonly currentStreakSeconds: number;
  readonly absenceCountToday: number;
}

export interface SupervisionClassroomItem {
  readonly classroomId: string;
  readonly displayName: string;
  readonly studentCount: number;
}

export interface SupervisionClassroomList {
  readonly status: "available";
  readonly serverTime: string;
  readonly role: "facility_admin" | "teacher";
  readonly classrooms: readonly SupervisionClassroomItem[];
}

export interface SupervisionComparison {
  readonly classroomId: string;
  readonly displayName: string;
  readonly focusRate10m: number | null;
}

export interface SupervisionTrendPoint {
  readonly hour: number;
  readonly focusRate: number | null;
}

export interface SupervisionOverview {
  readonly status: "available";
  readonly serverTime: string;
  readonly classroom: { readonly classroomId: string; readonly displayName: string };
  readonly summary: {
    readonly totalStudents: number;
    readonly studyingStudents: number;
    readonly attentionCount: number;
    readonly focusRate10m: number | null;
    readonly avgCurrentStreakSeconds: number | null;
    readonly metricName: string;
    readonly rule: "realtime_duration";
  };
  readonly students: readonly SupervisionStudentRow[];
  readonly comparison: readonly SupervisionComparison[];
  readonly hourlyTrend: readonly SupervisionTrendPoint[];
}

export interface SupervisionEvidence {
  readonly type: "START" | "MIDDLE" | "CONFIRMATION";
  readonly reportId: string;
  /** 학생 단말에 있는 사진의 참조 ID(서버에 사진 원본 없음, ADR-0009) */
  readonly evidenceRef: string;
  readonly capturedAt: string;
}

export interface SupervisionAlert {
  readonly alertId: string;
  readonly studentId: string;
  readonly studentName?: string | null;
  readonly kind: "NON_FOCUS" | "CHECK_NEEDED";
  readonly behavior: SupervisionBehavior | null;
  readonly startedAt: string;
  readonly confirmedAt: string;
  readonly endedAt: string | null;
  readonly acknowledged: boolean;
  readonly acknowledgedAt: string | null;
  readonly evidence: readonly SupervisionEvidence[];
}

export interface SupervisionTimelineCell {
  readonly start: string;
  readonly state: FrameStateName | null;
}

export interface SupervisionStudentDetail {
  readonly status: "available";
  readonly serverTime: string;
  readonly student: SupervisionStudentRow;
  readonly timeline: readonly SupervisionTimelineCell[];
  readonly alerts: readonly SupervisionAlert[];
}

export interface SupervisionStudentReport {
  readonly status: "available";
  readonly serverTime: string;
  readonly studentId: string;
  readonly displayName: string;
  readonly minutes: number;
  readonly focusRate: number | null;
  readonly focusedSeconds: number;
  readonly longestStreakSeconds: number;
  readonly absenceCount: number;
  readonly timeline: readonly SupervisionTimelineCell[];
}

export interface SupervisionClassroomMembers {
  readonly status: "available";
  readonly classroomId: string;
  readonly displayName: string;
  readonly classroomStatus: "active" | "archived";
  readonly studentIds: readonly string[];
  readonly teacherAccountIds: readonly string[];
}

/** 학생 기기 1분 최신 상태 보고(POST /api/supervision/live-status) */
export interface SupervisionLiveReport {
  readonly schemaVersion: 1;
  readonly facilityId: string;
  readonly studentId: string;
  readonly sessionId: string;
  readonly deviceId: string;
  readonly reportId: string;
  readonly capturedAt: string;
  readonly analysis: "ok" | "unavailable";
  readonly factors: SupervisionFactors | null;
  readonly evidenceRef: string | null;
}
