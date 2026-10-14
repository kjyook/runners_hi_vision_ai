# 로컬 웹 행동 분류기 후속 비교와 개발 추천

> 로컬 근거 경로: 이 보고서의 `.local/` 파일·폴더는 저장소 루트 기준이며 Git에서 제외한 로컬 보존 자료입니다. 새 checkout이나 GitHub에는 포함되지 않으므로 클릭 링크 대신 경로로 표시합니다.

2026-10-12(KST). 사용자의 가설·후보 실험과 추천 요청에 따른 로컬 연구 결과다. [첫 분류기 비교](web-vision-classifier-results.md)의 모델·사진·원문을 보존하고 v2/v3를 별도 실행했다. 운영 스펙·백엔드 선택·실제 학생 태블릿의 성능 계약을 확정하지 않는다.

**개발 주력 구조는 EfficientNet-B0 + 작은 행동 분류기(MLP128), 전체 사진 1회 입력을 추천한다.** v3의 다양한 구도 학습 모델 D를 연구 프로토타입으로 남긴다. 동일한 새 합성 평가에서 이전 EfficientNet보다 전화·읽기를 더 잘 구분했고, 전체 및 구도별 사전 연구 기준을 통과했다. 그러나 기존 실제 사진에서는 전화와 읽기 오탐·누락이 남아 **현재 가중치를 서비스 자동 판정에 바로 사용하도록 추천하지 않는다.** 개발 후보를 고른 근거와 운영 검증의 한계를 구분한다.

## 추천하는 처리 과정

`사진 → EfficientNet의 이미지 특징 1,280개 → MLP128 → 사람 보임 / 머리 숙임 / 전화 사용 / 읽기·필기`

두 부분은 하나의 ONNX 모델로 내보내며 모두 학생 기기의 브라우저에서 실행할 수 있다. 점과 선을 그린 중간 이미지를 만들거나 Gemma에 다시 질문하지 않는다. 별도의 YOLO 방식은 물체·관절 좌표를 숫자로 만들어 작은 분류기에 전달하지만, 이번 비교에서는 주력 후보로 남기지 않았다.

Vision AI는 이미지 분석 역할이고 로컬 AI는 실행 위치다. 같은 모델이 둘 다 해당할 수 있다. 학습은 개발 환경에서 하고 학생 웹앱은 다운로드한 최종 모델의 추론만 수행한다. 이번 구현은 저장 사진을 읽는 연구 실행기이며 카메라 수집·학생 서버 기능은 구현하지 않았다. 사진을 WebAssembly로 처리할 때도 모델 파일과 실행 런타임의 다운로드·메모리 적재는 필요하다.

## 후보를 남기고 제외한 이유

| 후보 또는 구성 | 이번 결정 | 실제 근거 |
| --- | --- | --- |
| EfficientNet-B0 + MLP128, 전체 사진 1회 | 개발 주력 구조; v3 D를 연구 프로토타입으로 유지 | 새 평가에서 D만 전체·세 구도의 사전 연구 기준 모두 통과. 실사진 일반화는 미해결 |
| MobileNetV3-Small + MLP128 | 저자원 비교 기준으로 유지 | 모델 6.62MB, v2 CPU 추론 중앙값 약23.5ms. 새 구도에서 전화38/46·읽기34/46으로 품질 부족 |
| 같은 backbone의 전체+하단 두 화면 입력 | 현재 개발 구성에서 제외 | v2 validation의 사전 추가 비용 기준(행동 평균 BA +0.04 등)을 충족하지 못함 |
| TinyCLIP + MLP / 고정 문구 | 현재 행동 판정 주력에서 제외 | 첫 실사진4장에서 두 방식 모두 전화 양성 누락. 학습 MLP는 세 행동 모두 NO. 새 v3 시험은 하지 않음 |
| YOLO 검출+pose+MLP | 현재 주력에서 제외 | 첫 실사진 읽기1/4, 전화 양성 누락; 앞단 두 모델과 좌표 정보 손실 부담. 기본 YOLO가 행동3축을 원래 지원하는 것은 아님 |
| Gemma 4 E2B / SmolVLM / Qwen3.5-0.8B의 기존 설정 | 로컬 웹 행동 분류의 기본 구성에서 제외 | 이전 별도 시험에서 읽기 과잉 YES 또는 unknown/누락이 있었고 큰 다운로드 부담. 모델 계열 전체가 불가능하다는 결론은 아님 |

