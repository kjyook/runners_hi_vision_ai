# v4 EfficientNet-B0 + MLP128 추가학습

부모가 채택한 `.local/vision-classifiers-v4/planning/adopted-protocol.md`와 train/validation seal에 따라 실행하는 격리 연구다. 제품 스펙·공유 TODO·이전 v1/v2/v3 소스·사진·정답·선정·모델은 변경하지 않는다. 새 test 또는 기존 진단은 `fit.py`가 받지 않는다.

두 후보는 고정 pretrained EfficientNet-B0에서 MLP128만 다시 학습하는 A(`v4-union-frozen-eff1`)와 A의 validation-best에서 마지막 stage까지 학습하는 B(`v4-union-tail-eff1`)다. 같은 train160/13 families와 재사용 validation24/3 families를 쓰고 CPU4 threads·FP32·seed20261012를 고정한다. 네 축 logits 계약·1-view 224 letterbox는 v2 `core.py`를 읽기 전용 import해 그대로 재사용한다.

A는 v2/v3 `train_head`의 full-batch640, AdamW lr.003/wd.01, max300/patience40, clip5, 알려진 축의 unweighted validation BCE와 기존 1e-6 checkpoint 갱신 허용오차를 유지한다. train 전용 원본/반전/밝기0.9/반전+밝기1.1에서 mean/std와 positive weight를 구하고 unknown을 loss·지표 분모에서 제외한다.

B는 `encoder.blocks.6`의 conv/SE, `encoder.conv_head`, `head` 총1,286,068 parameters만 학습한다. 모든 BatchNorm affine/running buffers와 A의 feature mean/scale는 고정한다. A의 positive weights, lr3e-5/tail·3e-4/head, wd.01, batch16, clip1, max30/patience6, epoch0 후보, 600초 signal deadline을 사용한다. epoch마다 고정 상태를 검사하고 가장 낮은 validation BCE checkpoint를 복원한다. 예산 종료 시 불완전 epoch는 선정하지 않고 이전 best를 보존한다. bestEpoch0이면 추가학습 손실 개선이 없음을 명시한다.

고정 prefix는 `conv_stem → bn1 → blocks.0~5`, 캐시는 `[N,192,7,7]` FP32다. train640+validation24 총664개 activation의 실제 tensor 크기와 압축 파일 크기를 별도로 기록한다. 저장/재로드 일치, prefix+tail/full 경로, batch/단건 및 A→B epoch0를 검사한다. A 사본의 train16 한 번 gradient smoke는 실제 후보를 바꾸지 않는다. 고정 state 변경·NaN·split/hash 교차·정합성 실패는 중단 조건이다.

각 모델을 기존 batch-one `ImageClassifier`로 FP32 ONNX/opset17에 내보낸다. 모든 validation24에서 동일 tensor SHA·유한/비상수 logits·판정 차이0·atol/rtol.001을 확인한다. threshold는 validation BA grid.1~.9/step.025를 그대로 사용하고 양성/음성 미지원 축은 선정 불가로 표시한다. gate 충족 모델 중 행동 meanBA → 낮은 BCE → A 순으로 선정하며 모두 미달이면 추천 모델은 null, 보고용 모델만 표시한다. `final-selection.json`과 `selection-seal.json`은 독점 생성·fsync한다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v4/training/test_contract.py
.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v4/training/fit.py \
  --manifest .local/vision-classifiers-v4/dataset/trainval-manifest.json \
  --expected-manifest-sha <부모가 봉인한 SHA> \
  --protocol .local/vision-classifiers-v4/planning/adopted-protocol.md \
  --expected-protocol-sha <부모가 채택한 SHA> \
  --trainval-seal .local/vision-classifiers-v4/dataset/trainval-seal.json \
  --parity-criteria .local/vision-classifiers-v4/planning/parity-criteria.json \
  --expected-parity-sha <부모가 봉인한 parity SHA> \
  --unit-evidence .local/vision-classifiers-v4/training/tests/unit.log \
  --output .local/vision-classifiers-v4/training/run1
```

출력 디렉터리는 반드시 새 경로여야 한다. 실패는 해당 attempt의 `failure.json`으로 보존한다. 결과·source/data/protocol/cache/모델 해시·명령·학습 history·기본 환경·전체 Python 프로세스 RSS를 기록한다. RSS나 모델 bytes는 브라우저/태블릿 RAM 측정이 아니다. 새 test와 기존 진단은 부모가 manifest와 별도 실행 GO를 전달한 뒤에만 평가하며, 결과를 보고 설정을 재탐색하지 않는다.
