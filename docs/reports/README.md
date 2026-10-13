# 보고서 목록

실제 수행한 실험·학습·기반 설정의 결과를 모읍니다. 실행 방법은 [setup](../README.md), 현재 규칙은 [공동 작업 지침](../agent/README.md), 승인 기준은 [스펙](../spec/README.md)이 원본입니다.

## 먼저 볼 결과

| 문서 | 범위 |
| --- | --- |
| [v6 재개 학습 결과](efficientnet-training-v6-resume-results.md) | 현재 가장 최근의 추가 학습·새96장 비교·native/웹 검증 및 한계 |
| [모델 선정·학습 HTML 보고서](vision-ai-model-report.html) | 2026-10-13 작성 당시의 발표자료. v6 재개 결과는 포함하지 않는 시점 기록 |
| [공동 하네스와 문서 정비](shared-agent-harness.md) | Codex/Claude 설정과 단일 AGENTS 진입·문서 구조 검증 |

## 모델 비교와 학습 이력

| 순서 | 보고서 | 다룬 범위 |
| --- | --- | --- |
| 1 | [초기 웹 세 방식](web-vision-results.md) | 경량 검출·작은 VLM·웹용 Gemma 비교 |
| 2 | [합성 사진 추가 비교](web-vision-synthetic-results.md) | 초기 후보의 생성 이미지 평가 |
| 3 | [추가 두 후보](web-vision-candidates-results.md) | Qwen·YOLO의 웹 실행 결과 |
| 4 | [행동 분류기 비교](web-vision-classifier-results.md) | 공개 모델과 행동 분류기 구성 비교 |
| 5 | [분류기 후속 비교](web-vision-followup-results.md) | v2·v3 구조 및 검증 결과 |
| 6 | [EfficientNet v4](efficientnet-training-results.md) | 추가 학습과 분류 결과 |
| 7 | [EfficientNet v5](efficientnet-training-v5-results.md) | 최종 시험과 실제 웹 측정 |
| 8 | [EfficientNet v6 중단 기록](efficientnet-training-v6-results.md) | 재개 전 가중치·검증 결과 보존 |
| 9 | [EfficientNet v6 재개](efficientnet-training-v6-resume-results.md) | 후속 학습·비교·복구와 최종 실행 근거 |

설정 이력은 [최초 bootstrap](bootstrap.md)과 [공동 하네스 정비](shared-agent-harness.md)에 기록합니다. 보고서마다 입력·분모·unknown 제외·합성/실사진·실행 환경이 다르므로 수치를 합산한 통합 정확도로 만들지 않습니다.

## 경로 이동과 과거 근거

2026-10-14 문서 정리에서 `docs/setup/`에 있던 `*-results.md`, `bootstrap.md`, `shared-agent-harness.md`를 같은 파일명으로 이 폴더에 옮겼습니다. 기존 내부 링크와 현재 보고서 생성기의 기본 경로는 새 위치를 사용합니다. `docs/development-preparation.txt`는 `docs/handoff/development-preparation.txt`로 이동했습니다.

과거 명령·검증 JSON·HTML 내장 데이터의 source 경로·bytes·SHA는 작성 당시의 원문 스냅샷입니다. 경로 이동만으로 당시 해시를 다시 계산하거나 과거 검증 성공을 갱신하지 않습니다. HTML은 원문으로 연결하는 href만 새 위치로 고쳤고 내장 수치·차트·스냅샷 JSON은 유지했습니다. 과거 `.local/` 생성기·검증기는 이전 스냅샷용이므로 현재 구조의 검증기로 재사용하지 않습니다.

이동 대응·변경 전 파일·링크 변경 내역은 `.local/docs-restructure-2026-10-14/`에 보존합니다. 현재 문서 검사는 `pnpm docs:check`를 사용합니다.
