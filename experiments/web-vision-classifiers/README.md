# 웹 분류기 격리 연구 실행기

이 폴더는 사용자가 새 공개 모델·분류 조합의 학습/비교를 직접 허용한 연구 실험이다. SPEC-001/002, 제품 프론트/백엔드, 공유 TODO, 기존 실험 결과는 수정하지 않는다. 사진/모델/측정 결과는 Git에서 제외된 `.local/vision-classifiers-v1/`에 둔다.

## 실행

```sh
node experiments/web-vision-classifiers/serve.mjs
```

`http://127.0.0.1:3003/`에서 실행한다. 기본 포트는 3003이며 기존 3000/3002/8765 서버는 이용하거나 종료하지 않는다. ONNX Runtime 파일과 YOLO 모델 파일은 기존 `.local/vision-candidates-v1/`에서 읽기만 하며, 새 결과는 `.local/vision-classifiers-v1/web-runner/<runId>.json`과 `.csv`에 배치 종료 시 보존한다. 동일 runId 덮어쓰기는 거부한다. JSON/CSV 다운로드도 제공한다.

데이터 준비 동안 dataset/models manifest의 HTTP 404는 미준비 상태이다. 서버/화면 성공 자체는 실제 ONNX 추론·행동 정확도의 검증이 아니다.

## 데이터 계약

기본 입력은 `.local/vision-classifiers-v1/dataset/manifest.json`이다. 선택적으로 `VISION_CLASSIFIER_DATASET_MANIFEST`로 별도 경로를 지정한다.

```json
{
  "schemaVersion": 1,
  "datasetId": "<frozen-dataset-id>",
  "samples": [{
    "sampleId": "<letters-digits-underscore-hyphen>",
    "split": "train|validation|evaluation|external-human|external-synthetic",
    "groupId": "<scene-group-id>",
    "path": "<absolute-local-image-path>",
    "labelSource": "<synthetic-reference|human-reference>",
    "labels": {
      "person_visible": "yes|no|unknown", "head_down": "yes|no|unknown",
      "phone_interaction": "yes|no|unknown", "reading_or_writing": "yes|no|unknown"
    }
  }]
}
```

서버는 원본 manifest SHA와 이미지별 실제 bytes/SHA를 기록하고 브라우저에는 `/dataset/<sampleId>` 경로를 전달한다. 원본 absolute path는 브라우저 manifest에서 제거한다. 브라우저는 매 사진 읽기 시 bytes/SHA를 다시 검증한다. group/split의 생성·분리 및 정답은 부모/데이터 담당의 책임이며, 실행기가 평가 사진을 학습 사진으로 재분류하지 않는다.

## 모델 계약

기본 입력은 `.local/vision-classifiers-v1/training/export/manifest.json`이다. 선택적으로 `VISION_CLASSIFIER_MODEL_MANIFEST`를 지정한다. `models` 배열의 각 모델은 아래 필드를 갖는다.

```json
{
  "schemaVersion": 1,
  "models": [{
    "modelId": "<frozen-model-id>", "inputKind": "image",
    "onnx": { "path": "<export-directory-model.onnx>", "bytes": 0, "sha256": "<64-hex>" },
    "inputName": "images", "outputName": "logits", "inputShape": [1, 3, 224, 224],
    "axes": ["person_visible", "head_down", "phone_interaction", "reading_or_writing"],
    "preprocess": { "size": 224, "paddingValue": 114, "resize": "letterbox", "interpolation": "bilinear",
      "mean": [0.485, 0.456, 0.406], "std": [0.229, 0.224, 0.225] },
    "thresholds": { "person_visible": 0.5, "head_down": 0.5, "phone_interaction": 0.5, "reading_or_writing": 0.5 },
    "abstention": null,
    "calibration": { "split": "validation", "<provenance-field>": "<frozen-validation-evidence>" }
  }]
}
```

샘플 수치와 placeholder는 형식 설명이며 실제 학습/선정 근거가 아니다. 모델 파일은 manifest와 같은 export 디렉터리 내부에 있어야 한다. `inputKind:"features"`이면 입력명 `features` 및 `[1,78]`을 사용하고 같은 4-logit 출력/축/threshold 계약을 따른다. CPU/WebGPU 중 명시한 provider만 사용하며 자동 대체하지 않는다. WASM은 항상 1스레드, proxy=false이다.

출력은 네 독립 logit이고, sigmoid와 사전 고정한 threshold/선택적 보류 band를 적용한다. 평가 출력으로 threshold를 조정하는 UI는 없다. 학습 모델은 calibration.split=`validation`을 요구한다. 학습 없는 zero-shot은 `split:null`, `fitting:false`, `method:"pre-fixed-zero-shot-threshold"`의 세 필드를 모두 요구한다. evaluation에서 고른 기준이나 fitting을 생략한 preset은 거부한다. 이미지의 mean/std는 각 모델 manifest의 명시한 3채널 값을 사용하며, 기본 ImageNet 모델의 값은 그대로 보존한다. TinyCLIP은 사전 고정한 mean `[0.48145466,0.4578275,0.40821073]`, std `[0.26862954,0.26130258,0.27577711]`을 사용한다. 양쪽 모두 동일 224 letterbox/pad114 프로토콜이며 평가 이후 center-crop으로 바꾸지 않는다.

## 이미지 전처리와 정합성

