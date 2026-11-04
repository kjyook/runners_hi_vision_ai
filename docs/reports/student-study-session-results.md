# 학생 학습 세션 명령·상태 화면 구현 결과

2026-11-03 KST. [SPEC-007 v3 WI-01](../spec/007-student-study-capture/workitem/wi-01.md)의 시작·일시정지·재개·종료 API, 로컬 SQLite 이력, 학생 상태 제어기와 화면을 구현했다. 실제 로그인/기기 등록 제공자는 fixture이며 서비스 전체 완료가 아니다. 사용자 전체 목표 10개 스펙·38개 WI를 유지한다.

## 현재 Java·MySQL·Vite 연결 진행

2026-11-04: 기존 TS source-v2 22파일을 보존하고 같은 `codex/student-study-session`에서 Spring/MySQL/Vite 연결 코드를 구현했다. 현재 포트는 별도 근거 폴더 `.local/student-study-java-2026-11-03/`의 source-v2 33파일(content SHA `5429d467b23a93e07e74906ef0c0f4998a4d37326bfb3328e477fa273bef85d6`)로 고정했다. 기존 TypeScript 서비스/controller 등20파일은 그대로이며 package script·index2파일만 공유 흐름을 합쳤다.

Java 전이·중복/이력 원장 V6·현재 인증/기기 제공자 소비·본문/전체 요청 timeout과 전용 bounded executor를 구현했다. Vite host는 기존 controller를 사용하며 로그인/학생/기기·환경·lease를 함께 확인한다. 실제 사진·모델·라벨 전송 본체는 소유 WI에서 후속 연결한다.

| 현재 검사 | 관찰한 결과·제한 |
| --- | --- |
| Java 오프라인 | main/신규 tests/부모 migration direct javac, TS oracle128+직접3+본문fixture6+work budget3 =140사례 통과. 실제DB/HTTP 아님 |
| 프론트 | 193검사·lint/typecheck/Vite build 통과. 기존187개 유지·복구 회귀6개 추가 |
| 공통/부모 | 계약115·하네스31·TS backend build/lint·부모 script2 lint 통과. 이와 무관한 변경 없는 근거 유지 |
| 독립 부분 검증 | Java44클래스 컴파일·순수전이·TS wire7응답/4events/2sessions 확인. source-v2 V01 원재현 및별도경계7개로 국소해결 확인 |
| 실제 통합 | MySQL9·HTTP9·V5→V6업그레이드1 총19검사·다중async/Security/session·브라우저·전체Java/pnpm gate 미실행. 최종PASS 보류 |

독립 V-STUDY-01(P2)은 연결 응답을 놓친 뒤 정상 만료 view를 받아도 같은 requestId만 반복하던 문제다. scope/ID/revision/시각 검증을 통과한 만료·해제 응답은 확인 완료로 처리하고 다음 명시적 연결에서 새 요청 ID를 사용하도록 수정했다. 불확실·위조·역행 응답에는 원 ID를 유지한다. 같은 등록의 학습 pending/writer를 보존하며 새 기기에는 재귀속하지 않는다. source-v1 실패와 source-v2 원재현의 동일 기대값 통과를 각각 보존했다.

기준 데이터는 기존 TypeScript 실행에서 전이29·중복/전역ID5·입력94를 추출했다. 현재 artifact SHA는 `87145f9e4f0be66f52ce8bc45d7419ec36ee051368d502ce797138f200548488`이며 Node builtin 선언/import 정리 전후 입력·기대값128건이 동일하다. Java 결과로 기대값을 만들지 않았다.

실제 검사 요청은 자동 승인 검토의 두 차례 시간 초과로 프로세스 시작 전에 중단됐고 사용자 실행 확인은 대기 중이다. 다른 작업 공간으로 Docker/서버 검사를 우회하지 않았다. 의존성은 동일 lockfile의 기존 virtual store를 읽기 전용으로 참조하며 workspace 계약/출력은 별도다. 별도 복사 시 공간 부족이 발생했을 때 방금 만든 불완전 복사만 정리했다. 이 개발 환경의 결과를 깨끗한 새 설치/원격 CI 성공으로 기록하지 않는다.

다음 수신 연결은 `.local/observation-intake-java-2026-11-03/planning/`에 원본179파일 대조·권한/바인딩/자동시각/alias·격리 이력 합류 계획을 준비했다. 이 계획은 제품/DDL/승인 변경이나 실제 실행이 아니다.

아래 SQLite/HTTP/Chrome 결과는 이전 TypeScript source-v2의 당시 결과다. 새 Java/Vite 통합 성공과 구분한다.

## 구현한 동작

