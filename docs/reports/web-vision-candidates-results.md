# 추가 두 후보 웹 비교 결과

실행 2026-10-11 · 최종 검증/리뷰·로컬 보고 완료 2026-10-12(KST) / [SPEC-002 v1](../spec/002-web-vision-candidates/spec.md). 사용자가 확인한 범위인 **사전 학습 모델의 웹 실행·비교**를 수행했습니다. 가중치 학습이나 미세조정은 하지 않았습니다.

Qwen3.5-0.8B와 YOLO26n 객체·자세 모델 모두 실제 Chrome에서 실행됐습니다. Qwen은 작은 이미지 언어모델로 네 관찰을 생성했지만 읽기·필기를 모든 평가 사진에서 `yes`로 답했습니다. YOLO는 빠르게 객체·자세 좌표를 반환했으며 학습 행동을 직접 분류하는 기능은 없습니다. 두 후보 모두 현재 상태로 학생의 집중도를 판정하는 근거가 되지 않습니다.

## 실행 범위와 입력

- 격리된 `experiments/web-vision-candidates/` 화면, Chrome 155/macOS, Worker, WebGPU. Qwen→해제→YOLO det/pose→해제 순서이며 최종 활성 후보는 없음입니다. 기존 학생 서비스·백엔드·SPEC-001 코드는 변경하지 않았습니다.
- 모델별 준비4장×1회, 사람 정답4장×3회, 생성8장×3회. 합계 **80 actual = 준비8 + 평가72**, 모두 실행·형식 성공입니다. 품질 성공이나 정답80개를 의미하지 않습니다.
- 품질 단위는 사진별 **첫 회차**입니다. 사람 정답은 고유4장/원본 group2, 생성 사진은 고유8장/보수적으로 한 생성 계열입니다. 반복3회는 표본 수를 늘리지 않습니다.
- 사람 정답은 사용자의 기존 16개 예/아니오 답변, 생성 참조는 기존 agent sidecar이며 사람 검토가 없습니다. 두 종류를 합산하지 않습니다.
- 이전 비교에서 사진과 모델 출력이 이미 노출됐습니다. 새로운 미노출 평가셋이나 실제 학원 학생 검증으로 부르지 않습니다. 같은 원본·정답·참조를 유지했으며 이번 결과를 보고 다시 라벨링하지 않았습니다.
- 사진은 로컬 브라우저에서 처리했습니다. 외부 AI API나 사진 업로드를 사용하지 않았습니다. 원본 사진·원시 결과는 Git 제외된 `.local/`에 보관했습니다.

## 사람 정답 4장의 결과

`일치/N`의 N은 첫 회차의 알려진 사람 정답 수입니다. 보류를 정답에서 제외해 높은 정확도로 표시하지 않습니다.

| 후보 | 관찰 축 | 일치/N | 오답 | 보류 | 판독 범위 |
| --- | --- | --- | --- | --- | --- |
| Qwen | 사람 보임 | 4/4 | 0 | 0 | 4/4 |
| Qwen | 머리 숙임 | 2/4 | 2 | 0 | 4/4 |
| Qwen | 휴대전화 상호작용 | 1/4 | 1 | 2 | 2/4 |
| Qwen | 읽기·필기 | 1/4 | 3 | 0 | 4/4 |
| YOLO | 사람 보임 | 4/4 | 0 | 0 | 4/4 |
| YOLO | 머리 숙임 | 0/4 | 0 | 4 | 미지원4, 판독0/4 |
| YOLO | 휴대전화 상호작용 | 0/4 | 0 | 4 | 미지원4, 판독0/4 |
| YOLO | 읽기·필기 | 0/4 | 0 | 4 | 미지원4, 판독0/4 |

YOLO의 미지원 축을 분류 오답4개로 처리하지 않습니다. 머리 숙임·전화 사용·독서를 판정할 검증된 규칙이나 학습 분류기는 이번 구현에 없습니다. 사람 검출 또는 pose가 양성이면 `yes`, 검출이 없으면 `unknown`을 반환합니다.

## 생성 사진 8장의 보조 결과

정확도 표준시험이 아닌 기존 agent 참조와의 일치입니다. 머리 숙임은 빈 좌석의 참조가 `unknown`이라 알려진 N=7이고 나머지 축은 N=8입니다.

