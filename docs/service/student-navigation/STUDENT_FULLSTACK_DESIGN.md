# 학습 내비게이션 학생 기능 — Full-stack 설계

| 항목 | 값 |
| --- | --- |
| 상태 | **승인됨** — 2026-11-22 사용자 "추천대로 승인", [SPEC-016 v1](../../spec/016-student-learning-navigation/spec.md) 의 계약 원본 |
| 작성 | 2026-11-22, Claude(Cowork) 부모 세션 |
| 기준 코드 | 브랜치 `codex/supervisor-dashboard` 커밋 `9fcdd4e` + SPEC-015 미커밋 변경 |
| 짝 문서 | [데이터·알고리즘 설계](DATA_AND_ALGORITHM_DESIGN.md) |

첨부 명세서 §12 의 산출물 6개(현재 구조·차이 분석·ERD·API·구현 계획·UI 매핑)를 이 문서 한 곳에 모았습니다. 승인되면 이 내용으로 `docs/spec/016-student-learning-navigation/spec.md`(SPEC-016 v1)와 WI 문서를 만들고 Phase 1 부터 구현합니다.

---

## 1. 현재 구조 (파일 근거)

| 영역 | 실제 구현 | 근거 경로 |
| --- | --- | --- |
| 저장소 | pnpm·Turborepo 모노레포 | `package.json`, `turbo.json` |
| 백엔드(실사용) | **Spring Boot 3.3 / Java 21**, JPA(`ddl-auto: validate`), Flyway(이력 테이블 `supervisor_flyway_history`) | `supervisor-api/` |
| 백엔드(골격) | NestJS health 엔드포인트만 | `backend/src/` — 학생 기능에 쓰지 않음 |
| DB | MySQL 8. 로컬 docker(3308), 팀 공용 `herestudy`(미연결·미조사) | `supervisor-api/compose.yaml`, `application-shared.yml` |
| 프론트 | Next.js 16 App Router, React 19, CSS Modules, 차트 라이브러리 없음(SVG 직접) | `frontend/app/` |
| 공유 계약 | TypeScript 타입 | `packages/contracts/src/supervisor.ts`, `vision.ts` |
| 인증 | 임시 토큰(SHA-256 저장), 주체 SUPERVISOR·STUDENT·INGEST_SERVICE, 경로별 허용 주체 | `auth/AuthInterceptor.java`, `api_tokens` |
| AI 추론 위치 | **학생 브라우저**(분석기 인터페이스, 현재 수동 입력·연구용 어댑터). 서버는 결과만 판정 | `frontend/lib/student/analyzer.ts`, `capture.ts` |
| 수집 주기 | 학생 화면 기본 20초(변경 가능). 결과 JSON, 행동 프레임만 이미지 첨부 | `app/student/student-capture.tsx`, `lib/student/capture.ts` |
| 판정 | 비동기 레인, 행동별 지속 시간 기준 엔진 | `monitoring/engine/*`, `MonitoringService.java` |
| 실시간 | STOMP(WebSocket), 감독관 전용 | `realtime/*` |
| 감독관 집계 | 몰입률·연속 몰입·타임라인·시간대 구간(순수 함수) | `classroom/FocusMetrics.java`, `ClassroomStatsService.java` |
| 학생 화면 | `/student` = 카메라 캡처·전송 **테스트 화면** 하나 | `app/student/page.tsx` |
| 배포 | 없음(각자 로컬 실행) | `docs/setup/local-development.md` |
| 개발 절차 | 스펙 → 사람 승인 → WI 구현 → 자체 검증 → 독립 verifier·reviewer → PR | `AGENTS.md`, `docs/agent/workflow.md`, `docs/spec/README.md` |

## 2. 요구사항 차이 분석 매트릭스

