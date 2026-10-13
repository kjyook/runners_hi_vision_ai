# 웹 행동 분류기 후속 실험 v3

부모 세션이 배정한 촬영 구도 다양성 통제 실험의 격리된 웹 실행기입니다. 제품 기능·기존 SPEC-001/002·학생 서버 API·Git 게시를 변경하지 않습니다. v1/v2 실행기와 원문은 유지합니다. 실제 Chrome 조작과 모델·데이터 선택은 부모가 담당합니다.

## v2 보존과 재사용

v2 고정 source aggregate `7667fca80921a346ff78bab7f53030c5aa6144f40b52adf1585ef8821099b92f`의 보존 snapshot에서 17개 파일을 복사했습니다. 버전 식별자·포트·입력/출력 경로·부모 lineage·준비 검증 파일 이름·문서를 조정했으며 전처리·판독·측정·parity 계산은 동일합니다. `.local/vision-classifiers-v3/web/v2-lineage.json`은 복사 전 파일 해시를 기록합니다. v2 port3004와 `.local/vision-classifiers-v2/` 결과·모델·소스는 수정하지 않습니다.

기존 ORT 파일은 `.local/vision-candidates-v1/runtime/ort/`에서 읽기 전용으로 같은 origin에 제공합니다. 이전 라운드의 모델이나 결과를 자동 대체하지 않습니다. 이번 integration에는 v3 validation으로 선정·봉인한 EfficientNet-B0 1-view FP32 모델을 연결합니다. 모델 선정과 test 공개 순서는 `.local/vision-classifiers-v3/planning/adopted-protocol.md`를 따릅니다.

## 실행과 준비 상태

저장소 루트에서 Node.js로 실행합니다. 기존 서버를 종료하지 않고 기본 port3005를 사용합니다.

```sh
node experiments/web-vision-classifiers-v3/web/serve.mjs
```

기본 입력은 `.local/vision-classifiers-v3/integration/evaluation-and-diagnostics.json`, `.local/vision-classifiers-v3/integration/model-manifest.json`입니다. 결과는 `.local/vision-classifiers-v3/web/` 아래에 원문 JSON·CSV·HTTP journal로 저장합니다. manifest가 없으면 UI에 미준비로 표시하며 fixture나 이전 결과를 실제 평가로 대신하지 않습니다. 반복 기본값은 3회, zero-tensor 준비 워밍업은 2회입니다.

환경 변수는 `VISION_CLASSIFIER_V3_DATASET_MANIFEST`, `VISION_CLASSIFIER_V3_MODEL_MANIFEST`, `VISION_CLASSIFIER_V3_RUNTIME_ROOT`, `VISION_CLASSIFIER_V3_PORT`입니다. 모델 파일은 model manifest가 있는 폴더의 하위에 있어야 하며, symlink로 그 폴더 밖의 모델을 제공하지 않습니다. 데이터 이미지 절대경로는 public manifest에서 제거하고 `/dataset/<sampleId>`로 매핑합니다.

## 고정 이미지 입력 계약

모델 입력은 `images`, float32 `[viewCount,3,224,224]`, `viewCount`는 1 또는 2입니다. 출력은 `logits`, float32 `[1,4]`이며 축은 `person_visible`, `head_down`, `phone_interaction`, `reading_or_writing` 순서입니다. shared backbone의 두 화면 특징을 모델 그래프가 합칩니다. 브라우저는 그림 두 장을 분리 호출하거나 새 모델을 두 번 적재하지 않습니다.

이 일반 입력 계약은 v2에서 그대로 보존했습니다. 이번 v3 실험 모델은 1-view만 사용하며, 2-view 또는 abstention의 지원 코드가 있다는 사실을 이번 실험 수행 근거로 취급하지 않습니다.

1-view 모델의 `preprocess.views`:

```json
[{"kind":"full"}]
```

2-view 모델의 `preprocess.views`:

```json
[{"kind":"full"},{"kind":"crop","left":0,"top":0.35,"right":1,"bottom":1,"rounding":"floor"}]
```