| 후보 | 관찰 축 | 일치/알려진 참조 | 오답 | 보류 | 미지원 |
| --- | --- | --- | --- | --- | --- |
| Qwen | 사람 보임 | 7/8 | 1 | 0 | 0 |
| Qwen | 머리 숙임 | 5/7 | 2 | 0 | 0 |
| Qwen | 휴대전화 상호작용 | 3/8 | 0 | 5 | 0 |
| Qwen | 읽기·필기 | 3/8 | 5 | 0 | 0 |
| YOLO | 사람 보임 | 7/8 | 0 | 1 | 0 |
| YOLO | 머리 숙임 | 0/7 | 0 | 7 | 8 |
| YOLO | 휴대전화 상호작용 | 0/8 | 0 | 8 | 8 |
| YOLO | 읽기·필기 | 0/8 | 0 | 8 | 8 |

미지원 수는 전체 고유 사진 수, 보류 수는 알려진 참조 수로 집계해 YOLO 머리 숙임 행의 8과7은 다른 분모입니다. 빈 좌석에서 Qwen은 사람과 읽기를 `yes`, YOLO는 사람을 검출하지 않고 `unknown`을 반환했습니다. YOLO의 이 보류도 자리 비움의 확정 정답으로 세지 않습니다.

사전 정책에 따라 애매한 휴식 사진 `synthetic-004`를 읽기·필기 축에서만 제외하면 Qwen은 **3/7 일치·오답4**, YOLO는 **0/7 일치·보류7·미지원7**입니다. 이 감도 결과로 라벨이나 주 결과를 교체하지 않았습니다.

두 후보 각각 고유12장 모두 세 회차의 네 관찰이 같았습니다(사진12/12, 첫 회차 대비 이후 회차 pair24/24; 사람8pair·생성16pair). 반복이 일관돼도 Qwen의 읽기 오답은 그대로 반복됐습니다. 좌표의 반복 일치와 행동 정답은 별도입니다.

## YOLO가 실제로 반환한 증거

다음은 첫 회차의 confidence≥0.25 객체 수와 pose 인스턴스 수입니다. 원문에는 모든 객체 bbox/score, pose별17개 keypoint와 두 ONNX 출력 tensor가 있습니다. 관찰 대상 학생과 주변 사람을 구분하는 추적·좌석 연결은 없습니다.

| 사진 | person 객체 | cell phone 객체 | book 객체 | pose 인스턴스 |
| --- | --- | --- | --- | --- |
| 사람013 / 읽기 참조 | 2 | 0 | 1 | 2 |
| 사람014 / 비학습 참조 | 1 | 0 | 6 | 1 |
| 사람015 / 비학습 참조 | 2 | 0 | 1 | 1 |
| 사람016 / 전화 사용 참조 | 1 | 1 | 5 | 1 |
| 생성001 / 필기 참조 | 2 | 0 | 1 | 1 |
| 생성002 / 독서 참조 | 1 | 0 | 1 | 1 |
| 생성003 / 다른 곳 보기 참조 | 1 | 0 | 1 | 1 |
| 생성004 / 휴식 참조 | 1 | 0 | 0 | 1 |
| 생성005 / 문자 참조 | 1 | 1 | 1 | 1 |
| 생성006 / 통화 참조 | 1 | 1 | 0 | 1 |
| 생성007 / 책상 전화·독서 참조 | 1 | 1 | 1 | 1 |
| 생성008 / 빈 좌석 참조 | 0 | 0 | 1 | 0 |

책상에 둔 전화를 검출한 생성007도 전화 상호작용은 `unknown`입니다. 비학습·빈 좌석의 책 검출을 독서로 바꾸지 않았습니다. 별도의 객체 존재 정답이 없으므로 휴대전화·책 검출 정확도, precision/recall, pose 정확도를 산출하지 않았습니다.

## 속도와 화면 처리 비용

성공 평가 회차만 계산하며 준비는 제외합니다. percentile은 정렬 값의 선형 보간입니다. `inferenceMs`는 Worker 내부 모델 호출 구간(Qwen 생성 또는 YOLO det+pose 두 호출), `pipelineMs`는 행 시작부터 결과 수신까지의 UI 처리·사진 fetch/hash·Worker 전송·전처리·추론·후처리를 포함합니다. 최종 export 갱신의 일부는 pipeline 이후 수행됩니다.