| 요구사항(첨부 명세) | 현재 상태 | 재사용 가능 | 신규 개발 | 변경 위험 | 미확정 |
| --- | --- | --- | --- | --- | --- |
| 학생 역할·본인 소유권 | STUDENT 토큰은 `/api/vision/**` 만 허용 | 토큰·주체·`CurrentPrincipal` | `/api/student/**` 허용 규칙, 소유권 검사 | 낮음(인터셉터 규칙 1줄 추가) | 실제 학생 로그인(공용 DB 계정 체계) |
| 상태 이벤트 | `vision_frames` 프레임 단위 | 그대로 | — | 없음 | 공용 DB 에 같은 테이블이 생길지 |
| 학습 세션 | `monitoring_sessions`(카메라 세션, 상태 이력 없음) | 세션 ID 연결 | `nav_study_sessions`, `nav_study_breaks` | 없음(새 테이블) | — |
| 계획·진도·메모 | 없음 | — | 신규 테이블·API·화면 | 없음 | 계획 단위 목록 |
| 지표 계산 | 감독관용 `FocusMetrics` | 순수 함수 전부 | 세션 경계·커버리지·5분 칸·시간 배분 확장 | **중간**: 공통 모듈로 옮길 때 감독관 숫자가 바뀌면 안 됨 → 기존 테스트 유지 | — |
| 일간·주간·월간 | 감독관 1시간 리포트만 | 집계 함수 | 학생 리포트 서비스·API·화면, 일 캐시 테이블 | 낮음 | — |
| 예보·루틴·휴식 | 없음 | 시간대 경향 | 규칙 엔진 | 없음 | 루틴 입력(가능 시간) UX |
| 성향 진단 | 없음 | — | 문항·응답·채점 | 없음 | **문항 출처** |
| 선택과목 추천 | 없음 | 몰입(보조) | 흥미·성취·진로·카탈로그·추천 | 없음 | **카탈로그·연계표 출처** |
| 감독관 노출 범위 | 감독관은 기관 학생 상태·이미지 열람 | — | 학생 사적 데이터(진로·흥미·메모·성취) 감독관 API 미노출 | 낮음 | 감독관에게 학습 계획 공개 여부 |
| 감독관 알림 규칙 | 지속 시간 기준·10분 쿨다운 | — | **변경 없음** | — | 첨부 문서의 규칙과 실제가 다름(데이터 설계 §1.3) |
| 이미지 정책 | 행동 프레임 이미지 업로드(SPEC-014 v4) | — | 학생 기능은 이미지 미사용 | — | Q-D1 |
| 공용 DB 반영 | 미연결 | — | 새 테이블은 CREATE 전용 | 팀 규칙: DROP·TRUNCATE·ALTER 금지, 새 테이블 이름 사전 공유 | 공용 DB 기존 테이블(학생·과목 등과 중복 여부) |

## 3. DB 확장 설계 (ERD)

원칙
- **새 테이블만 만들고(CREATE) 기존 테이블은 건드리지 않습니다.** 공용 DB 규칙을 지키기 위해 학생 기능 마이그레이션에는 ALTER·DROP 을 쓰지 않습니다.
- 이름 앞에 `nav_`(학습 내비게이션)를 붙여 팀 공용 DB 의 다른 서비스 테이블과 충돌을 피합니다(Q-F2). 만들기 전 팀에 이름·용도를 공유합니다.
- 학생·기관은 기존 `students.id`·`institutions.id` 를 그대로 씁니다. 다만 공용 DB 의 학생 테이블 구조가 아직 확인되지 않았으므로 **외부 테이블로의 FK 는 걸지 않고** 앱에서 검사합니다. `nav_` 테이블끼리는 FK 를 겁니다.
- 시각 `DATETIME(3)` UTC, 날짜 `DATE`(KST 기준 학습일).
- 삭제는 학생 요청 시 행 삭제(계획은 `deleted_at` 소프트 삭제 후 보관 기간 정책 결정, Q-F5).

```mermaid
erDiagram
  students ||--o{ nav_study_plans : "student_id(논리)"
  students ||--o{ nav_study_sessions : "student_id(논리)"
  monitoring_sessions ||--o| nav_study_sessions : "monitoring_session_id(논리)"
  vision_frames }o--|| monitoring_sessions : "session_id(기존)"
  nav_subjects ||--o{ nav_study_plans : subject_id
  nav_subjects ||--o{ nav_study_sessions : subject_id
  nav_study_plans ||--o{ nav_progress_events : plan_id
  nav_study_plans ||--o{ nav_study_sessions : plan_id
  nav_study_sessions ||--o{ nav_study_breaks : session_id
  students ||--o{ nav_daily_reflections : "student_id(논리)"
  students ||--o{ nav_focus_hourly : "student_id(논리)"
  students ||--o{ nav_focus_days : "student_id(논리)"
  nav_routines ||--o{ nav_routine_blocks : routine_id
  nav_school_subjects ||--o{ nav_career_subject_links : school_subject_id
  students ||--o{ nav_subject_recommendations : "student_id(논리)"
```

