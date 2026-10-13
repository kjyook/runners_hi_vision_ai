# 웹 로컬 Vision 실행 결과와 발표 준비

2026-10-11 기준 로컬 실험 결과입니다. **세 방식의 웹 구현·고정 비교 실행·발표 리허설을 완료했고, 전체 완료 조건의 독립 검증과 최종 리뷰를 모두 통과했습니다.** 출력 전에 사람이 표시한 정답으로 재현용 책상 사진 4장을 모델마다 3회 실행했습니다. 주평가 36회와 준비 워밍업 12회는 분리했습니다. 실제 학생 사진·태블릿 성능은 미측정이며, [SPEC-001 v1](../spec/001-web-vision-comparison/spec.md)의 발표용 로컬 비교 목표를 완료했습니다. 초기 세팅은 [bootstrap](bootstrap.md), 실행·사진 준비는 [재현 안내](../setup/web-vision-lab.md), 현재 단계는 [TODO](../spec/todo.md)에서 확인합니다.

## 현재 확보한 결과

사용자의 후속 요청으로 [생성 사진 8장의 추가 비교](web-vision-synthetic-results.md)를 별도로 수행했습니다. 추가 평가72회와 워밍업12회는 아래 사람 정답 주평가·발표 리허설과 합산하지 않습니다. 생성 이미지의 예상값은 에이전트 참조이며 사람 정답이 아닙니다.

- pnpm 모노레포, 웹 실험 화면, 공통 관찰 계약, 세 실제 모델 어댑터, 익명 JSON/CSV 및 비교 요약 내보내기를 구현했습니다.
- 공통 docs 규칙·planner/implementer/verifier/reviewer 역할, 승인 스펙·workitem·TODO 템플릿과 검사를 프로젝트에 맞게 마련했습니다.
- 출력 전 사람 정답 16개·사진 SHA·group/split·v4 프로파일을 고정했습니다. 준비4 워밍업12회와 새 평가4의 36회를 분리한 실제 JSON/CSV·비교 화면·회차별 집계를 확보했습니다.
- 최종 제품 프론트·백엔드 스택은 미정입니다. 현재 Next.js/React/TypeScript와 NestJS health 골격은 실행 기반이며 모델 비교에는 backend가 필요하지 않습니다.
- GitHub origin은 `https://github.com/kjyook/runners_hi_vision_ai.git`입니다. 아직 unborn HEAD이며 commit·push·PR·배포는 수행하지 않았습니다.

## 사람 정답을 고정한 새 사진 비교

사진 번호와 정답 축 순서는 **사람 보임 / 머리 숙임 / 휴대전화 상호작용 / 읽기·필기**입니다. 사용자의 실제 답변을 아래처럼 enum으로만 변환했고, 사진3의 머리 숙임 no를 포함해 답변을 임의로 고치지 않았습니다. 사전 입력 독립 verifier와 reviewer가 답변·원본·분할·프로파일 일치를 확인한 뒤 추론을 시작했습니다.

| 번호 / ID | 사람 | 머리 숙임 | 휴대전화 | 읽기·필기 |
| --- | --- | --- | --- | --- |
| 1 / sample-013 | yes | yes | no | yes |
| 2 / sample-014 | yes | no | no | no |
| 3 / sample-015 | yes | no | no | no |
| 4 / sample-016 | yes | yes | yes | no |

같은 M5 Pro 24GB·Chrome154·production 코드에서 경량→SmolVLM→Gemma 순서로 한 모델씩 실행·해제했습니다. 준비4는 모델당 워밍업1회에만 사용했고 새 평가4는 모델당 3회, 예정/시도/성공 12/12/12회입니다. 실패·시간 초과·취소·미시작은 각각 0입니다. 총 실제 실행48회 중 워밍업12회는 품질과 평가 지연에서 제외합니다. **주 품질은 1회차의 고유 사진4장**이며 2·3회차는 보조입니다. 세 모델 모두 2·3회차의 각 사진별 네 관찰과 상태가 1회차와 같았습니다. 반복36회를 독립 사진36장으로 해석하지 않습니다.

공통 프로파일은 `web-vision-v4`, 질문 SHA-256은 `95b93454015301a2c7c266f22bf51a8aa4e3fbbd20314840a34d283579ddf335`로 유지했습니다. 평가 결과를 본 뒤 질문·규칙·파서를 바꾸지 않았습니다. 같은 원본을 사용하되 경량은 원본 bitmap/CPU IMAGE 경로, Smol은 최장변2048·512px patch와 전체 이미지, Gemma는 비율 유지·crop 없음·최대 soft token280의 각 고정 전처리를 사용합니다. 전처리 차이와 준비·추론 구간은 원시 기록에 있습니다. 전원/절전 설정·다른 앱 부하·온도는 정량 계측하지 않았습니다.

### 주 품질: 공통 관찰

전체 일치는 정확히 맞힌 수/판정 가능한 사람 정답4입니다. coverage는 yes/no를 답한 수/4이며 unknown·미지원·실패를 전체 일치 분모에서 빼지 않습니다. 조건부 일치는 답한 사진에 한정한 보조 수치입니다. P/R/F1은 yes를 positive로 계산하며 분모0은 N/A입니다.

