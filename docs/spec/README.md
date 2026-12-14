# 스펙과 workitem 활용법

2026-11-18 [ADR-0008](../adr/0008-device-first-aggregation-and-batched-sync.md)의 단말 중심 15분 동기화·요약 보관 구조와 추천 정책을 사용자가 수용했다. 이 ADR은 후속 SPEC-003/005/007/008/010 변경의 입력이며 아래 기존 요구사항 버전·승인·완료 기록을 덮어쓰지 않는다. 후속 [SPEC-012 v1](012-device-first-study-sync/spec.md)의 새 WI·입력·전환/검증 계획에 연결했으며 제품 구현·운영 공개 완료로 해석하지 않는다.

2026-11-02 후속 변경: [ADR-0006](../adr/0006-evidence-acquisition-and-local-retention.md)에 따라 보고서/관리 사유가 근거를 선정할 때 서버가 사진을 요청해 선택 근거 자산으로 보관한다. 학생 기기 원본은 보관 기간 후 자동 정리하며 1일/7일 설정 중 사용자가 선택한 **7일 보관 후 자동 삭제**를 초기 기본값으로 확정했다. 현재 계획은 SPEC-003 v6·005 v5·007/008/010 v3다. 상세 구현/실제 삭제는 미실행이다.

2026-11-02 현재 설계는 [ADR-0005](../adr/0005-local-evidence-and-direct-observations.md)를 따른다. 대표 시간 칸을 제거하고 대상 촬영별 결과를 모두 집계한다. 원본은 각 학생 촬영 기기 폴더, 서버에는 라벨/메타데이터를 보관하며 필요한 근거 사진만 요청한다. SPEC-003 v5·005 v4·007 v2·008 v2·010 v2와 18개 WI에 반영했고 서비스 구현 상태는 draft/pending을 유지한다.

[SPEC-001 v1: 발표용 웹 Vision 비교 실험](001-web-vision-comparison/spec.md)은 2026-10-10 계획 제시 후 사용자의 직접 완료 지시를 받아 approved로 기록했습니다. WI-01~06의 로컬 구현·실사진 추론·비교·보고를 진행하며, 실제 단계와 근거는 [TODO](todo.md)와 각 WI에서 확인합니다. 원격 base·최초 commit이 없는 미게시 상태에서 로컬 산출물 확보·독립 검증·리뷰로 다음 로컬 작업을 진행하고 PR 게시/리뷰·develop 반영은 미수행으로 구분합니다. 모델·최종 스택 채택 결정이 아닙니다.

SPEC-001의 승인 대상은 버전 1의 목적·범위·관찰/평가 계약·AC와 WI-01~06 계획입니다. 실제 학생 사진·태블릿이 없는 발표 실험을 실제 학원 정확도나 태블릿 적합성으로 확대하지 않습니다. 기존 학생 서비스 API·교사 브리핑·백엔드 선정은 이 실험의 구현 범위에 포함하지 않습니다.

## 승인 기준 찾기

