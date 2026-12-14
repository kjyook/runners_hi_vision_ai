# 보고서 목록

실제 수행한 실험·학습·기반 설정의 결과를 모읍니다. 실행 방법은 [setup](../README.md), 현재 규칙은 [공동 작업 지침](../agent/README.md), 승인 기준은 [스펙](../spec/README.md)이 원본입니다.

## 먼저 볼 결과

| 문서 | 범위 |
| --- | --- |
| [종료 보고 발행의 128건 상한 최종 인수인계](end-report-count-cap-handoff.md) | 건수 상한의 기능 시험, 128명 최종 전후 실측과 공유 스레드 지연 |
| [학습 종료 보고서 발행 결과 인수인계](end-report-drain-handoff.md) · [이전 실험](end-report-publish-results.md) | 발행 함수의 역할, 128명 변경 전후 실측, 만료 정리 지연과 병합 보류 근거 |
| [삭제 도중 교사 확인 조회의 실행 계획이 바뀌는 조건](facility-retention-plan-switch-results.md) | 대량 적재 후 실행 계획·통계, 일별 만료 시나리오, 수정 조회의 삭제 묶음 크기 비교 |
| [만료 보고 수에 따른 삭제 배치 비용](facility-retention-scaling-results.md) | 규모별 정리·발행 시간, 교사 확인 조인의 실행 계획과 SQL 변경 전후 비교 |
| [15분 관찰 접수 한도 비교](study-interval-limit-results.md) | 한도 80·160에서 학생의 재시도 대기, 서버 작업 대기, 보고 발행, 동일 본문 재제출 결과 |
| [사진 열람 SSE와 대기 단말 재알림](photo-relay-sse-results.md) | Chrome 표시 시간, 256대 유휴 비용, 동시 전송 자리 반환 시 재알림 전후와 연결 복구 |
| [보관 배치와 동시 관찰 수신 부하](study-service-load-results.md) | 4,200건 보관 묶음 비교, 64·128·256명 503과 동일 제출 재시도 및 저장 확인 |
| [서버 보관 배치의 학습관별 선점](facility-retention-results.md) | SPEC-031의 동시 삭제, 연결 중단·재선점, 고정 기한의 잔여 확인 및 워커 수별 측정 |
| [등록 기기 권한 진행](device-registration-results.md) | SPEC-008 v3 WI-01 기기provider·공통108/helper12/migration2/wire4 PASS·추가HTTP 및 통합 진행, 전체근거Java/서비스/운영 미완료 |
| [학생 명부·담당 배정 진행](service-roster-results.md) | SPEC-006 v1 WI-03 source-v4·실MySQL/Vite/Chrome·최종 독립검증/리뷰PASS·V01/C01/R1해결. 새Node172·불변Java758 유지·운영/PR 후속 |
| [계정 인증·현재 권한·Vite 접속](service-auth-results.md) | SPEC-006 v1 WI-02 source-v2·실제 Spring/MySQL/Vite·전체901검사·Chrome 역할/회수, R1 수정/기존DB업그레이드 PASS·독립 검증/최종 리뷰 PASS·운영/전체 서비스/게시 미완료 |
| [학생 주기 촬영·로컬 원본](student-study-capture-results.md) | SPEC-007 v3 WI-02 source-v3 자체107/독립13/전체416 PASS·Chrome 실제 폴더/인덱스/두 탭 잠금. 로컬 리뷰 PASS, 실제 하드웨어/Vite 통합 후속 |
| [학생 학습 세션·상태 화면](student-study-session-results.md) | SPEC-007 v3 WI-01 source-v2 자체77/독립88+인증27/전체294 PASS·Chrome 가상 학생 네 전환 확인·최종 로컬 리뷰 PASS. 실제 인증/촬영/전체 통합 미완료 |
| [선택 근거 사진 요청·저장](evidence-acquisition-results.md) | SPEC-008 v3 WI-01 source-v4 실제 로컬 파일/SQLite/HTTP·C01/R1~R3 해결·자체92/독립69/전체309 PASS·최종 로컬 리뷰 PASS. 학생기기/운영 미연결 |
| [일일 보고 문장·발행·조회](report-publication-results.md) | SPEC-003 v6 WI-03 source-v2·자체60/독립14·전체375검사 PASS, 최종 로컬 리뷰 PASS. 실제 DB/인증/사진/운영 미연결 |
| [집중 참고·학습 관찰 공통 집계](study-aggregation-results.md) | SPEC-003 v6 WI-02 순수 집계 source-v6·R1~R7 해결·자체98/독립41·전체315검사 PASS, 최종 로컬 리뷰 PASS. 운영/전체 서비스 완료 아님 |
| [관찰·세션 계약과 수신 구현](observation-intake-contract-results.md) | SPEC-003 v6 WI-01 로컬 schema/port/fixture 독립 검증·리뷰 및 workspace217개 PASS. 실제 인증/DB/HTTP·전체 WI 완료는 남음 |
| [접속·역할·명부 계약 구현](service-access-contract-results.md) | SPEC-006 v1 WI-01 로컬 구현·독립 검증/리뷰·workspace 검사 PASS. 실제 인증/DB/UI·PR/배포 미수행 |
| [근거 확보·로컬 자동 정리 설계 수정](evidence-acquisition-retention-design-results.md) | HTML v3.1·근거 선정 시 서버 요청/선택 사진 보관·기기 기본 7일 후 자동 정리 확정. 제품 구현/실제 삭제 미실행 |
| [촬영별 집계·학생 기기 원본 설계 수정](local-evidence-design-results.md) | HTML v2·대표 칸 제거·학생 기기 원본/서버 라벨·선택 근거 요청. 5개 서비스 스펙·18 WI 정합성, 제품 구현/실기기 검증 아님 |
| [별도 학습 관찰 분류기 예비 결과](focus-observation-pilot-results.md) | 실제 사진 없이 합성 연구 재개·새192장 생성·개발1616장 학습/결합. 고정 후보 새64장 known 판독16→26/32·unknown32/32, 보정미달·작은분모·기존개발 unknown1건 회귀. A278개/192장 회귀·12 OOF fold·5보고 감사; 새 후보 Chrome·실사용 미완료 |
| [v15 한쪽 손 가림·읽기 행동 보정](efficientnet-robustness-v15-results.md) | 재학습712장 요청12건 교정·기존 정답2,717개 유지. 별도 새64장 전화 보류 누락15→10·과보류1→0·읽기50/56→52/56; 읽기 오탐2건 개선, 실제 읽기 누락4건 유지 |
| [v14 전화·읽기 보류 개선](efficientnet-robustness-v14-results.md) | 재학습648장의 보류 누락1→0·과보류2→0·기존 정답2,497개 유지. 별도 새64장 읽기49/56→51/56·과보류3→0·보류 누락12→11; 보류 해제 후 읽기 오답1건 |
| [v13 머리·손/팔 보류 개선](efficientnet-robustness-v13-results.md) | 재학습에 편입한584장의 보류 누락5→0·과보류3→0, 기존 정답2,266개 유지. 별도 새64장 과보류10→2·머리37/47→45/47, 보류 누락1은 동일 |
| [v12 엎드림·보류 오류 교정](efficientnet-robustness-v12-results.md) | 재학습에 편입한520장의 엎드림 오탐2→0·보류 누락4→0, 기존 정답2,026개 유지. 별도 새64장 엎드림39/40→40/40·보류 누락16→5·과보류3 유지 |
| [v11 읽기·엎드림·보류 재학습](efficientnet-robustness-v11-results.md) | 과거456장 v10 개별 정답 손실0; 새64장 읽기54/56→55/56·보류 누락12→4건·과보류0. 새 엎드림46/46 동률, 이전 엎드림 오탐은 미개선 |
| [v10 기존 정답 보호·읽기·보류 개선](efficientnet-robustness-v10-results.md) | 기존264장 개별 정답 손실0·남은 보류7→0; 선택에 사용한 이전64장 읽기41/48→45/48. 별도 새64장 읽기49/52로 v9 동률·엎드림1건 하락·필요한 보류51/52 |
| [v9 과도한 보류·crop 손실 개선](efficientnet-robustness-v9-results.md) | 전체 사진·독립 보류 재학습, 새64장 과보류36→0·이전64장14→3; 기존 추가 오답2·보류4가 남아 v7 유지 |
| [v8 촬영 조건 대응 실험](efficientnet-robustness-v8-results.md) | 모자·촬영 범위·배경 인물 새64장, crop/보류/추가 학습 비교, 기존264장 회귀와 웹 확인; 과한 보류로 v7 유지 |
| [Apple Vision 비교](apple-vision-comparison-results.md) | 기존264장에 Mac native 판독 실행·v7과 항목별 정답 수 비교·직접 지원과 대리 규칙 구분 |
| [v7 엎드림 추가 학습 결과](efficientnet-training-v7-results.md) | 엎드림47/48·기존4축264장 판정 보존·native/WASM/WebGPU 검증 |
| [v6 재개 학습 결과](efficientnet-training-v6-resume-results.md) | 네 출력 기준 모델의 추가 학습·새96장 비교·native/웹 검증 및 한계 |
| [모델 선정·학습 HTML 보고서](vision-ai-model-report.html) | 2026-10-13 작성 당시의 발표자료. v6 재개 결과는 포함하지 않는 시점 기록 |
| [공동 하네스와 문서 정비](shared-agent-harness.md) | Codex/Claude 설정과 단일 AGENTS 진입·문서 구조 검증 |

