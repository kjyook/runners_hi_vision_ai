# EfficientNet-B0 + 행동 분류기 추가학습 결과 v4

2026-10-12. 사용자가 확정한 **EfficientNet-B0 + MLP128 행동 분류기**를 실제 추가 학습했다. 구조 결정은 [ADR-0002](../adr/0002-efficientnet-behavior-classifier.md)에 기록했다. 새 합성48장에서 사람48/48·머리33/38·전화46/48·읽기/필기48/48이지만, 반복 진단용 실사진4장에서는 전화와 읽기/필기가 각각2/4이고 각각의 실제 양성1장도 놓쳤다. **현재 가중치의 실사용 품질이 확보된 결과는 아니다.**

마지막 이미지 분석 층까지 미세조정하는 B도 실제 실행했으나 검증 손실이 개선되지 않았다. 사전에 정한 규칙에 따라 A의 학습 완료 가중치로 복원했고, 최종 연구 모델은 분류기만 재학습한 **A `v4-union-frozen-eff1`**이다. A/B 최종 파일의 bytes가 같다. B를 별도의 성공 모델이나 성능 향상으로 세지 않는다.

## 새 합성 사진48장: 같은 사진에서 이전 모델과 비교

분자는 정답 수, 분모는 해당 축의 정답이 알려진 사진 수다. YES와 NO를 모두 포함한다. 머리는 빈자리6장과 판독이 모호한4장의 정답을 unknown으로 고정해38장만 점수에 포함했다. 모델 자체의 판단 보류 기능을 시험한 것은 아니다.

| 관찰 항목 | 이전 v3 D | 새 A / B 최종 | 새 모델의 양성 발견 | 새 모델의 음성 구분 |
| --- | ---: | ---: | ---: | ---: |
| 사람 존재 | 48/48 | **48/48** | 42/42 | 6/6 |
| 머리 숙임 | 33/38 | **33/38** | 18/23 | 15/15 |
| 휴대전화 사용 | 46/48 | **46/48** | 12/12 | 34/36 |
| 읽기·필기 | 48/48 | **48/48** | 18/18 | 30/30 |

세 행동의 균형 정확도 평균은 v3 D94.5250% → A95.4509%(+0.9259%p)다. 이는 YES/NO 각각의 정답률을 평균한 지표이며 전체 정답률이나 실제 학생 정확도가 아니다. 전화는 누락1장을 해결하는 대신 오탐이1장 늘었고, 전체 정답 수는46/48로 같다. 읽기·필기는 두 모델 모두48/48로 개선 차이가 없다. A의 전화 오탐2장은 거리·높이 변화 구도의 옆을 보는 휴식 장면이다. 책상 위에 전화가 있다는 사실과 실제 사용을 충분히 구분하지 못하는 사례가 남았다.

| 목표 구도 | 사진 수 | 사람 | 머리 숙임 | 전화 사용 | 읽기·필기 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 정면 | 16 | 16/16 | 11/12 | 16/16 | 16/16 |
| 좌우 치우침 | 16 | 16/16 | 9/12 | 16/16 | 16/16 |
| 거리·높이 변화 | 16 | 16/16 | 13/14 | 14/16 | 16/16 |

전체와 세 구도 집계는 사전 연구 기준을 통과했다. 개별 생성 family는 A5/6, v3 D5/6 통과했으며 A의 offset-1 family는 실패했다. 구도별 합계 통과를 모든 상황 통과로 해석하지 않는다. 특히 치우친 구도에서 머리 숙임의 양성 발견은4/7이다. 구도는 생성 요청 태그이며 물리 각도나 거리 측정값이 아니다.

## 기존 실사진4장: 개선을 확인하지 못함

이 사진들은 사용자가 앞서 정답을 확인했던 반복 진단 자료다. 신규 독립 시험도, 실제 서비스 학생 전체의 대표 표본도 아니다. 가중치·임계값 선정이나 학습에는 사용하지 않았다.

| 관찰 항목 | 이전 v3 D | 새 A | 새 A의 실제 양성 발견 | 새 A의 실제 음성 구분 |
| --- | ---: | ---: | ---: | ---: |
| 사람 존재 | 4/4 | 4/4 | 4/4 | 음성 없음 |
| 머리 숙임 | 2/4 | 2/4 | 1/2 | 1/2 |
| 휴대전화 사용 | 2/4 | **2/4** | **0/1** | 2/3 |
| 읽기·필기 | 2/4 | **2/4** | **0/1** | 2/3 |

새 모델은 전화·읽기를 모두 NO로만 출력한 것은 아니다. 각각 잘못된 사진에서 YES를 출력했고 실제 YES 사진에서는 놓쳤다. 숫자2/4만으로 쓸 만하다고 해석할 수 없다.

