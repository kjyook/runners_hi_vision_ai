# SPEC-002: 추가 두 후보의 웹 로컬 Vision 비교

## 기본 정보

| 항목 | 값 |
| --- | --- |
| 스펙 ID | SPEC-002 |
| 요구사항 버전 | 1 |
| 승인 상태 | approved |
| 계획 담당 | 사용자 요청을 기록하는 부모 /root |
| 관련 서비스 문서·ADR | [서비스](../../service/overview.md), [기존 비교](../../reports/web-vision-results.md), [생성 사진 비교](../../reports/web-vision-synthetic-results.md) |
| 선행 스펙·workitem | SPEC-001 v1의 실제 로컬 코드/런타임/사진/검증 근거 확보. 기존 PR/develop 미게시를 새 실험 실행의 전제로 바꾸지 않음 |
| 기능 전체 검증 담당 workitem | SPEC-002-WI-04 |

## 목적과 범위

- 사용자 또는 시스템이 달성할 목적: 사전 학습된 Qwen3.5-0.8B와 YOLO26n 계열을 웹에서 실제 실행해 기존 세 후보에 추가할 비교 근거를 얻고 결과를 보고한다.
- 포함 범위: 고정 공개 모델/런타임 자산 확보, 별도 로컬 웹 실험 도구, Qwen 이미지 질문, YOLO26n 객체 및 YOLO26n-pose 자세 출력, 준비/평가 분리, JSON/CSV·지연·단독 적재/해제, 독립 검증/리뷰와 로컬 보고.
- 제외 범위: 미세조정·가중치 학습, 기존 학생 서비스/API 연동, 실제 학생 정확도·집중도, 태블릿 적합성 확정, 최종 모델/백엔드 선정, commit/push/PR/배포. 기존 SPEC-001 코드·관찰 계약·평가 원문은 보존한다.

## 동작과 계약

- 입력·전제 조건: 기존 준비4장, 사람 사전 정답 평가4장, 생성 사진8장 및 불변 참조 sidecar. 사진/기존 출력의 노출 이력을 유지하며 새 미노출 평가셋으로 부르지 않는다. 모델 프롬프트/전처리는 준비에서 정하고 평가 전에 버전/해시를 고정한다.
- 정상 흐름과 출력: 한 후보만 Worker에 적재 → 준비4 워밍업1회 → 기존 사람 평가4 및 생성8을 각각3회 → 익명 원문/비교/export → 해제 → 다음 후보. 기본 예정80actual=워밍업8+평가72. 반복은 고유 사진 수를 늘리지 않는다.
- 오류·경계 조건과 관찰 가능한 응답: load/runtime/parse/cancel/timeout을 보류와 구분해 기록하고 실패 시도를 보존한다. 숨은 추론 재시도/출력 수선/원문 덮어쓰기는 없다. 중지는 현재 Worker를 종료하고 미시작 분모를 유지한다.
- API·데이터·이벤트 계약의 원본: 새로운 독립 `experiments/web-vision-candidates/contract.mjs`와 실험 profile/manifest. 기존 `packages/contracts/src/vision.ts`의 세 adapter ID/스키마를 변경하지 않는다. 공통 네 축은 yes/no/unknown, 미지원은 unknown+unsupported. Qwen은 자유 생성의 원문을 로컬에 보존해 strict JSON 파싱 결과와 구분한다. YOLO는 COCO person/cell phone/book bbox 및 pose keypoint 원문을 별도 증거로 출력한다. 객체 존재를 휴대전화 상호작용·독서로 바꾸지 않으며 검증되지 않은 자세 임계 규칙을 발명하지 않는다.
- 상태·날짜·권한·외부 연동 제약: 모델 다운로드는 요청된 실행에 필요한 공개 고정 자산만 로컬에 저장. 사진은 로컬 브라우저 추론, 외부 AI API/업로드 없음. 원시 사진·개인 식별자·원시 생성문은 Git에 넣지 않는다. Qwen 및 YOLO det/pose 세션은 후보별 단독 사용하고 후보 사이 해제를 확인한다.
- fixture/mock으로 확인할 범위와 실제 연동이 필요한 범위: JSON/parser/전처리/출력 형상/분모·export/타이밍 유틸 경계는 단위 검증, 모델 inference·화면·다운로드는 실제 브라우저로 확인. CLI/Python 추론은 웹 성공의 대체 근거가 아니다.

## 미정 사항과 사용자 답변