- 서버가 세션 ID·이벤트 ID·순서·시각을 정하고, 학생별 revision은 새 세션에서도 증가한다. 사진 유무나 모델 오류로 세션을 생성·삭제하지 않는다.
- 상태·이벤트·명령 처리 영수증을 한 SQLite transaction으로 저장한다. 중복 명령은 같은 처리를 반복하지 않으며, 과거 명령 재시도에는 원래 영수증과 현재 상태를 함께 반환한다.
- 동시에 시작한 탭은 하나만 성공한다. 일시정지/재개는 원래 기기·탭에서 수행한다. 원래 화면을 잃은 학생은 다른 등록 기기/탭에서 현재 revision으로 종료한 뒤 새 세션을 시작할 수 있다. 종료 이벤트의 학생·세션·기기 귀속은 원래 값을 유지한다.
- 학생 화면은 서버 확인 전에 학습 중으로 바꾸지 않는다. 응답 유실 시 같은 명령을 재시도하고, 늦은 응답·학생 전환·권한 해제·연결/가시성 중단으로 촬영 허용이 잘못 복구되지 않게 한다.
- 매 요청의 현재 인증·기기 권한을 확인하고, 비동기 처리 중 인증 만료/시각 역행을 commit 직전 재검사한다. 추가한 `revalidateServiceAccessTime`은 시간 경계 확인이며 현재 제공자 조회를 대신하지 않는다. 기존 `authorizeServiceAccess`의 동일 시각 조건은 그대로다.
- `POST /study/session/read`, `POST /study/session/commands`에 크기·동시 요청·시간 제한과 비공개 응답을 적용했다. 기본 `/study`는 실제 인증 연결 전 로그인 대기 화면이며 가상 계정 API를 자동 활성화하지 않는다.

## 검증과 수정

| 검증 | 관찰 결과 | 범위 |
| --- | --- | --- |
| 계약·서비스·SQLite·HTTP·클라이언트 연결 | 자체 43개 PASS | 계약7·서비스15·SQLite15·HTTP3·실제 클라이언트/HTTP3 |
| 학생 controller·transport | 자체 34개 PASS | controller26·transport8; 중복/응답 역순/학생 전환/전송 오류 |
| 전체 workspace | 294개 PASS, exit0 | harness31·contracts91·backend58·frontend114, lint/typecheck/build; 일부 캐시 재사용 |
| 실제 Chrome | 정상 네 전환 및 기본 로그인 대기 화면 확인 | 실제 패널→임시 same-origin bridge→HTTP→SQLite, 인증/기기만 가상 fixture |
| 독립 verifier | 88/88 + 기존 인증27/27 PASS, 필수0 | source-v2·V09~V11 원본 재현 기대값 유지 |
| 독립 reviewer | PASS_LOCAL_SCOPE, 필수 코드0·D1 해결 | source-v2·직접 HTTP 본문 중단 검사1건 정상 종료·기존 검증 근거 대조 |

독립 검증에서 V09~V11을 발견했다. 명령 종류·세션 상태·오류 사유에서 문자열로 강제 변환해 배열도 통과시키던 오류를 고쳤다. source-v2는 공통 계약과 계약 검사 2파일만 변경하며 전체 22파일을 다시 동결했다. 실제 브라우저 검증은 v1에서 수행했고 화면/서비스 소스는 v2와 동일하다. 정상 입력 연결과 엄격한 형식 검사는 v2 자동 검사로 다시 확인했다.

첫 전체 검사에서 새 worktree에 기존 보고서 참조 파일이 빠지고 사람 승인 행이 두 번째 표에 있어 문서 검사가 실패했다. 원본 203개 파일을 내용 그대로 확보하고 승인 행을 기존 표에 넣어 해결했다. v2 첫 검사에서는 삭제한 임시 브라우저 경로가 Next dev 생성 타입에 남아 실패했고, 종료한 시험 서버의 생성 캐시만 정리한 뒤 통과했다. 실패 로그도 보존했다. Next 개발 서버에서 보안 업데이트 안내가 출력됐다. 이번 WI에서 의존성 버전을 바꾸지 않았으며 운영 의존성 점검은 SPEC-010에서 별도로 수행한다.

## 근거와 인수인계

- 코드: `.local/worktrees/student-study-session/`, branch `codex/student-study-session`. 기존 HEAD `5509ce8d530b4aab514476c872c44d79c54d346f` 위 미커밋 산출물이며 원격 base fetch/PR/게시 전이다.
- 근거: `.local/student-study-session-2026-11-03/`. 변경 전 문서·baseline·선행 source-v3 11파일·source-v1/v2 22파일 사본/해시·실패/성공 로그를 보존한다.
- 최종 전체 검사: `workspace-check-v2-attempt2.log`. 사용한 도구는 bundled Node24.22.1·pnpm11.19.0, 실제 명령은 `pnpm_config_verify_deps_before_run=warn pnpm check`이며 PATH에 해당 runtime/toolchain을 지정했다.
- Chrome: `browser/result.json`, `ended.jpg`, `ended-ax.txt`, `default-ax.txt`와 시험용 임시 route 사본. 학생 원본/실제 계정은 사용하지 않았다. 임시 route는 제거했고 브라우저 탭과 두 소유 서버는 종료했다.

## 남은 범위

실제 인증·기기 등록·명부 제공자와 세션 이력의 공통 수신/집계 연결, 학생 카메라·탭 간 촬영 잠금·사용자 폴더·7일 자동 삭제·원본 요청 전달, 최종 학생 화면/교사 화면/운영·실기기 품질은 남는다. `captureBinding()`은 현재 확인한 세션의 귀속/허용 정보이며 실제 카메라 준비나 탭 간 촬영 잠금을 대체하지 않는다. 서버 session active는 클릭/명령 기록이고 지속 학습이나 집중의 증거가 아니다. 로컬 구현을 전체 WI의 실제 인증 통합·PR 완료로 표시하지 않는다.

최종 로컬 리뷰는 `review/report-v2.md`와 `summary-v2.json`에 보존한다. D1 초기 계획/미확보 문구를 실제 인수 근거로 정정했고 reviewer가 해결 확인했다. WI-01은 로컬 검증/리뷰 PASS의 reviewing이며 실제 인증 통합·PR 완료로 전이하지 않는다.