| 사진 | 확인된 전화 / 읽기 | 이전 D 예측 | 새 A 예측 | 변화 |
| --- | --- | --- | --- | --- |
| 013 | NO / YES | NO / YES | NO / NO | 읽기 정답을 새로 놓침 |
| 014 | NO / NO | NO / NO | NO / NO | 두 항목 유지 |
| 015 | NO / NO | YES / YES | YES / NO | 읽기 오탐 해소, 전화 오탐 유지 |
| 016 | YES / NO | NO / YES | NO / YES | 전화 누락·읽기 오탐 유지 |

013의 읽기 점수는0.8324로 validation에서 정한0.875 기준보다 낮고, 016의 전화 점수는0.49935로0.5보다 낮다. 이 점수는 정답 확률로 보정된 값이 아니다. 이4장 결과를 본 뒤 임계값을 변경하지 않았다.

기존 진단156장 전체에서도 전화150/154·읽기145/154의 정답 수는 v3 D와 같고, 머리만112/128→115/128이다. 읽기는 오탐6→2와 누락3→7이 교환됐다. 당시 v3 새 test였던48장에서는 머리36/41→38/41, 읽기43/46→42/46이다. 기존 진단을 신규48장과 합쳐 높은 단일 정확도를 만들지 않는다.

## 실제로 학습한 내용

입력은 점·선 그림이 아닌 원본 사진을 RGB224×224로 letterbox한 이미지다. EfficientNet-B0가1,280개 특징을 만들고 MLP128이 네 개의 독립 점수를 출력한다. 사람·머리·전화·읽기 관찰이며 집중도, 감정, 수면 여부, 학습 성과나 행동 지속 시간의 측정값으로 사용하지 않는다.

| 항목 | A: 분류기 재학습 | B: 마지막 stage 미세조정 |
| --- | --- | --- |
| 같은 원본 학습 사진 | 160장, 고정 변형 적용640입력 | A와 같음 |
| 학습 변수 수 | 164,484 | 1,286,068 |
| 수정 범위 | MLP128 | 마지막 stage conv/SE, projection, MLP128 |
| 고정 범위 | 전체 이미지 encoder | 앞부분 encoder, 모든 BatchNorm, A의 feature mean/scale |
| 실제 epoch / 최적 epoch | 60 / 20 | 6 / 0 |
| 최적 validation BCE | 0.05478325 | 0.05478332(시작점) |
| 결과 | 최종 선정 | 개선 없이 A 시작점 복원 |

A는 AdamW lr0.003, B는 tail3e-5/head3e-4, 단일 seed20261012와 CPU4 threads로 실행했다. B는 정해진 patience6에 따라 종료됐고600초 시간 제한에 걸린 것은 아니다. 새 test를 본 뒤 learning rate·seed·stage·증강을 바꿔 다시 시도하지 않았다. 학습·캐시·export·선정 전체163.013초, 그중 B미세조정80.526초였다. 전체 학습 Python 프로세스 peak RSS948,715,520bytes는 모델만의 메모리나 학생 브라우저 RAM이 아니다.

validation24장은 이미 v3 선정에 사용한 자료이며 반복 선택 편향이 있다. A의 validation 사람24/24·머리18/19·전화24/24·읽기24/24, 행동 평균 균형 정확도98.4848%는 독립 시험 성적이 아니다. validation만으로 정한 threshold는 사람0.5·머리0.85·전화0.5·읽기0.875이며 선정 후 고정했다.

## 웹 실행과 실제 자원

학습이 끝난 모델을 실제 Chrome155 / Apple M5 Pro / 물리 RAM24GiB에서 실행했다. 학생 태블릿은 아직 측정하지 않았다. pinned `onnxruntime-web 1.31.0-dev.20260914-8d85527a0`, FP32, Worker/session 하나, WASM CPU1스레드 다음 WebGPU 순서다. 각204장×3회=612회이며 준비 워밍업2회는 시간 집계에서 제외했다. 이번 작업의 학습·native 재현은 브라우저 배치 시작 전에 종료했다. 모든 운영체제 프로세스를 연속 감시한 측정은 아니다.

| 처리 시간 | WASM CPU | WebGPU 설정 |
| --- | ---: | ---: |
| 모델 추론 p50 | **126.24ms** | **9.55ms** |
| 모델 추론 p95 | 132.02ms | 13.72ms |
| 이미지 읽기·검증·전처리 포함 전체 p50 | 145.00ms | 23.95ms |
| 전체 p95 | 182.75ms | 61.31ms |

