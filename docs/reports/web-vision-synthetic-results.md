# 생성 이미지로 추가 비교한 웹 Vision 결과

2026-10-11 사용자의 “너가 이미지를 생성해서 테스트 해보는거로 하자” 요청으로, **독서실 태블릿 전면 카메라와 비슷한 생성 사진 8장을 세 후보에 각각 3회 실행했습니다. 추가 평가 72회와 준비 워밍업 12회가 모두 성공했습니다.** Gemma는 휴대전화 사용과 방치를 구분했지만 빈자리와 통화 장면도 읽기·필기 yes로 답했습니다. 경량은 사람·손에 든 휴대전화 일부를 관찰했고, 현재 SmolVLM 설정은 전 축을 보류했습니다.

이 기록은 [기존 사람 정답 비교](web-vision-results.md)에 더한 별도 실험입니다. **생성 사진·에이전트 예상값 대비 일치이며, 사람 정답 정확도·실제 학생 서비스 품질이 아닙니다.** 주평가와 이전 발표 리허설에 합산하지 않습니다. [SPEC-001 v1](../spec/001-web-vision-comparison/spec.md)의 모델·질문·규칙·완료 조건과 최종 제품 스택은 바꾸지 않았습니다.

## 이미지와 사전 예상값

내장 imagegen 도구로 가상의 동아시아 대학생과 빈자리 8장을 생성했습니다. 프롬프트에는 좌석 칸막이, 책상에서 약 20~25cm 높이의 태블릿 전면 카메라, 약 60cm 거리, 약간 위를 향한 정면 구도와 손·책·휴대전화의 가시성을 명시했습니다. 실제 태블릿 촬영 각도의 검증은 아닙니다. 모든 PNG는 1448×1086이고 합계 16,940,217bytes입니다. 원본 생성 파일을 바이트 변경 없이 프로젝트 안으로 복사했으며 crop·합성 편집·결과를 보고 다시 생성한 사진은 없습니다.

아래는 생성 의도가 아니라 출력 전에 픽셀을 확인하고 고정한 **에이전트 참조값**입니다. `humanReviewed=false`이고 테스트 모델에 전달하지 않았습니다. 입력 verifier가 8개 원본·복사본·SHA·픽셀을 독립 대조했습니다. ID는 `sample-synthetic-001`부터이며 아래에서는 뒷번호만 표시합니다.

| 번호 | 장면 | 사람 보임 | 머리 숙임 | 휴대전화 상호작용 | 읽기·필기 |
| --- | --- | --- | --- | --- | --- |
| 001 | 책에 필기 | yes | yes | no | yes |
| 002 | 책을 읽음 | yes | yes | no | yes |
| 003 | 책에서 시선을 떼고 옆을 봄 | yes | no | no | no |
| 004 | 팔에 머리를 기대고 있음 | yes | yes | no | no* |
| 005 | 휴대전화 문자 입력 | yes | yes | yes | no |
| 006 | 휴대전화를 귀에 대고 통화 | yes | no | yes | no |
| 007 | 휴대전화는 따로 놓고 독서 | yes | yes | no | yes |
| 008 | 책이 펼쳐진 빈자리 | no | unknown | no | no |

004는 눈이 일부 보이고 책 앞에 머리를 기대어 있어 수동 독서를 완전히 배제할 수 없습니다. 사전 verifier가 첫 모델 출력 전에 이 모호성을 지적했습니다. 고정 참조 no는 유지하고, 해당 읽기 축만 제외한 N7 보조 분석도 사전에 정했습니다. 잠듦이나 내적 집중 상태를 정답으로 삼지 않습니다. 빈자리의 머리 숙임은 보이는 머리가 없어 unknown입니다.

## 실행 조건과 집계 범위

기존 production BuildID `ZfSQNB6szG-e6YW1_t8pj`, 코드 79파일 내용 해시 `e49da2a82b090eeea9b935b31c167fd0ca3e3439795668e19271e4b2be03adea`, `web-vision-v4`, 질문 SHA `95b93454015301a2c7c266f22bf51a8aa4e3fbbd20314840a34d283579ddf335`를 유지했습니다. 경량→SmolVLM→Gemma 순서로 한 모델씩 적재·실행·해제했습니다. 기존과 같은 MacBook Pro M5 Pro 24GB의 Chrome155에서 로컬 모델 자산과 기존 캐시를 사용했습니다. 새 빌드·프로파일 조정·정답에 맞춘 튜닝·추론 재시도는 없습니다.

