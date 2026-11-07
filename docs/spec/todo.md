# 전체 작업 목록

## 공유 기준

| 항목 | 값 |
| --- | --- |
| 공유 TODO 위치·기준 브랜치 | 최초 게시 전 로컬 docs/spec/todo.md; 원격 develop 기준은 아직 없음 |
| 작업 배정 조율자 | 단일 부모 /root가 실행 배정·공유 문서 관리; 같은 workspace의 서브에이전트 수정 영역을 분리 |
| 최신 상태 확인·배정 공유 방법 | 현재 로컬 TODO와 각 WI의 인수인계 기록. 별도 부모의 예약·배정은 없으며 다중 세션 공유 위치는 첫 병렬 배정 전에 확정 |
| 승인된 계획 | [SPEC-001 v1](001-web-vision-comparison/spec.md)·WI-01~06; [사람 승인 기록](001-web-vision-comparison/spec.md#사람의-승인-기록) 2026-10-10 직접 완료 지시; [SPEC-002 v1](002-web-vision-candidates/spec.md)·WI-01~04 / [사용자 최신 웹 비교 승인](002-web-vision-candidates/spec.md#사람의-승인-기록); [SPEC-003 v1](003-supervisor-monitoring/spec.md)·WI-01~07 / [사용자 승인](003-supervisor-monitoring/spec.md#사람의-승인-기록) 2026-11-07 |
| 마지막 동기화 기준 | 2026-10-11 WI05 로컬 verifier/reviewer PASS(reviewing/PR미게시), WI06 정식 리허설12 actualok·실제 export4파일·전체 AC-01~12 독립 verifier/reviewer PASS·발표용 로컬 목표 완료, reviewing/PR 미게시. 주비교Chrome154/새Chrome155분리 / unborn HEAD / 원격게시없음; 2026-10-12 SPEC-002 source14/실제80·최종verifier/reviewerPASS·로컬비교완료 |

이번 배정은 승인된 로컬 웹 비교 실험입니다. 부모가 코드·계약 소유자와 각 담당을 아래에 기록합니다. 원격 base가 없는 미게시 상태에서 선행의 실제 로컬 산출물·검증·리뷰를 확보한 후 다음 로컬 작업을 진행하고, PR 게시/리뷰·develop 반영은 별도로 미수행 기록합니다. 기능 done을 허위로 만들지 않습니다. 브랜치·병합은 [워크플로우](../agent/workflow.md#브랜치와-병합)를 따르고 Git 문서를 동시 작업 잠금으로 취급하지 않습니다.

## 작업 선택 기준

사람이 승인한 버전·미배정·착수 선행 산출물이 확보된 WI를 선택합니다. 번호는 우선순위입니다. 계약/fixture로 병렬 착수하더라도 실제 연결 검증은 완료 전 통합 조건으로 유지합니다. 조율자는 중복 배정·공유 파일·병합 차례를 확인합니다. 상세는 [워크플로우](../agent/workflow.md#2-작업-선택과-병렬-착수)를 따릅니다.

실제 단계는 아래에 기록합니다. 착수 선행의 코드·검증·리뷰 산출물을 확보하고, 독립 어댑터의 번호를 새로운 선행 조건으로 삼지 않습니다. docs 검사나 계획 리뷰 통과를 모델 구현 완료로 기록하지 않습니다. 필수 실제 연결·검증·PR 리뷰를 충족한 기술적 done과 develop 병합 여부를 구분합니다.

## 작업 선택 목록

| 우선순위 | 스펙·버전 / workitem 링크 | 담당 사람 / 부모 세션·배정 근거 | 착수 선행 workitem·산출물 | 완료 전 통합 의존성 | 상태 | 구현·검증·리뷰 결과 링크 | PR·develop 반영 | 코드·문서 공유 위치와 확보 상태 | 차단 사유·재개 단계 / 다음 행동 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | SPEC-001 v1 / [SPEC-001-WI-01](001-web-vision-comparison/workitem/wi-01.md) | 부모 /root; WI-01 구현 담당 vision_common / 2026-10-10 사용자 승인 확인·중복 배정 없음 | 없음; v1 승인·bootstrap 코드 확보 | 없음; 후속 어댑터 종단 간 검증은 WI-06 | reviewing | [결과](001-web-vision-comparison/workitem/wi-01.md#구현-결과); 공통 revision-6·입력 revision-8 확보; 최신 frontend80/80·pnpm check; production48/6준비/CSV65행·화면 독립 대조 통과 | [PR 기록](001-web-vision-comparison/workitem/wi-01.md#pr-기록); 미생성·미반영 | 공통 계약/UI·Worker·정답 이력·사전 human manifest 확보; 구현/독립 보존 manifest | 독립 verifier 통과; 최종 로컬 reviewer 통과; 실제 경계 통합은 WI-05, PR 미수행 
| 2 | SPEC-001 v1 / [SPEC-001-WI-02](001-web-vision-comparison/workitem/wi-02.md) | 부모 /root 직접 구현 / 2026-10-11 조율·중복 배정 없음 | SPEC-001-WI-01; 공통 계약·fixture·모델 수명주기·측정 기반 | 없음; 실제 경량 추론은 이 WI 개별 검증에 포함 | reviewing | [결과](001-web-vision-comparison/workitem/wi-02.md#구현-결과); MediaPipe 실제 준비4 × (warmup1+repeat3) 16ok·규칙 경계·pnpm check | [PR 기록](001-web-vision-comparison/workitem/wi-02.md#pr-기록); 미생성·미반영 | pinned 두 모델/규칙·actual export; 준비4만 사용, 학생 품질 미측정 | 최종 로컬 reviewer 통과; 독서실 구도·가림/빈장면·자세 보정은 추가 자료 필요 
| 3 | SPEC-001 v1 / [SPEC-001-WI-03](001-web-vision-comparison/workitem/wi-03.md) | 부모 /root; small_vlm_implementer / 2026-10-11 조율·중복 배정 없음 | SPEC-001-WI-01; 공통 계약·fixture·모델 수명주기·측정 기반 | 없음; 실제 SmolVLM 추론은 이 WI 개별 검증에 포함 | reviewing | [결과](001-web-vision-comparison/workitem/wi-03.md#구현-결과); Smol v4 실제16ok; v1~v3 각4invalid 보존·공통 grammar12건·pnpm check | [PR 기록](001-web-vision-comparison/workitem/wi-03.md#pr-기록); 미생성·미반영 | pinned 이미지 q4f16·actual export; v4 네 축 모두 unknown | 최종 로컬 reviewer 통과; 형식 성공과 관찰 유용성 구분, 고정 학생 평가 대기 
| 4 | SPEC-001 v1 / [SPEC-001-WI-04](001-web-vision-comparison/workitem/wi-04.md) | 부모 /root; gemma_implementer / 2026-10-11 조율·중복 배정 없음 | SPEC-001-WI-01; 공통 계약·fixture·모델 수명주기·측정 기반 | 없음; 실제 Gemma 이미지 추론은 이 WI 개별 검증에 포함 | reviewing | [결과](001-web-vision-comparison/workitem/wi-04.md#구현-결과); Gemma v4 실제16ok·image/audio 네 세션 확인·pnpm check | [PR 기록](001-web-vision-comparison/workitem/wi-04.md#pr-기록); 미생성·미반영 | pinned 이미지 q4f16·실제 파일/비용·actual export; RAM/태블릿 미측정 | 최종 로컬 reviewer 통과; 실제 전환/해제·coldwarm 재준비 확인; 학생 정답/기기 추가 검증 
| 5 | SPEC-001 v1 / [SPEC-001-WI-05](001-web-vision-comparison/workitem/wi-05.md) | 부모 /root 데이터·실측; verifier·reviewer 최신 반환 확보 / 2026-10-11 조율·중복 배정 없음 | SPEC-001-WI-01; 평가/측정 계약·데이터 fixture·출력 형식 | SPEC-001-WI-02·SPEC-001-WI-03·SPEC-001-WI-04; 세 실제 어댑터의 동일환경 실측 | reviewing | [결과](001-web-vision-comparison/workitem/wi-05.md#검증-결과); 주평가/품질/저장/gate와 새native-boundary 독립 verifier/reviewer 로컬PASS | [PR 기록](001-web-vision-comparison/workitem/wi-05.md#pr-기록); 미생성·미반영 | 준비4 워밍업 전용·평가4/group2·사람16축 고정, 전 모델 같은 v4·평가12/12ok | 로컬 선행 충족. 경계 Chrome155/주 평가Chrome154 분리; 태블릿·학원 성능 미측정, PR 미게시 |
| 6 | SPEC-001 v1 / [SPEC-001-WI-06](001-web-vision-comparison/workitem/wi-06.md) | 부모 /root 정식 실행 / 2026-10-11 WI05 로컬 선행PASS·중복배정없음 | SPEC-001-WI-05; 세 실제 모델의 비교 결과·정답·조건·실패 기록 | 없음; WI-01~04 산출물은 WI-05를 통해 확보 | reviewing | [결과](001-web-vision-comparison/workitem/wi-06.md#구현-결과); 정식리허설12actualok/3batch/3prepare·JSON/CSV/요약실제저장4파일·대표사례/발표순서 | [PR 기록](001-web-vision-comparison/workitem/wi-06.md#pr-기록); 미생성·미반영 | source79동일·고정8원본/사람16답/모델v4, 부모 actual로그/PNG·comparison_verifier 전체12AC PASS·final_comparison_reviewer 최종 PASS/필수 부족·차단 지적 없음 | 전체 AC verifier/reviewer PASS, 로컬 비교·발표 준비 완료/사용자 보고. PR 미게시/태블릿·운영 미측정 |
| 7 | SPEC-002 v1 / [SPEC-002-WI-01](002-web-vision-candidates/workitem/wi-01.md) | 부모 /root / /root / 최신 사용자 웹 비교 요청·초안 리뷰PASS 후 확정 배정 | 없음; 사용자 요청 범위와 기존 런타임/입력 실물 확보 | 없음; 후속 실제 모델 종단 간 확인은 WI-04 | reviewing | [결과](002-web-vision-candidates/workitem/wi-01.md#구현-결과); 실제80·단위42·사전독립감사PASS, 최종verifier/reviewerPASS·로컬비교완료 | [PR](002-web-vision-candidates/workitem/wi-01.md#pr-기록); 미생성·미반영 | source14/고정profile/실제80·export확보 | 로컬 비교·결과 보고 완료; PR미게시·기술적done 아님 |
| 8 | SPEC-002 v1 / [SPEC-002-WI-02](002-web-vision-candidates/workitem/wi-02.md) | qwen_candidate_preflight에서 부모 배정 후 implementer / /root / 최신 사용자 웹 비교 요청·초안 리뷰PASS 후 확정 배정 | 없음; 위 공통 interface와 fixture로 병렬 착수 | SPEC-002-WI-01의 실제 Worker/UI와 연결 | reviewing | [결과](002-web-vision-candidates/workitem/wi-02.md#구현-결과); 실제80·단위42·사전독립감사PASS, 최종verifier/reviewerPASS·로컬비교완료 | [PR](002-web-vision-candidates/workitem/wi-02.md#pr-기록); 미생성·미반영 | source14/고정profile/실제80·export확보 | 로컬 비교·결과 보고 완료; PR미게시·기술적done 아님 |
| 9 | SPEC-002 v1 / [SPEC-002-WI-03](002-web-vision-candidates/workitem/wi-03.md) | yolo_candidate_preflight에서 부모 배정 후 implementer / /root / 최신 사용자 웹 비교 요청·초안 리뷰PASS 후 확정 배정 | 없음; 위 공통 interface와 fixture로 병렬 착수 | SPEC-002-WI-01의 실제 Worker/UI와 연결 | reviewing | [결과](002-web-vision-candidates/workitem/wi-03.md#구현-결과); 실제80·단위42·사전독립감사PASS, 최종verifier/reviewerPASS·로컬비교완료 | [PR](002-web-vision-candidates/workitem/wi-03.md#pr-기록); 미생성·미반영 | source14/고정profile/실제80·export확보 | 로컬 비교·결과 보고 완료; PR미게시·기술적done 아님 |
| 10 | SPEC-002 v1 / [SPEC-002-WI-04](002-web-vision-candidates/workitem/wi-04.md) | 부모 /root 실제 브라우저 실행; 독립 verifier/reviewer 별도 배정 / /root / 최신 사용자 실행 요청·초안 리뷰 후 배정 | SPEC-002-WI-01, SPEC-002-WI-02, SPEC-002-WI-03 실제 로컬 module/검증 산출물 확보; PR 미게시 별도 | 없음; 이 작업이 최종 전체 실제 통합 담당 | reviewing | [결과](002-web-vision-candidates/workitem/wi-04.md#구현-결과); 실제80·단위42·사전독립감사PASS, 최종verifier/reviewerPASS·로컬비교완료 | [PR](002-web-vision-candidates/workitem/wi-04.md#pr-기록); 미생성·미반영 | source14/고정profile/실제80·export확보 | 로컬 비교·결과 보고 완료; PR미게시·기술적done 아님 |
| 11 | SPEC-003 v1 / [SPEC-003-WI-01](003-supervisor-monitoring/workitem/wi-01.md) | 사용자 / Claude(Cowork) 부모 세션; 역할별 배정 없음 | 없음 | 없음 | verifying | [WI-01 구현·검증·리뷰](003-supervisor-monitoring/workitem/wi-01.md#구현-결과) | 미생성·미병합 | `codex/supervisor-dashboard` / 승인 전 사전 구현 있음(커밋 4394af4 + 2026-11-07 미커밋 수정) | 차단 없음 / 조율자가 독립 verifier 배정 → reviewer |
| 12 | SPEC-003 v1 / [SPEC-003-WI-02](003-supervisor-monitoring/workitem/wi-02.md) | 사용자 / Claude(Cowork) 부모 세션; 역할별 배정 없음 | 없음 | 없음 | verifying | [WI-02 구현·검증·리뷰](003-supervisor-monitoring/workitem/wi-02.md#구현-결과) | 미생성·미병합 | `codex/supervisor-dashboard` / 승인 전 사전 구현 있음(커밋 4394af4 + 2026-11-07 미커밋 수정) | 차단 없음 / 조율자가 독립 verifier 배정 → reviewer |
| 13 | SPEC-003 v1 / [SPEC-003-WI-03](003-supervisor-monitoring/workitem/wi-03.md) | 사용자 / Claude(Cowork) 부모 세션; 역할별 배정 없음 | SPEC-003-WI-01, SPEC-003-WI-02 | 없음 | verifying | [WI-03 구현·검증·리뷰](003-supervisor-monitoring/workitem/wi-03.md#구현-결과) | 미생성·미병합 | `codex/supervisor-dashboard` / 승인 전 사전 구현 있음(커밋 4394af4 + 2026-11-07 미커밋 수정) | 차단 없음 / 조율자가 독립 verifier 배정 → reviewer |
| 14 | SPEC-003 v1 / [SPEC-003-WI-04](003-supervisor-monitoring/workitem/wi-04.md) | 사용자 / Claude(Cowork) 부모 세션; 역할별 배정 없음 | SPEC-003-WI-02 | SPEC-003-WI-03 | verifying | [WI-04 구현·검증·리뷰](003-supervisor-monitoring/workitem/wi-04.md#구현-결과) | 미생성·미병합 | `codex/supervisor-dashboard` / 승인 전 사전 구현 있음(커밋 4394af4 + 2026-11-07 미커밋 수정) | 차단 없음 / 조율자가 독립 verifier 배정 → reviewer |
| 15 | SPEC-003 v1 / [SPEC-003-WI-05](003-supervisor-monitoring/workitem/wi-05.md) | 사용자 / Claude(Cowork) 부모 세션; 역할별 배정 없음 | 없음 | SPEC-003-WI-03 | verifying | [WI-05 구현·검증·리뷰](003-supervisor-monitoring/workitem/wi-05.md#구현-결과) | 미생성·미병합 | `codex/supervisor-dashboard` / 승인 전 사전 구현 있음(커밋 4394af4 + 2026-11-07 미커밋 수정) | 차단 없음 / 조율자가 독립 verifier 배정 → reviewer |
| 16 | SPEC-003 v1 / [SPEC-003-WI-06](003-supervisor-monitoring/workitem/wi-06.md) | 사용자 / Claude(Cowork) 부모 세션; 역할별 배정 없음 | 없음 | SPEC-003-WI-04 | verifying | [WI-06 구현·검증·리뷰](003-supervisor-monitoring/workitem/wi-06.md#구현-결과) | 미생성·미병합 | `codex/supervisor-dashboard` / 승인 전 사전 구현 있음(커밋 4394af4 + 2026-11-07 미커밋 수정) | 차단 없음 / 조율자가 독립 verifier 배정 → reviewer |
| 17 | SPEC-003 v1 / [SPEC-003-WI-07](003-supervisor-monitoring/workitem/wi-07.md) | 사용자 / Claude(Cowork) 부모 세션; 역할별 배정 없음 | SPEC-003-WI-03, SPEC-003-WI-04, SPEC-003-WI-05, SPEC-003-WI-06 | 없음 | pending | [WI-07 구현·검증·리뷰](003-supervisor-monitoring/workitem/wi-07.md#구현-결과) | 미생성·미병합 | `codex/supervisor-dashboard` / 미착수 | 차단 없음 / WI-03~06 검증 후 실제 연결 전체 검증 |

의존성 상세와 개별 완료 조건은 각 WI가 원본입니다. `없음`은 추가 workitem 의존성이 없다는 뜻이며 스펙 승인·배정·개별 실제 검증을 생략하지 않습니다. 이번 로컬 환경/하네스 준비 결과는 [bootstrap](../reports/bootstrap.md)에서 별도로 관리합니다.

## 필수 순차 구간과 병렬 예시

로컬 구현의 필수 순서는 WI-01 공통 기반 → WI-02·03·04 개별 어댑터 → WI-05 실제 비교 완료 → WI-06 통합·발표·전체 검증입니다. WI-05의 데이터 준비는 WI-01 이후 WI-02·03·04와 병렬로 착수할 수 있습니다. 실제 사진 추론·정답 대조·cold/warm 측정을 fixture 성공으로 대신하지 않습니다.

공통 화면·계약·패키지 설정·lockfile은 WI-01 담당 및 부모가 한 수정 소유자로 조율합니다. 세 어댑터는 각 폴더에서 병렬 개발하고 공통 파일 수정이 필요하면 요청 후 통합합니다. 개발 병렬화와 실제 벤치마크 순차 실행을 구분합니다. 2026-10-10 사용자의 직접 완료 지시를 확인한 부모가 실행을 배정합니다.

## 의존성·우선순위·담당 변경 기록

| 일시 | 변경 전후·이유 | 사용자 지시 또는 담당 변경 합의 | 영향받는 작업·다음 행동 |
| --- | --- | --- | --- |
| 2026-10-10 | 모노레포 하네스와 빈 TODO 초기화 | 프로젝트 초기 세팅 직접 요청 | 사업 기능 계획은 미착수 |
| 2026-10-10 | 발표용 3개 웹 방식 비교 계획과 6개 WI·필수 의존성 추가 | 사용자의 ‘3개를 개발해서 비교…계획…환경은 전부 우선 웹’ 요청 | SPEC-001 v1 draft; 모든 WI pending·실행 미배정·사람 승인 미기록 |
| 2026-10-10 | SPEC-001 v1 승인 확인·WI-01 로컬 실행 배정; PR/develop 미수행 구분 | 사용자 “위 작업을 완료해서 나에게 요약 보고하는게 너의 목표야. 목표를 완수하도록” | 모든 AC 유지, 공통 계약·UI 먼저 구현하고 독립 검증/리뷰 후 어댑터 연결 |
| 2026-10-11 | WI-01 revision-3 로컬 검증/리뷰 확보 후 WI-02·03·04·05 배정 | 동일 승인 v1 범위; 조율자 /root, 실제 파일 소유 분리 | WI-02 직접·WI-03 small_vlm_implementer·WI-04 gemma_implementer·WI-05 부모; 실측은 순차 |
| 2026-10-11 | WI-05 데이터/실측과 순수 집계 모듈 소유를 분리; 사진 입력 이력·교체·취소 분모 경계 보완 | 사용자 독서실 웹캠 사진 설명 반영; 기존 v1 평가/분모 계약 유지, 조율자 /root | 부모 실제 실행; vision_common 입력 경계 수정 후 별도 evaluation 모듈 배정. 공개 사진을 학생 서비스 정확도로 해석하지 않음 |
| 2026-10-11 | 공통 입력 revision-8·세 실제 모델 v4/48회와 집계 확보; WI-01~04 verifying, WI-05 사람 평가 자료 blocked, WI-06 pending 유지 | 기존 승인 v1·동일 질문/관찰 계약. 공개 개발 사진은 최종 품질 제외; 내부 JSON 제약 영향 리뷰상 재승인 대상 아님 | 부모 비교 UI/보고 구조 사전 준비; 전체 pnpm check 통과. 최종 독립 검증/리뷰·프로덕션 경계 확인, 실제 웹캠 정답 확보 후 품질 평가 |
| 2026-10-11 | 최종 production48과 cold/warm 준비6건·익명 CSV65행·DOM48셀의 독립 대조 통과; WI01~04 reviewing으로 전이 | 동일 승인 v1/코드79파일 동결; verifier revision8 반환 후 harness_reviewer 최종 검토 배정 | WI05 사람 평가 자료 blocked/WI06 pending 유지. PR/develop/게시 미수행, 실제 숨김·file chooser·download 저장은 미확인 |
| 2026-10-11 | 최종 로컬 코드/결과 문서 reviewer 통과; Gemma revision·테스트 파일명 재현 오탈자 정정 해결 확인 | 승인 v1/코드79파일 동일, 새 승인·제품 재검사 불필요. File 기본 보류 UI(P3)는 유효 사람 manifest 사용 안내와 후속 개선으로 기록 | WI01~04 reviewing은 PR 미게시 대기; WI05blocked/WI06pending과 전체 미완료 유지. 실제 독서실 서버 표본/사람 정답 확보 후 재개 |
| 2026-10-11 | 새 Pexels 책상 후보4/group2 확보·해시/입력 확인; 사람 정답0·새 추론0. 실제 학원 사진 필수라는 이전 결과 해석 정정 | 사용자 태블릿 구도 사진 검색·이번 작업 다운로드 직접 허용. 독립 범위 리뷰가 원래 v1 재현용 책상 사진 허용 확인; 버전·AC·사전 사람 정답 조건 유지 | WI05 사람 정답 대기/WI06pending. 고정 v4·기존 준비4 워밍업과 새4 평가 분리; 서비스 구도·태블릿 성능은 미측정 |
| 2026-10-11 | 기존 production48 CSV의 실제 Downloads 파일·현재 화면 원문 325,122바이트 일치 확인; 이벤트 timeout과 실제 저장을 구분 | 동일 v1/코드·모델·정답·기존48 결과 유지. 4표본/6묶음/6준비/48실행 payload 동일; context의 최종 해제 상태만 구분 | CSV 저장 미확인 해소. 새 후보 사전 사람 정답·고정 평가·실제 숨김/복귀는 대기; WI05blocked/WI06pending 유지 |
| 2026-10-11 | 사용자 사진1~4의 실제 네 축 답변16개 확보·출력 전 human manifest/원본SHA/group 고정; WI05blocked→verifying | 본 대화의 직접 예/아니오 답변; 동일 승인v1/프로파일v4/기존 코드와 비용 기록 유지 | 부모 실제 실험 재개, bootstrap_verifier 입력 독립 검증. WI06은 선행 실제 평가 확보 전 pending |
| 2026-10-11 | 사전 입력 독립 검증/영향 리뷰 통과 뒤 경량→Smol→Gemma 새 평가4×3회씩 성공. 새48=warmup12+evaluation36, 준비3·배치6, 모델별 실패/취소/미시작0 | 동일 v1/v4·코드79·원본/정답/split 고정 유지. 별도 후보 출력에 따른 재튜닝 없음 | WI05verifying: bootstrap_verifier 새 출력 수치 대조, 실제 숨김/복귀는 직접 전환 요청 대기. WI06pending은 최종 선행 확보 전 유지 |
| 2026-10-11 | 새48 raw/CSV66개 data record/DOM384셀·비교48셀/CLI의 전 회차 품질·분모·네 지연 구간 및 실제 Downloads CSV312,780바이트 보존 대조 통과. 최신 literal pnpm check attempt2 exit0 | 동일 v1/코드79·보호 자료109개 유지. 첫 docs 앵커 실패·이벤트 timeout은 보존; fresh harness20/frontend80/backendHTTP1·lint/typecheck/build 캐시 재사용을 구분 | WI05verifying 최신 영향 리뷰 배정·실제 숨김/복귀 직접 전환 요청 대기. WI06pending 유지; 전체 AC/원격 CI/PR 완료 아님 |
| 2026-10-11 | 최신 결과 문서6개 영향 리뷰 통과·Q03 이전 정답 대기 P3 정정 해결 확인. WI05 verifying→blocked(실제 숨김/복귀 직접 관찰), WI06 pending 유지 | 부모가 현재 자동 제어의 visible→visible/네이티브 서비스 실패 근거와 미응답인 실제 탭 전환 요청을 확인. 계약·AC·승인·원본/프로파일/모델 유지 | 직접 전환 가능 응답 후 준비 사진의 별도 실제 경계 시험→검증/리뷰→WI06 정식 통합·리허설·전체 AC. 전체 목표 완료로 표시하지 않음 |
| 2026-10-11 | 사용자 목표 재개 후 별도 Smol 준비12actual 성공·기존48 payload 보존, 실제 숨김 표시는 여전히 미관측. WI05blocked/WI06pending 유지 | CUA 외 UI 기술은 명시적 요청이 필요해 AppleScript로 실험/임시 탭만 전환하는 지시 또는 직접 전환 선택을 질문; 아직 미응답. 새 테스트를 기존 품질/지연에 합치지 않음 | `.local/vision-integration-final/`에 관찰/대기 checkpoint·리허설 사전 계획 보존, 전체 AC 준비 감사 진행. 제어 방법 확인 후 실제 경계→독립 검증/리뷰→WI06 정식 실행 |
| 2026-10-11 | 사용자의 탭 전환 승인 후 같은 Chrome 창에서 실제 전환·활성 ID 대조 성공, 별도 Smol preparation12회 추가. UI 숨김 미관측으로 WI05blocked/WI06pending 유지 | 사용자 “왜 블락이야. 승인. 목표재개해”. 새12는 primary48/평가36에서 제외. JavaScript DOM 진단은 자동 승인 검토가 별도 권한/CUA 우회 사유로 거부해 실행0 | 현재72/8묶음/6준비·모델 해제·임시 탭 종료·비교 화면/보완 기록 보존. 새 원문 좁은 독립 감사 배정; 로컬 DOM 읽기·시험 화면 조작의 추가 지시 질문 대기. 실제 경계 후 WI06 정식 실행 |
| 2026-10-11 | 승인된 탭 전환 동안 main CUA 조회0·실제45.0114초 대기 후에도 별도 Smol 준비12actual 완료. 실제 숨김 정지 미확인으로 WI05blocked/WI06pending 유지 | 기존 탭 전환 승인 범위, native JavaScript·설정 변경·합성 visibility0. 추가 DOM 질문은 답변 대기 | `visibility/no-observer/`에 전후72→84/9묶음/7준비·실행 시각·해제/null·임시 탭 종료 보존. 원래 평가36과 추가 준비36을 분리; 좁은 독립 감사 후 실제 경계→WI06 |
| 2026-10-11 | WI05 실제 off-tab 신규start0/43.389146초·고유복귀·dispose와 독립 verifier/reviewer PASS 확보, WI05blocked→reviewing·WI06pending→implementing 정식 배정 | 최신 사용자 승인·기존 승인v1/모델/원본/정답/계약/AC/의존성 유지; 부모 /root 조율 | 새 Chrome155 리허설12회는 기존 Chrome154 주 평가36/비용에 합치지 않고 전체 AC·독립 리뷰 후 로컬 완료 보고. PR/develop 미수행 |
| 2026-10-11 | WI05 로컬선행PASS 후 WI06정식배정·새탭8입력/0추론→3후보순차4평가/해제·총12actualok/관찰재현/실제파일4저장, implementing→verifying | 기존승인v1·원본/정답/모델/계약/AC/의존성 유지. Chrome155 새리허설을Chrome154 주비교36과분리; 부모 /root | comparison_verifier 전체AC배정, 이후final_comparison_reviewer·부모비교보고. productsource/Git/게시변경0 |
| 2026-10-11 | SPEC-002 WI01~03 병렬 구현 실물/42단위PASS→WI04실제80·export/최종해제·사전독립감사PASS 확보, WI01~04 verifying으로 갱신 | 사용자 최신 사전학습두모델 웹비교 승인v1, /root 단일조율·source14/정답 불변 | 최종전체verifier·결과영향reviewer·로컬보고; PR/develop미게시 별도 |
| 2026-10-12 | SPEC-002 실제80/CSV80×19·품질/속도/bytes·전체source/원문·승인계획 독립대조·42단위/문서43/213 PASS, WI01~04 reviewing | v1 범위·AC·승인·source14/모델/사진/raw 불변 | final_comparison_reviewer 결과·문서 영향검토→부모 로컬완료/PR미게시 구분 |
| 2026-10-12 | SPEC-002 전체AC01~08 최종 로컬reviewer PASS·필수0, 실제80/42단위·독립검증 및 보고 확보로 로컬 비교 완료 | 승인v1/계획·AC·source14/profile2/사진·원문80·기존결과 불변; 부모가 P3 표 형식과 준비 초기 취소 한계를 기록 | WI01~04 reviewing은 PR미게시 대기; 기술적done/운영채택 아님. 최종 마감 diff·해시·문서 검사 및 좁은 리뷰 근거 보존 |
| 2026-11-07 | SPEC-003 v1(감독관 실시간 모니터링)·WI-01~07 추가, 전 항목 blocked | 사용자 2026-11-07 요청 "Supervisor SPEC 및 Workitems 등록과 승인 절차 보완". 승인 기록 없음 → needs-approval, 사전 구현물은 승인 기준 완료로 보지 않음 | SPEC-003 v1 승인 또는 수정 지시 후 상태·배정 갱신 |
| 2026-11-07 | SPEC-003 v1 사용자 승인 기록, WI-01~06 blocked→verifying(사전 구현·자체 테스트 53건 통과, 독립 검증 대기), WI-07 blocked→pending | 사용자 답변 "2.승인"(범위·임계값 승인 질문에 대한 답) | 조율자가 verifier·reviewer 배정; 커밋은 사용자가 완료 후 직접 |

## 추가 두 후보 웹 실험 배정

사용자 2026-10-11 두 후보 진행 요청과 재학습 제외 답변을 [SPEC-002 v1](002-web-vision-candidates/spec.md)에 기록합니다. 초안 영향 리뷰 PASS 뒤 최신 직접 요청을 승인 v1로 기록했습니다. WI-01 부모 공통, WI-02 Qwen 담당, WI-03 YOLO 담당의 독립 구현을 확보한 뒤 WI-04 실제80을 수행했습니다. 현재 WI01~04의 최종 독립 verifier/reviewer는 PASS이며 승인된 로컬 비교·보고를 완료했습니다. reviewing은 PR미게시 대기이고 기술적 done은 아닙니다. 기존 SPEC-001 행·단계·결과는 보존합니다.

## 감독관 실시간 모니터링 배정

[SPEC-003 v1](003-supervisor-monitoring/spec.md)은 2026-11-07 사용자 승인([사람의 승인 기록](003-supervisor-monitoring/spec.md#사람의-승인-기록))을 받았습니다. 구현은 승인보다 먼저 이루어졌으므로(커밋 `4394af4` + 2026-11-07 미커밋 수정) WI-01~06 은 verifying(독립 검증 대기), 마지막 통합 WI-07 은 pending 입니다. 자체 테스트 통과를 독립 검증·리뷰나 done 으로 기록하지 않습니다.