### 3.1 Phase 1 테이블 (MVP 기반)

| 테이블 | 컬럼 | 키·인덱스 |
| --- | --- | --- |
| `nav_subjects` | id, institution_id NULL(공통 과목은 NULL), name VARCHAR(50), display_order | UK(institution_id, name) |
| `nav_study_plans` | id, student_id, subject_id NULL, title VARCHAR(100), plan_date DATE, target_amount INT NULL, unit VARCHAR(20)(문제·쪽·단어·지문·단원·분), difficulty INT(1~3) NULL, expected_minutes INT NULL, status VARCHAR(20)(PLANNED·IN_PROGRESS·DONE·SKIPPED), created_at, updated_at, completed_at NULL, deleted_at NULL | IDX(student_id, plan_date) |
| `nav_progress_events` | id, plan_id, student_id, completed_amount INT(누적값), recorded_at, request_id VARCHAR(64) | UK(request_id) 중복 요청 방지, IDX(plan_id, recorded_at) |
| `nav_study_sessions` | id, student_id, plan_id NULL, subject_id NULL, session_type VARCHAR(20)(SELF_STUDY·CLASS), monitoring_session_id VARCHAR(100) NULL, started_at, ended_at NULL, end_reason VARCHAR(20) NULL(USER·REPLACED), request_id VARCHAR(64) NULL | IDX(student_id, started_at), UK(monitoring_session_id), UK(request_id) |
| `nav_study_breaks` | id, session_id, started_at, ended_at NULL, source VARCHAR(20)(MANUAL·SUGGESTED) | IDX(session_id, started_at) |
| `nav_daily_reflections` | student_id, study_date, satisfaction INT(1~5) NULL, memo VARCHAR(1000) NULL, updated_at | PK(student_id, study_date) |

한 학생에게 진행 중 세션은 하나만 허용합니다(서비스에서 검사, 새 세션 시작 시 이전 세션 `end_reason = REPLACED`).

### 3.2 Phase 2~4 테이블

| 단계 | 테이블 | 핵심 컬럼 |
| --- | --- | --- |
| 2 | `nav_availabilities` | student_id, weekday, start_time, end_time (가능 시간 기본값) |
| 2 | `nav_routines` / `nav_routine_blocks` | routine: student_id, routine_date, generated_by(RULE·EDITED), algorithm_version / block: plan_id NULL, subject_id, starts_at, ends_at, block_type(STUDY·BREAK·REVIEW), label, status |
| 2 | `nav_break_suggestions` | session_id, suggested_at, trigger(TIME·DROP), decision(ACCEPTED·SKIPPED·IGNORED), decided_at |
| 3 | `nav_focus_hourly` / `nav_focus_days` | hourly: student_id, study_date, hour, 상태별 프레임 수 5종, focused·observed·study·net·camera_net 초, computed_at — PK(student_id, study_date, hour) / days: student_id, study_date, longest_streak_seconds, absence_count, computed_at. 학습일이 끝나고 1시간 뒤 계산한 값만 확정(그 전 값은 재계산). 마이그레이션 `V7__nav_learning_reports.sql` |
| 4 | `nav_assessment_results` | student_id, assessment_version, answers_json, scores_json, submitted_at |
| 4 | `nav_subject_interests` / `nav_subject_achievements` | student_id, subject_ref, rating·score, scale, source, recorded_at |
| 4 | `nav_career_choices` | student_id, career_code, priority, updated_at |
| 4 | `nav_school_subjects` / `nav_career_subject_links` | curriculum_version, school_id, subject_code, subject_name, grade, prerequisites_json, available / career_code, subject_code, link_level(CORE·RECOMMENDED·RELATED), source |
| 4 | `nav_subject_recommendations` | student_id, generated_at, input_snapshot_json, algorithm_version, weights_json, result_json |