| 스펙 | 계획한 범위 |
| --- | --- |
| [SPEC-001](001-web-vision-comparison/spec.md) | 발표용 웹 Vision 세 방식 비교 |
| [SPEC-002](002-web-vision-candidates/spec.md) | 추가 두 후보의 웹 로컬 비교 |
| [SPEC-003](003-daily-study-report/spec.md) | v7 approved·A의 다섯 관찰과 수치 집중값 미제공, 불변 타임라인·22/02 개발 발행·선정 근거·교사 기본 확인 화면 |
| [SPEC-004](004-focus-observation-research/spec.md) | v2 approved·독립 분류기 학습·기존/새 결합·보정·부분 신체 평가·PC Chrome 검증·WI-01~04 |
| [SPEC-005](005-study-monitoring-dashboard/spec.md) | v6 draft·최근 30/60분·반복 관찰 관리 대상·집중 참고 대시보드 조회·WI-01~04. episode 확인·메모/이력은 SPEC-009-WI-03 별도 승인 대기 |
| [SPEC-006](006-service-access-and-roster/spec.md) | v1·WI-01 계약/fixture 구현 승인·WI-02/03 실제 인증/명부 미정 조건 유지 |
| [SPEC-007](007-student-study-capture/spec.md) | v4 approved·기존 A만 실행하는 세션/촬영·로컬 START/STOP·실제 학생 흐름 |
| [SPEC-008](008-observation-delivery-and-evidence/spec.md) | v4 approved·라벨/촬영 실행 ACK·선택 근거·양쪽 7일과 실제 전달 통합 |
| [SPEC-009](009-teacher-review-records/spec.md) | v2 approved·WI-01/02 일일 보고 revision 기본 확인. WI-03 메모/이력/episode는 별도 승인 대기 |
| [SPEC-010](010-service-operations-and-pilot/spec.md) | v4 approved·WI-01/02 한 학습관 개발 정책·실제 E2E. WI-03 현장 평가/운영은 별도 승인 대기 |
| [SPEC-011](011-focus-report-research/spec.md) | 격리 개발 환경에서 일일 몰입도 계산과 예약 발행을 검증 |
| [SPEC-012](012-device-first-study-sync/spec.md) | v1 approved·ADR-0008 후속 단말15분 동기화·서버구간/행동 보관·하루보고·최대3장·교사조회·개발 검증, WI-01~07. 2026-11-18 사용자 직접 개발·게시·순차 병합 승인 |
| [SPEC-013](013-local-photo-references/spec.md) | v3 approved. 학생 단말 원본과 서버 근거 참조 정책, 합성 촬영·발행·7일 정리 종단 검증 및 서버 구간 동기화·보고 부하 |
| [SPEC-014](014-study-report-retention/spec.md) | v1 approved. 서버 관찰 통계·상세 타임라인 30일, 일일 보고 요약·교사 확인 90일 보관 |
| [SPEC-015](015-supervisor-monitoring/spec.md) | 감독관 실시간 모니터링(카메라 수신·비몰입 판정·기관별 대시보드) — v1 승인(2026-11-07)·v2·v3 승인(2026-11-10, 카테고리 unknown·신뢰값 / DB 축소)·v4 승인(2026-11-12, 이미지 전송 줄이기), 독립 검증 대기(2026-11-23 SPEC-003에서 재번호) |
| [SPEC-016](016-supervisor-ui-revamp/spec.md) | 감독관 화면 개편(대시보드·카메라 모니터링·몰입률 집계) — v1 승인(2026-11-22), 구현 중(2026-11-23 SPEC-004에서 재번호) |
| [SPEC-017](017-student-learning-navigation/spec.md) | 학생 학습 내비게이션(계획·세션·리포트·선택과목 추천) — v1 승인(2026-11-22), 구현 중(2026-11-23 SPEC-005에서 재번호) |
| [SPEC-018](018-develop-integration/spec.md) | 팀 develop과 감독관·학생 기능 통합 — v1 승인(2026-11-23), [ADR-0011](../adr/0011-develop-integration.md) |
| [SPEC-019](019-integration-capture-continuity/spec.md) | v1 완료. 통합 학생 촬영 시작과 자동 갱신을 검증 |
| [SPEC-020](020-main-release-preparation/spec.md) | v1 완료. 자동 복구 시험과 출시 후보 검사 절차. 과거 develop의 SPEC-015 |
| [SPEC-021](021-renewal-observation-continuity/spec.md) | v1 완료. 자동 갱신 관찰 연속성. 과거 develop의 SPEC-016 |
| [SPEC-022](022-study-schema-simplification/spec.md) | 동일 저장 단위의 테이블 통합과 V26 자료 이관 |
| [SPEC-023](023-consolidate-study-database/spec.md) | 37개 스키마로 통합 및 로컬 이관 검증 |
| [SPEC-024](024-on-demand-photos-and-end-reports/spec.md) | v1 개발 검증·병합 완료(2026-11-27). 관리자 원본 열람, 두 수신 흐름의 큐, 학생 종료 보고 |
| [SPEC-025](025-report-timeline-photos/spec.md) | v1 승인. 하루 학습 타임라인과 선택 구간의 학생 단말 사진 열람 |
| [SPEC-026](026-observation-queue-operations/spec.md) | v1 승인. 관찰 큐 복구, 전달 조회, 종료 부하 검증 |
| [SPEC-027](027-queued-study-end/spec.md) | v1 개발 검증·병합 완료(2026-12-02). END의 RabbitMQ 접수와 기존 종료 보고 연결 |
| [SPEC-028](028-buffer-interval-admission/spec.md) | v1 승인. 15분 관찰 동시 HTTP 접수 개선 |
| [SPEC-029](029-local-photo-queue-release/spec.md) | v1 승인. 사진 요청 대기와 최신 출시 준비 |
| [SPEC-030](030-photo-retention-on-resume/spec.md) | 학생 로그인·학습 화면 복귀 시 단말 만료 사진 정리 |
| [SPEC-031](031-facility-retention/spec.md) | 학습관별 보관 배치 동적 선점·복구 |
| [SPEC-033](033-study-service-load/spec.md) | 보관 정리와 15분 관찰 수신의 확대 부하 검증 |
| [SPEC-034](034-live-monitoring-photos/spec.md) | 실시간 시연의 최신 사진 자동·수동 요청, 20초 기본 촬영 |
| [SPEC-035](035-student-capture-recovery/spec.md) | 학생 단말의 기기 연결과 촬영 자동 복구 |
| [SPEC-036](036-photo-relay-sse/spec.md) | 사진 요청 SSE 알림과 전후 레이턴시 측정 |
| [SPEC-037](037-study-admission-metrics/spec.md) | 관찰 접수와 학습 종료의 503 원인을 집계한다 |
| [SPEC-038](038-retention-confirmation-lookup/spec.md) | 만료 보고의 교사 확인을 학습관 범위에서 찾는다 |
| [SPEC-039](039-end-report-drain/spec.md) | 학습 종료 보고서 직렬 발행. v1 네 묶음 보류, v2 호출당 128건 최종 p95 28.3% 단축. 채택 기준 충족 |
| [SPEC-040](040-photo-slot-notification/spec.md) | 사진 전송 자리 반환 후 다음 단말에 재알림 |
| [SPEC-041](041-report-observation-photo/spec.md) | 일일 보고의 행동 구간에서 사진 한 장을 바로 연다 |
| [SPEC-042](042-present-desk-observation/spec.md) | 재석 관찰을 몰입률에 반영하고 약한 엎드림 판정을 보류한다 |

