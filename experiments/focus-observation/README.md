# 독립 학습 관찰 분류기

[SPEC-004 v2](../../docs/spec/004-focus-observation-research/spec.md)와 WI-01~04의 로컬 연구 구현이다. 기존 다섯 판독 모델 A는 읽기 전용이며 B 학습, 결과 결합, 확률 보정의 산출물은 `.local/focus-observation-v1/`에 분리한다. 학습·평가용 사진과 라벨 원문, 특징, 가중치는 Git에 포함하지 않는다. 공유 승인된 합성 예시는 [시연용 보드와 판독 메모](demo-samples/README.md)에 있다.

## 현재 데이터와 목표

- 기존 합성 1,880장 / 알려진 연결 성분 128개. 전부 기존 A 개발에 노출된 자료다. 새 독립 최종 시험은 별도로 확보한다.
- 개발용 train 1,320, model-selection 280, calibration 280. 원본·보드·가족·동일 픽셀 연결 관계는 분할을 넘지 않는다. 기록되지 않은 유사 인물/장면의 독립성까지 증명한 것은 아니다.
- 새 정답은 사진의 직접 픽셀 검토로 붙인다. 기존 예측·생성 프롬프트를 정답으로 복사하지 않는다. 에이전트 검토와 독립 사람 검토를 구분한다.
- `study_visual_support=yes`: 보이는 필기, 읽기 자세와 교재의 연결, 독서 위치에서 열린 책을 다루는 단서. 실제 내적 집중이나 학습 성과의 정답이 아니다.
- `no`: 얼굴을 팔에 묻고 엎드린 모습 등 사전 정의한 분명한 다른 자세. 수면 진단이 아니다. 초기 자료에서 no가 엎드림에 치우쳤음을 기록하고 일반적인 비학습 정확도로 확대하지 않는다.
- `unknown`: 용도를 알 수 없는 전화 조작, 얼굴/상체만 보이면서 과제 단서가 없는 사진, 순간적인 다른 방향 보기, 가림 등. 빈자리는 재석 집중에 비적용이라는 별도 이유를 남긴다.
- 손과 필기만 보이는 사진은 yes가 가능하다. 얼굴이 안 보인다는 이유로 전체 학습 관찰을 버리지 않는다. 눈이 안 보이는 사진의 시선을 머리 방향으로 채우지는 않는다.

## 실행

기존 실험의 Python 환경을 사용한다. 다음은 실행 예시이며 각 실행의 완료 여부는 결과 JSON/로그로 확인한다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/focus-observation/dataset.py --help
.local/vision-classifiers-v1/env/bin/python -B experiments/focus-observation/features.py --help
.local/vision-classifiers-v1/env/bin/python -B experiments/focus-observation/train.py \
  --labels .local/focus-observation-v1/labels/pilot-reviewed.json \
  --out .local/focus-observation-v1/training/pilot128-v1
```

`train.py`의 기본 CPU thread는 1이다. `--calibration factorized`(기본)는 판독 가능성과 조건부 학습 단서를 별도로 보정하며, 자료가 부족하거나 calibration 그룹 외 예측이 개선되지 않으면 원래 값을 유지한다. identity·공동 온도·분리 보정을 모두 결과에 보존한다. 임계값은 calibration의 실제 확률 경계에서 선택하고, 기준을 만족할 수 없으면 전부 보류한다.

`evaluate.py --training <학습 출력> --manifest <새 평가 manifest> --cache <새 특징 경로> --out <새 출력>`은 저장된 후보와 보정/임계값을 고정해 평가한다. 같은 원본/보드/그룹·이미지의 재사용을 검사하고 추론 전 해시를 기록한다. `exposure.py`는 `.local/focus-observation-v1/evaluation/exposure.sqlite3`에 실제 추론 전에 노출을 예약한다. 재사용은 `--diagnostic`으로만 실행하며, manifest의 과거 `eligibleForIndependentFinalTest=true`보다 원장이 우선한다. 실패·중단 후에도 첫 사용으로 되돌리지 않는다. 이 로컬 재사용 방지는 미기록 유사 장면·독립 사람 판독까지 증명하지 않는다. test에서 다시 학습하거나 임계값을 선택하지 않는다. 이미 본 test를 다음 개선의 독립 test로 재사용하지 않는다.

[학습·새 부분 신체 자료의 예비 결과](../../docs/reports/focus-observation-pilot-results.md)는 1,200장 특징/결합 비교와 실사용 품질 미충족을 포함한 진행 기록이다. 실제 보정 성공과 구현/단위 테스트 성공을 구분한다.

기존 A의 특징은 고정된 별도 로드 인스턴스에서 추출하며 기존 모델·ONNX·정책 파일을 수정하지 않는다. feature cache는 원본 입력과 source 해시를 보유한다. B는 별도 파일에 저장된다. `--fusion-folds 3`은 그룹별 학습 외 B 예측과 기존 A 판독을 사용하는 결합 실험이며, 기존 A 자체의 과거 자료 노출을 제거하는 기능은 아니다.

학습/선정/보정에 사용한 자료는 최종 시험으로 재명명하지 않는다. 보정용 자료의 보정 후 성능은 표본 내 적합도다. 새 봉인 시험과 실제 사용 환경 근거 없이는 실사용 성능 통과로 표시하지 않는다. 모든 조건군의 표본 수·오류·판독률·신뢰구간과 기존 A의 불변성, 브라우저 실행을 함께 검증한다.

## 방향·가시성과 브라우저 준비

`auxiliary.py`는 검토된 방향/가시성 annotation만 학습한다. `--input-mode image|geometry|image+geometry`로 비교하고 기하 입력에는 `--geometry <추출 result.json>`이 필요하다. `--geometry-representation compact|dense`는70/5,834차원이며 정답이 아닌 추가 특징이다. 교재가 안 보인다는 이유로 학습 no를 만들거나, 머리 방향을 시선으로 복사하지 않는다. 현재 좌우는 TinyCLIP 비교에서도 판독 범위가11.4%이며 시선은 전체 보류해 검증된 기능으로 표시하지 않는다.

`--head-visibility-policy face-visible`가 기본이다. `face-in-frame` 비교안은 얼굴의 일부가 가려져도 머리 방향 자체의 gate를 통과한 값은 유지하지만, 얼굴 화면 밖/불명이면 보류한다. 시선은 여전히 눈/얼굴 가시 조건이 필요하며 머리 방향으로 채우지 않는다. 기존 개발 자료에서의 개선은 독립 시험 합격이 아니다.

라벨 검토에서 눈 주변/눈꺼풀의 가시성과 홍채 방향의 판독 가능성을 구분한다. 눈을 감았거나 아래를 보아 홍채 방향을 읽을 수 없어도 눈 주변이 가리지 않고 보이면 `visibility.eyes=visible`, `gaze=unknown`이 함께 가능하다. 모자·손·불투명 안경 등의 가림은 `occluded`, 화면 밖이면 `out_of_frame`, 가림인지 자체를 구분할 수 없으면 `unknown`이다. `visible`만으로 시선을 채우지 않는다. 초기 라벨의 서로 다른 해석은 원본을 보존하고 직접 재검토한 수정안·사유·출처를 별도 버전으로 기록한다. 일부 수정만으로 전체 라벨이 일관되다고 주장하지 않는다.

`face_probe.mjs <manifest> <새 출력 경로>`는 설치된 Chrome의 별도 프로필·localhost에서 기존 사진을 한 장씩 분석한다. `@mediapipe/tasks-vision`의 로컬 wasm/JS와 SHA로 고정한 모델만 제공한다. 사용자 브라우저/지도 작업은 제어하지 않는다. 모델은 `.local/focus-observation-v1/face-geometry/assets/face_landmarker.task`, 출처·라이선스는 같은 폴더의 `provenance.json`이다. 실제 실패도 행 단위로 저장하므로 프로세스 exit0만으로 전체 성공이라고 판단하지 말고 `failed`와 `cleanup.json`을 확인한다. 얼굴 검출과 시선/가시성의 정답을 구분한다.

`runtime.mjs`는 raw B softmax→A5 one-hot 결합 입력, 별도 보정, confidence gate, captureId 대조와 신규 실패 시 A 보존의 순수 연구 adapter다. unknown/실패는 점수0이 아니다. `runtime-fixtures.json`은 사진 없는 수치 fixture이며 Python 보정/게이트를 직접 실행해 얻은21개 결과다. 이 단위 시험은 전체 Chrome 모델 실행을 대신하지 않는다.

`browser_probe.mjs`는 실제 PNG 전처리, A/B/결합·보정, 실제 B 입력 오류 후A 복구와 전용 자원 해제를 검증한다. `--provider wasm|webgpu`의 기본값은 wasm이며 두 실행의 출력 디렉터리는 분리한다. WebGPU는 실제 adapter를 확인하고 직접 만든 장치를 단독 provider에 전달하며 CPU fallback을 금지한다. API/adapter 미지원은 `skipped.json`, 실행·검증 실패는 실패 근거, 전체 검증 통과만 `manifest.json`이다. 후보의 분류 품질 합격을 뜻하지 않는다.

```sh
node experiments/focus-observation/browser_probe.mjs \
  --export-manifest .local/focus-observation-v1/exports/pilot1008-unweighted-v1/manifest.json \
  --parity .local/focus-observation-v1/exports/pilot1008-unweighted-v1/parity.json \
  --native-evaluation .local/focus-observation-v1/evaluation/pilot1008-board001-diagnostic \
  --provider webgpu \
  --out .local/focus-observation-v1/browser/new-unique-run