브라우저가 EXIF 방향을 적용한 원본 raster를 한 번 읽습니다. view0은 전체 원본, view1은 `x=0,y=floor(H*0.35),w=W,h=H-y`의 원본 RGB입니다. 각각 v1과 같은 224 RGB letterbox, padding114, `floor(value+0.5)` 크기 반올림, 중앙 padding floor, 명시적 half-pixel bilinear와 RGB NCHW 정규화를 사용합니다. 기본 mean/std는 ImageNet 값이며 manifest가 채널 mean/std를 명시할 수 있습니다. `geometry.views`에 crop 좌표와 각 letterbox geometry, `inputViews`에 각 tensor SHA, `inputSha256`에 packed 전체 SHA를 저장합니다.

모델 manifest는 v1의 `onnx:{path,bytes,sha256}`, `inputKind:"image"`, 이름·shape·axes·preprocess·thresholds·calibration을 유지합니다. v1 baseline을 명시적으로 포함할 때 1-view의 views 누락은 full로 해석하며, 2-view는 명시한 두 화면 계약이 필요합니다. 학습 모델 threshold는 validation에서 선택한 값, zero-shot은 `split:null,fitting:false,method:"pre-fixed-zero-shot-threshold"`인 사전 고정 값만 허용합니다. optional `abstention`은 axis별 `{low,high}`이며 `abstentionProtocol:{frozenBeforeEvaluation:true,selectionSplit:"validation",sha256:"<실제 protocol SHA>"}`가 함께 있어야 합니다. 이번 라운드는 abstention 없이 실행합니다. 평가 화면에서 기준을 수정하지 않습니다. 실제 protocol seal은 부모가 확인합니다.

학습 모델의 `calibration.split`은 계약 값 `"validation"`이어야 합니다. v3의 자세한 선정 코호트 `"new validation24 only"`는 별도 `calibration.selectionCohort`에 보존하고 원 export manifest의 경로·해시를 integration에 기록합니다. 이 metadata 정규화로 threshold나 모델 bytes를 변경하지 않습니다.

## 실행 장치와 출력 비교

WASM CPU는 numThreads1, proxyfalse이며 한 Worker·한 session에서 직렬 실행합니다. WebGPU는 명시적으로 선택한 별도 batch이고 지원 실패 시 CPU로 재시도하지 않습니다. 선언된 provider만으로 개별 연산의 GPU 배치를 증명하지 않으며 placement profiling은 아직 없습니다. 매 batch 해제 후 tensor·session을 release하고 Worker를 종료합니다.

CPU/WebGPU parity 기준은 model manifest에 사전에 고정합니다.

```json
{"parity":{"frozenBeforeEvaluation":true,"atol":0.001,"rtol":0.001,"requireIdenticalDecisions":true,"protocolSha256":"<실제 protocol SHA>"}}
```

위 형식에 맞춰 부모가 `.local/vision-classifiers-v3/planning/parity-criteria.json`으로 이번 FP32의 atol/rtol .001과 동일 판정을 사전 고정했습니다. integration model manifest가 실제 criteria 객체·protocol SHA를 모델별 parity에 담아야 적용됩니다. 비교 rule은 `abs(cpu-webgpu) <= atol + rtol*abs(cpu)`입니다. 기준이 없으면 `criteria_missing`으로 수치만 기록합니다. UI의 저장 배치 비교는 두 원문의 파일 bytes/SHA를 검증하고 모델 byte SHA·model/dataset manifest SHA·실행기 source SHA·ORT 버전·판정 기준·각 sample/repetition·실제 입력 tensor SHA를 일치시킵니다. `requireNonconstantAcrossDifferentImages:true`일 때 서로 다른 입력 두 개 이상에서 전체 네 logits 벡터가 달라야 하며, 축별 범위도 기록합니다. 불일치는 `incomparable`, 기준을 벗어나면 `mismatch`이며 정확도나 실험 반복 표본으로 합치지 않습니다.