위의 이전 모델은 [초기 3후보](web-vision-synthetic-results.md), [추가 2후보](web-vision-candidates-results.md), [첫 분류기](web-vision-classifier-results.md)의 원문을 참조했다. 입력·실행 조건이 달라 모든 모델의 점수를 하나의 통계적 순위로 합산하지 않는다. 첫 EfficientNet FP16 WebGPU의 상수 출력 실패도 그대로 보존하며 채택하지 않았다. v2/v3는 FP32이며, v1 FP16의 크기·정합성을 새 가중치 검증으로 대신하지 않는다.

## v2: 물체가 있는 것과 사용하는 것을 구분할 수 있는가

책을 놓고 다른 곳 보기, 사용하지 않는 전화 옆에서 읽기, 책이 펼쳐진 상태에서 전화 사용 같은 반례를 추가했다. MobileNet/EfficientNet 각각 전체 사진과 전체+하단 두 화면을 비교했다. 학습112장, validation48장으로 선정한 뒤 새 합성32장과 기존 진단28장을 평가했다. 여러 사진이 한 생성 board에 묶이므로 32개의 독립 실제 촬영 세션은 아니다.

| v2 고정 후보 | 새 평가 사람 | 머리 숙임 | 전화 사용 | 읽기·필기 |
| --- | --- | --- | --- | --- |
| MobileNet 1-view | 32/32 | 26/27 | 32/32 | 32/32 |
| MobileNet 2-view | 32/32 | 27/27 | 30/32 | 32/32 |
| EfficientNet 1-view | 32/32 | 24/27 | 32/32 | 31/32 |
| EfficientNet 2-view | 32/32 | 25/27 | 32/32 | 32/32 |

선정은 test 전에 validation만으로 EfficientNet 1-view, 저자원 대안 MobileNet 1-view로 봉인했다. test에서 더 높은 점수가 나왔다고 후보를 다시 고르지 않았다. 두 선정 후보는 책이 놓였지만 읽지 않는 반례20/20과 사용하지 않는 전화 반례10/10을 맞혔다.

그런데 두 후보 모두 기존 실사진4장에서는 읽기를 전부 NO로 답했다. 읽기3/4라는 단순 일치율 뒤에 **양성 재현율0/1**이 있다. 합성 점수만으로 개선을 끝내지 않고 v3 구도 실험을 진행한 이유다. v2의 사전 조건상 고정 backbone 후보가 validation 기준을 통과했으므로 추가 backbone 미세조정 단계는 실행하지 않았다.

## v3: 같은 장수에서 촬영 구도를 다양하게 하면 나아지는가

새 사진120장을 서로 다른 생성 호출의15개 board ×8장으로 만들었다. 인물은 허구의 성인이다. 두 검토자가 실제 픽셀을 확인해 모호한 축을 unknown으로 보존했다. 원본1086×1448에서 2px 안쪽을 잘라 각 사진539×358을 사용했으며, 목표 구도 태그는 실제 카메라의 물리 각도를 측정한 값이 아니다.

- C: 기존 학습112장 + 정면24장 = 136장.
- D: 기존 학습112장 + 정면·치우친 구도·거리/높이 변화24장 = 136장.
- 공통 새 validation24장으로만 checkpoint·임계값·후보를 선정했다.
- 새 test48장은 세 구도별16장/2boards다. 기존 validation48장과 기존 진단60장은 별도 진단108장으로만 사용했다.

두 arm은 동일한 frozen EfficientNet-B0, MLP128, seed와 학습 절차를 사용했다. 새 validation의 행동 평균 balanced accuracy(양성 재현율과 음성 특이도의 평균을 축별 계산한 뒤 세 행동 평균)는 C0.969697, D0.988889여서 **D를 평가 전에 선정·봉인**했다. 사전 threshold 탐색 범위는0.1~0.9, 간격0.025였다. 학습·선정·평가 간 ID/사진 SHA/원본 family 교차는0이다.

아래 네 후보는 **같은 새 test48장**의 결과다. 전축 unknown2장을 제외하면 사람·전화·읽기는46장, 머리 숙임은 추가 unknown5장을 제외한41장이다.