```

실제로 사용한 Node24.22.1은 `/Users/kjyook/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/bin/node`다. 위 모델/입력/소스의 고정 해시가 현재 파일과 다르면 실행을 거부한다. 과거 성공 근거를 새 소스의 성공으로 재사용하지 않는다.

## 다른 이미지 특징과 결합 보류 실험

`encoder_features.py --source-cache <기존 A cache> --out <새 encoder-features 하위 경로> --limit 16`으로 CPU1 thread smoke를 실행한다. `--limit`을 빼면 전체를 추출한다. 새 특징은 TinyCLIP 전체/중앙ROI 각512차원의 연결이며 원래 A 판정·logits·입력 SHA는 보존한다. 모델/전처리 hash, 원래 로컬 TinyCLIP full 입력과의 정확한 일치, view별 L2 norm을 검사하고 성공한 경우에만 마지막으로 `index.json`을 게시한다. `--derive full`은512차원 슬라이스, `--derive legacy-concat --legacy-cache <A cache>`는8,704차원 연결이며 추론하지 않는다. 다른 cache의 ID/순서/모델/전처리를 혼합하면 실패한다.

새 특징에도 같은 `train.py`를 사용한다. `evaluate.py`는 차원뿐 아니라 `featurePipeline`의 모델/전처리/view 순서 동일성을 검사한다. 기존7,680차원 전용 `export.py`/브라우저 경로는 TinyCLIP 후보에 아직 적용할 수 없다. 모델 제작사 전처리와 현재 로컬 letterbox 전처리의 차이도 비교 한계로 유지한다.

`consensus.py --training <동결된 학습 결과> --out <새 출력>`은 A의 보수적 관찰 매핑과 B가 같은 known 라벨인 경우만 반환한다. calibration에서만 threshold를 맞추며 A/B 가중치·기존 결과를 수정하지 않는다. `metrics(..., accept_mask=...)`는 보류 후 판정을 평가하되 Brier/ECE에는 보류한 known 정답도 포함한다. 보류가 추가 확률 보정은 아니다. 개발 selection 통과와 별개로 부분 촬영 진단6/9 coverage가 미달이므로 운영 정책으로 채택하지 않았다.

## 첫 실험의 남은 검증

`conditions.py --training <학습 결과> --labels <조건 검토 라벨> --out <새 출력>`은 저장된 예측으로 필수10개 조건을 집계한다. 누락 조건/분모50 미만/미분류 사진을 표시하며 사진 태그를 자동으로 일반 구도로 채우지 않는다. 전체 sampleId·group·split·truth가 일치해야 하며 일부 예측만으로 유리한 결과를 만들 수 없다. 조건은 중첩 가능하고 부분 신체 합집합은 중복 제거한다. 현재 selection296장에 저조도/흐림16장이 포함됐지만 그 조건의 known7/unknown9 분모는 충분하지 않다.

`multitask.py --labels <라벨> --inventory <목록> --cache <TinyCLIP cache> --out <새 출력> --aux-weight 0.2`는64차원 공유 투영·7개 보조 출력·별도 study 출력과3fold OOF A+B를 학습한다. 비교 가중치0은 같은 구조에서 보조 라벨 손실만 제외한다. 보조 정답은 fitting split의 손실에만 사용하고 추론에는 예측 확률만 넣는다. 미라벨은 제외하며 내부 방향 확률은 독립 품질을 통과한 서비스 출력이 아니다. CPU1 thread로 실행하며 결과는 개발 평가 전용이다. 전용 `focus-multitask-v1` checkpoint는 기존 `evaluate.py`/`export.py`/브라우저 경로에 아직 연결하지 않았다. 저장/재로딩1,136장 일치는 native 실행 검증이다.

`quality_features.py --source-cache <TinyCLIP cache> --out .local/focus-observation-v1/quality-features/<새 이름>`은 전체+4×4구역의 밝기/선명도136특징을 추가한다. 새 특징만 별도 cache에 기록하며 기존 이미지·임베딩·A 판정/logits를 보존한다. 품질 규칙이 아닌 학습 입력 후보이며 같은 `train.py`로 비교한다. 실제2,024장 추출·1,200장 학습에서 양성 정밀도/unknown 보류가 개선되지 않아 채택하지 않았다. 새1,200장 기본/보조/밝기 특징 세 후보는 native 재로딩 확률이 모두 동일했지만 새 export/Chrome/최종 시험은 미실행이다.

`factorized_learning.py --labels <라벨> --inventory <목록> --cache <cache> --out <새 출력>`은 판독 가능성과 known 조건부 yes/no를 별도 학습한다. unknown은 후자의 학습에서 제외한다. 두 출력부는 각각 학습 행으로 정규화하고 hidden0/64를 개발 NLL로 선택한다. 전용 checkpoint는 native 연구 경로이며 일반 `evaluate.py`/export/Chrome 지원을 주장하지 않는다. 현재 개발 비교는 정밀도/unknown 기준 미달이다.

`conservative_gate.py --training <저장된 학습 결과> --labels <검토 라벨> --out <새 출력>`은 확률을 재학습하지 않고 calibration에서 Wilson 하한 기준의 보류 임계값을 비교한다. 계열을 공유하는 합성 사진의 하한은 독립 위험 보장이 아니다. 전체/조건별 coverage를 함께 보고하며 infeasible은 전부unknown이다. 실제 비교에서는 판독 범위를 크게 잃어 채택하지 않았다.

고정 B의 확률/로그확률과 선형/MLP16 결합 비교는 `.local/focus-observation-v1/fusion-ablation/run-v1.py`와 `probability-log-v1/`에 남아 있다. 제어군의 완전 일치와6개 새 경로 각1,200장 native 재로딩을 검증했다. 작은 결합기의 전체 개발 기준 통과에도 저조도와 일부 부분 신체 정보 부족 오류가 남는다.

`export_tinyclip.py --training <TinyCLIP 학습 결과> --fusion <고정 결합 비교 결과> --parity-manifest <라벨 없는 사진 목록> --out .local/focus-observation-v1/exports/<새 이름>`은 이미 선택된 확률 결합기를 별도 내보낸다. TinyCLIP 가중치는 한 번만 담고 full/ROI를 내부 batch2로 처리한다. 공개 입력 batch는 사진1장으로 고정한다. A의 정규화는 보존하고 B에는 고정 CLIP 정규화를 사용한다. 후보/보정값을 바꾸지 않으며 결합 비교 결과의 선택이 없거나 로그확률 방식이면 거부한다. 새 그래프의 인코더 기준은 원래 ORT 파일, 출력부/A 기준은 native PyTorch다. 생성한 모델 파일도 parity 전후 해시를 대조한다.

이 export의 `native/`에는 라벨 없이 계산한 보정 확률 기준과 원본 해시가 들어 있다. 기존 `browser_probe.mjs`에 `--native-evaluation <export>/native --export-manifest <export>/manifest.json --parity <export>/parity.json --out <새 browser 경로> --provider wasm|webgpu`를 전달한다. B 전용 입력 정규화와 A/B별 텐서 해시를 검증한다. 실제 TinyCLIP+MLP16은 이미 본32장에 대해 WASM/WebGPU 출력·오류 후 A 복구·자원 해제를 통과했다. 이 경로가121개 Python/25개 브라우저·후처리 fixture 검사와 실제 실행으로 검증됐다는 것과 저조도 품질/실사용 완료는 다르다. 최신 `exports/tinyclip1200-mlp16-v2/`의 모델 SHA·전처리·보정·native32장 결과가 실제 Chrome에서 실행한 v1과 같다는 근거도 보존했다.

방향·가시성의 일관된 라벨과 충분한 판독 범위, 학습/선정/보정의 충분한 그룹 수와 음성 다양성, 새 봉인 시험, 실제 사용 구도에서의 독립 판독이 필요하다. ONNX/Chrome WASM·WebGPU16장 연결·실패 분리 확인과 사용자 목표 달성은 별도다. 현재 스펙의 성능 기준을 시험 후 유리하게 낮추지 않는다.

## 경계 자료 128장 후속 비교

`.local/focus-observation-v1/boundary-data/`에 생성 전 계획, 8개 생성 요청, 출처와 직접 검토 manifest128을 보존했다. train64/calibration32/selection32를 추가하며 `development/prepare1328.py`는 이전 1,200장 라벨과 split을 보존해 1,328장으로 병합한다. 전체 cache2,152장의 정체성과 A 판정/logits를 대조한다. 새 selection도 개발용이며 최종 시험이 아니다.

기존 `train.py --class-weighting none --calibration factorized --fusion-folds 0`으로 B를 학습한 후 `fusion-ablation/run-boundary1328.py`로 고정 확률 MLP16/OOF3를 학습한다. `boundary-data/compare-v1.py`는 이전/새 가중치를 동일 296/32/328장에 재로딩해 전체·조건별 결과를 보존한다. 두 새 후보 모두 전체 정밀도 목표에 미달했다.

`agreement-v1.py`는 저장된 B와 결합 최종 판정이 같은 known일 때만 반환하는 후속 개발 가설이다. 확률·가중치·임계값은 바꾸지 않는다. 전체 기준을 통과해도 흐린 손과 모호한 펜 접촉의 공통 오류가 남는다. 새 가중치/규칙의 export·Chrome 실행은 미수행이다.

## 고정 구역 확대 특징

`regional_features.py --source-cache <기존 TinyCLIP full/ROI cache> --out .local/focus-observation-v1/encoder-features/<새 이름> [--limit 16]`은 EXIF 회전 후 네 모서리의 가로·세로60% 구역을 같은 인코더로 처리한다. 각 구역512차원을 기존1,024차원 뒤에 추가한다. 원본 특징과 A 출력은 복사하고, 고정 좌표·전처리·모델·입력/출력 해시를 보존한다. 검증 완료 전에는 cache index를 게시하지 않는다.

실제2,152장 추출·동일1,328장 학습/결합 비교에서 새 경계 사진의 unknown 보류가 악화해 채택하지 않았다. 확대 특징은 독립 표본이나 관찰 정답이 아니다. 기존1,024차원 export와 호환된다고 표시하지 않으며, 새 특징의 브라우저 실행은 미수행이다. `training/regional-comparison-plan-v1.json`과 `evaluation/regional1328-*`에 기준 후보·개별 판정 변화·조건군·검증을 기록했다.

## DINOv3 고정 특징 비교

`dino_features.py --source-cache <기존 TinyCLIP full/ROI cache> --out .local/focus-observation-v1/encoder-features/<새 이름> [--limit 16]`은 공개 DINOv3 small 가중치를 로컬의 고정 revision/SHA/runtime과 대조해 불러온다. 실행 시 네트워크 호출이나 모델 다운로드를 하지 않는다. 준비된 `models/dinov3-small-v1/provenance.json`과 원본 가중치·설정·라이선스가 필요하다.

전체/중앙ROI의256픽셀 bicubic letterbox·ImageNet 정규화, 각 영역 CLS/공간patch평균384차원씩의 L2 정규화로1,536차원을 만든다. patch 평균에서 CLS/register4개를 제외한다. center crop과 다른 전처리를 명시하고, 고정 encoder 가중치/buffer·원본 A logits/판정·입력 SHA를 대조한다. CPU1 thread 순차 실행이며 기존 TinyCLIP 특징은 결과 벡터에 포함하지 않는다.

고정 `training/dinov3-comparison-plan-v1.json`에 따라2,152장 추출 후 같은1,328장으로 B/MLP16 결합을 학습했다. 비교·일치 보류·보존 감사는 `boundary-data/compare-dinov3-v1.py`, `agreement-dinov3-v1.py`, `audit-dinov3-v1.py`다. 정보 부족 단정이 증가해 채택하지 않았다. 새 특징은 기존 export/Chrome 경로의 지원 대상이 아니며 최종 사용 성능을 입증하지 않는다.

## 두 특징 연결과 학습 라벨 보강

`combined_features.py --tiny-cache <TinyCLIP1024 cache> --dino-cache <DINO1536 cache> --out .local/focus-observation-v1/encoder-features/<새 이름>`은 동일 사진·순서·원본 A 출력의 특징만2,560차원으로 연결한다. 추론 없이 원래 블록을 그대로 복사하고 pipeline 두 개를 manifest에 보존한다. 실제 서비스에서는 두 인코더가 필요하며 기존 export/브라우저의 지원 후보가 아니다. 같은1,328장 비교에서는 부분 신체 오류가 유지되고 결합 보정 Brier가 악화해 미채택이다.

미라벨train64장을 직접 판독한 `labels/train-supplement64-reviewed-v1.json`은25yes/7no/32unknown의 합성 에이전트 라벨이다. `labels/prepare-supplement64-v1.py`로 기존1,328장 라벨·inventory·selection/calibration을 보존한1,392장 자료를 만들었다. 기존 TinyCLIP cache를 그대로 사용해B/MLP16·OOF3를 다시 학습했으나 개선되지 않았다. 새 모델을 export하거나 기존 모델을 교체하지 않는다. `boundary-data/audit-combined-supplement-v1.py`가 특징/A 보존·라벨/분할·OOF·native 재로딩·일치 보류 결과를 대조한다.

## 손·접촉·가림 대비 자료 보강

`.local/focus-observation-v1/detail-data/`는 내장 imagegen의6보드96장, 생성 전 split/요청, 원본 복사본, 직접 픽셀 판독42yes/6no/48unknown을 보존한다. `crop-v1.py`, `review96-v1.py`, `prepare1488-v1.py`는 새 파일만 만드는 단회 연구 도구이며 기존 출력이 있으면 덮어쓰지 않는다. 실제 보드 크기는1448×1086이고 요청 크기2048×1536과 구분한다. 학습64/보정16/개발선정16이며 같은 장면 템플릿을 공유한 합성 자료로 독립 현장 평가가 아니다.

기존 `features.py --parity-count 96 --threads 1`과 `encoder_features.py`로 새 사진만 추론한 뒤 기존2,152행을 보존해1,488라벨/2,248사진 cache를 만들었다. 같은 `train.py --class-weighting none --calibration factorized --fusion-folds 0` 학습 후 `fusion-ablation/run-detail1488.py`가 고정MLP16/OOF3를 학습한다. `detail-data/compare1488-v1.py`는1,328/1,392/1,488장 후보를 동일344장 및 이전/신규 조건군에서 비교하고 확률을 바꾸지 않는 일치 보류도 함께 기록한다.

새 공중 펜 오판은 개선됐으나 이전 흐린 손·애매한 접촉 오류가 남아 운영 채택하지 않았다. `audit1488-v1.py`는 A278개·새96장회귀·기존 라벨/특징·OOF784장·세 후보 재로딩·13,392개 출력의 정체성을 검증한다. 핵심 코드가 변하지 않아 이전134개Python 검사를 반복하지 않았다. 새 export/Chrome 및 실제 사용 구도의 독립 정답 검증은 남아 있다.

## DINO 공간 구역 특징과 복합 보류 비교

`dino_spatial.py --source-cache <TinyCLIP cache> --out .local/focus-observation-v1/encoder-features/<새 이름> [--reference-global <이전 DINO cache>] [--limit 16]`은 같은 고정 DINO 전체/ROI 입력에서 원래1,536차원 뒤에4×4 구역×384차원×2view를 추가한다. 각 구역의4×4 patch 평균은 개별 L2 정규화하며 CLS/register5개를 제외한다. 원래 전체 특징과 A를 직접 대조하고 encoder 상태 불변을 확인한 뒤 cache index를 게시한다. 여백도 구역에 포함하며 가시성 정답으로 바꾸지 않는다.

`--derive-global`은 완성한 공간 특징 cache의 앞1,536차원만 복사해 같은 사진의 대조군을 만든다. 추가 추론은 없다. 실제2,248장 추출에서 기존2,152장 전체 특징·A가 정확히 보존됐고 smoke16장도 일치했다. `spatial-data/run-fusion-v1.py dino-global|dino-spatial`과 `compare-v1.py`, `audit-v1.py`가 고정1,488라벨/344선정 사진의 학습·그룹 OOF·재로딩·부분 조건을 비교한다. 입력 차원 증가에 따른 출력부 파라미터 수 변화도 기록한다.

구역 경로는 손/교재 보류를 개선하면서 다른 상체 사진에서 오판을 늘렸다. 후속 `crossencoder-agreement-v2.py`는 Tiny B/결합과 DINO 구역 B/결합 네 최종 판정이 모두 같은known일 때만 반환한다. 기존 확률·임계값은 바꾸지 않는다. 개발 평가에서known162/172·양성119/121·unknown170/172, 부분 신체unknown69/69이나 정상2장을 추가 보류했고 기존 저조도16장 ECE는0.06060으로 미달이다. v1/v2는 모델 식별자만 다르고 판정·확률이 같다.

`evaluation/crossencoder-candidate1488-v1.json`은 새 자료 평가 전에 고정한 연구 후보다. 실제 서비스에 채택하거나 내보낸 것은 아니며 현재 export/browser 경로는 이 두 인코더 복합 구조를 지원하지 않는다. 기존 A를 보존하면서 새 봉인 시험·복합 ONNX/Chrome·실제 사용 구도의 독립 정답을 추가 검증해야 한다. Python139개 및 실제 source/cache/OOF/재로딩 감사 근거를 보존했다.

## 복합 후보의 첫 사용 합성 시험

`evaluate_composite.py --plan <생성 전 계획> --manifest <봉인 라벨> --candidate <고정 후보> --reservation <추출 전 원장 예약> --development <기존 inventory> --tiny-cache <1024차원 cache> --spatial-cache <13824차원 cache> --out <새 출력 폴더>`는 네 분류기의 고정 판정과 기존 Tiny 결합 확률을 사용한다. 모델/보정 재학습·임계값 변경은 없다. 모든 계획 사진/그룹 포함과 비중첩을 확인하고 기존 예약을 일회 소비한 뒤 추론한다. 실패한 실행도 예약을 복구하지 않으며 `--diagnostic`은 새 첫 사용이 아니다.

실제 `heldout160-v1/`의10보드160장은 생성 전 배정하고 출력 전59yes/20no/81unknown으로 직접 판독했다. 기존 cache 추출기의 일반적인 `finalTest:false`/development 설명은 특징 추출만으로 품질 검증을 주장하지 않는 필드다. 이번 실제 첫 사용 여부는 해당160장의 추출 전 노출 원장·봉인 계획·평가 예약 소비 기록이 원본이다. 최종 평가 결과도 독립 사람/실제 학생 성능으로 해석하지 않는다.

`evaluation/crossencoder-heldout160-v1/` 결과는 known74/79·정답74/74이나 정밀도54/59·unknown76/81로 미달했다. 공중 펜/잘린 접촉점의5개 공동 오판 때문에 네 경로 일치만으로 운영 채택하지 않는다. Python145개·A160장 native/ONNX 회귀·`heldout160-v1/audit-result-v2.py`의 저장 출력 재계산을 확인했다. 감사v1은raw float32를float64로 읽은 미세 차이로 실패했고v2에서 원래dtype을 복원했다. 최초 출력·실패 로그·가중치·라벨은 보존했다. 추가 모델 추론은 없으며 새 버전은 별도 계획/시험으로 진행해야 한다.

## 384픽셀 해상도 비교

`dino_highres.py --source-cache <TinyCLIP cache> --labels <검토 라벨 JSON> --out .local/focus-observation-v1/encoder-features/<새 이름> [--limit 16]`은 고정 DINO에384픽셀 입력을 사용한다. labels는 필요한 사진 ID/해시를 선택하며 정답을 특징 계산에 사용하지 않는다.24×24 patch의6×6 평균을4×4구역으로 보존해 특징 수는13,824로 같다. pipeline은 원래256픽셀과 구분한다. 원래 입력크기에서 전처리/집계가 비트 단위로 같은지, 특수token 제외·가중치/A 불변·smoke일치를 검사한다.

`training/dino384-1488-plan-v1.json`과 `resolution384-data/`의 학습·비교·후보 고정·감사 도구를 사용했다.1,488장 특징 추출181.64초(CPU1thread), B/MLP16 학습 후 같은344장과 이미 노출된160장을 비교했다.160장 결과는 `--diagnostic`이며 이전 라벨/최초 시험을 변경하지 않았다. 모델입력384픽셀은 사진 밖 정보의 복원이 아니다.

개발 복합 판독162→158/172,160장 진단 오판5→3·known판독74→69였다. 정밀도52/55와 부분신체unknown48/51이95% 기준 미달이라 채택하지 않았다. A278개/1,488행 보존·OOF784·세표현재로딩·진단640분기/160출력·Python150개를 확인했다. 새 export/Chrome·독립 실제 사용 시험은 미실행이다.

## 판독 가능성과 활동의 독립 출력부

`hierarchical.py --plan <고정계획> --labels <라벨> --inventory <inventory> --cache <특징cache> --out <새학습폴더>`는known/unknown gate와known-only no/yes activity를별도로학습한다. 두binary64노드모델의확률을3분류로조합하고기존factorized보정/보류, 그룹OOF3의MLP16결합을적용한다. 정규화도각출력부의fit자료에한정한다. 두망의파라미터수증가를포함한구조비교이며 새물리적가시성/시선정답이아니다. 체크포인트는 `separate-observability-activity-v1` 전용loader를사용하며 기존export에그대로넣지않는다.

`training/hierarchical1488-plan-v1.json`과 `hierarchical-data/compare-v1.py development|diagnostic`은기존/분리×Tiny/DINO의B·결합·일치보류·두복합규칙14경로를모두보고한다. development에서모델/보정목록을동결한후같은160장은diagnostic으로만실행한다. `audit-v1.py`는정규화/OOF/재로딩·20,832+2,240예측행·112cohort·원래160장기준정확재현을확인한다.

분리구조도진단정밀도55/60·unknown76/81로미달하며기존과같은5장을오판했다. 기존 A·라벨·최초시험을보존하고운영채택하지않았다. Python156개가통과했으며 새구조의export/Chrome·새봉인/실제현장검증은남아있다.

## B 전용 마지막 특징 변환 학습

`dino_lora.py`는 DINO 마지막 MLP `fc2`에 rank 8의 별도 `up @ down` 가중치를 추가한다. 원래 인코더·A·LayerNorm·LayerScale은 고정한다. 캐시에는 원래 마지막 MLP 활성값과 최종 정규화 전 토큰을 float32로 보존하며, 새로운 특징의 계산과 학습은 별도 B 경로에서만 한다. 캐시를 원래 공간 특징으로 재구성한 결과는 1,488장 모두 정확히 일치했다.

추출 CLI는 `--plan --labels --inventory --cache --out [--limit]`를 받는다. `.local/focus-observation-v1/lora-data/train-v2.py`는 특징 고정 대조군과 추가 가중치 경로를 비교하고, `fusion-v1.py`는 각각 독립 OOF 3개·기존 A와 MLP16 결합·일치 보류·Tiny와 네 경로 일치를 평가한다. OOF용 추가 가중치는 fold 내부에서만 학습해야 하며, 전체 학습으로 바뀐 특징을 다른 fold에 재사용하면 안 된다. 원래 160장 진단 자료는 이번 실험에서 사용하지 않았다.

`audit-v1.py`와 `audit-fusion-v1.py`는 원본·분할·정규화·재로딩·보정·예측 14,880행과 60개 cohort를 검산한다. Python 163개가 통과했다. 개발 평가에서 B/결합의 unknown 오판과 부분 신체 단정이 늘어 후보를 채택하지 않았다. 체크포인트는 전용 `load_model`로 읽으며 기존 export나 Chrome에 자동 적용하지 않는다. 실행 계획·결과·해시는 `source/dino-lora1488-v1/`과 각 실험 디렉터리에 보존한다.

## 실제 사진의 독립 정답 준비

`field_review.py`와 `field_review.html`은 모델을 실행하지 않는 로컬 자료 준비 도구다. 사용자는 실제 학습관 사진·독립 판독 정답이 아직 준비되지 않았다고 다시 확인했다. 현재 확보한 실행 근거는 도형 이미지 3장의 명시적 fixture이며 실제 사진이나 사람 판독이 아니다.

입력 JSON은 `collectionId`, `sourceCustodian`, `captureContext`, `sourceKind: "actual-target-camera"`, `samples`를 갖는다. 각 사진에는 `sampleId`, 절대 `path`, 안정적인 익명 계열값 `subjectGroup`, `sceneGroup`, `sourceGroup`이 필요하다. 같은 학생·장면·원본 계열은 동일 값으로 기록한다. 도구는 얼굴 신원을 알아내지 않으며, 제공되지 않은 관계를 자동으로 찾아냈다고 주장하지 않는다. fixture에는 `sourceKind: "fixture"`와 `--mode fixture`를 사용한다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/focus-observation/field_review.py prepare \
  --intake <사진-목록.json> --development <개발-inventory.json> \
  --candidate <사전에-고정한-후보.json> --ledger <기존-exposure.sqlite3> --out <새-판독-묶음>
```

