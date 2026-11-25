# 문서 지도

2026-11-20 최신 사진 저장 결정은 [ADR-0009](adr/0009-local-photo-references-only.md)이다. 사진은 학생 촬영 단말에만 저장하고 서버에는 관찰·보고 자료와 필요한 사진의 참조 ID를 남긴다.

2026-11-18 최신 합의: [ADR-0008](adr/0008-device-first-aggregation-and-batched-sync.md)에 단말 IndexedDB 상세 7일·15분 전송/단기 계산·서버 구간 통계/행동 구간과 하루 보고·학생 운영일당 근거 최대 3장·비동기/동시성·대안/용량 추산을 기록했다. 구조와 추천 정책을 사용자가 수용한 기록이며 새 구현 완료가 아니다. 아래 날짜별 설명은 당시 이력으로 읽고, 영향 스펙/WI의 새 계약 반영은 후속으로 진행한다.

2026-11-02 후속 변경: [ADR-0006](adr/0006-evidence-acquisition-and-local-retention.md)에 따라 보고서/관리 사유가 근거를 선정할 때 서버가 사진을 요청해 선택 근거 자산으로 보관한다. 학생 기기 원본은 보관 기간 후 자동 정리하며 1일/7일 설정 중 사용자가 선택한 **7일 보관 후 자동 삭제**를 초기 기본값으로 확정했다. 현재 계획은 SPEC-003 v6·005 v5·007/008/010 v3다. 상세 구현/실제 삭제는 미실행이다.

2026-11-02 현재 설계는 [ADR-0005](adr/0005-local-evidence-and-direct-observations.md)를 따른다. 대표 시간 칸을 제거하고 대상 촬영별 결과를 모두 집계한다. 원본은 각 학생 촬영 기기 폴더, 서버에는 라벨/메타데이터를 보관하며 필요한 근거 사진만 요청한다. SPEC-003 v5·005 v4·007 v2·008 v2·010 v2와 18개 WI에 반영했고 서비스 구현 상태는 draft/pending을 유지한다.

문서는 역할별로 한 곳에서 관리합니다. 전체 안내는 이 문서, 실제 작업 지침은 [agent/README.md](agent/README.md)가 시작점입니다. 루트 `AGENTS.md`와 `CLAUDE.md`는 모두 이 작업 지침의 상대 symlink입니다.

| 위치 | 관리하는 내용 | 먼저 볼 문서 |
| --- | --- | --- |
| `agent/` | Markdown으로 관리하는 공통 규칙·작업 순서·역할·검사 기준·배정 | [공동 작업 지침](agent/README.md) |
| `service/` | 제품 방향·사용자 요구·현재 결정과 미정 | [서비스 개요](service/overview.md), [감독관 모니터링 아키텍처](service/supervisor-monitoring.md) |
| `setup/` | 설치·실행·시험을 재현하는 방법 | [로컬 실행](setup/local-development.md), [웹 Vision 실험](setup/web-vision-lab.md) |
| `spec/` | 기능별 승인 기준·WI·우선순위·진행 상태·양식 | [스펙 활용법](spec/README.md), [TODO](spec/todo.md) |
| `adr/` | 채택하거나 보류한 결정의 이유·대안·영향 | [결정 목록](adr/README.md) |
| `reports/` | 실제 수행한 비교·학습·설정 검증 결과와 발표자료 | [보고서 목록](reports/README.md) |
| `handoff/` | 전달 당시의 인수인계와 준비 메모 | [원문](handoff/original-development-handoff.txt), [준비 메모](handoff/development-preparation.txt) |
| `pull_request_template.md` | GitHub가 읽는 공통 PR 양식 | [PR 템플릿](pull_request_template.md) |

## 현재 작업에 필요한 기준