### 3.3 마이그레이션·백필·롤백

- 위치: `supervisor-api/src/main/resources/db/migration/V6__nav_*`(Phase 1), 이후 단계별 버전. **모두 CREATE TABLE 만.**
- 백필: 없음(과거 프레임을 학습 세션에 시간으로 이어 붙이지 않음).
- 롤백: 새 테이블만 있으므로 로컬에서는 테이블 삭제로 되돌림. **공용 DB 에서는 DROP 이 금지**이므로, 공용 DB 적용은 테이블 이름 공유·팀 합의 뒤 한 번에 수행하고 이후 변경은 새 테이블로만 합니다.
- 배포 순서: DB 마이그레이션 → 백엔드 → 프론트. 감독관 기능은 새 테이블을 읽지 않으므로 순서와 무관하게 동작.
- 주의: 기존 감독관 마이그레이션 V2~V5 에는 ALTER 가 있어 공용 DB 에 그대로 못 올림(SPEC-015 에서 확인한 남은 과제, 학생 기능과 별개).

## 4. API 명세

공통
- 경로 `/api/student/**`, 허용 주체 **STUDENT 만**. 학생 ID 는 **토큰의 주체에서만** 가져오고 경로·본문의 학생 ID 는 받지 않습니다. 다른 학생 자원 ID 를 넣으면 404(존재 여부를 알리지 않음, 감독관 API 와 같은 방식).
- 오류 형식: 기존 `ErrorResponse { code, message }`(`common/GlobalExceptionHandler`). 400 `VALIDATION_FAILED`, 401, 403, 404 `NOT_FOUND`, 409 `CONFLICT`.
- 시각: ISO-8601 오프셋 포함(`2026-11-22T13:00:00+09:00`). 날짜 파라미터: KST 학습일 `YYYY-MM-DD`. 응답에 `timezone: "Asia/Seoul"` 포함.
- 비율: **0~1 실수**(감독관 계약과 같음), 화면에서 %로 표시. 시간: **초 단위 정수**. 데이터 부족 값은 `null`.
- 쓰기 요청의 중복 방지: 진도 입력·세션 시작은 `Idempotency-Key` 헤더(→ `request_id`).

### 4.1 Phase 1·2

| 메서드·경로 | 요청 | 응답 | 비고 |
| --- | --- | --- | --- |
| `GET /api/student/me` | — | studentId, name, institutionName, dataSource | |
| `GET /api/student/subjects` | — | `[{subjectId, name}]` | 기관 과목 + 공통 과목 |
| `GET /api/student/study-plans?date=` | — | `StudyPlan[]` | 기본 오늘 |
| `POST /api/student/study-plans` | title, subjectId?, planDate, targetAmount?, unit?, difficulty?, expectedMinutes? | StudyPlan | unit 은 목록 값만 |
| `PATCH /api/student/study-plans/{id}` | 부분 수정, status | StudyPlan | DONE 이면 completed_at |
| `DELETE /api/student/study-plans/{id}` | — | 204 | 소프트 삭제 |
| `POST /api/student/study-plans/{id}/progress` | completedAmount(누적), recordedAt? | `{plan, remaining, eta}` | 누적값 감소는 400(되돌리기는 PATCH) |
| `POST /api/student/study-sessions` | planId?, subjectId?, sessionType, monitoringSessionId? | StudySession | 진행 중 세션 있으면 그것을 REPLACED 로 종료 |
| `PATCH /api/student/study-sessions/{id}/finish` | — | StudySession + 요약 | |
| `POST /api/student/study-sessions/{id}/breaks` | source | StudyBreak | 동시에 기존 `PATCH /api/vision/sessions/{sid}` PAUSED 는 프론트가 호출(기존 API 그대로) |
| `PATCH /api/student/breaks/{id}/end` | — | StudyBreak | |
| `GET /api/student/navigation` | — | 오늘 진척률·남은 범위·ETA(범위·근거)·오늘 경로(루틴 블록)·집중력 가계부·현재 집중도(최근 20분 R·커버리지)·휴식 제안 기준값(L, B, R_base) | 홈 화면 한 번 호출 |
| `GET/PUT /api/student/reflections/{date}` | satisfaction, memo | Reflection | |
| `GET /api/student/routines?date=` / `POST …/routines?date=` | (POST) 가능 시간·재생성 | Routine | 규칙 생성 |
| `PATCH /api/student/routines/blocks/{id}` | starts_at, ends_at, status | RoutineBlock | generated_by → EDITED |
| `POST /api/student/break-suggestions` | sessionId, trigger, decision | 204 | 수락·건너뛰기 기록 |