| 질문 ID | 필요한 정보·선택지 | 관련 서비스 미정 ID | 질문·답변 근거 | 결론 또는 미정 | 구현 차단 범위 |
| --- | --- | --- | --- | --- | --- |
| Q-01 | 학습 또는 기존 가중치 비교 | 해당 없음 | 2026-10-11 사용자 질문 답변: 사전 학습된 두 모델을 웹에서 실행해 비교 시험 | 가중치 재학습 제외 | 없음 |
| Q-02 | 실제 학생 사진/태블릿 | 기존 서비스 미정 | 기존 요청과 결과 기록 | 확보되지 않았으며 이번 로컬 비교 범위에서 제외 | 없음 |
| Q-03 | 모델/출력 범위 | 해당 없음 | 앞선 Qwen3.5-0.8B·YOLO26n 계열 제안에 사용자 두 후보 진행 요청 | Qwen 네 관찰, YOLO 객체·자세; 미지원 행동은 보류 | 없음 |

## 기능 완료 조건

| ID | 입력·전제 | 관찰 가능한 기대 결과 | 검증 방법·필요 환경 | 담당 workitem |
| --- | --- | --- | --- | --- |
| AC-01 | 모델·런타임 원본 고정 | revision/URL/SHA/선택 파일 bytes·다운로드 실패와 실제 확보 기록 | 파일 무결성·공식 metadata 대조 | SPEC-002-WI-01, SPEC-002-WI-02, SPEC-002-WI-03 |
| AC-02 | 고정 입력·준비/사람/생성 분리 | 기존 PNG/JPG·사람 정답·생성 참조 불변, 노출 이력·분모 정확 | 독립 파일 hash/manifest·집계 대조 | SPEC-002-WI-01, SPEC-002-WI-04 |
| AC-03 | Qwen 준비 및 이미지 입력 | 실제 브라우저 image inference와 strict parser·원문·오류 분리; 성공/보류/오답 모두 정직하게 반환 | 실제 Chrome WebGPU 준비4·평가12×3 | SPEC-002-WI-02, SPEC-002-WI-04 |
| AC-04 | YOLO det/pose 준비 및 입력 | 실제 객체 bbox/score와 자세 keypoints, 지원/미지원 명시; phone 존재와 상호작용 구분 | 실제 브라우저 ONNX 두 그래프·평가12×3 | SPEC-002-WI-03, SPEC-002-WI-04 |
| AC-05 | 모델 수명주기와 중지 | 두 후보 동시 적재 없음; 종료/오류 상태와 미시작 포함; 최종 세션 해제 | 단위 경계+실제 준비/해제/후보전환 관찰 | SPEC-002-WI-01, SPEC-002-WI-04 |
| AC-06 | 실제 평가 결과 | 사람4의 품질과 생성8의 agent 참조를 분리, 첫 회차가 품질의 고유 표본·반복은 보조, 성공 평가 지연 N 명시 | raw·CSV·DOM·별도 계산 대조 | SPEC-002-WI-04 |
| AC-07 | 비교 보고/export | 실제 JSON/CSV·화면과 결과 보고, 파일 크기와 RAM 구분, 기존 결과 합산 없음 | 실제 다운로드 바이트·공개 UI·보고 영향 리뷰 | SPEC-002-WI-01, SPEC-002-WI-04 |
| AC-08 | 구현·검증·리뷰 완료 | 현재 source·실제 결과의 독립 verifier/reviewer 근거 확보 및 필수 지적 해결 | 필요한 단위/문서 검사와 실제 모델 검증; 로컬 완료/PR미게시 구분 | SPEC-002-WI-04 |

## workitem

상세 계획·결과의 원본은 개별 문서, 배정·상태의 원본은 [TODO](../todo.md)입니다.

### 개발 의존성과 병렬 범위

- 반드시 순차인 구간과 이유: 실험 contract/profile/manifest 고정 후 실제 평가, 두 후보 실제 반영 후 최종 계산/리뷰.
- 병렬 착수 가능한 작업: WI-01 공통 도구, WI-02 Qwen, WI-03 YOLO는 아래 공통 module interface로 병렬 구현 가능. 부모가 입력/fixture를 준비한다.
- 완료 전 실제 통합이 필요한 지점: WI-02/03은 WI-01 실행 화면·Worker와 연결돼야 하며 WI-04는 모든 실제 실행 원문을 확보한다.
- 공유 수정 영역·조율 사항: 부모만 contract/UI/server·package/lockfile·스펙/TODO를 수정. 모델별 module·fetch script는 각각 담당. 원래 app/모델·원문은 수정하지 않는다.

