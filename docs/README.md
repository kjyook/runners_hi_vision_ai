# 문서 지도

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

- 모델 개발 구조의 선택은 [ADR-0002](adr/0002-efficientnet-behavior-classifier.md), 최신 학습 검증은 [v6 재개 결과](reports/efficientnet-training-v6-resume-results.md)에서 확인합니다.
- 비교 실험의 승인 범위는 [SPEC-001](spec/001-web-vision-comparison/spec.md)과 [SPEC-002](spec/002-web-vision-candidates/spec.md), 실행 상태는 TODO와 해당 WI가 원본입니다. 이 지도에 별도 진행 상태를 복제하지 않습니다.
- 초기 실행 골격과 설정 검증 이력은 [bootstrap 보고서](reports/bootstrap.md), 단일 진입과 문서 구조 정리는 [하네스 정비 기록](reports/shared-agent-harness.md)을 참고합니다.

## 문서를 추가하거나 정리할 때

현재 규칙은 `agent/`, 재현 방법은 `setup/`, 실제 결과는 `reports/`에 둡니다. 승인된 동작·완료 조건은 스펙, 그 작업의 실행 근거는 WI에 남기며 결과 보고서의 수치를 새 계약으로 해석하지 않습니다. 보고서와 인수인계는 작성 시점의 기록이므로 현재 지침과 구분합니다.

`experiments/`의 README는 해당 실험 코드의 실행·복구 안내로 유지합니다. 공통 규칙이나 평가 결론을 복사하지 않습니다. [초기 분류기 실행](../experiments/web-vision-classifiers/README.md), [v4 안내](../experiments/web-vision-classifiers-v4/README.md), [v6 학습 재개](../experiments/web-vision-classifiers-v6/training/README_RESUME.md)에서 각 실행 자료로 이어집니다.

`references/`는 전달받은 프로토타입·발표자료 원본이며 무결성 목록으로 보존합니다. `.local/`의 모델·사진·검증 원문·과거 생성기는 Git 제외 실행 자료입니다. 문서 이동 전의 경로와 source 해시는 당시 스냅샷 기록으로 보존하고, 링크 이동을 새 성능 검증이나 새 사람 승인으로 기록하지 않습니다.
