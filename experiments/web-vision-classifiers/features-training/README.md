# YOLO 숫자 특징의 새 분류 head 학습

부모가 3003 웹에서 WASM 1스레드로 실제 추출한 모든 고유 사진의 78-feature JSON을 입력받는다. 이 폴더는 새 linear/MLP32 head만 학습하며 기존 YOLO 모델·SPEC001/002·제품 코드·공유 모델 manifest를 수정하지 않는다.

```sh
.local/vision-classifiers-v1/env/bin/python experiments/web-vision-classifiers/features-training/train.py \
  --features .local/vision-classifiers-v1/web-runner/<actual-yolo-feature-run>.json
```

입력은 completed/sourceUnchanged WASM feature-extraction 배치와 고정 schema SHA를 요구한다. YOLO 모델 bytes/SHA와 단일 스레드 provider, 이미지 ID/labels/SHA, 중복·split·scene group 분리도 검증한다. train/validation/evaluation 및 두 external split을 모두 포함한 고유 사진별 정확히 한 행을 받는다. 반복 추출 데이터를 독립 학습 사진으로 늘리지 않는다.

첫 학습 입력 preflight 중 image-only normalize validator/test/docs가 변경되었다면, 부모의 명시한 `--source-change-proof <reconstruction-evidence.json>` 예외를 사용할 수 있다. 이는 이전 source snapshot의 정확한 aggregate 재구성 및 adapter/features/serve/ui/worker/yolo 여섯 파일의 start/end byte 동일성을 모두 요구한다. 원래 source_changed 배치를 수정하지 않고 보존하며, 해당 추출 지연은 메인 성능 근거에서 제외한다. 학습 후 최종 combo는 동결한 새 source에서 다시 평가하고 feature 입력 수치를 대조해야 한다.

mean/scale은 train에서만 계산한다. unknown 정답은 BCE와 지표에서 마스크한다. seed=20261012, CPU 4스레드, AdamW, linear(316 parameters)와 32-hidden ReLU MLP(2660 parameters)를 사전 고정해 비교한다. checkpoint/threshold/head 선택은 validation의 두 클래스가 존재하는 축의 macro balanced accuracy로 결정하고, 동률일 때 validation BCE 및 작은 head 순서로 정한다. threshold grid는 0.1~0.9, 0.05 간격이며 0.5에 가까운 값을 동률 우선한다. 보류 구간은 학습하지 않는다.

선택 기록을 `selection-before-evaluation.json`에 저장한 다음 evaluation/external의 예측과 지표를 계산한다. ONNX에는 train-only mean/scale과 head를 포함해 웹에 전달하는 raw 78-float 입력과 맞춘다. 모든 고유 사진에서 PyTorch와 native ONNX CPU 출력 parity를 확인하고 입력 tensor SHA/raw logits/지표/가중치·파일 크기/전체 YOLO+head 모델 크기를 저장한다. native Python 지연/RSS는 학생 브라우저 성능으로 사용하지 않는다.

기본 결과는 `.local/vision-classifiers-v1/web-runner/features-training/`이다. ONNX는 담당 전용 `.local/vision-classifiers-v1/training/export/yolo-feature-heads/`에 저장하고, 부모가 결과 `models.json`을 공유 export manifest에 통합한다. checkpoint/ONNX가 이미 존재하면 덮어쓰기를 거부하며 새 version 폴더를 명시해야 한다.

```sh
.local/vision-classifiers-v1/env/bin/python experiments/web-vision-classifiers/features-training/test_train.py
```

테스트는 train-only 정규화, unknown gradient 마스크, validation-only threshold, split fitting guard와 inline 정규화를 포함한 ONNX fixture smoke를 검증한다. fixture 시험은 행동 품질 근거가 아니다. 실제 학습 후에도 browser WASM 검증 및 학생 태블릿·배터리·발열은 별도로 확인한다. YOLO 선행 모델의 AGPL 조건은 작은 새 head를 붙여도 그대로 남는다.