승인 내용은 각 스펙의 사람 승인 기록, 현재 우선순위·배정·단계는 [TODO](todo.md), 수행 근거는 각 WI와 [보고서](../reports/README.md)를 확인합니다. 이 안내는 별도 승인·상태 원본이 아닙니다.

## 구조와 양식

```text
docs/spec/NNN-feature-name/
├── spec.md
└── workitem/
    ├── wi-01.md
    └── wi-02.md
```

[spec 템플릿](templates/spec.md)은 기능 전체 목적·범위·계약·질문·AC·승인 원본입니다. [workitem 템플릿](templates/workitem.md)은 하나의 작업 PR에서 구현할 세부 범위·산출물·착수/완료 전 의존성·검증·리뷰·PR·인계 원본입니다. [TODO 템플릿](templates/todo.md)은 우선순위·담당·상태·의존성 요약입니다. 작성 직전에 양식 전체를 읽고 모든 필수 항목을 채웁니다. 해당 없으면 이유를 쓰며 결과 빈칸을 성공으로 해석하지 않습니다.

TODO 템플릿을 `docs/spec/todo.md`로 복사하면 두 워크플로우 링크의 경로를 `../../agent/`에서 `../agent/`로 바꿉니다. 기존 실제 TODO는 이 위치에 맞춰 연결되어 있습니다. 실제 작업 행에는 `SPEC-001 v1 / [SPEC-001-WI-01](001-feature/workitem/wi-01.md)` 형식으로 스펙 버전과 workitem 링크를 기록합니다.

## 새 기능 계획