### 4.2 Phase 3

| 경로 | 응답 핵심 |
| --- | --- |
| `GET /api/student/reports/daily?date=` | planCompletion{completed,total,rate}, studySeconds, netStudySeconds, focus{rate, focusedSeconds, coverage, determinateFrames, expectedFrames}, longestStreakSeconds, absenceCount, hourly[{hour, studySeconds, netStudySeconds, focusRate, cells[12]{start,state}}], subjects[{subjectId,name,netStudySeconds,focusRate}], yesterday{…}, reflection, forecast[{hour, tendency, observedDays}] |
| `GET /api/student/reports/weekly?weekStart=` | netStudyRatio, netStudyRatioDelta, planCompletion{done,inProgress,missed,total}, selfStudyRatio, selfStudyRatioDelta, heatmap[7][9]{focusRate, determinateFrames}, days[{date, studySeconds, netStudySeconds, focusRate}], habits[{rule, message, evidence}] |
| `GET /api/student/reports/monthly?month=` | calendar[{date, netStudySeconds, plansDone}], subjects[{name, netStudySeconds, share, targetRatio, weeklyTrend[]}] |

예시(값은 **설명용 가상값**):

```json
{
  "date": "2026-11-22",
  "timezone": "Asia/Seoul",
  "planCompletion": { "completed": 3, "total": 5, "rate": 0.6 },
  "studySeconds": 14400,
  "netStudySeconds": 12600,
  "focus": { "rate": 0.857, "focusedSeconds": 9800, "coverage": 0.78, "determinateFrames": 490, "expectedFrames": 630 },
  "longestStreakSeconds": 2700,
  "absenceCount": 1,
  "hourly": [{ "hour": 9, "studySeconds": 3600, "netStudySeconds": 3000, "focusRate": 0.9, "cells": [{ "start": "2026-11-22T09:00:00+09:00", "state": "FOCUSED" }] }],
  "reflection": { "satisfaction": 4, "memo": "" }
}
```

### 4.3 Phase 4

`GET/POST /api/student/assessments`, `GET/PUT /api/student/subject-interests`, `GET/PUT /api/student/subject-achievements`, `GET/PUT /api/student/careers`, `GET /api/student/subjects/available`(학교 개설 과목), `GET/POST /api/student/subject-recommendations`(생성 시 입력 스냅샷·가중치·알고리즘 버전 저장).

### 4.4 감독관 API 영향

없음. 감독관 응답 형식·경로·알림 규칙을 바꾸지 않습니다. 학생 사적 데이터(진로·흥미·성취·메모·계획)는 감독관 API 에서 조회되지 않습니다.

## 5. 프론트엔드 구조

### 5.1 경로

| 경로 | 화면 | 참고 이미지 |
| --- | --- | --- |
| `/student` | 홈(오늘의 학습 진행률·학습 경로·휴식·집중력 가계부·현재 집중도) | 파스텔 학습 분석(4번째) |
| `/student/study` | 학습 진행: 세션 시작·종료, 진도 입력, 휴식, **기존 카메라 캡처 컴포넌트 재사용** | — |
| `/student/navigation` | 계획 목록·편집, 오늘 루틴 편집 | 4번째 "오늘의 학습 경로" |
| (공통) | 리포트 3화면 상단에 일간·주간·월간 탭, 같은 줄 카드는 높이를 맞춤(그리드 영역 배치) | 2·3번째 상단 탭 |
| `/student/reports/daily` | 일간 레포트 | 다크 일간(2번째) |
| `/student/reports/weekly` | 주간 레포트 | 다크 주간(3번째) |
| `/student/statistics` | 월간 학습 통계 | — |
| `/student/assessment` | 학습 성향 진단 | 1번째 왼쪽 위 |
| `/student/subjects` | 선택 과목 추천 | 1번째 |
| `/student/settings` | 가능 시간·과목·카메라 간격 | — |
| `/student/capture` | 지금의 캡처 **테스트 화면**(개발용으로 유지, Q-F3) | — |

