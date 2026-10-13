# 웹 행동 분류기 추가학습 v6

사용자가 확정한 EfficientNet-B0 + MLP128의 추가학습 결과를 실제 브라우저에서 확인하는 로컬 연구 실행기입니다. 사진의 관찰 행동을 평가하며 집중도·학습 성과를 측정하지 않습니다.

## 원본과 변경

v5 source aggregate `c4bd3b05c0f00eab106e5c6a957021af6184088258a1696d9c4c75f6b4cbf138`의 17파일을 복사해 버전·로컬 경로·포트·lineage와 이 문서만 조정했습니다. 전처리·판독·측정·parity 계산은 그대로입니다. `.local/vision-classifiers-v6/web/v5-lineage.json`에 원본 목록과 해시를 보존합니다. v1~v5 소스·데이터·모델·결과는 수정하지 않습니다. `prepare_browser_test.py`는 새 staging 연결 계약의 fixture 검사이며 추론하지 않습니다.

## 준비와 실행

학습 implementer의 `training/run1/selection-seal.json`과 독립 검증한 `dataset/dataset-seal.json`, `dataset/evaluation-and-diagnostics.json`의 정확한 SHA를 받아 연결합니다. 아래 SHA 자리는 실제 봉인값으로 채웁니다. 준비 과정은 가중치·임계값·정답을 변경하지 않습니다.

```sh
python experiments/web-vision-classifiers-v6/prepare_browser.py \
  --expected-selection-seal-sha SELECTION_SEAL_SHA \
  --expected-dataset-seal-sha DATASET_SEAL_SHA \
  --expected-dataset-manifest-sha DATASET_MANIFEST_SHA
node experiments/web-vision-classifiers-v6/web/serve.mjs
```

기본 URL은 `http://127.0.0.1:3008`입니다. 입력은 `.local/vision-classifiers-v6/web/staging/model-manifest.json`과 `evaluation-and-diagnostics.json`, 결과는 `.local/vision-classifiers-v6/web/`입니다. pinned ORT는 `.local/vision-candidates-v1/runtime/ort/`에서 읽기 전용으로 제공합니다. `VISION_CLASSIFIER_V6_PORT`, `VISION_CLASSIFIER_V6_DATASET_MANIFEST`, `VISION_CLASSIFIER_V6_MODEL_MANIFEST`, `VISION_CLASSIFIER_V6_RUNTIME_ROOT`로 경로를 지정할 수 있습니다.

모델은 새 validation48만으로 선정·봉인한 FP32 1-view 후보입니다. 적격 후보가 없으면 사전순위의 보고용 후보를 측정하고 `reportOnly` 상태를 보존합니다. 기존 모델이 선정되면 기존 가중치와 threshold의 출처를 유지합니다. test 결과를 보고 모델이나 임계값을 바꾸지 않습니다. staging은 선정 봉인·프로토콜·모델·parity·데이터 SHA와 새96+노출72+노출48 코호트를 검증한 뒤 원문 그대로 복사합니다. 생성한 파일이 있으면 덮어쓰지 않습니다.

전체 이미지 `images:[1,3,224,224]`에서 `logits:[1,4]`를 얻습니다. 축은 person_visible, head_down, phone_interaction, reading_or_writing 순서입니다. 원 export 전처리·threshold를 그대로 사용합니다. EXIF 방향 보정·RGB·letterbox/bilinear·pad114·ImageNet normalize의 Python/JS tensor를 확인합니다. 기존 2-view/abstention 지원 코드가 남아 있지만 v6 실제 실행은 1-view와 abstention 미사용입니다.

## 측정과 저장

새 test96과 기존 v5 합성 진단72·v4 합성 진단48, 고유216장을 같은 배치로 실행합니다. `evaluationRole`로 새 시험과 진단을 구분하고 진단 원문은 manifest의 `diagnosticKind`와 sampleId로72/48을 각각 연결합니다. 기존 실사진은 포함하지 않습니다. 사진별 3회, 총648행/provider, zero tensor warmup2회는 평가에서 제외합니다. Worker/session 하나, WASM1 thread 다음 WebGPU 순서이며 실행 전 학습/native 고부하 작업을 마칩니다. 반복 횟수를 독립 사진 수로 세지 않습니다. 각 실행의 input/model/source/manifest SHA, 지연 분포, bytes, 환경, 가시성, 실패 기록을 저장합니다. 메모리는 API가 관찰한 페이지/Worker 범위이며 OS RAM·VRAM·태블릿 요구 RAM으로 해석하지 않습니다. UI의 external-synthetic 합계는 두 노출 진단의 실행 상태 참고이며 최종 품질 보고에서는72/48을 분리합니다.

`POST /results`는 v6 marker를 확인해 `wx`로 JSON/CSV를 저장합니다. 이미 저장된 원문을 덮어쓰지 않습니다. `/results/index.json`과 `/results/<runId>.json`은 CPU/GPU 비교에 사용합니다. 원문·model·dataset·runtime·source·sample/repetition·input tensor SHA가 같을 때만 비교하며 사전 parity 기준 `atol=.001, rtol=.001`, 같은 판정·finite·nonconstant logits를 검사합니다. 기준 누락이나 입력 차이는 통과로 표기하지 않습니다.

## 준비 검증

```sh
python experiments/web-vision-classifiers-v6/web/prepare_browser_test.py
node --test experiments/web-vision-classifiers-v6/web/*.test.mjs
node experiments/web-vision-classifiers-v6/web/verify-preprocess.mjs
node experiments/web-vision-classifiers-v6/web/freeze.mjs
```

fixture는 실제 모델 품질 근거가 아닙니다. 기존 v2 인공 raster fixture는 읽기 전용으로 재사용하고 준비 결과는 v6 경로에 남깁니다. `freeze`는 17개 웹 소스와 해시를 보존하며 Python preparer/test의 해시는 별도 준비 증거에 기록합니다. 준비 완료와 실제 브라우저 실행 완료를 구분하며, 학생 태블릿 실기기 성능은 미측정입니다.
