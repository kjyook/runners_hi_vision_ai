# v3 촬영 구도 다양성 통제 실험의 학습 실행기

활성 사용자 목표가 허용한 독립 연구입니다. C(정면 사진 추가)와 D(다양한 구도 추가)의 데이터 효과를 비교합니다. v1/v2 원문·모델·선정 결과, 제품 스펙, 공유 TODO, Git 상태를 변경하지 않습니다. 실행 원본은 부모가 봉인하는 `.local/vision-classifiers-v3/planning/adopted-protocol.md`입니다.

## 고정 모델과 데이터

두 군 모두 EfficientNet-B0 frozen backbone + MLP128, 전체 1-view를 사용합니다. 모델 ID는 `v3-control-eff1`, `v3-diverse-eff1`입니다. 공개 가중치·라이선스·전처리·head 학습·threshold 알고리즘은 이미 검증한 v2의 `core.py`, `train.py`를 읽기 전용으로 import합니다. 독립 v3 source freeze에는 이 두 의존성의 해시도 포함합니다. 새로운 backbone 다운로드나 의존성 설치가 필요하지 않습니다.

각 arm manifest는 `schemaVersion:1`, `samples`의 v2 형식을 사용하며 train136 + 새validation24입니다. 각 sample은 `sampleId`, `split`, `groupId`, 절대 `path`, `sha256`, 네 축의 `labels`, `labelSource`를 포함합니다. C/D의 기존 train112와 새 validation24는 ID·정답·픽셀 SHA가 같아야 합니다. 새 train24씩은 이미지·family가 서로 겹치면 안 됩니다. 기존 validation48의 ID 또는 픽셀이 fit에 들어오면 거절합니다.

seed20261012, AdamW lr.003/wd.01, max300/patience40, gradient clipping5를 유지합니다. 각 arm의 train 원본·증강(반전, 밝기0.9, 반전+밝기1.1)으로만 feature mean/scale와 positive class weight를 계산합니다. 공통 이미지의 frozen 특징 계산은 이미지 SHA+augmentation 키로 재사용하지만 각 arm의 정규화와 head는 별도로 학습합니다. `unknown`은 손실·지표 분모에서 제외합니다.

새 validation24의 BCE가 가장 낮은 epoch를 선택한 뒤 축별 validation balanced accuracy 기준 threshold를 고정합니다. grid.1~.9/step.025, 동점은.5에 가까운 값→낮은 값입니다. phone/read recall·specificity 각각≥.75, headBA≥.75, 세 행동 meanBA≥.80인 arm 중 meanBA가 높은 것을 primary로 선택합니다. 동점은 낮은 BCE, 다시 동점이면 C입니다. 둘 다 미달이면 선정 불가로 기록하며, 테스트 성적을 보고 선정을 바꾸지 않습니다.

## 단계 분리

- `fit.py`: 두 arm 학습·native ONNX export·validation 결과 → 두 모델/threshold/source/data/protocol 기록 → `final-selection.json` 및 `selection-seal.json` 독점 생성·fsync. heldout manifest 인수를 받지 않습니다.
- `evaluate.py`: 선택 봉인과 모든 입력 파일 해시를 먼저 확인한 후 새test48 + 기존진단60 + priorvalidation48 총156장을 평가합니다. 두 모델 모두 보존하며 threshold와 선정 모델을 변경하지 않습니다.
- `baselines.py`: 같은 v3 봉인을 확인한 뒤 v2 Mobile1/EfficientNet1의 모델과 threshold를 그대로 새test48에 적용합니다. v2 파일에 쓰지 않습니다.

평가 sample은 `evaluationRole:test|diagnostic`, 새test는 `viewCategory:front|offset|scale`를 포함해야 합니다. priorvalidation48은 `split:external-synthetic`, `diagnosticKind:prior-validation`로 받습니다. 나머지 진단의 권장 `diagnosticKind`는 `prior-user`, `prior-synthetic`, `v2-test`입니다. `split:evaluation`은 새test48, `external-human`은 기존 사용자 정답4, `external-synthetic`은 나머지104장이 되는 구성이 가능합니다. 기존 원문 split은 `originalSplit`에 보존합니다.

결과는 split, diagnosticKind, family, 새test의 세 구도, 비정면/거리변화 합계별로 분리합니다. 각 원시 row에 구도·시나리오·태그와 input SHA를 남깁니다. 기존 사용자4의 all-NO와 읽기 양성 누락은 부모 통합 보고에서 따로 해석하며 재선정에 쓰지 않습니다. C/D 차이와 연구 gate의 최종 해석도 고정 프로토콜에 따른 부모 통합 영역입니다.

## 준비 검사와 실제 실행

빠른 준비 검사는 표준 라이브러리만 사용하며 Torch/NumPy/ONNX Runtime이나 backbone을 실행하지 않습니다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v3/training/test_contract.py
```

실제 학습은 부모의 데이터 독립 검증과 명시한 GO 이후에만 실행합니다. `--parity-criteria`에는 새 protocol SHA 및 FP32 atol/rtol.001, input SHA·판정 일치·finite/nonconstant 요구를 봉인한 JSON을 전달합니다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v3/training/fit.py \
  --control-manifest .local/vision-classifiers-v3/dataset/control-manifest.json \
  --diverse-manifest .local/vision-classifiers-v3/dataset/diverse-manifest.json \
  --expected-control-sha <control-SHA> --expected-diverse-sha <diverse-SHA> \
  --protocol .local/vision-classifiers-v3/planning/adopted-protocol.md \
  --expected-protocol-sha <protocol-SHA> \
  --parity-criteria .local/vision-classifiers-v3/planning/parity-criteria.json \
  --output .local/vision-classifiers-v3/training/run1

.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v3/training/evaluate.py \
  --training-output .local/vision-classifiers-v3/training/run1 \
  --manifest <봉인된-evaluation-and-diagnostics.json> --expected-manifest-sha <SHA> \
  --output .local/vision-classifiers-v3/training/evaluation156

.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v3/training/baselines.py \
  --training-output .local/vision-classifiers-v3/training/run1 \
  --manifest <같은-evaluation-and-diagnostics.json> --expected-manifest-sha <SHA> \
  --output .local/vision-classifiers-v3/training/baselines48
```

평가와 baseline은 학습 봉인 확인 뒤 별도 GO로 실행합니다. 오류가 난 출력 디렉터리를 덮어쓰지 않으며 새 attempt 경로와 실패 원문을 보존합니다. 실제 웹 실행은 별도 검증이고, native 프로세스 RSS나 모델 bytes를 학생 태블릿 최소 RAM으로 해석하지 않습니다. 합성 구도 실험 결과는 실제 학생 카메라의 운영 정확도 근거를 대신하지 못합니다.