- 입력12장 = 기존 준비4 + 생성 평가8. 기존 준비 사진은 후보마다 워밍업1회만 사용했습니다.
- 모델당 워밍업4 + 평가8×3=24, 총84actual = 워밍업12 + 평가72. `source=actual`은 실제 추론이라는 뜻이며 생성 사진을 실제 학생 사진으로 만드는 표기가 아닙니다.
- 준비3건 모두 성공, 배치6개 모두 complete. 모델당 평가 예정/시도/성공24/24/24, 실패·시간 초과·취소·미시작 각각0. 최종 상태 disposed/currentPreparation=null입니다.
- 품질 참고값의 주 비교는 **1회차 고유 사진8장/보수적으로 묶은 생성 그룹1개**입니다. 2·3회차는 각각 같은 네 축·상태를 반환했고 모델마다 16/16쌍이 1회차와 같았습니다. 반복72회를 독립 사진72장으로 해석하지 않습니다.
- UI 입력은 모두 unlabelled, availability=false, provenance=null입니다. 사람 검토0장·제공 정답0/48축을 유지하며 공식 품질 집계는 `no_available_ground_truth`입니다. UI 정답 선택을 조작하지 않았습니다. 예상값은 별도 sidecar에만 보관했습니다.

## 사전 참조값 대비 일치

분모는 참조값 yes/no인 고유 사진 수입니다. 보류와 미지원을 분모에서 빼지 않습니다. 머리 숙임의 빈자리 unknown 1건은 별도이며 나머지7건을 사용합니다. 아래 수치는 사람이 평가한 정확도가 아닙니다.

| 후보 | 사람 보임 | 머리 숙임 | 휴대전화 상호작용 | 읽기·필기 |
| --- | --- | --- | --- | --- |
| 경량 Vision | 7/8 | 0/7 | 1/8 | 0/8 · 미지원 |
| SmolVLM-500M q4f16 | 0/8 | 0/7 | 0/8 | 0/8 |
| Gemma 4 E2B q4f16 | 7/8 | 7/7 | 7/8 | 3/8 |

yes/no coverage도 같은 분모로 각각 경량 **7/8·0/7·1/8·0/8**, Smol **0/8·0/7·0/8·0/8**, Gemma **7/8·7/7·7/8·8/8**입니다. 경량은 005 문자 입력의 휴대전화에만 yes를 답했고 나머지는 보류했습니다. 검출되지 않음과 no를 구분하므로 빈자리의 사람 보임도 unknown입니다. Smol은 1회차32/32축 모두 unknown이고 형식/런타임 실패는0입니다. 제약 생성 성공이 장면 관찰 성공을 뜻하지 않습니다.

Gemma는 001·002·007의 네 축이 참조와 같고, 005 문자·006 통화에 휴대전화 yes, 007 책상 위 휴대전화에 no를 답했습니다. 빈자리008의 사람·휴대전화는 unknown입니다. 머리 숙임 unknown은 세 후보 모두 빈자리에서 유지했습니다. **Gemma는 8장 전부 읽기·필기 yes**여서 옆을 보는003, 문자005, 통화006, 빈자리008에서도 이 답을 반환했습니다. 004의 모호한 참조를 제외해도 읽기 일치는 **3/7**, 경량과 Smol은 각각0/7입니다. 004만으로 실제 독서 오답을 확정하지 않습니다.

## 실행 비용

성공 evaluation N24/후보의 `(N−1)×p` 선형 보간이며 워밍업은 제외했습니다. 전체 파이프라인은 전처리·추론·후처리를 포함합니다. 준비는 기존 캐시 사용1건/후보입니다.

| 후보 | 파일 합산 참고 | 캐시 있는 준비 | 추론 p50 / p95 | 전체 파이프라인 p50 / p95 |
| --- | --- | --- | --- | --- |
| 경량 Vision | 약 23.87MB | 368.6ms | 248.8 / 265.2ms | 263.6 / 284.2ms |
| SmolVLM-500M q4f16 | 약 391.00MB | 2,713.9ms | 1,814.3 / 2,167.9ms | 2,267.2 / 2,729.2ms |
| Gemma 4 E2B q4f16 | 약 3.43GB | 5,779.7ms | 1,289.0 / 1,365.5ms | 1,339.9 / 1,423.4ms |

전처리 p50/p95는 경량14.4/17.8ms, Smol449.9/585.9ms, Gemma43.9/117.4ms입니다. 두 VLM의 준비 HTTP 본문은 각각26,914,834bytes의 새 Worker 런타임 전송이며 캐시된 모델 전체를 인터넷에서 받은 양이 아닙니다. 경량의 전체 준비 전송량은 미측정입니다. 파일 합산은 RAM이나 총 전송량이 아니며 실제 총 RAM/GPU peak·학생 태블릿·배터리·발열은 미측정입니다. 입력 해상도와 장면·브라우저 버전·시점이 기존 주평가와 달라 지연을 합치거나 차이의 원인을 확정하지 않습니다.

## 발표에서 설명할 결론