| 방식 | 축 | 정답 yes/no | 전체 일치 | coverage | 조건부 일치 | P / R / F1 | 보류 / 미지원 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 경량 | 사람 보임 | 4/0 | 4/4 | 4/4 | 4/4 | 1 / 1 / 1 | 0 / 0 |
| 경량 | 머리 숙임 | 2/2 | 0/4 | 1/4 | 0/1 | 0 / 0 / 0 | 3 / 0 |
| SmolVLM | 사람 보임 | 4/0 | 0/4 | 0/4 | N/A | N/A / 0 / 0 | 4 / 0 |
| SmolVLM | 머리 숙임 | 2/2 | 0/4 | 0/4 | N/A | N/A / 0 / 0 | 4 / 0 |
| Gemma | 사람 보임 | 4/0 | 4/4 | 4/4 | 4/4 | 1 / 1 / 1 | 0 / 0 |
| Gemma | 머리 숙임 | 2/2 | 2/4 | 4/4 | 2/4 | 0.5 / 0.5 / 0.5 | 0 / 0 |

### 주 품질: 추가 장면 관찰

| 방식 | 축 | 정답 yes/no | 전체 일치 | coverage | 조건부 일치 | P / R / F1 | 보류 / 미지원 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 경량 | 휴대전화 | 1/3 | 0/4 | 0/4 | N/A | N/A / 0 / 0 | 4 / 0 |
| 경량 | 읽기·필기 | 1/3 | 0/4 | 0/4 | N/A | N/A / 0 / 0 | 4 / 4 |
| SmolVLM | 휴대전화 | 1/3 | 0/4 | 0/4 | N/A | N/A / 0 / 0 | 4 / 0 |
| SmolVLM | 읽기·필기 | 1/3 | 0/4 | 0/4 | N/A | N/A / 0 / 0 | 4 / 0 |
| Gemma | 휴대전화 | 1/3 | 4/4 | 4/4 | 4/4 | 1 / 1 / 1 | 0 / 0 |
| Gemma | 읽기·필기 | 1/3 | 1/4 | 3/4 | 1/3 | 0.333 / 1 / 0.5 | 1 / 0 |

미지원은 보류의 부분집합이므로 두 열을 더하지 않습니다. 사람 정답 unknown은 이번 평가에서 0개이고 오류도 0개입니다. 경량의 머리 숙임은 오탐1·positive 보류2, Gemma 머리 숙임은 오탐1·미탐1, Gemma 읽기·필기는 오탐2·negative 보류1입니다. 전체 yes/no/unknown/error 혼동표와 2·3회차 품질은 로컬 요약 JSON/Markdown에 보존합니다. 사람 보임은 모든 사진이 yes라서 사람 없는 장면의 오탐률은 평가하지 못했습니다.

### 같은 평가 사진의 실행 비용

| 방식 | 파일 합산 참고 | warm 준비 | 추론 p50 / p95 | 전체 파이프라인 p50 / p95 | 성공 / 실패 / 미시작 |
| --- | --- | --- | --- | --- | --- |
| 경량 Vision | 약 23.87MB | 482.2ms | 1,356.9 / 1,702.1ms | 1,472.8 / 1,844.1ms | 12 / 0 / 0 |
| SmolVLM-500M q4f16 | 약 391.00MB | 1,656.1ms | 1,997.8 / 2,314.9ms | 3,203.0 / 3,567.5ms | 12 / 0 / 0 |
| Gemma 4 E2B q4f16 | 약 3.43GB | 7,598.2ms | 1,296.5 / 1,341.0ms | 2,003.3 / 2,134.8ms | 12 / 0 / 0 |

지연 N은 각 후보의 성공 evaluation 12회(1~3회차)이며 p50/p95는 `(N−1)×p` 선형 보간입니다. 전처리 p50/p95는 경량108.2/137.8ms, Smol1,192.2/1,352.0ms, Gemma696.5/794.8ms입니다. 이 표의 준비는 기존 모델 캐시 사용으로 분류된 warm 1건/후보입니다. 두 VLM의 준비 HTTP 본문은 각각26,914,834bytes의 새 Worker 런타임 전송이며 캐시 모델 파일을 다시 인터넷에서 받은 양이 아닙니다. 경량의 전체 준비 전송은 Resource Timing 불완전으로 unavailable입니다. 총 RAM/GPU peak·배터리·발열은 미측정입니다. 이전 작은 준비 사진의 비용은 아래 별도 기록이며 이번 원본 고해상도 사진의 지연과 합치지 않습니다.

### 발표에 사용할 대표 사례와 방향

| 사진 | 사람 정답과 대조할 핵심 | 관찰 결과 |
| --- | --- | --- |
| 1 / sample-013 | 머리 숙임 yes, 읽기·필기 yes | Gemma 네 축 모두 일치. 경량은 사람 yes 외 세 축 보류, Smol은 모두 보류 |
| 2 / sample-014 | 읽기·필기 no | Gemma 읽기·필기 yes 오탐. 책이 보여도 사람이 읽기 no로 표시한 장면의 오답 사례 |
| 3 / sample-015 | 머리 숙임 no, 읽기·필기 no | 경량 머리 숙임 yes 오탐. Gemma는 두 항목을 yes로 오탐. 사용자의 사전 정답을 유지 |
| 4 / sample-016 | 휴대전화 yes, 머리 숙임 yes, 읽기·필기 no | Gemma 휴대전화는 일치, 머리 숙임 no 미탐·읽기 보류. 경량과 Smol은 휴대전화 보류 |