공통 module interface: `prepare({assetRoot,onProgress})` → metadata, `analyze({imageBlob,sampleId,profile})` → observations/capabilities/reasons/rawEvidence/localRawText/timings, `dispose()`. Worker는 부모가 책임지며 model module은 DOM을 사용하지 않는다. 자산 root는 같은 로컬 실험 서버의 경로이고 외부 API로 사진을 보내지 않는다. Qwen/YOLO 네 축 지원 범위는 실제 module metadata에 고정한다.

| workitem 문서 | 작업명 | 연결한 기능 완료 조건 |
| --- | --- | --- |
| [SPEC-002-WI-01](workitem/wi-01.md) | 격리된 웹 실행·입력·결과 계약 | AC-01, AC-02, AC-05, AC-07 |
| [SPEC-002-WI-02](workitem/wi-02.md) | Qwen3.5-0.8B 웹 이미지 추론 | AC-01, AC-03 |
| [SPEC-002-WI-03](workitem/wi-03.md) | YOLO26n 객체·자세 웹 추론 | AC-01, AC-04 |
| [SPEC-002-WI-04](workitem/wi-04.md) | 실제 통합 실행·독립 비교·보고 | AC-01~08 전체 |

## 기능 전체 완료 기록

- 마지막 통합 workitem과 검증·리뷰 결과 링크: [WI-04](workitem/wi-04.md#검증-결과), [결과 보고](../../reports/web-vision-candidates-results.md). verifier-final/report.md·result.json·coverage.json PASS_VERIFIER_STAGE 및 final-review/report.md·result.json PASS_LOCAL_FINAL_REVIEW, 필수 수정·차단0.
- 모든 workitem 완료 확인: WI01~04 실제 산출물·통합80·독립 verifier/reviewer PASS로 승인된 로컬 비교를 완료. TODO reviewing / PR미생성·미반영 / 기술적 done 아님.
- 기능 AC별 최종 충족 여부·남은 제한: AC01~08 로컬 PASS. 준비 manifest 조회 대기 중 취소 경계는 현재 source의 선택 P3 제한으로 보고에 기록하며 실제 실행중 취소 검증과 구분. 높은 정확도/실제학생/태블릿/최종모델/백엔드/게시 결정을 완료 조건으로 추가하지 않음.
- 부모 세션의 완료 판단·일시·공유 위치: 2026-10-12(KST) 사전 학습 두 후보의 웹 비교·로컬 결과 보고 완료로 판단. source14·프로파일2·원문80 불변, .local/vision-candidates-v1/final/·verifier-final/·final-review/ 및 위 보고. 마지막 상태·P3 기록 반영은 보관 diff와 별도 좁은 문서 확인으로 식별.

## 변경 영향과 승인

### 요구사항 변경 이력

| 요구사항 버전 | 변경 내용·이유 | 영향받는 스펙·workitem·계약 | reviewer 판단·필요 재검증 | 이전 승인으로 진행 가능한 범위 | 이전 승인 본문 참조 |
| --- | --- | --- | --- | --- | --- |
| 1 | 사용자 두 후보 추가 요청과 재학습 제외 답변의 실행 분해 | SPEC-002 WI-01~04, 격리된 로컬 실험 계약; SPEC-001 불변 | 2026-10-11 final_comparison_reviewer 초안 영향 리뷰 PASS; 실제 실행 검증은 별도 | 기존 SPEC-001 권한을 확대하지 않음 | 아래 최신 사용자 요청 원문 |

### 사람의 승인 기록

| 승인자 | 날짜 | 요구사항 버전 | 승인 대상 범위 | 실제 승인 근거 |
| --- | --- | --- | --- | --- |
| 사용자 | 2026-10-11 | 1 | 앞선 두 후보의 로컬 웹 실행/비교/보고와 이에 필요한 WI-01~04 내부 실행 분해 | “오케이 후보 2개 전부 학습 진행해봐. 진행해서 나에게 결과 보고하는걸 목표로 해.” 이후 질문 답변 “사전 학습된 두 모델을 웹에서 실행해 비교 시험”. 실제 재학습·제품 기능·원격 게시로 확대하지 않음 |

부모는 위 실제 요청과 범위 확인을 기록한다. 초안 영향 리뷰는 `.local/vision-candidates-v1/plan-review/result.json`의 PASS이며 추가 승인 질문·필수 차단이 없음을 확인했다. 이 계획은 기존 결과·미정을 바꾸지 않는 내부 실행 분해이며 새 사업 계약이나 사용자 비용·외부 데이터 업로드를 추가하지 않는다.