- [집중 추정·보고 방향 결정](adr/0004-parallel-focus-analysis-and-reports.md)은 기존 관찰과 새 분류기를 나눠 최근 30/60분 대시보드와 운영일 전체 보고를 제공하는 방향입니다. 기존 간격 사진·학생 보정 없는 자동 분석·기존/합성 자료·PC Chrome 연구를 유지합니다. 한국 시간 22시 1차 보고·지연 자료가 있으면 02시 새 버전 보완, 반복 관찰 사유에 따른 관리 대상 선정·집중 점수 참고 표시가 확정됐습니다. 기존 일일 보고 draft의 구현 승인과는 별개입니다.
- [전체 서비스 개발 계획](service/development-plan.md)은 학생 접속·명부 → 학습 세션/촬영 → 기존/새 모델 → 전송/근거 → 대시보드/일일 보고 → 교사 기록 → 운영/현장 검증을 **8개 기능·28개 WI**로 연결합니다. [스펙 목록](spec/README.md)에서 기능별 승인 기록을, [TODO](spec/todo.md)에서 각 작업의 의존성과 진행 상태를 확인할 수 있습니다.
- 2026-11-01 사용자의 전체 계획 요청에 따라 구현 담당 미정인 기능도 계획에 포함했습니다. SPEC-003은 v3, SPEC-005는 v2로 실제 공급자·교사 기록 책임을 연결하고 SPEC-006~010 v1을 추가했습니다. 현장 파일럿은 전체 서비스 연결 뒤 SPEC-010에서 수행합니다.
- 모델 개발 구조는 [ADR-0002](adr/0002-efficientnet-behavior-classifier.md), 현재 관찰 요소와 추가 자세 분류 보류는 [ADR-0003](adr/0003-observation-scope-and-posture-deferral.md), 최신 학습 검증은 [v7 엎드림 추가 결과](reports/efficientnet-training-v7-results.md)에서 확인합니다.
- 비교 실험의 승인 범위는 [SPEC-001](spec/001-web-vision-comparison/spec.md)과 [SPEC-002](spec/002-web-vision-candidates/spec.md), 실행 상태는 TODO와 해당 WI가 원본입니다. 이 지도에 별도 진행 상태를 복제하지 않습니다.
- 초기 실행 골격과 설정 검증 이력은 [bootstrap 보고서](reports/bootstrap.md), 단일 진입과 문서 구조 정리는 [하네스 정비 기록](reports/shared-agent-harness.md)을 참고합니다.

## 문서를 추가하거나 정리할 때

현재 규칙은 `agent/`, 재현 방법은 `setup/`, 실제 결과는 `reports/`에 둡니다. 승인된 동작·완료 조건은 스펙, 그 작업의 실행 근거는 WI에 남기며 결과 보고서의 수치를 새 계약으로 해석하지 않습니다. 보고서와 인수인계는 작성 시점의 기록이므로 현재 지침과 구분합니다.

`experiments/`의 README는 해당 실험 코드의 실행·복구 안내로 유지합니다. 공통 규칙이나 평가 결론을 복사하지 않습니다. [초기 분류기 실행](../experiments/web-vision-classifiers/README.md), [v4 안내](../experiments/web-vision-classifiers-v4/README.md), [v6 학습 재개](../experiments/web-vision-classifiers-v6/training/README_RESUME.md)에서 각 실행 자료로 이어집니다.

`references/`는 전달받은 프로토타입·발표자료 원본이며 무결성 목록으로 보존합니다. `.local/`의 모델·사진·검증 원문·과거 생성기는 Git 제외 실행 자료입니다. 문서 이동 전의 경로와 source 해시는 당시 스냅샷 기록으로 보존하고, 링크 이동을 새 성능 검증이나 새 사람 승인으로 기록하지 않습니다.

2026-11-01 판정 기준 후속 답변으로 현재 SPEC-003 v4·SPEC-005 v3에 조건부 이석 점수 반영·15분 초기 확인 후보·하루 반복 우선/긴 단일 구간 별도를 기록했습니다. 후속 답변으로 점수도 15분 유예 후 초과 관찰만 반영하도록 기록했습니다. 산식/품질 검증은 후속입니다.

2026-11-02: [SPEC-004 v2](spec/004-focus-observation-research/spec.md)의 기존 모델 보존·별도 분류기 학습·두 결과 결합/보정·부분 신체 평가를 사용자 목표로 직접 실행한다. 새 이미지 생성과 기존 합성 사진 라벨링은 허용됐다. 실사용 성능은 합성 시험만으로 완료 판정하지 않으며 현재 검증 진행 전이다.