### 5.2 컴포넌트

```text
app/student/layout.tsx                     (서버: 메타데이터)
app/student/student-shell.tsx              (클라이언트: 토큰 로그인·사이드바·상단바·날짜 선택·컨텍스트)
├─ page.tsx → home/
│   ├─ StudyProgressCard      진척률 링 · 남은 범위 · ETA(범위·근거·"초기 추정")
│   ├─ StudyRouteTimeline     루틴 블록(완료·진행·예정)
│   ├─ BreakSuggestionCard    수락/건너뛰기
│   ├─ RouteAdjustmentCard    정적 제안(학생이 선택)
│   ├─ FocusBudgetCard        상태별 관측 시간 + 결측, "AI 추정"
│   └─ CurrentFocusCard       최근 20분 몰입률 · 커버리지
├─ study/                     StudySessionPanel · ProgressInput · CameraCapture(기존 student-capture 분리 재사용)
├─ reports/daily/             DailySummaryCards · StudyTimeChart · FocusHourHeatmap · DailyRoutineList · DailyResultCards · SubjectTable · ReflectionEditor
├─ reports/weekly/            WeeklyKpiCards · WeekdayHourHeatmap · WeeklyStudyChart · HabitCards
├─ statistics/                MonthlyCalendar · SubjectStudyCharts
├─ assessment/                AssessmentForm · AssessmentResult
└─ subjects/                  SubjectMetricTable · CareerSelector · RecommendedSubjects · RecommendedPathCards · RadarChart
lib/student-nav/              api.ts · view.ts(형식·라벨) · break-rule.ts(휴식 규칙, 서버와 같은 테스트 표) · *.test.mjs
packages/contracts/src/student.ts   학생 API 타입(단일 계약)
```

- 데이터 받기는 감독관 화면과 같은 방식(`fetch` + 컨텍스트 + 주기 갱신)을 우선하고 TanStack Query 는 들이지 않습니다.
- 차트는 감독관 화면처럼 **SVG 직접 구현**(막대·꺾은선·히트맵·링·레이더). 새 차트 라이브러리는 필요해지면 별도 검토.
- 디자인: 감독관 셸과 같은 토큰(짙은 네이비 사이드바, 밝은 본문, 흰 둥근 카드, 블루·퍼플·민트). 참고 이미지 2·3번의 **전체 다크 본문은 쓰지 않고** 첨부 명세 §2(밝은 본문)를 따릅니다. 감독관 CSS 는 리팩터링하지 않고 학생용 모듈 CSS 를 따로 둡니다.
- 모든 카드에 로딩·기록 없음·관측 부족·권한 없음·서버 오류 상태. 추정치는 점선·"추정" 배지로 실제 기록과 구분. 색과 함께 글자 라벨.
- 이미지 속 숫자(82%, 6:20 등)는 하드코딩하지 않습니다. 개발 미리보기는 명시적인 가짜 API(개발 전용)로만.

### 5.3 UI 레퍼런스 매핑