현재 고정 구현/사진4에서는 Gemma가 휴대전화와 여러 시각 행동을 더 구체적으로 답해 **후속 시각 관찰의 비교 기준 모델**로 사용할 근거가 생겼습니다. 3.43GB 파일과 준비 비용, 머리 숙임·읽기 오답을 함께 공개해야 합니다. Smol은 형식 성공에도 보류16/16축이어서 이 설정을 그대로 행동 판별에 채택할 근거가 없습니다. 경량은 사람 보임과 작은 파일의 기준 경로로 유지하되 현재 자세 규칙·휴대전화/읽기 범위를 실제 서비스 판별기로 취급하지 않습니다.

다음 개발 방향은 실제 태블릿에서 Gemma 적재·지연을 재고, 실제 웹캠 정답을 확보해 경량 전용 행동 분류와 필요한 때만 VLM을 쓰는 방식도 비교하는 것입니다. 자동 선택 기준·추론 주기·최소 기기·최종 모델/스택은 아직 결정하지 않습니다. 네 장/group2의 결과를 일반 정확도·집중도 점수·학생 서비스 적합성으로 확대하지 않습니다.

## 이전 준비 사진의 실행 비용

MacBook Pro M5 Pro, RAM 24GB, macOS 26.6.2, Chrome 154.0.0.0, 동일 브라우저·로컬 자산 서버·최종 production 빌드에서 측정했습니다. BuildID는 `ZfSQNB6szG-e6YW1_t8pj`, 실행 순서는 MediaPipe → SmolVLM → Gemma이며 한 모델씩 적재했습니다. 실제 모델 캐시 두 개를 삭제한 뒤 각 후보의 최초 준비·실행·해제·캐시 재준비를 기록했습니다. OS 여유 RAM·전력·온도·다른 작업의 부하는 정량 측정하지 않았습니다.

Stanford40의 원래 준비 사진 네 장을 같은 SHA·순서로 사용했습니다. 후보마다 워밍업 4회 후 같은 사진을 3회 반복하여 12회를 측정했습니다. 고유 사진은 후보별 네 장이고 반복 결과는 독립 사진이 아닙니다. 프로파일 `web-vision-v4`, 공통 질문 SHA-256 `95b93454015301a2c7c266f22bf51a8aa4e3fbbd20314840a34d283579ddf335`입니다.

| 방식 | 고정 모델·실행 경로 | 파일 합산 참고 | 성공/실패/미시작 | 추론 p50 / p95 | 캐시 빈 준비 / 캐시 있는 준비 |
| --- | --- | --- | --- | --- | --- |
| 경량 Vision | EfficientDet-Lite0 int8 + Pose Lite float16 · MediaPipe WASM/CPU | 약 23.87MB | 12 / 0 / 0 | 212.7 / 285.5ms | 337.3 / 387.2ms |
| 작은 이미지 언어모델 | SmolVLM-500M q4f16 · WebGPU | 약 391.00MB | 12 / 0 / 0 | 2,065.8 / 2,890.0ms | 2,867.0 / 1,091.1ms |
| 웹용 Gemma | Gemma 4 E2B q4f16 · WebGPU | 약 3.43GB | 12 / 0 / 0 | 1,304.8 / 4,307.0ms | 19,829.9 / 10,262.0ms |

지연은 전처리·후처리를 제외한 실제 모델 추론 구간입니다. p50/p95는 성공 12회의 `(N−1)×p` 선형 보간이며 워밍업을 제외합니다. 모든 후보의 워밍업도 각각 4/4 성공했습니다. 합계 48회의 실제 실행은 **형식·런타임 확인**이며 정확도나 태블릿 적합성 검증이 아닙니다. 이 작은 표본과 실행 순서로 일반 성능 우열을 확정하지 않습니다.

각 후보의 실행 16회는 cold 준비에 연결되어 있습니다. warm 재준비는 실행 0회이며 별도 준비 기록으로 남겼습니다. 전처리·후처리를 포함한 전체 파이프라인 p50/p95는 경량 213.8/286.6ms, SmolVLM 2,632.3/3,432.4ms, Gemma 1,330.2/4,360.5ms입니다.

SmolVLM cold 준비의 HTTP 응답 본문은 388,137,417bytes, Gemma는 3,428,364,474bytes였습니다. 두 VLM의 warm 준비에서도 각각 26,914,834bytes의 새 Worker 런타임 전송을 관측했습니다. 경량 cold/warm 전체 전송량은 Resource Timing 근거가 불완전하여 미측정입니다. 파일 합산 추정은 압축·캐시 복사·총 네트워크 전송·추론 RAM과 다릅니다. 로컬 자산 서버의 준비 시간을 인터넷 다운로드 시간으로 해석하지 않습니다. Gemma의 현 기본 로더는 이미지 분석에도 음성 인코더 파일을 적재합니다.

이전 개발 모드의 48회도 별도로 보존했습니다. 그 조건의 추론 p50/p95는 경량 68.8/75.4ms, SmolVLM 1,785.9/2,346.4ms, Gemma 1,218.7/1,530.0ms였습니다. 실행 순서·모드·시점이 달라 최종 production 측정과 합산하지 않으며, 두 기록만으로 지연 차이의 원인을 특정하지 않습니다.

