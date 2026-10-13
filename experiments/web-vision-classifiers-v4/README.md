# EfficientNet-B0 + 행동 분류기 추가학습 v4

사용자가 2026-10-12 확정한 개발 구조를 실제 학습·평가하는 격리 연구입니다. `docs/adr/0002-efficientnet-behavior-classifier.md`에 구조 결정을 기록했습니다. 제품의 운영 가중치 승인이나 SPEC-001/002 구현 변경을 뜻하지 않습니다.

## 비교와 데이터

전체 사진 1장 → EfficientNet-B0 1,280개 특징 → MLP128 → 사람 존재·머리 숙임·휴대전화 사용·읽기/필기 네 축입니다. 각 축을 독립적으로 판독하며 집중도·감정·학습 성과를 추정하지 않습니다.

- A: 사전학습 encoder를 고정하고 MLP128을 160장으로 재학습.
- B: A에서 마지막 encoder stage와 projection까지 제한적으로 미세조정. 모든 BatchNorm과 feature normalization을 고정.
- 비교 기준: 이전 v3 D 가중치와 threshold를 그대로 사용.

학습160장·재사용 validation24장·새 생성 test48장·기존 진단156장을 분리합니다. 새 test는 6번의 생성 호출에서 얻은 가상 성인 사진이며 가족별 상관성이 있습니다. 동일 인물·실제 촬영 세션 독립성이나 실제 학생 성능을 보장하지 않습니다. 두 검사자가 모델 출력 전 픽셀을 보고 라벨을 정하고 불일치 축은 unknown으로 남겼습니다. 기존 진단156장은 반복 노출 자료이며 새 test 점수로 합치지 않습니다.

## 고정 산출물과 실행 순서

`.local/vision-classifiers-v4/planning/adopted-protocol.md`와 `parity-criteria.json`이 사전 계약입니다. 생성 프롬프트, PNG, 잘라낸 타일, manifest, 모델, 추론 원문은 모두 `.local/vision-classifiers-v4/`에 보관합니다. v1~v3 파일은 읽기 전용으로 재사용합니다.

1. `prepare_definitions.py`로 6개 프롬프트와 시나리오 순서를 봉인합니다. 이미지 생성은 내장 imagegen 도구로 각 프롬프트를 한 번 실행했습니다.
2. 부모·독립 검사 결과와 `label-resolution.json`을 저장한 뒤 `build_dataset.py`로 픽셀 자르기·중복·커버리지 검사를 거쳐 새 test/진단 manifest를 봉인합니다.
3. `training/`의 실제 명령·해시는 `training/run1/fit-start.json`에 기록됩니다. A/B 학습, validation-only 선정, ONNX 변환 후 selection-seal을 보존합니다. 학습 시 test manifest를 읽지 않습니다.
4. 봉인과 dataset preflight 이후에 native 평가를 실행합니다. 결과를 보고 추가 설정이나 seed를 탐색하지 않습니다.
5. `prepare_browser.py`가 선정된 모델을 integration에 복사하고 같은 threshold와 데이터·parity 기준을 묶습니다. `web/README.md`의 절차로 WASM과 WebGPU를 실제 실행합니다.

위 생성·봉인 스크립트는 기존 파일을 덮어쓰지 않도록 exclusive write합니다. 재실행 시 기존 결과를 삭제하거나 재사용하지 말고 별도 버전/실행 경로를 준비해야 합니다. 원본160장에 네 변형을 적용한640개 입력과 웹 반복 실행을 별개의 독립 사진으로 세지 않습니다.

## 범위

이번 연구의 완료는 실제 학습, 사전 선정, 새 test/기존 진단 분리 평가, 새 모델의 native/웹 정합성과 비용 기록, 독립 검증·리뷰입니다. 이전보다 성능이 좋아졌는지는 결과로 보고합니다. 실제 독서실 카메라 데이터 및 학생 태블릿에서의 메모리·배터리·발열은 별도 확인 대상입니다.