| 모델 | 사람 보임 | 머리 숙임 | 전화 사용 | 읽기·필기 | 행동 평균 BA |
| --- | --- | --- | --- | --- | --- |
| v2 MobileNet 1-view 그대로 | 46/46 | 36/41 | 38/46 | 34/46 | 0.770950 |
| v2 EfficientNet 1-view 그대로 | 46/46 | 35/41 | 43/46 | 38/46 | 0.860566 |
| v3 C: 정면 추가 | 46/46 | 38/41 | 43/46 | 41/46 | 0.915791 |
| **v3 D: 다양한 구도 추가** | **46/46** | **36/41** | **45/46** | **43/46** | **0.930225** |

v3 D 전화는 TP11/TN34/FP0/FN1, 읽기는 TP17/TN26/FP2/FN1이다. 단순 다수 라벨 응답의 높은 일치율과 구분하기 위해 혼동행렬·재현율·특이도를 함께 확인했다.

| 구도 | C 읽기 | D 읽기 | D 머리 | D 전화 |
| --- | --- | --- | --- | --- |
| 정면 | 14/15 | 14/15 | 10/13 | 14/15 |
| 좌우 치우침 | 16/16 | 16/16 | 14/14 | 16/16 |
| 거리·높이 변화 | 11/15 | 13/15 | 12/14 | 15/15 |

비정면 두 범주32장에서 읽기 BA는 C0.848684 → D0.932018로 **8.33%p** 올랐다. D의 읽기 재현율0.916667·특이도0.947368, 머리 BA 변화−0.03125·전화+0.043478도 사전 조건을 충족했다. 이 합성 표본에서는 다양성 가설을 지지한다. 생성 세부 차이까지 모두 통제한 인과 효과나 실제 학생 정확도를 입증한 것은 아니다.

개발 후보 연구 기준은 전체와 각 구도에서 전화·읽기 재현율/특이도≥0.75, 머리BA≥0.75, 세 행동 평균BA≥0.80이다. D만 모두 통과했고 C는 거리 변화의 읽기 재현율0.5로 실패했다. 더 작은 board 단위에서는 D도6개 중4개만 통과했다(`front-1`, `scale-2` 실패). 구도 범주 평균의 통과를 모든 장면의 성공으로 확대하지 않는다.

## 기존 실제 사진에서는 아직 해결되지 않았다

사용자가 이전에 답한 정답4장은 계속 노출된 진단 자료다. 새 blind test 또는 실제 서비스 학생 평가로 부르지 않는다. 사람 보임은 아래 모두4/4다.

| 모델 | 머리 숙임 | 전화 사용 | 읽기·필기 | 읽기 오류 내용 |
| --- | --- | --- | --- | --- |
| v2 MobileNet 1-view | 2/4 | 3/4 | 3/4 | 전부 NO, 유일 양성 누락 |
| v2 EfficientNet 1-view | 2/4 | 4/4 | 3/4 | 전부 NO, 유일 양성 누락 |
| v3 C | 2/4 | 3/4 | 3/4 | 전부 NO, 유일 양성 누락 |
| v3 D | 2/4 | 2/4 | 2/4 | TP1/TN1/FP2/FN0 |

D는 읽기 사진013을 맞혔지만 읽지 않는015·016을 읽기로 오탐했다. 전화 양성016도 놓쳤다. 이전 합성24장에서도 D의 머리는12/18로 C16/18보다 낮았다. 모델이 좋아진 부분과 나빠진 부분을 모두 보존했다. 실사진4장에 맞춰 임계값을 바꾸거나 모델별 잘 맞는 축을 섞지 않았다.

따라서 다음 개발 투자는 **같은 구조에 실제 좌석·태블릿 카메라 데이터로 학습하는 것**이다. 사람/좌석/촬영 세션을 분리한 validation과 미노출 평가를 확보하고, 읽기·필기·전화·딴곳보기·엎드림·가림·빈자리를 포함한다. 이번 합성 실험을 더 반복하는 것만으로 실사진 일반화가 해결됐다고 주장하지 않는다. 보류 판정 기준도 실제 validation으로 별도 정해야 하며 이번 가중치에는 미구현이다.

## 로컬 웹 자원 비용

실제 Chrome155/macOS, Apple M5 Pro, 물리 RAM24GiB에서 측정했다. WASM은 Worker1개·CPU1스레드다. 브라우저 deviceMemory16은 반올림 힌트이며 물리 RAM과 다르다. 실제 학생 태블릿의 속도·메모리·배터리·발열은 미측정이다.