원본/픽셀/EXIF 방향을 반영한 픽셀 중복, 학생·장면·원본 계열, 기존 개발 자료와 노출 원장을 확인한다. 원장이 없다고 미노출로 간주하지 않는다. 사진은 바이트를 바꾸지 않고 임의 이름·순서로 복사하며, 판독자에게는 출력의 `review/` 폴더만 전달한다. 이 폴더에는 모델 예측·정답·원래 파일명·학생 그룹 정보가 없다. 사진 자체의 화면 내용이나 삽입 메타데이터가 모든 맥락 단서를 숨긴다는 뜻은 아니다. 생성된 `packet.json`·무결성 파일·HTML·사진은 수정하지 않고, 정답은 화면에서 별도 파일로 저장한다.

화면은 학습 단서, 근거, 눈/얼굴/손/책 가시성, 머리 방향, 시선, 촬영 조건을 받는다. 빈 선택은 미작성이고 `unknown`은 실제로 확인한 판단 불가다. 눈·얼굴이 보이지 않을 때 각각 시선·머리 방향을 임의로 확정할 수 없다. 사람/에이전트와 직접 판독·모델 예측 비열람·모델 개발로부터 독립 여부를 명시한다. 작성 중 저장과 불러오기도 지원하며 외부 전송·서버·자동 업로드는 없다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/focus-observation/field_review.py finalize \
  --packet <새-판독-묶음/packet.json> --reviews <판독자-정답.json> --out <새-정답-묶음>