## 모델 비교와 학습 이력

| 순서 | 보고서 | 다룬 범위 |
| --- | --- | --- |
| 1 | [초기 웹 세 방식](web-vision-results.md) | 경량 검출·작은 VLM·웹용 Gemma 비교 |
| 2 | [합성 사진 추가 비교](web-vision-synthetic-results.md) | 초기 후보의 생성 이미지 평가 |
| 3 | [추가 두 후보](web-vision-candidates-results.md) | Qwen·YOLO의 웹 실행 결과 |
| 4 | [행동 분류기 비교](web-vision-classifier-results.md) | 공개 모델과 행동 분류기 구성 비교 |
| 5 | [분류기 후속 비교](web-vision-followup-results.md) | v2·v3 구조 및 검증 결과 |
| 6 | [EfficientNet v4](efficientnet-training-results.md) | 추가 학습과 분류 결과 |
| 7 | [EfficientNet v5](efficientnet-training-v5-results.md) | 최종 시험과 실제 웹 측정 |
| 8 | [EfficientNet v6 중단 기록](efficientnet-training-v6-results.md) | 재개 전 가중치·검증 결과 보존 |
| 9 | [EfficientNet v6 재개](efficientnet-training-v6-resume-results.md) | 후속 학습·비교·복구와 최종 실행 근거 |
| 10 | [EfficientNet v7 엎드림 추가](efficientnet-training-v7-results.md) | 새 출력 학습·새48장/과거216장 비교·기존4축 보존·실제 웹 실행 |
| 11 | [Apple Vision 내장 기능 비교](apple-vision-comparison-results.md) | 기존264장 판독·고정 규칙 기준 v7 비교·추가 학습 없음 |
| 12 | [EfficientNet v8 촬영 조건 대응](efficientnet-robustness-v8-results.md) | 합성192장 분리·새64장 최종 시험·관찰성 보류와 행동 학습·기존 성능 저하 확인·v7 기준 유지 |
| 13 | [EfficientNet v9 과보류·crop 손실 개선](efficientnet-robustness-v9-results.md) | 새 합성128장 분리·전체 사진 재학습·392장6방식과 WASM/WebGPU 비교; 필요한 보류 유지·일부 회귀가 남아 v7 기준 유지 |
| 14 | [EfficientNet v10 기존 정답 보호·읽기 보정](efficientnet-robustness-v10-results.md) | 새192장 분리·전체/중앙 특징 결합; 과거392장을 호환성 선택에 사용한 점을 공개하고 새64장으로 별도 평가. 기존 정답 보호·보류 개선, 새 읽기 v9 동률 |
| 15 | [EfficientNet v11 공간 특징·독립 보류 보강](efficientnet-robustness-v11-results.md) | 새224장 분리·과거456장 개별 정답 보호·별도 새64장 평가. 읽기1장과 보류 누락8건 개선, 이전 엎드림 오탐 미해결 |
| 16 | [EfficientNet v12 기존 오류 replay 재학습](efficientnet-robustness-v12-results.md) | 이전520장을 경사 학습에 넣은 점을 명시하고 기존 오류6개 교정·정답 보존 확인. 새 합성192장 분리와 별도 새64장 시험에서 엎드림1개·보류11개 개선, 보류 누락5개와 기존 과보류3개 잔존 |
| 17 | [EfficientNet v13 머리·손/팔 관찰성 분리](efficientnet-robustness-v13-results.md) | 이전584장 replay 경사 학습으로 보류8개 교정·정답2,266개 보존. 새 합성192장 분리, 별도 새64장 머리 보류8개 개선·기존 정답220개 유지; 전화 보류 누락1·읽기 과보류2 잔존 |
| 18 | [EfficientNet v14 전화·읽기 관찰성 보강](efficientnet-robustness-v14-results.md) | 이전648장 replay로 요청3건 교정·정답2,497개 보존. 새 합성192장 분리, 별도 새64장 읽기 정답2개 증가·과보류3→0·보류 누락12→11; 한쪽 손 독서11건 미개선·읽기 보류→오답1건 |
| 19 | [EfficientNet v15 한쪽 손 가림·읽기 행동 보정](efficientnet-robustness-v15-results.md) | 이전712장 replay로 전화 보류11건·읽기 오답28건 교정, 기존 정답2,717개 보존. 새 합성192장 분리, 별도 새64장 보류 누락15→10·과보류1→0·읽기50/56→52/56; 한쪽 손 개선3건이 한 가족에 집중, 실제 읽기 누락4건 잔존 |