이번 생성 사진에서는 Gemma가 머리 자세와 휴대전화 상호작용을 더 구체적으로 답했습니다. 그러나 **책이 보이는 통화·빈자리에도 읽기 yes를 답한 결과는 그대로 집중 판별에 사용할 수 없다는 근거**입니다. 읽기·필기 축을 별도로 검증하고 사람 보임·손·휴대전화·머리의 시각적 단서와 함께 해석해야 합니다. “책이 보이면 공부 중”이라는 규칙은 채택하지 않습니다.

Gemma는 후속 관찰 비교의 기준 후보, 경량은 작은 파일·짧은 실행의 기준 경로로 유지할 근거가 있습니다. 현재 SmolVLM 제약 생성 설정의 행동 판별 채택 근거는 없습니다. 실제 서버 웹캠 사진의 사전 사람 정답과 학생 태블릿 적재·지연을 확인한 뒤 다음 모델·전용 경량 행동 분류·필요시 VLM 사용 방식을 비교합니다. 이번 실험은 모델 계열의 일반 우열·학생의 내적 집중도·최종 채택을 확정하지 않습니다.

## 재현과 근거

이미지·익명 실행 기록은 Git 제외 `.local/`에 보관합니다. 생성 원본은 사용자 generated_images 폴더에도 보존했습니다.

- 이미지: `.local/vision-assets/synthetic-study-room-v1/dataset/samples/synthetic-001.png`~`synthetic-008.png`. 갤러리: `.local/vision-synthetic-v1/generated-images.md`.
- 정확한 전체 프롬프트와 생성 모드: `.local/vision-synthetic-v1/generation-protocol.json`·`generation-receipts.json`; 내장 imagegen8회, 각1장, 투명 배경false.
- 출력 전 고정: `sealed-synthetic-reference.json` SHA `60631344dd392d47eb24aad40b62ac9f89e0fae7fc0c5495f7aaf4b83f5c4c61`, `analysis-plan.json`, `pre-model-ui-export.json`. 실패 manifest와 ID correction receipt도 보존합니다.
- 실행 원문: `.local/vision-synthetic-v1/three-models-actual.json/.csv`, 모델별 warmup/evaluation checkpoint, 공개 DOM84행·비교6행, `three-models-comparison.jpg`. JSON SHA `0795b26e3c188ee304d280662476b59afa2a29ad2d708a04a20a8cfd6823ef6c`.
- 실제 내보내기: `actual-downloads/`의 JSON·CSV·공식 summary JSON/Markdown4파일과 `download-receipt.json`. JSON과 공개 원문, CSV와 공개 textarea.textContent의 바이트가 같습니다.
- 공식 정답 없는 요약: `three-models-official-summary.json/.md`. 별도 참조값 계산: `analyze-reference.py`와 `synthetic-reference-summary.json`. 원문에 정답을 삽입하거나 수정하지 않았습니다.

`[Node경로] --experimental-transform-types scripts/vision/summarize.mjs .local/vision-synthetic-v1/three-models-actual.json --format json --output .local/vision-synthetic-v1/three-models-official-summary.json`로 공식 집계를 재현합니다. 참조값 비교는 `python3 .local/vision-synthetic-v1/analyze-reference.py`이며 출력 위치는 별도 JSON입니다. 실행 화면의 자산 주소를 `http://127.0.0.1:8765/synthetic-study-room-v1/`로 두고 표본을 가져온 뒤 **모델 주소를 `http://127.0.0.1:8765/`로 되돌리고** 준비4 워밍업1회/생성8 평가3회를 모델마다 실행합니다. 일반 서버 실행법은 [웹 실험 재현 안내](../setup/web-vision-lab.md)를 따릅니다.

이전 서버 종료로 첫 페이지는 연결 실패였고 동일 빌드를 다시 시작했습니다. 초기 manifest ID의 접두어 오류는 추론 전에 입력 ID만 고쳐 해결했습니다. 공개 큰 JSON 단건 읽기의 도구 잘림과 enabled/select/click 대기 deadline은 원문과 실패 기록을 보존해 모델 실패와 구분했습니다. 같은 공개 textarea를 나눠 읽고, 필요할 때 같은 탭의 문서화된 CUA AX 버튼을 사용했습니다. 숨은 모델 재시도·보안 설정 변경·native JavaScript·외부 컴퓨터 제어 기술은 사용하지 않았습니다.

입력·추가 실험 결과의 독립 검증과 최종 문서 영향 리뷰를 모두 통과했으며, 추가 실험의 로컬 비교·보고 준비를 완료했습니다. 변경하지 않은 코드의 이전 literal `pnpm check` 통과를 재사용하며 새 full gate로 표시하지 않습니다. 추가 실험의 로컬 결과 기록이며 commit·push·PR·배포는 수행하지 않았습니다.