v2는 사진60장을 각3회, CPU5배치와 WebGPU1배치로 총1,080회 실행했다. 모델별 CPU 순서를 바꾸어 두 배치를 기록했다. 반복을 고유 사진 수로 세지 않는다. 모델 추론 시간과 이미지 읽기·전처리를 포함한 전체 시간은 구분한다.

| 실행 구성 | 모델 파일 | 실제 요청 runtime 포함 | 추론 p50 ms | 전체 p50 ms | 전체 p95 ms |
| --- | --- | --- | --- | --- | --- |
| v2 MobileNet FP32 / WASM 2배치 | 6.62MB | 33.65MB | 23.45 / 23.54 | 36.79 / 37.09 | 308.93 / 281.39 |
| v2 EfficientNet FP32 / WASM 2배치 | 16.68MB | 43.71MB | 115.31 / 116.46 | 132.19 / 132.25 | 372.35 / 385.97 |
| v2 EfficientNet FP32 / WebGPU | 16.68MB | 43.71MB | 9.48 | 21.45 | 310.03 |

MB는1,000,000bytes이며 실제 요청 runtime 세 파일 합계27,032,763B다. 다운로드 시간이나 최적화된 제품 번들 크기를 측정한 값이 아니다. 큰 원본 JPEG 진단 사진에 긴 전처리 시간이 집중되지만 원인을 세부 프로파일하지 않았다. 페이지가 요청한 provider가 모든 연산의 GPU 배치를 증명하지는 않는다.

v2의 `after_runs` page+관련 Worker 메모리 API 측정값은 Mobile 약38.1~38.3MB, Efficient 약64.5~64.6MB였다. 전체24회 probe 중 성공7·timeout12·skip5이고 WebGPU 성공은0이다. 이 값은 **모델 단독 RAM, OS 프로세스 peak, GPU VRAM, 태블릿 최소 RAM 요구량이 아니다.** GPU 메모리를 다른 값으로 대신 추정하지 않는다.

v3 D 모델16,680,989B로 실제 웹 CPU·GPU를 각각156장×3회, 총936회 실행했다. 워밍업은 배치당2회로 품질·지연 집계에서 제외했다. 새test48장과 진단108장을 분리했다. 같은 사진을 반복한936개의 독립 표본으로 해석하지 않는다.

| v3 D FP32 | 추론 p50 / p95 ms | 전체 p50 / p95 ms | after_runs 페이지+Worker 메모리 |
| --- | --- | --- | --- |
| WASM CPU | 118.96 / 125.39 | 133.85 / 173.38 | 63,161,249B |
| WebGPU | 9.00 / 13.90 | 20.98 / 63.43 | 63,775,258B |

v3도 실제 요청 runtime은27,032,763B로 모델과 합쳐43.71MB다. v3 메모리8회 probe 중 성공3·timeout3·skip2였다. GPU 배치의 페이지+Worker 측정은 성공했지만 **GPU VRAM 측정은 아니다**. 비교한 이미지 구성이 v2와 달라 p95 감소를 모델의 속도 개선으로 주장하지 않는다. 두 배치는 전체 실행 중 보이는 상태였고 시작·종료의 모델·입력·웹 소스가 일치했다. CPU/GPU468쌍의 입력 tensor와 행동 판정도 같고 최대 logit 차이0.000364780426으로 사전 허용 범위 안이었다. 독립 웹 감사도 통과했다.

## 재현과 근거

v2/v3 모두 학습과 ONNX export를 개발 환경에서 끝낸 후 실제 Chrome에서 실행했다. fp32 출력 허용 오차는 평가 전에 atol/rtol0.001로 고정하고, 동일 입력 tensor SHA·동일 행동 판정·유한 출력·서로 다른 입력의 비상수 출력을 확인한다. v2는 native와 웹1,080행, CPU↔GPU180쌍에서 판정 차이0이며 최대 CPU/GPU logit 차이0.000172794였다.

```sh
# 기본 입력은 .local/vision-classifiers-v3/integration/ 아래 두 manifest다.
/Users/kjyook/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/bin/node \
  experiments/web-vision-classifiers-v3/web/serve.mjs
# http://127.0.0.1:3005 — 선정 D, evaluation+external 두 종류, 반복3·warmup2
```