설정 이력은 [최초 bootstrap](bootstrap.md)과 [공동 하네스 정비](shared-agent-harness.md)에 기록합니다. 보고서마다 입력·분모·unknown 제외·합성/실사진·실행 환경이 다르므로 수치를 합산한 통합 정확도로 만들지 않습니다.

## 경로 이동과 과거 근거

2026-10-14 문서 정리에서 `docs/setup/`에 있던 `*-results.md`, `bootstrap.md`, `shared-agent-harness.md`를 같은 파일명으로 이 폴더에 옮겼습니다. 기존 내부 링크와 현재 보고서 생성기의 기본 경로는 새 위치를 사용합니다. `docs/development-preparation.txt`는 `docs/handoff/development-preparation.txt`로 이동했습니다.

과거 명령·검증 JSON·HTML 내장 데이터의 source 경로·bytes·SHA는 작성 당시의 원문 스냅샷입니다. 경로 이동만으로 당시 해시를 다시 계산하거나 과거 검증 성공을 갱신하지 않습니다. HTML은 원문으로 연결하는 href만 새 위치로 고쳤고 내장 수치·차트·스냅샷 JSON은 유지했습니다. 과거 `.local/` 생성기·검증기는 이전 스냅샷용이므로 현재 구조의 검증기로 재사용하지 않습니다.

이동 대응·변경 전 파일·링크 변경 내역은 `.local/docs-restructure-2026-10-14/`에 보존합니다. 현재 문서 검사는 `pnpm docs:check`를 사용합니다.