p50은 중앙값, p95는 실행의95%가 그 시간 이내였다는 뜻이다. 각 provider의 배치가 한 번이므로 반복612회를 독립 실험612개로 세지 않는다. WebGPU 설정은 연산자별 GPU 배치의 증명이 아니다. 이전 v3는 입력 사진 집합과 실행 조건이 달라 이번 시간 차이를 모델의 속도 향상·퇴보로 주장하지 않는다.

| 내려받는 항목 | 실제 파일 bytes | 약 MB(십진) |
| --- | ---: | ---: |
| 최종 ONNX 모델 | 16,680,989 | 16.68 |
| 실제 요청된 ORT 실행 파일3개 | 27,032,763 | 27.03 |
| 모델+실행 파일 합계 | **43,713,752** | **43.71** |

합계에는 앱 HTML/JS·사진·결과JSON 등은 포함하지 않는다. 브라우저 캐시가 있으면 재방문의 네트워크 전송량은 달라지며 이번 localhost 원본 파일bytes를 통신요금·전체 서비스 다운로드량으로 해석하지 않는다.

실행 후 페이지와 연결된 Worker의 브라우저 메모리 추정은 CPU63,181,435bytes, GPU63,697,757bytes였다. 전체8회 측정 중4회가 측정됐고 준비 후·해제 후4회는 timeout이었다. 이는 모델 단독 RAM, OS 전체 메모리, peak, GPU VRAM 또는 태블릿 최소 RAM이 아니다. 배터리·발열·오래 켜둔 상태의 안정성도 미측정이다.

CPU↔GPU 실제612쌍은 input tensor SHA가 같고 판정 차이0, 최대logit차이0.000327468로 사전 `.001/.001` 기준을 통과했다. 각 provider와 native 원문을 비교한4,896개 축에서도 판정 차이0이며, native 최대오차는 WASM0.000328541/GPU0.000035286이었다. 유한·비상수 출력과 고유 사진204장, 새test48/진단156 분리도 확인했다. 정합성 통과는 잘못된 행동 판정을 정답으로 바꾸는 근거가 아니다.

원문은 `.local/vision-classifiers-v4/web/`의 `v4-union-frozen-eff1-wasm-1791774855834-9492ef4e.json`, `v4-union-frozen-eff1-webgpu-1791775053806-b43657c4.json`, `parity-1791775182521-0412eb91.json`에 있다. 실행 완료·parity PASS 화면은 `browser-parity-proof.png`, 로컬 실행 화면은 `http://127.0.0.1:3006/`이다.


## 데이터·검증 범위

- 학습은 기존 합성 train112 + v3 control24 + diverse24의 합집합160장/13families, validation24장/3families다. 실제 독서실 서비스 카메라 사진을 새로 학습한 것이 아니다.
- 새 test는 내장 imagegen 도구로 별도6회 생성한 가상의 성인48장이다. 각2열×4행1086×1448 PNG에서 셀의 각변2px을 제외한539×358 이미지를 추출했다. 스타일·인물 표현의 상관과 동일 생성 방식의 편향이 남아 있다. 실제 사람·세션의 독립성을 확인한 데이터가 아니다.
- 프롬프트·시나리오 순서를 생성 전에 고정했다. 두 검사자가 모델 출력을 보기 전에 픽셀을 판독했고 불일치는 해당 축만 unknown으로 보존했다. 생성 의도에는 노출돼 있었으며 사람 정답 검수는 없었다. 사진은 점수에 따라 제외하지 않았다.
- 학습160+validation24+새test48+기존진단156=388장의 ID·파일SHA·decoded RGB·family·원본보드 SHA 교차0을 확인했다. 보드 메타데이터가 있는376장의 crop 픽셀도 일치했다. 기존12장은 원본보드 정보가 없어 파일·행 보존만 확인했다.
- A/B 각각204장, 기존 v3 D는 새48장에 실제 native/ONNX 추론했다. D의 기존156장은 이전 원문의 ID·정답·입력tensor SHA를 확인해 비교에 재사용했으며 새로 추론했다고 표시하지 않는다. native456개 새 모델/사진 조합에서 판정 차이0, 최대logit오차4.76837e-5였다.

독립 verifier는 A/B각15장(새8종·실사진4·validation3), 총30개 모델/사진 조합을 직접 PyTorch/ONNX로 재현했다. 판정 차이0, 최대logit오차0.000039101이었다. 저장된456개 native 결과, 전체·구도·family·진단·실사진4의 혼동행렬과 오류 변화도 재계산해 일치했다. Reviewer의 별도 감사는222개 고유파일, A/B checkpoint364 tensors 동일, 고정 pretrained encoder358 tensors와 train-only 정규화·validation threshold·선정 결과를 확인했다.

