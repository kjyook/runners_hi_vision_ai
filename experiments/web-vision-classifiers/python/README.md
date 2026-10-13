# 소형 이미지 분류기 학습 실험

사용자의 공개·무료 모델 비교 및 학습 요청을 위한 격리된 연구 코드입니다. 제품 코드·기존 SPEC-001/002·공유 TODO·이전 모델과 평가 자료를 수정하지 않습니다. 실제 학생 서비스나 태블릿 정확도 계약을 확정하지 않습니다.

## 후보와 가중치

- [timm/mobilenetv3_small_100.lamb_in1k](https://huggingface.co/timm/mobilenetv3_small_100.lamb_in1k): ImageNet 사전학습 MobileNetV3-Small.
- [timm/efficientnet_b0.ra_in1k](https://huggingface.co/timm/efficientnet_b0.ra_in1k): ImageNet 사전학습 EfficientNet-B0.

각 저자 모델 카드의 `license: apache-2.0` 선언을 코드에서 확인합니다. 최초 조회한 Hub commit revision에 `model.safetensors`, `config.json`, `README.md`를 고정하고 실제 bytes·SHA-256을 `training/cache/<architecture>/weights-lock.json`에 기록합니다. ImageNet 출력층을 제거하기 전에 `strict=True`로 체크포인트를 로드합니다. 이후 명령은 원격 변경 대신 고정 로컬 파일과 해시를 확인합니다. TorchVision 가중치는 별도로 내려받거나 혼합하지 않았습니다. torchvision 라이브러리는 timm 의존성으로 설치되어 있습니다.

이 가중치에 우리 행동 라벨이 준비되어 있는 것은 아닙니다. 각 이미지 encoder에 선형 head와 hidden 128의 작은 MLP head를 붙여 각각 학습합니다. 학습 전 비교는 동일 encoder와 동일하게 초기화한 새 head의 출력이며, 사전학습된 행동 분류기의 성능을 뜻하지 않습니다.

## 실행 환경

Python 3.12를 별도 `.local/vision-classifiers-v1/env/` venv에 준비하고 `requirements.txt`를 설치합니다. 본 환경의 실제 하위 의존성은 `training/requirements-lock.txt`에 남깁니다. 기존 JavaScript lockfile·시스템 Python·시스템 패키지에 변경을 가하지 않습니다.

저장소 루트에서 실행합니다.

```sh
.local/vision-classifiers-v1/env/bin/python experiments/web-vision-classifiers/python/test_core.py
node experiments/web-vision-classifiers/python/verify_preprocess.mjs
.local/vision-classifiers-v1/env/bin/python experiments/web-vision-classifiers/python/prepare_models.py
.local/vision-classifiers-v1/env/bin/python experiments/web-vision-classifiers/python/train.py
.local/vision-classifiers-v1/env/bin/python experiments/web-vision-classifiers/python/precision_variants.py
```

`prepare_models.py`는 랜덤 텐서로 native/ONNX 실행 호환성만 확인합니다. 이 smoke를 이미지 분류 정확도나 학생 태블릿 속도로 표시하지 않습니다. 공개 가중치 다운로드는 네트워크가 필요하고 최초 다운로드 후의 학습은 고정 로컬 캐시를 사용합니다.

## 데이터와 누출 방지

부모 세션이 `.local/vision-classifiers-v1/dataset/manifest.json`을 준비합니다. 형식은 `schemaVersion: 1`, `datasetId`, `samples`이며 각 sample은 `sampleId`, `split`, `groupId`, 이미지 절대경로 `path`, `labelSource`, 네 축의 `labels`를 갖습니다.

축 순서는 `person_visible`, `head_down`, `phone_interaction`, `reading_or_writing`입니다. 정답은 독립적인 `yes`/`no`/`unknown`이고 `unknown`은 손실·품질 지표에서 제외합니다. 읽기·필기, 휴대전화 조작 등 보이는 행동의 판정이지 내부 집중도 판정이 아닙니다.

- `train`: head와 특징 정규화 mean/scale을 학습합니다. 원본·좌우 반전·밝기 0.9·좌우 반전과 밝기 1.1만 이 split에서 사용합니다.
- `validation`: early stopping, 두 head 중 선택, 축별 판정 threshold에만 사용합니다.
- `evaluation`: 학습·선택 후 고정 모델의 새 합성 이미지 결과입니다.
- `external-human`: 이전 사람 사진과 사용자 정답을 평가에만 사용합니다.
- `external-synthetic`: 이전 생성 사진과 이전 agent 정답을 평가에만 사용합니다.

sampleId 중복, groupId의 split 간 공유, 동일 이미지 SHA-256의 split 간 공유를 실패로 처리합니다. near-duplicate와 장면 분리는 부모의 사진 검토·그룹 설계 증거가 별도로 필요합니다. 평가용 사진을 많이 반복 실행해도 고유 표본 수를 늘리지 않습니다.

encoder는 고정합니다. 미리 추출한 train 특징의 원본·증강 데이터로 mean/scale을 계산하고 head를 학습합니다. 평가는 원본만 사용합니다. 마지막 block을 fine-tune하지 않습니다. 학습 방식 확장 시 새 실험 버전이 필요합니다.

## 이미지 전처리와 ONNX 계약

입력 `images`: FP32 `[1,3,224,224]`, RGB, 전체 사진을 유지하는 중앙 letterbox, padding RGB 114, ImageNet mean `[.485,.456,.406]` 및 std `[.229,.224,.225]`입니다. EXIF 방향을 반영한 디코딩 RGB raster에 half-pixel bilinear·경계 clamp·float64 누산·`floor(value+0.5)` Uint8 반올림을 사용합니다. 리사이즈 폭·높이도 `floor(x+0.5)`, 홀수 padding은 왼쪽·위에 floor를 적용합니다.

`test_core.py`가 기록한 여섯 RGB fixture를 `verify_preprocess.mjs`에서 웹의 실제 `common.mjs`로 처리하여 letterbox RGBA와 정규화 CHW의 SHA를 비교합니다. 이 검사 자체는 PNG/JPEG 브라우저 디코더 차이까지 증명하지 않습니다. 실제 웹 평가에서 입력 SHA와 native logit parity를 확인해야 합니다.

출력 `logits`: FP32 `[1,4]`, 위 네 축의 독립 sigmoid logit입니다. 1000-class ImageNet softmax를 행동 라벨로 읽지 않습니다. threshold는 validation의 균형 정확도 최대화 grid `.1~.9`, `.025` 간격으로 고정합니다. 두 클래스가 validation에 모두 없으면 해당 축은 `.5`를 유지합니다. score를 검증된 확률로 표시하지 않으며 abstention은 이 head 실험에 구현하지 않았습니다.

ONNX는 batch 1, opset 17, FP32 단일 파일입니다. Python 실행 외부 checkpoint를 요구하지 않으며 PyTorch와 native ONNX CPU 출력의 오차를 실제 이미지 전체에서 확인합니다. 웹 WASM/WebGPU 통과는 부모 세션이 따로 실행해야 합니다.

## 산출물

로컬 `.local/vision-classifiers-v1/training/`에 다음을 남깁니다.

- `prepare-result.json`: 랜덤 입력 호환성 결과와 weights 출처.
- `dataset-evidence.json`: 고정 manifest·이미지 해시·split/group 근거.
- `training-result.json`: 후보별 학습 기록·학습 전후 각 split의 축별 confusion·실행 환경·시간·전체 Python 프로세스 peak RSS.
- `predictions.json`: 학습 전후 원시 logits·sigmoid·판정·정답·labelSource.
- `models.json`: 웹 worker가 사용할 실제 모델 bytes/SHA·입출력·전처리·validation threshold.
- `export/manifest.json`: validation loss로 고정한 backbone별 head 두 개와, 별도로 생성한 FP16 변형의 웹 실행 목록. 모든 head 원본은 `models.json`에 보존합니다.
- `final-selection.json`: dataset 불변 재검사, 선택 이유, source·checkpoint·선택된 모델의 내용 해시.
- `precision-result.json`: 선택된 FP32 모델의 threshold를 유지한 FP16 변형의 실제 native 출력 오차와 축별 판정 변화. 이 결과만으로 웹 FP16 통과를 주장하지 않습니다.
- `export/*.onnx`, `checkpoints/*.pt`, `features/*.npz`, `reference/*.json`와 `reference/*.npz`: 모델·학습 기록·Python 비교 입력과 출력.

기록된 peak RSS는 학습·여러 모델·export 버퍼를 포함한 전체 native Python 프로세스이며 학생 브라우저 모델 하나의 실행 메모리가 아닙니다. 모델 파일 bytes도 다운로드 참고량이지 RAM·GPU 메모리 측정값이 아닙니다. PC native 지연은 실제 태블릿 지연으로 바꾸지 않습니다. 합성 evaluation, 외부 생성 사진, 외부 사람 사진의 품질 지표는 각각 보고해야 합니다.

단일 모델 native 메모리 참고가 필요한 경우 `profile_onnx.py`를 새 프로세스로 실행할 수 있습니다. 아래 입력은 학습 스크립트가 validation 첫 사진에서 고정한 FP32 텐서입니다. 이 프로파일도 Python·ORT·입력 메모리를 포함한 PC CPU 프로세스 RSS이며 브라우저/태블릿 메모리 측정이 아닙니다.

```sh
.local/vision-classifiers-v1/env/bin/python experiments/web-vision-classifiers/python/profile_onnx.py \
  --model .local/vision-classifiers-v1/training/export/<modelId>.onnx \
  --input .local/vision-classifiers-v1/training/reference/validation-profile-input.npy \
  --output .local/vision-classifiers-v1/training/profiles/<modelId>.json
```