| 이미지 요소 | 컴포넌트 | API·필드 | 단계 |
| --- | --- | --- | --- |
| 4 오늘의 학습 진행률(68%, 3/5 단원, 2시간 10분) | StudyProgressCard | navigation.progress, remaining, eta | 2 |
| 4 오늘의 학습 경로 | StudyRouteTimeline | navigation.route | 2 |
| 4 휴식 추천 | BreakSuggestionCard | navigation.breakRule + 프론트 규칙 | 2 |
| 4 경로 재탐색(Beta) | RouteAdjustmentCard(정적) | — | 2 정적 / 5 자동 |
| 4 집중력 가계부 | FocusBudgetCard | navigation.budget | 2 |
| 4 현재 집중도 | CurrentFocusCard | navigation.currentFocus | 2 |
| 2 오늘의 학습현황 4종 | DailySummaryCards | daily.planCompletion·study·net·reflection | 3 |
| 2 몰입도 예보 | ForecastCard | daily.forecast(과거 경향) | 3 |
| 2 오늘의 루틴 | DailyRoutineList | routines | 2·3 |
| 2 학습 시간 분석 | StudyTimeChart | daily.hourly | 3 |
| 2 시간대별 몰입도 | FocusHourHeatmap | daily.hourly.cells | 3 |
| 2 만족도·메모 | ReflectionEditor | reflections | 1(API)·3(화면) |
| 2 오늘의 학습 결과·과목별 현황 | DailyResultCards·SubjectTable | daily.* | 3 |
| 2 오늘의 알림 | **학생 화면에서 제외** — 감독관 알림을 학생에게 보이지 않음(Q-F4) | — | — |
| 3 지난주 대비 순공률 | WeeklyKpiCards | weekly.netStudyRatio·Delta | 3 |
| 3 계획 달성률·자습 비율 | WeeklyKpiCards | weekly.planCompletion·selfStudyRatio | 3 |
| 3 시간대·요일 집중 패턴 | WeekdayHourHeatmap | weekly.heatmap | 3 |
| 3 습관 개선 | HabitCards | weekly.habits | 3 |
| 3 이번 주 학습 패턴 | WeeklyStudyChart | weekly.days | 3 |
| 1 학습 성향 진단 결과 | AssessmentResult | assessments | 4 |
| 1 과목별 분석(몰입·흥미·성취) | SubjectMetricTable | recommendations.metrics | 4 |
| 1 진로 기반 추천·추천 경로 | RecommendedSubjects·RecommendedPathCards | recommendations | 4 |
| 1 선택과목 적합도 레이더 | RadarChart | recommendations.metrics | 4 |

## 6. 단계별 개발 계획 (SPEC-016 WI 안)

| 단계 | WI | 범위 | 완료 조건 | 의존 |
| --- | --- | --- | --- | --- |
| 0 | — | 이 설계 검토·질문 답변 → SPEC-016 v1 작성 → **사람 승인** | 승인 기록 | — |
| 1 | WI-01 | `FocusMetrics` 를 공통 `metrics` 패키지로 옮기고 세션 경계·커버리지·N분 칸·상태별 시간 배분 추가 | 기존 감독관 테스트 99개 그대로 통과 + 새 단위 테스트 | — |
| 1 | WI-02 | 학생 인증: `/api/student/**` = STUDENT, `StudentContext`(토큰→학생), 소유권 검사 공통 헬퍼, `GET /me` | 학생 A 토큰으로 B 자원 404, 감독관 토큰 401/403 테스트 | — |
| 1 | WI-03 | V6 CREATE 전용 마이그레이션(Phase 1 테이블 6개) + 과목·계획·진도·세션·휴식·메모 API + 계약 타입 | 통합 테스트(입력 검증·중복 요청·누적 감소 거부·진행 중 세션 1개) | WI-02 |
| 1 | WI-04 | 학습 세션 ↔ 모니터링 세션 연결, 학생 프레임 조회·전처리(APPLIED·정렬·세션 경계·자정) | 합성 프레임 테스트(결측·중복·지연·PAUSED·자정) | WI-01, WI-03 |
| 2 | WI-05 | 학생 셸·홈·학습 진행 화면(기존 캡처 재사용)·계획 편집 | tsc·eslint·node 테스트·브라우저 확인 | WI-03, WI-04 |
| 2 | WI-06 | 학습 속도·ETA, 루틴 생성·편집, 휴식 제안(서버 기준값 + 프론트 규칙), 집중력 가계부 | 규칙 단위 테스트(같은 입력 같은 결과, 데이터 부족 단계) | WI-04 |
| 3 | WI-07 | 일간 레포트 API·화면, 과거 경향 예보 | 골든 데이 통합 테스트, 감독관 1시간 리포트와 몰입률 일치 | WI-04 |
| 3 | WI-08 | 주간·월간, `nav_focus_hourly`·`nav_focus_days` 캐시 | 주 경계·지난주 비교·미측정 셀·캐시 무효화 테스트 | WI-07 |
| 4 | WI-09 | 성향 진단·흥미·성취·진로 입력 | 문항 제공 후 | 문항 출처 |
| 4 | WI-10 | 카탈로그·추천·경로·근거 문장 | 카탈로그 없으면 비활성, 근거 수치 일치 검사 | 카탈로그 출처 |
| 4 | WI-11 | 기능 전체 검증·감독관 회귀 | §7 전체 | 전부 |
| 5 | 별도 스펙 | 보정된 예측 모델, 개인화 ETA, 자동 경로 재탐색, LLM 설명 | 별도 승인 | — |