이미지 전체를 224×224 RGB letterbox에 보존하고 114로 패딩한다. 크기는 `floor(size * min(224/width,224/height) + 0.5)`, 중앙 패딩 시작은 `floor((224-resized)/2)`이다. resize는 half-pixel bilinear `(dst+0.5)*src/dst-0.5`, 경계 clamp, float64 보간 후 `floor(value+0.5)`로 Uint8 RGB를 만든다. NCHW float32에서 manifest의 채널별 normalize를 적용한다. 기본값은 ImageNet이다.

브라우저 canvas 확대/축소 및 Pillow의 축소 antialias 차이를 피하기 위해 명시적 bilinear 구현을 사용한다. 사진 decoding은 createImageBitmap/원본 크기 canvas를 사용하므로 JPEG/색관리/EXIF decode 차이는 별도로 확인해야 한다. 특히 실제 Python export와 **동일 이미지 입력 tensor SHA/수치 비교**가 끝나기 전에는 웹 추론 정합성을 완료했다고 주장하지 않는다.

## YOLO 특징 추출

기존 YOLO 모듈의 immutable 모델 목록, 640 letterbox 전처리, decoder, graph metadata validator만 읽기 재사용한다. 새 실행기는 검출·포즈 ONNX session을 요청 provider로 직접 실행한다. 기존 모듈의 WebGPU 고정 adapter나 행동 관찰 함수는 호출하지 않는다.

78 feature의 순서와 missing/selection 의미는 `features.mjs`의 `FEATURE_NAMES`/`FEATURE_SCHEMA`에 고정한다. 앞 51개는 17관절 x/width,y/height,confidence이고, 다음 5개는 person bbox/confidence, phone/book 각각 9개는 present,bbox4,confidence,좌/우 wrist-distance/image-diagonal,both-wrists-valid이다. 마지막 4개는 pose-present 및 person/phone/book count를 min(count,10)/10으로 정규화한 값이다.

가장 큰 pose bbox를 선택하고, pose가 없으면 가장 큰 검출 person bbox를 선택한다. phone/book은 각각 최고 confidence를 선택한다. 다중 인물의 좌석 연결은 구현하지 않았으므로 별도 한계이다. keypoint confidence 0.25 미만이면 x,y는 0으로 마스크하고 confidence 자체는 보존한다. missing object는 9개 모두0, missing wrist distance는1이며 validity flag를 함께 전달한다. 이 모듈은 행동 라벨을 계산하지 않는다.

`YOLO 숫자 특징 추출` 모드는 train/validation/evaluation/external을 같은 방법으로 처리하고 raw 숫자만 저장한다. 결과 phase는 feature-extraction이며 정확도 집계에서 제외한다. 학습한 MLP 연결 시 같은 특징 입력 위에 새 head를 실행하고 YOLO/MLP 각각 지연을 기록한다.

## 기록과 한계

- source manifest는 새 JS/HTML/README/test 파일과 읽기 재사용한 기존 yolo.mjs의 bytes/SHA를 포함한다. 시작/종료 aggregate가 달라지면 source_changed_during_run으로 보존한다.
- raw 사진별 logits/probabilities, labels, unique sample ID, repetition, model/image SHA, provider, 전처리·각 모델 추론·cleanup·사진 읽기 포함 end-to-end 지연을 기록한다. 워밍업은 zero tensor smoke만 수행하며 품질에서 제외한다.
- 새 생성 평가, 기존 사람 정답, 기존 생성 사진은 split별로 집계한다. 반복 실행 횟수와 고유 사진 수를 분리한다. train/validation 진단은 diagnostic이며 품질에서 제외한다.
- serial Worker와 하나의 준비 모델만 유지하고 tensor/session release 후 Worker를 terminate한다. 탭이 보이지 않으면 다음 사진 시작을 기다린다. 전체 raw JSON은 행마다 재직렬화하지 않고 배치 종료 시 만든다.
- 모델 파일 bytes/SHA, 실제 요청된 runtime 파일 bytes/SHA, Resource Timing의 transfer/encoded/decoded bytes를 구분한다. runtime manifest의 모든 variant를 합산하여 다운로드라고 부르지 않는다.
- COOP/COEP/CORP를 제공한다. 지원되는 경우 measureUserAgentSpecificMemory를 baseline/prepare/runs/release에 시도하며 실패·timeout·미지원은 그대로 기록한다. 이는 페이지/연결 Worker의 브라우저 추정치이고 OS 전체 process RAM·모델 단독 RAM·GPU VRAM이나 peak 메모리가 아니다. performance.memory도 별도 JS heap hint일 뿐이다.
- 현재 실제 학생 태블릿과 배터리/발열/운영 사진이 없으므로 해당 수치를 추정하여 실측이라고 표시하지 않는다.

## 자체 검증

```sh
node --test experiments/web-vision-classifiers/*.test.mjs
node --check experiments/web-vision-classifiers/ui.mjs
node --check experiments/web-vision-classifiers/worker.mjs
```

테스트는 resize/normalize, 다중 축 출력/보류, validation-only threshold, repeat/unique 분리, missing 특징 및 deterministic selection, explicit WASM/단일 session lifecycle, 서버 isolation/manifest mapping/integrity/range/immutable save 경계를 검증한다. fixture 테스트와 실제 browser ONNX 실행을 분리한다. 실제 Chrome 조작·평가 및 보고서 통합은 부모가 담당한다.
