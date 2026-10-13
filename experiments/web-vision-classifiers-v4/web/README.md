# 웹 행동 분류기 추가학습 v4

사용자가 확정한 EfficientNet-B0 + MLP128의 추가학습 결과를 실제 브라우저에서 확인하는 로컬 연구 실행기입니다. 제품 서비스와 분리하며 집중도·학습 성과를 측정하지 않습니다.

## 원본과 변경

v3 source aggregate `023961fb6c59dfd76749a829242bbca6fa2c110862d0ae91384ab6f44e77c86a`의 17파일을 복사해 버전·로컬 경로·포트·lineage와 이 문서만 조정했습니다. 전처리·판독·측정·parity 계산은 그대로입니다. `.local/vision-classifiers-v4/web/v3-lineage.json`에 원본 목록과 해시를 보존합니다. v1~v3 소스·데이터·모델·결과는 수정하지 않습니다.

## 실행

```sh
node experiments/web-vision-classifiers-v4/web/serve.mjs
```

기본 URL은 `http://127.0.0.1:3006`입니다. 입력은 `.local/vision-classifiers-v4/integration/model-manifest.json`과 `evaluation-and-diagnostics.json`, 결과는 `.local/vision-classifiers-v4/web/`입니다. pinned ORT는 `.local/vision-candidates-v1/runtime/ort/`에서 읽기 전용으로 제공합니다. `VISION_CLASSIFIER_V4_PORT`, `VISION_CLASSIFIER_V4_DATASET_MANIFEST`, `VISION_CLASSIFIER_V4_MODEL_MANIFEST`, `VISION_CLASSIFIER_V4_RUNTIME_ROOT`로 경로를 지정할 수 있습니다.

모델은 v4 validation만으로 선정·봉인한 FP32 1-view 후보입니다. 품질 gate 미달 시에도 사전순위의 보고용 후보를 실제 측정하고 그 상태를 구별합니다. test 결과를 보고 모델이나 임계값을 바꾸지 않습니다. 모델 `calibration.split`은 `validation`이며 재사용된 validation24라는 사실을 `selectionCohort`로 보존합니다.

전체 이미지 `images:[1,3,224,224]`에서 `logits:[1,4]`를 얻습니다. 축은 person_visible, head_down, phone_interaction, reading_or_writing 순서입니다. 원 export 전처리·threshold를 그대로 사용합니다. EXIF 방향 보정·RGB·letterbox/bilinear·pad114·ImageNet normalize의 Python/JS tensor를 확인합니다. 기존 2-view/abstention 지원 코드가 남아 있지만 v4의 실제 실행은 1-view와 abstention 미사용입니다.

## 측정과 저장

선정 봉인 뒤 새 test48와 기존 진단156을 같은 배치로 실행하되 `evaluationRole`로 분리 집계합니다. 예비 생성 규칙을 적용하면 새 test 수만 증가할 수 있습니다. 사진별 3회·zero tensor warmup2회, Worker/session 하나, WASM1 thread 다음 WebGPU 순서입니다. 반복 횟수를 독립 사진 수로 세지 않습니다. 각 실행의 input/model/source/manifest SHA, 지연 분포, bytes, 환경, 가시성, 실패 기록을 저장합니다. 메모리는 API가 관찰한 페이지/Worker 범위이며 OS RAM이나 VRAM으로 해석하지 않습니다.

`POST /results`는 v4 marker를 확인해 `wx`로 JSON/CSV를 저장합니다. 이미 저장된 원문을 덮어쓰지 않습니다. `/results/index.json`과 `/results/<runId>.json`은 CPU/GPU 비교에 사용합니다. 원문·model·dataset·runtime·source·sample/repetition·input tensor SHA가 같을 때만 비교하며, 모델 manifest의 사전 고정 parity 기준 `atol=.001, rtol=.001`, 같은 판정·finite·nonconstant logits를 검사합니다. 기준 누락이나 입력 차이는 통과로 표기하지 않습니다.

## 준비 검증

```sh
node --test experiments/web-vision-classifiers-v4/web/*.test.mjs
node experiments/web-vision-classifiers-v4/web/verify-preprocess.mjs
node experiments/web-vision-classifiers-v4/web/freeze.mjs
```

단위 fixture는 실제 모델 품질 근거가 아닙니다. 기존 v2 인공 raster fixture는 읽기 전용으로 전처리 비교에 재사용하고 준비 결과는 v4 경로에 남깁니다. `freeze`는 source-snapshots에 동일 소스와 해시를 보존합니다. 실제 선택 가중치의 브라우저 실행·native 정합성은 별도 확인하며 태블릿 실기기 성능은 미측정입니다.