| 후보/자료 | 성공 N | 모델 호출 p50 / p95 ms | 전처리 p50 / p95 ms | 행 처리 p50 / p95 ms |
| --- | --- | --- | --- | --- |
| Qwen / 사람 | 12 | 612.1 / 640.1 | 89.7 / 116.2 | 713.1 / 765.9 |
| Qwen / 생성 | 24 | 617.6 / 790.4 | 36.9 / 40.3 | 669.3 / 841.4 |
| YOLO 두 모델 / 사람 | 12 | 30.7 / 32.1 | 63.7 / 82.5 | 267.4 / 608.4 |
| YOLO 두 모델 / 생성 | 24 | 31.3 / 47.1 | 14.3 / 28.2 | 620.1 / 1022.2 |

YOLO 생성 평가의 행 처리 최대 **8168.3ms**도 원문과 계산에 남겼습니다. 내부 모델 추론은 해당 묶음 최대57.4ms였습니다. 화면은 매 행 이전 결과까지 전체 JSON/CSV를 직렬화해 내보내기 칸을 갱신하고 YOLO의 큰 원시 tensor를 보관합니다. 코드상 이 작업이 행 시작 측정과 완료 후에 포함되며, 관찰된 UI 비용의 유력 원인입니다. GC·브라우저 스케줄링·직렬화 개별 소요를 프로파일링한 결과는 아닙니다.

실제 묶음 벽시계 시간은 Qwen 사람12회 **8.681초**, 생성24회 **16.766초**, YOLO 사람12회 **6.040초**, 생성24회 **36.881초**였습니다. 따라서 이번 화면에서 YOLO가 초당32회 처리했다고 보고하지 않습니다. 모델 호출은 빠르지만 원문 보관용 실험 화면은 처리량 개선이 필요합니다. YOLO 원시출력 저장을 분리·지연하고 비교 UI 갱신 빈도를 줄이는 것은 후속 개선 제안입니다.

준비는 Qwen1539.1ms, YOLO457.2ms, 각1회입니다. Qwen은 이전 준비/파일 캐시가 섞인 실행이므로 cold download 결과가 아닙니다. YOLO 첫 준비사진은 모델 호출683.5ms로 shader 준비 비용 등이 들어갔을 수 있으며 평가 지연에 합산하지 않았습니다. 실제 태블릿·배터리·발열·학습 웹앱 동시 부하는 측정하지 않았습니다.

## 실제 확보한 파일 크기

MB는 1,000,000bytes입니다. 파일 크기는 다운로드/저장 크기이며 실행 중 RAM 또는 GPU 메모리가 아닙니다.

| 후보 | 고정 모델 선택 파일 | 모델/지원 파일 bytes | 이번에 실제 요청된 runtime 포함 합계 |
| --- | --- | --- | --- |
| Qwen3.5-0.8B | q4 embedding·q4 decoder·fp16 vision, tokenizer/config 포함13파일 | 871,365,677 (871.4MB) | 899,555,238 (899.6MB) |
| YOLO26n + pose | float32 ONNX 두 파일 | 22,067,813 (22.1MB) | 49,100,576 (49.1MB) |

두 후보가 실제 요청한 ORT WebGPU bundle117,929bytes와 asyncify mjs+WASM26,914,834bytes를 파일 합계에 포함했습니다. Qwen에는 import 두 개만 로컬 ORT 경로로 바꾼 Transformers.js1,156,798bytes도 포함합니다. 앱/UI 소스와 사진은 이 모델/runtime 합계에서 제외합니다. 공용 ORT는 두 후보 간 한 번 저장될 수 있습니다. 준비 metadata의 Qwen estimate898,280,511bytes는 JS bundle 두 개를 제외한 값이라 위 실제 파일 합계와 구분합니다.

설치한 runtime 폴더에는 쓰이지 않은 JSEP/일반 WASM 파일도 있으나 위 합계에는 실제 resourceEntries에 나타난 asyncify만 셉니다. 실제 HTTP transferSize는 캐시0·소형 probe·중복 요청·헤더를 포함할 수 있어 선택 파일 크기와 섞지 않습니다. 기기 RAM/GPU 점유를 실측하지 않았고 `navigator.deviceMemory` 힌트16GB를 물리 RAM 측정치로 사용하지 않습니다.