학습/평가 단위 검증16개, 웹 계약 검증18개, 인공 raster 전처리6개 exact-byte 검증을 실행했다. 첫 웹 단위 실행은 로컬 listen의 sandbox EPERM으로17개만 통과했고 HTTP1개는 scoped escalation 재실행으로 통과했다. fixture 검증을 실제 사진/모델 추론으로 세지 않는다. 독립 웹 감사는 저장 원문·입력 tensor·source/runtime 파일과 통계를 대조해 91,788개 assertion을 통과했고 필수 수정 사항은 없었다. 새 추론을 수행한 검증으로 세지 않는다. 최종 근거는 `verification/web-audit-report.md`와 `web-audit-result.json`이며, 본 문서의 내용 해시에 대한 최종 리뷰는 `review/final-result.json`에 별도 보존한다.


학습은 실제 학생 태블릿에서 수행한 것이 아니라 개발 Mac에서 수행했다. 학생 웹앱에는 학습 완료 가중치를 내려받아 추론하는 구조다. 실서비스 수준 판단에는 실제 태블릿 촬영 사진을 사람·좌석·촬영 세션별로 나눠 라벨링하고 새 train/validation/test를 구성해야 한다. 이번과 같은 합성 자료의 추가 학습만으로 실사진 문제가 해결됐다고 볼 근거는 없다. 구조는 확정하되 현재 가중치의 운영 채택은 보류한다.

## 산출물과 재현 근거

소스는 `experiments/web-vision-classifiers-v4/`, 데이터·모델·원문은 Git에서 제외된 `.local/vision-classifiers-v4/`에 있다. 생성 프롬프트6개는 `dataset/boards/*-prompt.txt`, 원본 경로와 SHA는 `generation-receipts-part1.json`, `generation-receipts-part2.json`에 보존했다. 생성 원본은 `/Users/kjyook/.codex/generated_images/01a12455-c444-78b0-8e87-fe87088931ec/`에도 남아 있다.

| 근거 | 로컬 경로 | SHA256 |
| --- | --- | --- |
| 채택 프로토콜 | `.local/vision-classifiers-v4/planning/adopted-protocol.md` | `844b77409f210717d6303aeaef15a93e9caffebb1e5d9e4775415c45af68fd14` |
| 학습/validation | `.local/vision-classifiers-v4/dataset/trainval-manifest.json` | `b11266b8d05c6a54bef8c2fabf811da9352ea3f06d2f3839531ec6c0e9302e98` |
| 새test/진단 | `.local/vision-classifiers-v4/dataset/evaluation-and-diagnostics.json` | `611f9befa77f3e47542713f42fe6336a930543308755f576863804056ef98660` |
| 사전 선정 | `.local/vision-classifiers-v4/training/run1/final-selection.json` | `533a6992cfe0ee4d7ede5dbe69ada8826d9c68589554036ea527fd6ef08e7e82` |
| 선정 봉인 | `.local/vision-classifiers-v4/training/run1/selection-seal.json` | `a17cbb2f8f7dfa9144dab6dc2dde6575a46c5848df2a20646f06b3562f9ab721` |
| 최종 ONNX | `.local/vision-classifiers-v4/training/run1/export/v4-union-frozen-eff1.onnx` | `99e55d9f2b20166ed6578475758ab20a8d18c7240b22bd8dc910a3db340737f1` |
| native 인계 | `.local/vision-classifiers-v4/training/heldout-handover.json` | `cfffd5fdc21b3a5e9ccfe471239f4ab5a40c89002b3086e95059f0663809e13c` |
| 웹 source17파일 | `.local/vision-classifiers-v4/web/source-snapshots/` | aggregate `17a1a92c6e1e2ac73d2f84d03ca8ce39cd9dfbf59f527505984dcc2dc81a0569` |

명령 원문은 `training/run1/fit-start.json`, `training/evaluation204/evaluation-start.json`, 각 실행 로그와 `web/preparation-evidence.json`에서 확인한다. 데이터 preflight는 `verification/dataset-preflight.md`, native/웹 감사와 최종 리뷰는 `verification/`, `review/`에 보존한다. `.local/vision-classifiers-v4/integration/final-closeout.json`이 이 문서와 실행 산출물의 정확한 해시를 연결한다.

저장소는 unborn HEAD 상태의 로컬 작업이며 base commit이 없다. 이번 요청의 구조 결정·연구 범위만 변경했으며 기존 SPEC-001/002의 승인·운영 계약과 v1~v3 원문은 보존했다. Git commit·push·PR·배포는 수행하지 않았다. [이전 v2/v3 결과](web-vision-followup-results.md)와 이어서 비교할 수 있다.