```

독립 판독은 한 명 이상을 지원하고, 여러 판독 결과가 다르면 사진을 제외하지 않고 `needs-adjudication`을 반환한다. 다른 식별값의 판독자가 전체 묶음을 재판독한 파일을 `--adjudication`으로 넣어 불일치를 해결한다. 모든 예정 사진이 남아 있어야 한다. 정답을 고정해도 `independentHumanEvaluation`·`operationalReady`는 false다. 사람 신원·사진 출처는 선언을 기록할 뿐 도구가 인증한 것이 아니다. fixture는 항상 `humanReviewed:false`·최종 시험 부적격이다.

**입력 도구의 범위는 정답 고정까지이며**, 이어지는 예약·추론·성능 평가는 아래 별도 현장 평가 실행 경로가 담당한다. 기존 `evaluate_composite.py`는 합성 전용이므로 이 manifest를 억지로 넣거나 사람 판독 플래그를 바꾸면 안 된다. 실제 자료·독립 판독·현장 성능·새 후보 Chrome은 아직 미검증이다.

입력 준비 당시 Python 전체 187개, 브라우저 없이 수행한 Node 폼 로직 9개가 통과했다. 세 fixture의 정답 미작성 거부·합의·불일치·재판독·개발 사진 재사용 거부·실제 노출 원장 불변을 확인했다. Chrome으로 로컬 HTML을 여는 시도는 브라우저 도구의 URL 정책에 거부됐고 우회하지 않았다. 실제 렌더링/브라우저 저장 동작은 미검증이며 Node 검사를 브라우저 시험으로 표시하지 않는다. 근거는 `.local/focus-observation-v1/field-review-fixture-v3/`, `field-review-data/`, `checks/field-review-*`, `source/field-review-v1/`에 있다.

## 정답 고정 후 현장 평가 실행

`field_evaluation.py`는 정답 고정 manifest에서 전체 사진·모델·라벨 해시를 재검사하고, 기존 노출 원장에 학생/장면/원본 계열을 원자적으로 예약한 다음 실행권을 한 번 소비한다. A 추론부터 이 순서를 적용하며 중간 실패도 이미 사용한 기록으로 남긴다. 재사용은 기본 거부하고 `--diagnostic`을 명시한 경우에만 과거 노출 이력을 포함한 진단 결과를 낸다. 기존 합성 평가기는 그대로 보존한다.

```sh
.local/vision-classifiers-v1/env/bin/python -B experiments/focus-observation/field_evaluation.py \
  --manifest <고정한-정답-묶음/manifest.json> \
  --out .local/focus-observation-v1/evaluation/<새-평가-이름>
