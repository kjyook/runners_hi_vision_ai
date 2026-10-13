# 공간 정보와 반례 데이터를 활용하는 분류기 실험

사용자가 승인한 추가 모델 연구의 격리된 학습 코드입니다. `v1` 코드·데이터·모델·근거는 읽기 전용으로 사용하며 제품 코드, 스펙, 공유 TODO, Git 게시 상태를 변경하지 않습니다. 실제 학생 태블릿이나 운영 모델의 채택을 확정하는 구현이 아닙니다.

## 후보와 입력 계약

고정 ImageNet backbone 두 개(MobileNetV3-Small, EfficientNet-B0)에 MLP128을 붙입니다. 각각 전체 사진 하나를 사용하는 `1view`, 전체 사진과 책상 쪽 확대를 사용하는 `2view`를 시험합니다. `v1`에서 출처·commit·bytes·SHA를 고정한 Apache-2.0 모델 파일만 로드하며 네트워크 다운로드, 캐시 lock 재작성, 의존성 변경은 수행하지 않습니다.

- `images`: FP32 `[viewCount,3,224,224]`. `viewCount`는 1 또는 2로 export 시 고정합니다.
- view 0: EXIF 방향을 반영한 RGB 원본 전체.
- view 1: 같은 RGB 원본의 `x=0, y=floor(height*0.35), width=width, height=height-y` 영역.
- 각 view에 `v1`과 같은 bilinear letterbox, padding 114, ImageNet normalization을 적용합니다. 원본 RGB에서 crop한 후 resize하므로 padding 영역을 확대하지 않습니다.
- 두 view는 동일한 backbone의 배치 두 개로 처리한 뒤 `[1,2*featureCount]`로 연결합니다. backbone 가중치를 두 벌 넣지 않습니다.
- `logits`: FP32 `[1,4]`. 순서는 `person_visible`, `head_down`, `phone_interaction`, `reading_or_writing`입니다.
- 화면의 선이나 관절 좌표를 사용하지 않는 직접 이미지 특징 분류 방식입니다.

## 학습과 평가의 물리적 분리

`train.py`는 `train`, `validation`만 포함하는 별도 manifest를 받습니다. 평가 split이 들어 있으면 이미지 파일을 열기 전에 거절합니다. 데이터 준비·라벨 봉인·분할 검토는 부모 세션이 담당하며, 학습은 확정한 프로토콜과 manifest SHA가 전달된 뒤에 실행합니다.

1. train 원본과 train 전용 증강(좌우 반전, 밝기 0.9, 좌우 반전과 밝기 1.1)에서 특징과 정규화 통계를 계산합니다. 증강은 crop 전에 적용합니다.
2. 고정 backbone 위 MLP128을 AdamW로 학습합니다. seed 20261012, 학습률 0.003, weight decay 0.01, 최대 300 epoch, patience 40, gradient clipping 5입니다. `unknown` 정답은 손실에서 제외합니다. 양성 가중치는 train에서만 계산하고 0.25~4로 제한합니다.
3. validation의 가중치 없는 masked BCE가 가장 낮은 epoch를 고릅니다. 축별 threshold는 validation의 균형 정확도를 최대화하는 0.1~0.9, 간격 0.025 grid로 고릅니다. 동률은 0.5에 가까운 값, 다시 동률이면 작은 값입니다. 양성과 음성이 모두 없는 축은 0.5를 유지합니다.
4. validation에서 전화·읽기 각각 recall와 specificity가 0.75 이상, 머리 숙임 균형 정확도 0.75 이상, 세 행동 평균 균형 정확도 0.80 이상인 후보를 확인합니다. 2-view는 같은 backbone의 1-view보다 행동 평균 균형 정확도 0.04 이상 개선되고 전화·읽기 각각의 균형 정확도가 0.05 초과 하락하지 않아야 합니다. 통과한 eligible 후보 중 validation BCE 최저를 고릅니다. primary보다 모델 파일이 작고 기본 gate를 통과한 1-view가 있으면 그중 가장 작은 하나를 자원 대안으로 고정합니다. eligible 후보가 하나도 없으면 `selectedModelId=null`, 추가 미세조정 필요 상태로 봉인하고 평가 실행을 거절합니다. 이 수치는 사전 연구용 선택 조건이며 운영 품질 보증이 아닙니다.
5. 모델·checkpoint·학습 source·프로토콜·train/validation 데이터 해시를 `final-selection.json`에 쓰고, 그 파일의 해시를 `selection-seal.json`에 독점 생성합니다. 두 파일은 flush와 fsync를 마친 뒤 fit이 종료합니다. 기존 선택 기록은 덮어쓸 수 없습니다.
6. `evaluate.py`는 먼저 선택·파일 해시를 검증한 다음에만 별도의 heldout manifest를 엽니다. train/validation과 sample ID, group ID, 이미지 SHA가 겹치면 거절합니다. 모델·threshold를 변경하지 않고 전체 이미지의 PyTorch/native ONNX logits와 판정 일치를 비교합니다.

평가 결과에는 각 split 및 group의 confusion, recall(=sensitivity), specificity, 균형 정확도, `unknown` 제외 분모를 기록합니다. sigmoid 점수는 검증된 확률이 아니며 이번 단계에 보류 판정은 없습니다. 실제 웹의 PNG 디코딩·WASM/WebGPU 실행·입력 SHA·자원 사용은 별도 브라우저 검증이 필요합니다.

## 실행

저장소 루트에서 기존 v1 Python 환경을 `-B`로 사용합니다. `prepare.py`는 무작위 텐서 호환성만 확인하며, 학습이나 이미지 정확도 측정이 아닙니다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v2/training/test_core.py
.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v2/training/prepare.py

.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v2/training/train.py \
  --manifest .local/vision-classifiers-v2/dataset/trainval-manifest.json \
  --protocol <봉인된-프로토콜-절대경로> \
  --expected-manifest-sha <trainval-SHA256> \
  --expected-protocol-sha <protocol-SHA256> \
  --output .local/vision-classifiers-v2/training/run1

.local/vision-classifiers-v1/env/bin/python -B experiments/web-vision-classifiers-v2/training/evaluate.py \
  --training-output .local/vision-classifiers-v2/training/run1 \
  --manifest <최종-선택-후-전달된-heldout-manifest> \
  --expected-manifest-sha <heldout-SHA256> \
  --output .local/vision-classifiers-v2/training/evaluation1
```

임의 형식의 프로토콜 파일을 해시로 고정하며, 명령의 학습 설정과 문서상의 계약 일치는 부모·검증자의 확인 대상입니다. 아직 받지 않은 프로토콜을 준비 단계에서 생성하거나 승인한 것으로 표시하지 않습니다.

## 산출물과 한계

`.local/vision-classifiers-v2/training/`에 전처리 RGBA fixture, 호환성 smoke, 학습 특징·history·validation 예측, ONNX와 checkpoint, 선택 봉인, 평가 원시 입력·logits·JSON을 저장합니다. 모든 모델·데이터 artifact는 Git 밖에 둡니다. 소형 모델 파일 크기는 RAM 사용량과 다르며 기록된 native 프로세스 RSS에는 Python과 학습/export 버퍼가 포함됩니다. 한 사진을 반복한 실행은 새로운 독립 평가 표본이 아닙니다. 새 합성 이미지의 일반화는 실제 학생 카메라 데이터로 추가 검증해야 합니다.