공개 파일 revision은 SmolVLM `a7da5b986cb59b408707209984f360a5f4ad7e47`, Gemma `7c6d3d1d4092253ea241428e88312ab34bfa9c26`입니다. 실제 파일별 바이트·SHA, 준비 기록, 모델/런타임/dtype·질문 조건은 로컬 원본에 남깁니다. 출처는 [MediaPipe 객체 검출](https://developers.google.com/edge/mediapipe/solutions/vision/object_detector), [자세 추출](https://developers.google.com/edge/mediapipe/solutions/vision/pose_landmarker), [SmolVLM 모델](https://huggingface.co/HuggingFaceTB/SmolVLM-500M-Instruct), [Gemma ONNX 모델](https://huggingface.co/onnx-community/gemma-4-E2B-it-ONNX)입니다.

## 관찰 결과를 해석하는 범위

공통 네 축은 사람 보임·머리 숙임·휴대전화 상호작용·읽기/필기의 시각적 근거입니다. 내적 집중·이해도·잠듦·휴대전화 사용 목적은 판정하지 않습니다. no는 반대 상태의 시각 근거가 있을 때이며 검출 실패는 no가 아닙니다.

경량 방식의 읽기/필기는 미지원 unknown입니다. 자세 규칙은 보정 전 기하학적 proxy이고 휴대전화 물체만 보이면 상호작용을 확정하지 않습니다. VLM은 네 축을 생성하지만 실제 정답과 대조해야 하며 더 큰 모델의 형식 성공을 관찰 정확도로 해석하지 않습니다.

SmolVLM의 초기 무제약 `web-vision-v1/v2/v3` 실행은 같은 준비 사진에서 각각 4/4 형식 실패였습니다. 질문 수정 후에도 설명·질문 반복 등으로 엄격한 JSON 계약을 충족하지 못했습니다. 이 실패 기록을 보존한 뒤 두 VLM에 같은 `json-token-trie-v1` 제약을 적용했습니다. 81가지 yes/no/unknown 조합을 모두 허용하고 각 모델의 원래 허용 토큰 점수로 선택하며 숨은 재시도·사후 문장 보정·정답 참조는 없습니다. v4의 형식 성공은 이 **제약 생성 조건**의 결과입니다. 이전 무제약 결과와 합쳐서 성공률을 발표하지 않습니다.

이전 비용 측정에 쓴 공개 준비 사진은 부분 원본 행동 라벨만 있고 출력 전 사람의 네 축 정답 검토 기록은 0장입니다. 개발 중 확인한 사진과 기본 재현 manifest의 준비4는 품질 평가에서 제외합니다. 새 책상 사진4의 사전 사람 정답과 실제 품질은 위 별도 평가에만 적용합니다. 정답 없음과 사람이 불명확하다고 표시한 unknown은 다릅니다.

이 실행에서 SmolVLM은 네 사진 모두 네 축을 unknown으로 반환했습니다. 경량은 사람 보임을 세 사진에서 yes, 한 사진에서 unknown으로 반환했고 나머지 축은 모두 보류였습니다. Gemma는 구체적인 yes/no를 반환했습니다. 이것은 준비 사진의 출력 양상이며 Gemma 답변이 맞았다는 판정이나 모델의 일반 정확도 비교가 아닙니다. 작은 모델의 보류 성향과 Gemma의 단정 오류 가능성을 실제 웹캠 정답으로 확인해야 합니다.

## 새 평가 사진의 출처와 범위

사용자는 독서실 좌석의 태블릿 카메라와 비슷한 구도의 사진을 찾아 달라고 요청했고, 이번 작업의 사진 다운로드를 명시적으로 허용했습니다. Pexels 공식 무료 링크에서 원본 JPEG 네 장, 합계 8,256,574바이트를 확보했습니다. 출처·제공자·해시·해상도·구도 한계는 `.local/vision-photo-search/source-catalog.json`과 갤러리에 보존했습니다. 사진을 수정하거나 생성하지 않았습니다.

| 익명 ID | 사진에서 보이는 장면·출처 | 구도 한계·group |
| --- | --- | --- |
| sample-013 | [책과 필기 도구가 있는 책상 장면](https://www.pexels.com/photo/woman-preparing-for-exam-in-library-7516544/) | 낮은 정면/약간 비스듬한 구도; group-001 |
| sample-014 | [책상에서 옆을 보는 장면](https://www.pexels.com/photo/thoughtful-young-lady-looking-away-while-doing-assignment-in-classroom-7516380/) | 가까운 정면 세로 구도; group-001 |
| sample-015 | [책상에 기대는 장면](https://www.pexels.com/photo/tired-female-student-lying-on-book-in-library-3808080/) | 책상 높이 정면 구도; 눈이 보이며 잠듦 정답이 아님; group-002 |
| sample-016 | [휴대전화를 손에 든 장면](https://www.pexels.com/photo/content-student-with-smartphone-in-library-7516538/) | 정면 세로 구도이며 낮은 태블릿 카메라보다 높음; group-001 |

이 장면 설명은 사람의 네 축 정답이 아닙니다. 같은 인물/촬영 묶음으로 보이는 세 장은 보수적으로 `front-desk-group-001`, 나머지는 `front-desk-group-002`로 묶었습니다. 실제 독서실 칸막이·태블릿 전면 카메라 촬영은 확인하지 못했고 빈 촬영 범위·흐림·가림 표본도 없습니다. 고유 사진 4장/그룹 2개이므로 서비스 전체 정확도로 확대할 수 없습니다.

원래 승인된 스펙은 학원 표본이 없을 때 재현용 책상 사진의 비교를 허용합니다. 앞선 결과 기록의 “실제 독서실 표본이 완료 필수” 표현은 이 조항보다 강해 정정했습니다. 사용자의 직접 답변으로 **출력 전 사람 네 축 정답과 고정 group/split**을 확보했습니다. 실제 학원 사진 성능은 계속 미측정입니다. 공식 [Pexels 라이선스](https://www.pexels.com/license/)와 [약관](https://www.pexels.com/terms-of-service/)을 검토한 결과, 단건 확보한 네 장의 외부 전송 없는 로컬 일회 추론·품질 비교를 명시적으로 금지한 조항은 확인하지 못했습니다. 이 판단을 학습·대량 수집·사진 재배포 허용으로 확대하지 않습니다.

초기 미기입 후보 manifest `.local/vision-assets/front-desk-candidates-v1/dataset/manifest.json`과 추론0/사람정답0 당시의 입력 기록은 그대로 보존했습니다. 이번 고정 manifest는 `.local/vision-assets/front-desk-evaluation-v1/dataset/manifest.json`으로 준비4와 평가4를 함께 담고 원점 기준 imageUrl을 사용합니다. 평가4의 labelSource=human, 16축 모두 available/provenance=human_visual_label_before_output입니다. `.local/vision-evaluation/front-desk-v1/human-label-record.json`의 사용자 원문·사진 순서와 연결했습니다. 실제 production 입력8의 정답·사진 SHA와 준비/배치/실행0/0/0 화면을 먼저 보존한 뒤 새 평가를 시작했습니다. 기존 default/pending manifest·48회 비용 기록·프로파일·코드는 바꾸지 않았습니다.

후속 서비스 검증에는 이미 서버에 저장된 대표 웹캠 사진을 사용할 수 있습니다. 서버 주소·샘플 경로·접근 방법은 아직 받지 못했고 운영 API도 연결하지 않았습니다. 이번 재현용 비교 완료의 전제와 실제 서비스 사진 검증을 구분합니다.

1. 사용 가능한 원본 사진과 익명 group을 확보합니다. 실제 웹캠 각도·손/책/휴대전화·가림·빈 장면을 포함하고 장면 누락을 기록합니다.
2. 모델 출력을 보기 전에 사람이 네 축 정답을 표시하고 같은 학생·연속 프레임·유사 사진을 같은 split에 묶습니다.
3. 준비와 평가 사진을 분리합니다. 준비에서 프로파일을 정한 뒤 새 고정 평가셋을 같은 기기·순서로 세 모델에 실행합니다.
4. 실제 N, 축별 정답 가용성, 보류·미지원·실패·취소·미시작을 분모에 남깁니다. 1회차 품질과 2·3회차 보조 결과를 구분합니다.

학생 사진은 로컬 파일 선택/로컬 manifest로 읽고 브라우저에서 추론합니다. 모델 파일을 받는 HTTP 요청과 사진 입력은 다른 흐름입니다. 기본 내보내기는 사진·원래 파일명·학생 식별자·원시 생성문을 제외합니다. 현재 사진 확보는 비교 실험의 입력 준비이며 운영 서비스 구조나 저장 정책을 결정하지 않습니다.

## 발표 구성안

| 순서 | 설명·시연 | 지금 사용할 근거 | 남은 근거 |
| --- | --- | --- | --- |
| 1 | 학생 웹캠 장면의 관찰과 로컬 연산 목적 | 사용자 요구·공통 네 축·웹 우선·재현용 후보4 | 실제 서비스 구도 표본은 후속 검증 |
| 2 | 세 방식·선택 다운로드·한 모델 적재 | 후보 화면·공개 파일 크기·실제 image inference | 태블릿/브라우저 범위 |
| 3 | 같은 사진 실행·보류·미지원·중지 | 주 품질4장, 읽기 오탐·휴대전화 일치·보류·실제 취소 분모 | 실제 off-tab/고유복귀·세 모델 리허설·전체 독립 검증/최종 리뷰 통과 |
| 4 | 비용과 관찰 품질을 함께 비교 | 사람 정답16축·평가36회, 축별 coverage/일치·혼동표와 같은 평가 사진의 지연 | 실제 웹캠 장면·학생 태블릿 비용 |
| 5 | 다음 실험과 결정 | Gemma 비교 기준·경량 전용 분류/필요시 VLM 후속 제안 | 운영 최소 기기·모델·최종 스택 선정 |

발표에서는 “웹 로컬 이미지 추론은 세 방식 모두 가능했다. 이번 고정 사진4에서는 Gemma의 답변 범위가 넓었지만 오답과 큰 파일 비용도 확인했다. 경량과 Smol의 보류/미지원은 분모에 남겼고, 실제 웹캠·태블릿에서 다음 검증을 한다”로 설명합니다. 최종 채택은 실제 웹캠 품질과 학생 태블릿 측정을 함께 본 뒤 결정합니다.

## 로컬 근거와 검증 상태

- 새 고정 평가: `.local/vision-evaluation/front-desk-v1/three-models-actual.json/.csv`, `three-models-actual.dom.txt`, `three-models-summary.json/.md`; 8입력/6batch/3prepare/48actual 중 평가36회. 출력 전 `input-before-output.json/.png`, 사람 원문·protocol·사전 verifier/reviewer 보고서와 모델별 checkpoint도 같은 폴더에 있습니다. 독립 verifier가 raw JSON·CSV66개 data record·결과 DOM384셀/비교48셀·CLI의 전 회차 품질/분모와 네 지연 구간을 대조해 통과했습니다. `verifier-output/independent-summary.json`과 보고서에 기록하며 실제 브라우저 실행은 부모, 자료의 독립 계산은 verifier가 수행했습니다.
- 최종 production 실제 기록: `.local/vision-browser/three-models-v4-production.json` SHA-256 `c7d195a45e2363e1ffabbe90759e515b4c8eaff5c969a4ffa37327f924c8a427`; 같은 화면에서 읽은 `.csv`, 비교표 `.txt`, 화면 `.png`도 보존했습니다. 원시 사진은 포함하지 않는 익명 실행 기록이며 사진 파일·개별 결과는 Git 제외입니다.
- 최종 집계: `.local/vision-evaluation/three-models-v4-production-summary.json`과 `.md`; `scripts/vision/summarize.mjs`로 재현합니다. 이전 개발 기록 `three-models-v4-smoke.json`/`three-models-v4-summary.json`은 다른 조건으로 보존했습니다.
- 변경 조건: `.local/vision-evaluation/profile-tuning-v4.json`; v1~v3 실제 실패 기록도 `.local/vision-browser/`에 보존합니다.
- 최신 literal `pnpm check` attempt2는 exit 0입니다. 하네스20/20·frontend80/80·backend 실제 HTTP health1/1은 직접 실행했습니다. lint4/4·typecheck4/4·build3/3과 test의 의존 build는 동일 입력 Turbo 캐시를 재사용했습니다. 시작/끝 문서 검사 모두 36Markdown·164링크·4symlink·1SPEC·6WI·9보존파일을 통과했습니다. 이번 attempt1은 재현 안내의 이전 결과 앵커로 첫 docs 단계에서 exit1이었고, 링크·상태 설명을 고친 뒤 attempt2를 실행했습니다. 두 로그와 wrapper 결과를 `front-desk-v1/verifier-output/`에 보존합니다. 이전 로컬 포트 EPERM 실패도 별도 보존하며 로컬 검사 통과를 전체 AC/원격 CI 성공으로 확대하지 않습니다.
- 독립 검증 revision-8은 최종 코드 79파일 내용 해시 `e49da2a82b090eeea9b935b31c167fd0ca3e3439795668e19271e4b2be03adea`, frontend80/80·타입·린트·root gate·비교/CSV 내용·CLI alias 원본 보호·누락 정답 가용성 수정 대조를 통과했습니다. 최종 production48·cold/warm 준비6건·CSV65행 전체 payload/바이트·DOM48셀/PNG·독립 p50/p95·CLI 대조도 통과했습니다. 같은 코드와 결과 문서의 최종 로컬 reviewer 검토도 통과했고 재현 문서 오탈자 정정 해결을 확인했습니다. `.local/vision-final-reviewer/report.md`와 각 workitem에 기록합니다. 실제 PR 리뷰·전체 AC 완료는 아닙니다.
- 실제 production SmolVLM 중지에서는 예정12/시작1취소/미시작11을 보존했고 재준비 후 별도12회 성공도 확인했습니다. 세 후보의 전환·해제·단독 적재와 이전 실제 CSV 파일 저장을 확인했습니다. 새 Smol 워밍업과 Gemma 평가 진행 중 메모 입력값도 확인했으나 반응 시간을 계측하지는 않았습니다. 당시 실제 숨김/복귀·자동 file chooser는 아래 도구 제약으로 미확인이었습니다.
- 새 재현용 평가4의 사전 사람 정답16개와 실제 결과는 확보했습니다. 실제 독서실 표본·태블릿·총 RAM/GPU 메모리·장시간 배터리·발열·운영 API·원격 게시·배포는 미측정/미수행입니다.
- 이전 주평가 결과 문서6개의 영향 리뷰도 통과했습니다. `front-desk-v1/reviewer-output/report.md`에서 사람16답·사진4/group2·품질/비용/CSV·한계와 계약/AC/승인 본문 유지, Q-03의 이전 상태 문구 정정 해결을 확인했습니다. 이 통과는 실제 숨김/복귀나 WI06 정식 통합·리허설의 완료를 뜻하지 않습니다. 당시 실제 탭 전환 대기로 WI05blocked/WI06pending이었으며, 아래 최신 경계/정식리허설로 해당 대기는 해소했습니다.

이전 자동 조작 시도 당시 file chooser 파일 설정은 Chrome 확장의 file URL 권한이 없어 완료하지 못했습니다. native UI 제어도 사용할 수 없었습니다. 일반 사용자의 File API와 별개인 자동 조작 도구의 제약입니다. 실제 로컬 manifest 사진 입력은 완료했고, 파일 Blob decode/입력/잠금은 자동 테스트로 검증했습니다. CSV 다운로드 클릭 후 도구의 완료 이벤트는 timeout이었으나 후속 확인에서 Downloads의 실제 저장 파일과 현재 화면 CSV 원문이 전체 바이트까지 일치했습니다. 당시 새 탭 생성 API는 기존 탭을 실제 hidden으로 만들지 않아 그 시도는 미통과로 보존했고, 이후 별도 native off-tab 실제 동작을 확인했습니다.

새 후보 준비와 별개로 독립 verifier가 기존 production48 화면의 CSV 버튼을 1회 눌렀으나 15초 다운로드 이벤트가 timeout되었습니다. 이 관찰은 `.local/vision-goal-audit/resumed-01-boundaries/`에 보존합니다. 후속 부모 확인에서 `/Users/kjyook/Downloads/vision-runs (1).csv`의 325,122바이트·SHA-256 `a8eb6613b9c3f7ca7191be386c99574429556eca3ebe8d32f7601a93b785b86e`가 현재 화면의 CSV 원문과 정확히 일치했습니다. 65행의 4표본/6묶음/6준비/48실행 payload는 기존 비용 기록과 같고 experiment context의 모델 해제 상태 두 필드만 다릅니다. 입력 textarea의 CRLF→LF 정규화도 별도로 구분했습니다. 저장 파일·현재 DOM 원문·화면·대조 기록은 `.local/vision-goal-audit/resumed-02-csv-proof/`에 보존했습니다. 새 추론·다운로드 버튼 재클릭·기존 결과 덮어쓰기는 없습니다. 당시 native 서비스는 후속 1회 접근에서도 시작에 실패하여 실제 숨김/복귀는 미실행이었습니다.

새 사람 정답 평가48회의 CSV 버튼도 부모가 해제 후 1회 클릭했습니다. 완료 이벤트는 15초 timeout으로 보존했으나 실제 `/Users/kjyook/Downloads/vision-runs (2).csv` 312,780바이트·SHA-256 `b058cfb20b73fa6c6801d38f32ce3427df6536179639b1e897ee60db0e25e157`가 당시 DOM 원문과 보존 사본에 정확히 일치했습니다. 독립 verifier가 전체 바이트와 66개 data record(실험1/표본8/묶음6/준비3/실행48)를 대조해 통과했습니다. 해제 전 원본과 표본·묶음·준비·실행의 65개 모든 payload/컬럼/순서는 같고 실험 context의 currentPreparation/preparationState만 해제 상태로 달랐습니다. `csv-download-proof/`와 `verifier-output/csv-download-result.json`에 보존하며 버튼 재클릭·사진/메모/원시 생성문 포함은 없습니다.

이번 평가 후 새 탭 생성·ctrl+Tab·로컬 홈 링크 Meta+Shift 클릭으로 실제 문서 visibility를 읽었으나 모두 visible 상태였습니다. 새 탭은 닫았고 성공으로 계산하지 않았습니다. native Chrome 앱 제어 서비스도 시작에 실패했습니다. 시도 근거는 `front-desk-v1/visibility-attempts.json`에 보존했고 사용자에게 별도 실제 탭 전환 시험의 진행 가능 여부를 요청했습니다. 문서 속성 덮어쓰기나 합성 visibility 이벤트를 사용하지 않았습니다. 자동 file chooser 제어 성공과 물리 GPU 강제 유실 자체는 별도 AC가 아니며 실제 미관측으로 구분합니다.

현재 File 입력의 기본 보류는 미기입이므로, 실제 사람 정답 평가에는 [manifest 기준](../setup/web-vision-lab.md#로컬-manifest)을 채워 사용합니다. 기본 보류를 명시적으로 확정하는 화면 조작은 후속 UX 개선 항목입니다.

사용자의 목표 재개 후 준비 사진만 쓰는 Smol12회의 별도 실제 시험을 추가했습니다. 기존 비교48회(워밍업12+평가36)의 실행·묶음·준비·표본 payload는 유지했고, 추가12회는 `preparation` 구간으로 비교 화면에서도 평가 제외입니다. 새 탭 선택과 일반 로컬 가림 창은 실제 숨김 표시를 만들지 못했으므로 해당 경계를 통과로 바꾸지 않았습니다. 임시 창과 진단 서버는 종료했고 현재 Worker도 해제했습니다. `.local/vision-integration-final/visibility/`에 관찰·원문·보존 대조, `current-standby.json`과 `current-comparison.png`에 현재60회/7묶음/5준비 화면을 보존합니다. 최신 준비1건은 run0이며 primary 비용 비교에 합치지 않습니다.

브라우저 보안 정책은 Chrome 내부 검사 화면 접근을 거부했습니다. CUA 제어 규칙은 다른 컴퓨터 제어 기술을 사용자의 명시적 요청이 있을 때만 허용하므로, AppleScript로 실험 탭과 임시 로컬 탭을 전환하라는 지시 또는 직접 전환 중 선택을 요청했습니다. 이 시점에는 해당 응답이 없었으며 WI05의 실제 경계와 이후 WI06 정식 리허설·전체 AC가 남아 있었습니다. 로컬 자산 서버의 최신 실제 GET2건과 이전 GET/HEAD 로그, 사진 Blob→Worker 코드 경로는 보존했으나 새 브라우저 전체 Network trace로 표현하지 않습니다. 서비스 개요의 현재 결과 기록은 독립 영향 리뷰를 통과했고 문서 검사도 36Markdown/165링크로 통과했습니다.

2026-10-11 사용자의 “왜 블락이야. 승인. 목표재개해”를 앞선 AppleScript 탭 전환 요청에 대한 승인으로 확인했습니다. 같은 Chrome 창의 실험 탭과 임시 로컬 탭만 전환했고, 실제 활성 탭 ID도 대조했습니다. 추가 Smol 준비4×3회12회를 실행했으나 CUA의 공개 UI에는 숨김 표시가 없고 시도가 계속 진행되어 실제 hidden→visible 통과로 처리하지 않았습니다. 현재 익명 원문은72실행/8묶음/6준비이고 모델은 해제했습니다. 원래 평가36회/워밍업12회와 앞선 별도 준비12회는 보존하며 이번 준비12회도 primary 품질·지연에 합치지 않습니다. `visibility/native-before.json`, `native-after.json`, `native-hidden-running-01/02.json`, `native-attempt-parent-record.json`, `native-current-comparison.png`에 결과와 관찰 한계를 보존했고 임시 탭은 닫았습니다. 첫 관찰의147행은 모든 비교/결과 table 행이며 실제 실행 수가 아닙니다.

자동 승인 검토는 Chrome AppleScript의 JavaScript 명령으로 DOM/visibility를 읽는 별도 진단을 거부했습니다. 이유는 탭 전환 승인이 해당 DOM 접근을 명시적으로 포함하지 않고 CUA 제한을 우회한다는 것입니다. 이 진단은 실행되지 않았습니다. 원인 확인과 별도 로컬 검증 탭의 공개 입력·준비/실행/해제 조작에 한정한 구체적 스크립트를 준비해 추가 지시를 요청했으며 당시 답변 대기였습니다. 최신 직접 승인 뒤 native 공개 UI와 탭 전환으로 WI05 경계·독립 검증/리뷰를 완료하고 WI06 정식 리허설을 수행했습니다. 보안 설정은 바꾸지 않았으며 현재 전체 AC 독립 검증과 최종 리뷰를 모두 통과했습니다.

이후 승인된 탭 전환만 사용해, 임시 탭으로 전환한 동안 실험 탭을 CUA로 조회하지 않는 추가 시험을 수행했습니다. 45.0114초 실제 대기와 전후 활성 탭 ID 대조 중에도 준비12회가 완료됐고, off-start 기록 이후에만 신규 시도7건의 시작 시각이 있습니다. 문서의 실제 hidden 상태는 직접 관측하지 못했으므로 숨김 정지 통과나 원인 확정으로 처리하지 않습니다. `.local/vision-integration-final/visibility/no-observer/`의 protocol·전후 원문·시각·공개 UI·비교 PNG·parent 기록에 보존했습니다. 당시 84실행/9묶음/7준비·모델 해제/null이며, 기존 평가36회/워밍업12회와 별도 preparation36회를 분리합니다. 임시 탭은 닫았고 native JavaScript·합성 visibility·브라우저 설정 변경은0입니다. 당시 추가 DOM 권한 답변·WI05 실제 경계·WI06 정식 실행을 기다렸으며, 아래 최신 경계와 리허설에서 해당 대기를 해소했습니다.

## 정식 리허설과 실제 탭 경계

2026-10-11 WI05 로컬 verifier/reviewer PASS 뒤 부모가 WI06을 정식 배정했습니다. 같은 production 코드/고정v4·원본8/사람16답으로 새 Chrome155 탭에서 경량→Smol→Gemma를 각 평가4장1회씩 실행·해제했습니다. 총12actualok/3batch/3prepare·고유run12·최종disposed/null이고, 네축 관찰12개는 기존1회차와 같습니다. 이12회는 발표 재연이며 **Chrome154 주비교36회/지연N12에 합치지 않습니다.** 새워밍업0이므로 화면의N4 지연도 주비교표의N12와 다릅니다.

실제 off-tab 경계는 별도 Smol준비 배치의 native 활성탭 전환과 raw시각을 독립검증했습니다. 기록된43.389146초 동안 신규start0, 진행중처리는 유지하고 복귀 뒤고유12pair/중복0·해제를 확인했습니다. 첫2최소화/이전controlled-tab시도는 성공으로 바꾸지 않았습니다. directdocument.hidden/event시각·브라우저원인은 직접계측하지 않았고 합성visibility/ChromeJS/보안설정변경은0입니다. `verifier-output/native-boundary/`, `reviewer-output/native-boundary/`에 로컬PASS·한계를 보존합니다.

새 리허설의 실제 Downloads 파일은 JSON129495bytes·CSV96893bytes와 summaryJSON/Markdown의4개입니다. JSON은 공개원문바이트와, CSV는 공개textarea.textContent와 정확히 같습니다. CSV.value는 CRLF27개를LF로 정규화해 최초바이트비교가false였고, 원문실패를 보존한 뒤 내용/레코드·공개textContent를 대조했습니다. 파일 재클릭/모델재시도/제품수정은0입니다. Smol 준비/실행button대기의 도구deadline1건도 후속4/4완료와 구분해 보존했습니다. 두VLM running 중 메모입력값을 확인했으나 반응ms는 재지 않았습니다.

최신 자료는 `.local/vision-integration-final/rehearsal/`의 protocol·모델별 checkpoint·JSON/CSV/DOM·비교 PNG, `actual-downloads/`, parent-result·reader/wait 기록입니다. 원래 주평가·정답·모델·코드 79파일과 보호 자료 109개는 유지합니다. `verifier-output/final-wi06/report.md`의 전체 AC-01~12 독립 검증을 통과했습니다. 새 실제 실행 12건·실제 다운로드 4파일·CSV 27 data record·품질/지연/DOM 독립 대조와 현재 문서 검사(36 Markdown/163 내부 링크, exit0)를 직접 확인했습니다. 동일 코드의 이전 literal `pnpm check` 통과를 재사용했으며 새 full gate 실행으로 기록하지 않습니다. `reviewer-output/final-wi06/report.md`의 전체 AC 최종 독립 리뷰도 PASS이며, 완료를 막는 지적은 없습니다. 부모 /root는 2026-10-11 발표용 로컬 실험·리허설·보고 준비의 완료를 판정했습니다. 과거 경계 기록 두 문장에 ‘당시’를 붙여 시점을 분명히 했습니다. PR/develop/게시·배포는 별도 미수행이며 TODO는 PR 미게시로 reviewing을 유지합니다.