각 WI 는 작은 PR 하나, 자체 검증 → 독립 verifier → reviewer 순서(저장소 규칙). 공용 DB 적용은 별도 결정 전까지 하지 않습니다.

## 7. 테스트 계획

### 7.1 감독관 회귀 목록 (모든 WI 공통)

- 백엔드 단위 테스트 전체(현재 99개)와 `SupervisorFlowIntegrationTest` 전체.
- 감독관 API 응답 형식 불변: `/api/supervisor/me·students·students/{id}·alerts·classrooms·classrooms/{id}/overview·students/{id}/report`.
- 알림: 비몰입 진입·상태 확인 필요·10분 쿨다운·확인 처리, 실시간 STOMP 메시지.
- `/api/vision/**` 수신·세션 PATCH 동작(학생 세션 기능이 같은 API 를 호출하므로 특히 중요).
- 프론트 `/supervisor` 4개 화면 렌더링(tsc·eslint·node 테스트).

### 7.2 학생 기능

- 권한: 학생 A ↔ B 교차 접근, 감독관 토큰으로 학생 API, 학생 토큰으로 감독관 API.
- 경계: 데이터 없음, 세션 중단(브라우저 종료 → 진행 중 세션 처리), 같은 요청 반복, 자정·주 경계, 판단 불가만 있는 날, 카메라 없는 세션.
- 수치 일치: 화면 수치 = API 응답(가짜 API 는 개발 전용 표시).
- 알고리즘 평가: [데이터·알고리즘 설계 §10](DATA_AND_ALGORITHM_DESIGN.md#10-정확도-평가-방법과-테스트-데이터).

## 8. 개인정보·권한

- 학생은 본인 데이터만, 감독관은 기존 범위(상태·근거 이미지)만. 학생 진로·흥미·성취·메모·계획은 감독관에게 보이지 않음(공개 여부는 Q-F4).
- 휴식·이석·폰 사용 기록으로 자동 불이익 없음. 학생 화면 문구는 중립.
- 로그에 메모·성취·진로 값을 남기지 않음.
- 미성년자 고지·동의·보관 기간·삭제·접근 기록 정책은 구현 전에 팀 결정 필요(Q-F5). 결정 전에는 개발용 테스트 데이터(`[테스트]` 표시)만 사용.

## 9. 결정이 필요한 사항

| ID | 질문 | 제안 기본값 |
| --- | --- | --- |
| Q-F1 | 학생 인증: 지금의 임시 토큰(개발용)으로 진행하고 실제 로그인은 공용 DB 계정 체계 확인 뒤 교체할까 | 예 |
| Q-F2 | 새 테이블 이름 앞에 `nav_` 를 붙일까(팀 공유용 이름 목록 §3.1·3.2) | 예 |
| Q-F3 | 학생 경로: `/student` 를 홈으로 바꾸고 지금의 캡처 테스트 화면은 `/student/capture` 로 옮길까 | 예(학습 진행 화면에서 캡처 컴포넌트 재사용) |
| Q-F4 | 일간 레포트 이미지의 "오늘의 알림"(감독관 알림) 을 학생에게 보여 줄까 | 보여 주지 않음 |
| Q-F5 | 개인정보 보관 기간·삭제 정책 | 결정 전에는 테스트 데이터만 |
| Q-F6 | Phase 1 범위: WI-01~04(지표 공통화·학생 인증·기본 테이블/API·세션 연결)로 시작할까 | 예 |
| 데이터 | Q-D1~D7 | [데이터·알고리즘 설계 §12](DATA_AND_ALGORITHM_DESIGN.md#12-이-문서에서-결정이-필요한-사항) |