Qwen 모델/가중치는 [고정 ONNX 저장소](https://huggingface.co/onnx-community/Qwen3.5-0.8B-ONNX-OPT/tree/969350d5f4647ec9ac277110f8974c65d8c10e4b), YOLO 가중치는 [공식 v8.4.0 자산](https://github.com/ultralytics/assets/releases/tag/v8.4.0)에서 확보했습니다. YOLO 실제 ONNX metadata의 exporter는8.4.38, opset20, E2E 출력 `[1,300,6]` / `[1,300,57]`입니다. release 이름과 exporter 버전을 동일시하지 않습니다. 모델 card의 Qwen Apache-2.0 표기와 [Ultralytics AGPL-3.0/Enterprise 안내](https://www.ultralytics.com/license)는 채택 시 확인할 조건이며 이번 실행을 제품 배포 결정으로 바꾸지 않습니다.

## 실패·경계·검증 근거

- Qwen 최초 준비 profile v1은4회 모두 Markdown fence+boolean 출력으로 strict 파싱 실패했습니다. 원문을 보존하고 준비 사진에서 출력 형식 문구만 보강한 v2를 고정했습니다. 자유 생성이며 grammar로 정답을 강제하거나 boolean을 문자열로 수선하지 않았습니다. 평가 사진에 맞춰 프롬프트를 재조정하지 않았습니다.
- 별도 실제 중지 시험은 예정4 중 현재1건 `cancelled`, 미시작3, 활성 후보 없음입니다. 그 경계 결과와 최초 파싱 실패4는 주 실행80과 품질/지연에 섞지 않습니다.
- 최종 리뷰의 선택 P3 한계: 모델 준비 중 manifest 조회를 기다리는 시점에 중지를 누르면, 조회가 끝난 뒤 Worker 준비가 다시 진행될 수 있습니다. 소스 제어 흐름에서 확인한 경계이며 실제 그 시점의 취소 재현·수정은 하지 않았습니다. 위 실행중 중지 시험 및 주 비교80과 구분해 후속 UI 보완으로 남깁니다.
- 다운로드의 최초 sandbox DNS 실패는 각각 보존하고 좁은 네트워크 권한으로 고정 파일을 확보했습니다. 실제 웹 JSON/CSV 다운로드 이벤트 대기는 각10초 timeout이었으나 Downloads 파일이 생성됐고 화면 원문 전체 SHA/크기와 일치합니다.
- 큰 DOM 원문을 처음 복사할 때 도구 출력이200,000자에서 잘렸습니다. 실패본은 `final/dom-copy-attempt-1/`에 보존했습니다. 최종 분석은 실제 다운로드 전체 JSON/CSV와 DOM 전체 해시를 사용했습니다.
- 구현 경계 단위42/42 PASS(공통5+Qwen18+YOLO19), `ui.mjs`/`worker.mjs` syntax 검사 PASS. Node 단위검증과 실제 모델80회는 다른 근거입니다. 이번에 전체 `pnpm check`나 원격 CI/PR gate를 실행했다고 표시하지 않습니다.
- 입력 사전 독립 검증 PASS: 원본16/사람16축/생성 참조·노출·감도, runtime8/import치환2, 모델 파일 SHA/bytes, 기존source79·보호109·원문22 불변을 대조했습니다. 최종 전체 AC의 verifier와 source·결과·문서 영향 reviewer가 모두 PASS를 반환했습니다. 필수 수정·차단은 없으며 승인된 로컬 웹 비교와 결과 보고를 완료했습니다.

| 상태 | 근거 |
| --- | --- |
| 실제 브라우저 통합·다운로드 확보 | 80/80 ok, 준비2·묶음6·최종해제, JSON25,954,229bytes/CSV14,183,826bytes |
| 입력 사전 verifier | `.local/vision-candidates-v1/verifier-input/{report.md,result.json}` PASS |
| 전체 AC-01~08 verifier | PASS_VERIFIER_STAGE·필수수정0/차단0; `.local/vision-candidates-v1/verifier-final/{report.md,result.json,coverage.json}` |
| 현재 source/문서 reviewer | PASS_LOCAL_FINAL_REVIEW·전체AC01~08 로컬PASS·필수0/차단0; `.local/vision-candidates-v1/final-review/{report.md,result.json}` |
| 로컬 비교·결과 보고 / 기능 TODO | 2026-10-12(KST) 승인 범위 완료; reviewing은 PR미생성·리뷰 대기, develop미반영·기술적done 아님 |

## 재현과 로컬 원문

현재 실행 화면은 `http://127.0.0.1:3002/`이며 결과가 남아 있습니다. 새 실행은 화면을 새로 열고 모델 준비→준비1회→사람3회→생성3회→해제를 후보별 반복합니다. 기존 입력이 `.local/`에 필요하며 원본을 임의 사진으로 대체하면 같은 비교가 아닙니다. WebGPU/f16 지원이 필요한 브라우저에서 실행합니다.

```sh
node experiments/web-vision-candidates/prepare-local.mjs
node experiments/web-vision-candidates/qwen-fetch.mjs
node experiments/web-vision-candidates/yolo-fetch.mjs
node experiments/web-vision-candidates/serve.mjs
```

단위 검사는 `node --test experiments/web-vision-candidates/*.test.mjs`, 문서 검사는 `node scripts/check-docs.mjs`입니다. 실제 parent 실행에는 제공된 Node24.19.0 절대경로를 사용했습니다. `.local/vision-candidates-v1/`의 원본은 다음과 같습니다.

| 자료 | 위치 / 식별 |
| --- | --- |
| 모델·runtime 확보 | `qwen-implementation/download-2026-10-11T14-26-14-733Z.json`, `yolo-implementation/download-attempt-2.json`, `runtime/receipt.json` |
| 승인·배정/초안 영향 리뷰 | `plan/user-request.json`, `plan/approval-canonical-correction.json`, `plan-review/result.json` |
| 고정 profile·source14·protocol | `frozen/protocol.json`, source aggregate `22a462b22c67e009e7ca95f8ac4531ca3dac6ed0994accd7e9646b1828a915b5` |
| Qwen / YOLO profile SHA | `37355ffd34a11e9a134db6a5fd586377b5f73522fab7fcf8a77fd15559fd355a` / `973aa51359fef058d7721b273dc7b0fd09e5616bdaeb39f0a62f450473acb085` |
| 주 실행80 JSON | `final/80-actual.json`; SHA `cb6f650f4ee664677383c46ed5ca71fd1d42481994f6e79cf7381d87b8f8d37b` |
| 전체80 CSV | `final/80-actual.csv`; SHA `3f347eaac9b4c62e591a811831e0cb4ff90b828affa8e72cdddfedbce5a46ec1` |
| 실제 download 및 DOM 대조 | `final/dom-export-hashes.json`, `final/parent-analysis.json`; 사용자 Downloads의 `vision-candidates-actual.{json,csv}` |
| 계산·화면 | `final/analyze.mjs`, `final/parent-analysis.json`, `final/dom-quality.txt`, `final/comparison-summary.png` |
| 별도 실패와 중지 | `pilot-v1/qwen-disposed.json`, `lifecycle/cancel-actual.json` |
| 최종 독립 검증·리뷰 및 마감 근거 | `verifier-final/{report.md,result.json}`, `final-review/{report.md,result.json}`, `final/closing-documents/`; 좁은 마감 확인은 `final-review/closeout-result.json` |

현재 결과는 미커밋 내용 해시 기준입니다. unborn HEAD / 이번 작업에서 fetch한 remote base 없음 / commit·push·PR·배포 미수행입니다. 승인된 로컬 비교와 Git 게시의 완료를 구분합니다.

## 발표에 사용할 판단

Qwen은 실행·출력 형식과 크기 면에서 추가 후보가 됐지만 이번 고정 구성에서 읽기·필기 판별 문제를 해결하지 못했습니다. YOLO는 전화·책·사람 및 자세를 얻는 가벼운 기반으로 사용할 가능성을 보여줬습니다. 다음 검증에서는 실제 태블릿 구도의 정답 사진을 확보해 손·전화·몸의 관계나 연속 프레임을 사용하는 행동 판별을 별도로 평가하는 방향이 타당합니다. 이는 이번 관찰에서의 후속 제안이며 구현·학습·모델 채택을 수행했다는 뜻이 아닙니다.

기존 [세 후보 사람 평가](web-vision-results.md)와 [생성 사진 비교](web-vision-synthetic-results.md)는 그대로 보존했습니다. Gemma도 생성8에서 읽기를 모두 `yes`로 답했던 문제가 있었고 이번 Qwen도 같은 패턴을 보였습니다. 기존 Gemma의 전화/머리 결과와 이번 두 후보의 속도는 서로 다른 profile·실행 순서·이전 Chrome 자료가 섞여 있으므로 동일 조건의 모델 우열이나 개선율로 계산하지 않습니다. 최종 스택·백엔드·운영 모델은 계속 미정입니다.