## 측정과 원문

raw file bytes, Resource Timing의 transfer/encoded/decoded bytes, 메모리는 구분합니다. runtime은 실제 요청한 파일만 합산합니다. 전처리·추론·후처리·해제·이미지 읽기/검증·end-to-end elapsed를 별도로 남깁니다. 추론 시간에는 tensor 생성과 runtime 대기가 포함되며 CPU 연산 시간을 단독으로 측정하지 않습니다. 원본 파일과 ONNX SHA를 확인합니다. 워밍업은 zero tensor 준비 smoke이며 품질 집계에서 제외합니다.

반복 3회는 같은 Worker/session 안의 한 독립 batch입니다. 배치 이름과 실행 순서를 기록할 수 있으나 UI가 속도 검증에 필요한 순서 무작위화·교차 배치를 자동으로 만들지 않습니다. 단일 배치나 desktop 결과를 태블릿 일반 성능으로 확대하지 않습니다. visibility events와 각 row의 visibleThroughout도 기록합니다.

메모리 API는 baseline/after_prepare/after_runs/after_release에서 시도하며, 호출 시작·완료·측정 소요 시간을 기록합니다. 15초 timeout 후 원 요청은 취소할 수 없으므로 unresolved 동안 후속 probe는 `skipped_prior_probe_unresolved`로 남겨 중복 호출을 막습니다. 늦게 도착한 결과로 이전 snapshot을 성공으로 다시 쓰지 않습니다. page+관련 Worker 추정과 attribution 원문을 남기며, Worker가 attribution에 없는 값을 모델 RAM으로 해석하지 않습니다. JS heap hint는 별도 필드이고 OS process RAM·GPU VRAM·peak RAM·배터리·발열은 측정하지 않습니다.

`POST /results`는 v3 marker가 있는 원문을 `wx`로 저장하고 기존 파일을 덮어쓰지 않습니다. JSON·CSV 다운로드도 제공합니다. `/results/index.json`과 `/results/<runId>.json`은 parity 비교용 읽기입니다. prepare/diagnostic/unknown GT/abstention/errors와 unique photos/repeat rows를 구분합니다. integration samples의 `evaluationRole:"diagnostic"`은 per-row phase를 diagnostic으로 남기고 test 품질 집계에서 제외합니다. `evaluationRole:"test"`는 새 test 사진에 사용합니다. 두 목적은 같은 배치에서도 별도 summary로 기록합니다.

## 소스 고정과 검증

모든 top-level `.mjs/.html/.md`를 source manifest에 포함하며 각 batch 시작·끝 aggregate SHA를 확인합니다. 실제 브라우저 실행 전에 보존 snapshot을 만듭니다.

```sh
node experiments/web-vision-classifiers-v3/web/freeze.mjs
node --test experiments/web-vision-classifiers-v3/web/*.test.mjs
node experiments/web-vision-classifiers-v3/web/verify-preprocess.mjs
```

freeze는 `.local/vision-classifiers-v3/web/source-snapshots/<aggregate>/`에 실제 파일과 manifest를 보존하고 기존 snapshot 파일을 덮어쓰지 않습니다. 변경이 발견되면 실패합니다. 단위 테스트는 v3 `preparation-fixtures/`에 임시 자료를 만들며, fake images/models/runtime은 계약 smoke만 입증합니다.

전처리 검증은 `.local/vision-classifiers-v2/training/tests/preprocess-fixtures.json`과 그 raster 파일을 읽기 전용으로 재사용하여 같은 resize/정규화 계약을 확인합니다. v3 `preparation-preprocess-parity-*.json`에 결과를 저장합니다. 이는 인공적인 decoded raster의 Python/JavaScript tensor bytes 비교이며 실제 브라우저 이미지 decode·ONNX 실행·행동 품질·WebGPU 지원 검증은 아닙니다. 후속 integration, 실제 WASM/WebGPU batch, native parity와 태블릿 측정은 별도 완료 조건입니다.