| 기록 | 원문 |
| --- | --- |
| v2 사전 계획·선정 | protocol (`.local/vision-classifiers-v2/planning/adopted-protocol.md`), selection (`.local/vision-classifiers-v2/training/run1/final-selection.json`) |
| v2 native·웹 감사 | native (`.local/vision-classifiers-v2/verification/native-audit-report.md`), web (`.local/vision-classifiers-v2/verification/web-audit-report.md`) |
| v2 실제 웹 배치·통계 | browser-analysis (`.local/vision-classifiers-v2/integration/browser-analysis.json`), web 원문 폴더 (`.local/vision-classifiers-v2/web`) |
| v3 사전 계획·입력 검증 | protocol (`.local/vision-classifiers-v3/planning/adopted-protocol.md`), dataset 감사 (`.local/vision-classifiers-v3/verification/dataset-preflight-report.md`) |
| v3 학습·평가·baseline | fit handover (`.local/vision-classifiers-v3/training/run1-handover.json`), heldout handover (`.local/vision-classifiers-v3/training/heldout-handover.json`) |
| v3 웹 사전 계획·소스 보존 | plan (`.local/vision-classifiers-v3/integration/browser-plan.json`), preparation (`.local/vision-classifiers-v3/web/preparation.json`) |
| v3 실제 웹 원문 | WASM (`.local/vision-classifiers-v3/web/v3-diverse-eff1-wasm-1791747601855-e70c07b9.json`), WebGPU (`.local/vision-classifiers-v3/web/v3-diverse-eff1-webgpu-1791747749445-48c30064.json`), CPU/GPU 비교 (`.local/vision-classifiers-v3/web/parity-1791747824552-ffa0166d.json`) |
| v3 독립 웹 검증 | 보고서 (`.local/vision-classifiers-v3/verification/web-audit-report.md`), 상세 결과 (`.local/vision-classifiers-v3/verification/web-audit-result.json`) |
| v3 독립 학습·native 검증 | 보고서 (`.local/vision-classifiers-v3/verification/native-report.md`), 상세 결과 (`.local/vision-classifiers-v3/verification/native-result.json`) |

공개 backbone 가중치는 [EfficientNet-B0 공식 모델 카드](https://huggingface.co/timm/efficientnet_b0.ra_in1k), [MobileNetV3-Small 공식 모델 카드](https://huggingface.co/timm/mobilenetv3_small_100.lamb_in1k)의 고정 revision을 사용했다. ImageNet의 원래 분류 head를 제거하고 행동4축 head를 학습했으므로 원래 모델의 분류 성능이나 파일 크기를 우리 모델 수치로 대신하지 않는다. 브라우저 지원은 [ORT Web 공식 안내](https://onnxruntime.ai/docs/get-started/with-javascript/web.html)와 별도로 실제 기기에서 검증해야 한다.

v3 protocol SHA `3ef82ccfe5a27d2db83a9a444495a5a846e52088b942ef727be4ff9f39dc53c7`, selection `5a45a821c3c3324b2345e7c4924a51f1113838b41f1403d77e952c19c1947a22`, dataset156 `d116f058197ecd62d5afb234246ffa21c46fa295b9b7691f202608a905768c20`, 웹 source `023961fb6c59dfd76749a829242bbca6fa2c110862d0ae91384ab6f44e77c86a`로 식별한다. Git은 unborn HEAD/base 없음이며 커밋·푸시·PR·배포는 하지 않았다. SPEC-001/002·공유 TODO·제품 코드·원본 결과는 변경하지 않았다.

독립 입력·학습·native·웹 검증과 최종 영향 리뷰 (`.local/vision-classifiers-v3/review/final-report.md`)를 통과했다. 필수 수정·선택적 제안은0건이며, 후보 선별·새 가설 실험·실제 웹 비교·개발 추천 보고의 로컬 연구 범위를 완료했다. 실제 학생 데이터 학습·태블릿 검증·서비스 운영 채택은 후속 범위다.

리뷰한 본문 SHA는 `0e6d108212610e2a09037a8101295dcc44aef6a8448779ea0041167cfa6322cb`다. 이 완료 기록은 실험 수치·후보 선정·추천 본문을 바꾸지 않는다. 검토 당시 사본 (`.local/vision-classifiers-v3/integration/report-under-review.md`), 최종 변경 및 해시 기록 (`.local/vision-classifiers-v3/integration/closeout.json`)을 보존했다.