1. [서비스 미정](../service/overview.md#계획-시-확인할-미정-사항)을 읽고 필요한 입력을 질문합니다.
2. 중복되지 않는 세 자리 번호와 기능 이름을 정해 spec 템플릿을 복사하고 SPEC-NNN·버전 1·draft를 채웁니다. 기능 전체 목적과 오류/경계·권한·기간·계약의 원본을 정의합니다.
3. AC마다 입력/전제 → 관찰 가능한 결과 → 검증 방법/환경 → 담당 WI를 씁니다. 실제 사진·공급자 검증을 fixture 통과와 구분합니다.
4. WI 템플릿으로 SPEC-NNN-WI-NN을 나눕니다. 착수에 꼭 필요한 계약/산출물과 완료 전 실제 통합 의존성을 구분하고 fixture 작성 담당과 공유 수정 영역을 적습니다. 모든 AC와 최종 전체 검증을 연결합니다.
5. TODO에 우선순위·의존성·담당·상태를 연결하고 docs:check로 ID·버전·링크·순환을 확인합니다. 번호 순서 자체가 선행 조건이 되지 않습니다.
6. 부모가 기존 스펙·서비스·ADR·계약 영향과 실제 연결 검증의 누락을 확인하고 필요하면 reviewer 검토를 요청합니다. 부모는 SPEC ID·버전·WI 계획을 포함한 승인 범위를 사용자에게 제시합니다. 독립 reviewer 승인은 PR 게시 전에 필수로 받습니다.
7. 사람의 명시적 답변을 확인한 부모만 승인 근거를 기록합니다. 해당 범위가 approved이고 배정/선행이 충족된 뒤 구현합니다.

## 상태·변경·결과

승인 상태는 draft/approved/needs-approval, 실행 상태는 pending/implementing/verifying/reviewing/done/blocked입니다. 범위·계약·AC 변경 시 버전을 증가시키고 영향 범위의 승인을 기다립니다. 표현·결과 기록과 필수 검증을 보존한 우선순위/의존성 정리는 이유·영향 리뷰를 남기며 버전을 유지할 수 있습니다.

PR 게시 조건(verifier 검증 통과·reviewer 승인, PR 템플릿 기록)은 [공통 규칙](../agent/common.md#역할과-작업-경계)을 따릅니다. 두 역할은 상위 스펙의 승인 버전·개별 WI·실제 코드/diff·정확한 base·검증 결과를 함께 읽습니다. 실행한 명령과 관찰만 기록하며 실패·차단·미실행을 숨기지 않습니다. 실제 스펙이 없는 문서/기반 PR에도 직접 요청 범위를 기준으로 적용합니다.

일반 기능 PR은 WI 하나·브랜치 하나·develop 대상 PR 하나입니다. PR 미생성/게시 전 리뷰는 실제 PR 리뷰 완료와 다릅니다. 기술적 done과 develop 반영은 별도로 기록하며 선행은 실제 반영 산출물을 확보합니다. 세부 절차는 [워크플로우](../agent/workflow.md), 게시 글은 [PR 템플릿](../pull_request_template.md)을 따릅니다.

2026-11-01 현재 서비스 계획은 SPEC-003~010의 8개 기능·28개 WI다. [전체 서비스 계획](../service/development-plan.md)에 학생 접속부터 운영까지 연결하고 각 WI에 실제 연결 검증을 명시했다. SPEC-003 v4·SPEC-005 v3·나머지 v1은 draft이며 제품 방향 합의와 구체적 버전/WI의 구현 승인은 구분한다. 기존 실험 SPEC-001/002의 10개 WI는 서비스 계획 수에 포함하지 않는다.

2026-11-01 후속 정책 답변은 조건부 이석 점수·15분 초기 후보·하루 반복 우선/긴 단일 구간 구분에 반영했다. 후속 답변으로 점수도 15분 유예·초과 관찰만 반영을 선택했으며 전체 스펙 구현 승인으로 간주하지 않는다.

2026-11-02 사용자 직접 목표 지시로 SPEC-004 v2·WI-01~04의 연구 실행을 승인 기록했다. 다른 서비스 스펙의 상태는 유지하며 실사용 성능은 실제 근거 확보 전 미충족이다.