```

실제 자료가 없는 시험에는 명시적인 `--fixture`가 필요하며 사람/현장 성능으로 승격되지 않는다. 현재 runner는 고정 TinyCLIP 전체/ROI와 DINO256 공간 특징의 B·A+B 네 출력, 네 경로 일치 시에만 알려진 판정을 쓰는 후보 계약을 지원한다. 확률은 원래 보정된 Tiny 결합 출력, 최종 unknown의 점수는 null이다. 다른 후보 구조를 자동 호환한다고 가정하지 않는다. 파생 모델 입력에는 사람 정답을 넣지 않으며 특징 캐시 자체의 최종 시험 적격은 false다. 평가 출처는 원래 고정 manifest와 예약 기록으로 확인한다.

분모·조건별 정확도/정밀도/보류/coverage·Brier/ECE·95% 구간을 기록한다. 판독 가능 부분 신체의 coverage 목표 60%, 전체 80%, 그 밖의 승인 기준은 유지한다. 분모 0을 100%로 표시하지 않고 핵심 분모 50 미만은 표본 부족이다. 도구의 계산 결과만으로 사람 신원·사진 출처를 인증하거나 `operationalReady`를 true로 만들지 않는다.

도형 fixture 3장으로 첫 실행(4.37초)과 명시적 재진단(4.08초), 재사용 거부, 추론 직전 실패 주입을 확인했다. CPU 1 thread 순차 실행이며 세 장의 네 분기/최종 예측은 재진단에서 같았다. A 보호 파일 278개·다섯 판정 보존, native/ONNX logits 최대차 0.0001449585(atol/rtol 0.001), 원래 노출 원장 불변을 확인했다. 실패해도 예약은 유지되고 재소비는 거부됐다. 실제 사진/독립 사람 정답은 0이다. Python 전체 208개(새 평가 경계 21개)가 통과했으며 이전 Node 폼 9개 결과는 브라우저 검사로 확대하지 않는다.

실행/감사 근거는 `field-evaluation-fixture-v1/`, `field-evaluation-data/`, `evaluation/field-fixture-*`, `checks/field-evaluation-*`, `source/field-evaluation-v1/`에 있다. 소스·평가·실패·재진단을 모두 보존한다. 이 단계의 blocked 인계는 당시 기록이다. 이후 사용자의 합성 생성·학습 계속 지시로 아래 연구를 재개했다. 실제 사용 자료/독립 판독·품질·새 후보 Chrome 검증은 여전히 실사용 완료의 미충족 조건이다.


## 합성 생성·학습 재개: contact-resume1616-v1

내장 imagegen의 개발128장/시험64장과 실제 픽셀 판독을 추가했다. `.local/focus-observation-v1/contact-resume-v1/plan.json`·`contact-test64-v1/plan.json`과 각 job의 `prompt.txt`, `generation.json`, `board.png`, `samples/`에 요청·원본·잘라낸 사진·출처를 보존한다. 개발1,616장(848/376/392), 시험16yes/16no/32unknown이며 정밀 시선/방향이나 사람 정답은 추가하지 않았다.

단회 연구 도구는 같은 로컬 디렉터리에 보존한다. `prepare-data.py`는 개발 라벨·crop을 검증하고 `train-compare.py`의 prepare/tiny/spatial/compare 단계가 기존 cache 보존 병합·B·그룹 OOF·MLP16 결합·동일 자료 비교를 수행한다. `train-compare-balanced.py`는 별도 사전 계획의 균형 손실 비교, `joint-fusion.py`는 두 B의 OOF 확률+A로 공동 결합 학습, `guarded-extension.py`는 기존 unknown만 제한적으로 no 확장한다. A 원본은 학습하지 않는다.

`contact-test64-v1/prepare.py`는 고정 후보/새 시험의 픽셀 정답·중복/계열·일회 예약을 처리한다. 최초 feature 추출 전에 소비를 기록했고 `evaluate.py`는 원래 후보와 고정 확장 후보만 비교한다. 재실행으로 첫 시험 원장을 초기화하지 않는다. 출력은 `evaluation/contact-test64-v1/`에 있으며 새64장은 이후 diagnostic 자료다. 개발 비교는 `evaluation/contact1616-*-v1/`, 학습은 `training/pilot1616-contact-*-v1/`, `fusion-ablation/contact1616-*/`에 있다.

새 시험 known 판독은16→26/32, 판독 정답26/26·양성16/16·unknown32/32다. 이전 개발344장에는 unknown→no가1건 늘었다. 기존 Tiny 결합 확률을 유지한 결과 보정Brier0.04874·ECE0.05785가 미달하며 주요 분모가50미만이다. 연구 후보로 보존하고 운영 채택하지 않는다. 이전160장 시험은 이번 학습·보정·추론에서 제외했다.

`contact-resume-v1/audit.py`는 문서 결과 갱신 전에 실행해192 crop/A회귀·1488라벨/기존cache·A278파일·이전444근거·12 OOFfold·5보고·81규칙 조합을 검산했다. 이 감사는 당시 소스 해시를 요구하므로 후속 결과 문서가 갱신된 현재 소스에 그대로 재실행하면 소스 불변 검사에서 거부될 수 있다. 당시 소스/결과는 snapshot으로 보존한다. 최초 잘못된 병합 순서 가정의 실패·수정 전 도구도 별도 보존했다. 핵심 Python208개 검사는 이전 실행이며 이번에는 새 학습/추출·연구 감사·문서 검사를 기록한다. CPU1 thread 순차 실행, 새 Chrome·제품 배포·독립 역할 승인은 없다.

다음 비교의 보정 학습은 개발calibration392장만 사용한다. 시험64/160장은 보정·임계값 선택에서 제외한다. 자료·소스·문서 이전 본문/diff·실패/검사/모델 해시는 `source/contact-resume1616-v1/`에 보존한다. 실제 사진 부재를 합성 연구 중단 사유로 쓰지 않으며 현재 TODO는 implementing이다.


## HTML 산정 문서와 calibration392 비교

`artifacts/reports/study-observation-logic-2026-11-02.html`은 사용자가 요청한 독립HTML 정리본이다. 확정 정책과 제안 산식/미정 임계값을 구분한다. 8개 section·14개 링크·계산 예시를 구조 검사했지만 file URL 보안 정책으로 앱 미리보기는 거부됐고 우회하지 않았다.

문서를 먼저 전달하고 `.local/focus-observation-v1/calibration1616-v1/run.py`에서 기존 B/결합의 저장 예측만 사용했다. `plan.json`을 고정한 뒤 `run.py test`5개와 `run.py`의392장 보정 비교를 수행했다. final 판정은 그대로 두고 기존360장/identity/factorized392/조건부온도1~6 완화안을 비교했다. 모든 fitting은392장 calibration이고 분리된selection376장을 개발 비교에 사용했다. 시험64/160은 읽지 않으며 모델추론도 없다.

새 재보정은 기존과 같은온도,완화안은identity여서 개선후보없음으로 기록했다. `audit.py`는 결과 문서 갱신 전에73개 그룹제외fold·6464행·12개cohort를 재계산하고A278파일·이전866근거를 확인했다. 이 감사는 당시 소스가 고정됐다는 전제이므로 후속문서 변경 후의 실행과구분한다. 구현/계약은 그대로이며 지난새64장의확률보정실패를 해결한 결과가 아니다. 다음은 경계합성자료/B학습과 새후보 고정후 별도평가다.

## 몰입도 집계와 일일 보고서 로컬 검증

`report-input.mjs`는 Model B 배치를 기존 일일 집계 입력과 연결합니다. 배치의 `model`에는
`provenance`(`ModelProvenance`), `labelSchemaVersion`, `calibrationVersion`,
`postprocessing`(ONNX manifest의 설정)을 넣습니다. `results` 항목에는 원래의 `observationId`와
`captureId`, `availableAt`(UTC 밀리초), `status`(`ok`, `failed`, `unavailable`)를 넣고,
`ok`에는 `logits` 3개를 제공합니다. 방향·시선·가시성이 관찰된 경우 각각 `headDirection`,
`gazeDirection`, `visibility`를 추가할 수 있습니다. 생략하면 해당 관찰을 알 수 없음으로 기록합니다. 머리 방향은 얼굴, 시선 방향은 눈이 보일 때만 반영합니다.
같은 관찰 ID와 촬영 ID가 모두 일치하는 경우에만 B를 붙이고, 마감 이후에 도착한 B는 다음 집계까지
유보합니다. 기존 다섯 판독은 그대로 보존합니다.

집계 입력은 일일 범위와 `mode: research`인 명시적인 `focus` 정책을 제공해야 합니다. 촬영 계획,
관찰 수신 시각, 모델 식별자와 보정 버전은 서버 집계가 검사합니다. 검증되지 않은 실험 후보에는
`modelQuality: unverified`를 사용합니다. `research_validated` 테스트 fixture는 계산 경계를
재현하는 용도이며 실제 학생이나 모델 품질을 증명하지 않습니다.

```sh
node experiments/focus-observation/report-input.mjs /path/to/aggregation-input.json /path/to/model-b-batch.json > /tmp/focus-input.json
cd backend
./gradlew focusResearchReport --args="/tmp/focus-input.json /tmp/focus-report.json"
```

Java 명령은 서비스 집계기와 보고서 렌더러를 사용해 연구 보고서 JSON을 씁니다. 산식은 재석 사진의
보정 점수 합을 유효한 재석 사진 수와 유예 초과 빈자리 사진 수의 합으로 나눈 뒤 100을 곱합니다.
같은 이석 구간에서 정확히 15분까지 유예합니다. 품질이나 관찰이 부족하면 참고 지수 값은
`null`이고 본문에는 보류 사유가 표시됩니다.

### 22시·02시 개발 발행

일일 발행을 검증할 때는 `report-publication-development`와 `report-focus-research` 프로필을
함께 켜고, 기존 개발 job 설정의 `aggregationPolicy`에 위 연구용 `focus` 정책을 넣습니다.
`rhv.report-publication-development.enabled`와 기존 학습관·운영일·발행 범위는 명시해야 합니다.
이 job은 MySQL에 저장된 관찰 revision에서 같은 사진의 보정 결과를 읽습니다. 22시 마감 이후 수신한
결과는 02시 보완에서만 반영됩니다. 발행된 22시 보고는 그대로 조회할 수 있습니다.

점수가 실제로 계산되려면 해당 운영일의 촬영 일정과 세션 경계를 읽는
`MysqlReportInput.AuxiliarySource`가 필요합니다. 현재 서비스에는 기본 구현이 없으며, 프로필만 켜면
수치가 보류됩니다. 통합 시험에서는 격리 MySQL에 가상 관찰을 저장하고 시험용 일정 공급자를 연결합니다.
일정과 판독 품질이 없으면 보고서의 점수는 보류됩니다. 일반 개발 발행 설정에는 이 정책을 사용할 수
없습니다.

### 새 합성 사진 검증

새 합성 사진 12장에 고정된 A v15, TinyCLIP B 및 별도 결합 ONNX를 CPU로 실행했습니다.
판독 기준은 추론 전에 사진을 검토해 고정했습니다. 결합 경로는 재석 10장 중 3장에
학습 단서 판정을 반환했고 세 판정은 기준과 일치했습니다. 가시성이 부족한 4장은 모두 보류했습니다.
손·팔만 보이는 필기는 결합 경로에서 판독했지만 정면 필기, 다른 독서, 휴대전화 사례는
보류했습니다. A는 빈자리 2장과 재석 10장을 일치시켰습니다.
한 생성 보드의 작은 검증이며, 점수 품질을 승인하는 데 쓰지 않습니다.
