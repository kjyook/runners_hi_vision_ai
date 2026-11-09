# SPEC-003: 감독관 실시간 모니터링(카메라 수신·비몰입 판정·기관별 대시보드)

## 기본 정보

| 항목 | 값 |
| --- | --- |
| 스펙 ID | SPEC-003 |
| 요구사항 버전 | 1 |
| 승인 상태 | approved |
| 계획 담당 | 부모 Claude(Cowork) 세션 — 사용자 요청을 기록하고 승인 요청안을 작성 |
| 관련 서비스 문서·ADR | [감독관 모니터링 아키텍처](../../service/supervisor-monitoring.md), [서비스 개요](../../service/overview.md#현재-구현-상태), [백엔드 규칙](../../agent/rules/backend.md), [프론트 규칙](../../agent/rules/frontend.md) |
| 선행 스펙·workitem | 없음. SPEC-001·SPEC-002 의 실험 코드·계약(`packages/contracts/src/vision.ts`)을 변경하지 않는다 |
| 기능 전체 검증 담당 workitem | SPEC-003-WI-07 |

> **v1 승인됨(2026-11-07).** 아래 동작·계약은 저장소에 구현된 내용을 그대로 기술한 v1 본문이며, 사용자가 이 범위와 임계값으로 승인했습니다([사람의 승인 기록](#사람의-승인-기록)). 구현은 승인보다 먼저 이루어졌으므로(사전 구현) 각 workitem 은 독립 verifier 검증·reviewer 리뷰를 거친 뒤에만 완료로 기록합니다.

## 목적과 범위

- 사용자 또는 시스템이 달성할 목적: 학생 기기 카메라의 캡처 이미지와 Vision AI 5개 카테고리 결과를 받아 학생별 상태를 판정하고, 비몰입으로 바뀐 학생을 근거 이미지와 함께 기관별 감독관 화면에 실시간으로 알려 감독관이 직접 확인하게 한다.
- 포함 범위: 학생 카메라 화면(`/student`)의 캡처·전송, 프레임 수신 API·비동기 판정, 판정 엔진(행동별 지속 시간·3분류), 비몰입 이벤트·알림·근거 이미지, 기관 범위 감독관 조회 API·STOMP 실시간 전송, 감독관 대시보드(`/supervisor`), MySQL 스키마(Flyway)·로컬/공동 DB 연결 준비, 임시 토큰 인증.
- 제외 범위: Vision AI 모델 학습·추론 구현(분석기는 인터페이스와 수동 입력만), 비몰입도 점수 계산(다른 팀원 담당, 표시만), 자동 제재, 학생 실제 집중력 진단, 일간·주간 통계·과목 추천, 실제 공동 DB·운영 인증·운영 이미지 저장소 연결, 배포·원격 게시.

## 동작과 계약

계약 원본: API·메시지 형태는 [`packages/contracts/src/supervisor.ts`](../../../packages/contracts/src/supervisor.ts), 판정 설정값은 [`supervisor-api/src/main/resources/application.yml`](../../../supervisor-api/src/main/resources/application.yml) 의 `monitoring.*`, DB 는 [`db/migration/V1__supervisor_schema.sql`](../../../supervisor-api/src/main/resources/db/migration/V1__supervisor_schema.sql). 흐름 설명은 [아키텍처 문서](../../service/supervisor-monitoring.md)를 함께 봅니다.

### 카메라 플로우(학생 기기)

- 학생 기기 토큰으로 연결 → `GET /api/vision/me` 로 학생 확인 → "학습 시작" 시 카메라 권한 요청, 새 `sessionId`, 즉시 1장 후 20초마다 캡처(긴 변 640px JPEG 0.7).
- 분석기(`FrameAnalyzer`)가 5개 카테고리를 낸다. v1 은 체크박스 수동 입력이며 실제 모델 결과 형식이 정해지면 같은 인터페이스로 교체한다. 카메라가 끊기면 이미지 없이 `frameStatus=UNAVAILABLE`.
- 전송 대기열: 캡처 순서대로 한 장씩 `POST /api/vision/frames`(multipart `metadata`+`image`). 전송 중·재시도 대기 프레임(head)은 대기열과 분리해 용량·overflow 의 영향을 받지 않는다. 대기열 용량 30장, 넘치면 가장 오래된 대기 프레임부터 버린다. 네트워크·5xx·429 는 같은 frameId 로 재시도(최대 5회), 그 외 4xx 는 버린다. send 는 동시에 하나만 실행한다.
- 접수 후 `GET /api/vision/frames/{frameId}` 로 판정 반영 여부를 보여 준다. 휴식·재개·종료는 `PATCH /api/vision/sessions/{sessionId}`(목표 상태 지정·멱등: 200 APPLIED/UNCHANGED, 대기 30초 초과 시 시작 전이면 취소 후 503 SESSION_CHANGE_NOT_APPLIED, 실행 중이면 202 IN_PROGRESS → `GET /api/vision/sessions/{sessionId}` 로 재조회). 이미지 원본은 수신 트랜잭션이 커밋되지 않으면 지우고, DB 에 없는 원본은 주기 점검으로 정리한다.

### 수신·판정 API

- `POST /api/vision/frames`·`POST /api/vision/results`: 동기 구간에서 캡처 시각(미래 2분 초과 400)·카테고리(분석 프레임 필수 400)·권한(학생=자기 학생, 수집 서비스=자기 기관)·세션 소유(409)·frameId 중복(DB UNIQUE. 같은 내용이면 200 DUPLICATE, 내용이 다르면 409 FRAME_ID_CONTENT_MISMATCH, 다른 학생의 frameId 는 409, frameId 와 무관한 제약 위반은 409 DATA_CONFLICT)·이미지(JPEG/PNG/WebP 매직 바이트 415, 2MB 413)를 확인하고 `PENDING` 저장 후 202 `ACCEPTED`.
- 이미지 참조값: 업로드 이미지는 서버가 `img_<UUID>` 로 만들고 `vision_images` 에 소유 학생과 함께 저장한다. 학생 토큰은 `imageRef` 를 직접 지정할 수 없다(403 `IMAGE_REF_NOT_ALLOWED`). 수집 서비스 토큰은 이 서버에 저장된 같은 학생의 이미지 참조만 지정할 수 있다(그 외 403 `IMAGE_REF_NOT_OWNED`).
- 비동기 판정: 커밋 후 학생별 레인(단일 스레드 N개, 기본 4)에서 PENDING 을 캡처 순서대로 처리. 학생 행 잠금 트랜잭션. 결과 `APPLIED`·`IGNORED_OUT_OF_ORDER`·`IGNORED_SESSION_PAUSED`·`IGNORED_SESSION_ENDED`·`REJECTED_SESSION_MISMATCH`·`FAILED_INVALID_DATA`(데이터 형식 오류, 재시도 없음)·`FAILED_RETRY_EXHAUSTED`(일시 오류 재시도 한도 초과, 재시도 대기 중 같은 학생 뒤 프레임은 대기)·`FAILED`(분류 안 된 오류). 실패 프레임은 판정에 반영하지 않으며 관찰 누락으로 취급(구간 DATA_GAP·수신 끊김 규칙 적용). 상세는 감독관 모니터링 아키텍처 문서. 세션 변경도 같은 레인에서 실행. 기동 시·30초마다 남은 PENDING 재처리.

### 이벤트 분류 기준(판정 엔진)

- 해석: `presence=false` → 자리 비움; `lyingDown`/`phoneUsage` → 각각 추적(동시 가능); 위 행동 없음+`handVisible=false` → 애매(단독 비몰입 불가); 그 외 추적 없음. 신뢰도는 쓰지 않는다.
- 지속 시간 = 최초 감지~마지막 감지 캡처 시각(경계 포함). 1장 미검출은 유지, 연속 2장이면 종료. 유효 프레임 간격 60초 초과 시 구간 끊음. 분석 불가 프레임 또는 60초 무수신 → `CHECK_REQUIRED`(비몰입 아님).

| 행동 | 확인 필요(의심) | 비몰입 |
| --- | ---: | ---: |
| 자리 비움 | 120초 | 300초 |
| 엎드림 | 60초 | 180초 |
| 휴대폰 사용 | 60초 | 180초 |
| 고개 숙임·손 미검출 | 설정 없음 | 설정 불가 |

- 상태 통합은 가장 강한 수준, 같은 수준이면 가장 오래 지속된 행동이 대표 사유(동률: 휴대폰→엎드림→자리 비움).
- 화면 3분류: NON_FOCUSED→비몰입, SUSPECTED·CHECK_REQUIRED→확인 필요(`checkReason` 로 구분), FOCUSED→몰입. 세션 없음·휴식·종료는 분류하지 않는다.
- `NON_FOCUSED` 신규 진입 시에만 이벤트·알림 1건. 근거 이미지는 대표 행동 구간의 최초 감지·중간·확정 시점 최대 3장이며, 서버가 저장했고 그 학생 소유로 확인된 이미지만 남긴다.

### 감독관 API·실시간

- `GET /api/supervisor/me|students|students/{id}|students/{id}/events|students/{id}/images/{imageRef}|alerts|events/{id}/images[/{type}]`, `PATCH /api/supervisor/alerts/{id}/acknowledge`. 모든 조회는 토큰의 기관으로 제한하고 타 기관 자원은 404.
- 근거 이미지 원본은 이벤트의 기관뿐 아니라 이미지의 소유 학생(=이벤트 학생)과 그 학생의 기관(=감독관 기관)까지 확인한 뒤 `Cache-Control: no-store, private` 로 바이트만 준다.
- STOMP `/ws`: CONNECT 에 감독관 토큰, SUBSCRIBE 는 `/topic/institutions/{자기 기관}/(students|alerts)` 만. 메시지는 DB 커밋 후 전송. 화면은 최초·재연결·30초마다 HTTP 로 다시 동기화.

### DB 스키마

| 위치 | 테이블 |
| --- | --- |
| `db/migration` (모든 프로파일) | `api_tokens`, `monitoring_sessions`, `vision_frames`, `vision_images`, `student_monitoring_states`, `behavior_episodes`, `non_focus_events`, `event_evidence_images`, `supervisor_alerts` |
| `db/directory` (local·test 전용) | `institutions`, `students`, `supervisors` — 공동 DB 의 기존 테이블 대역 |
| `db/dev`·`db/testseed` | 개발·테스트용 기관·학생·토큰 시드 |

Flyway 이력 테이블은 `supervisor_flyway_history`. `shared` 프로파일은 환경 변수 접속·`baseline-on-migrate`·`ddl-auto=validate`·테이블 이름 바꾸기(`SUPERVISOR_TABLE_*`)를 준비만 해 둔다.

### 오류·경계·권한

- 인증 없음 401, 주체 불일치 403, 타 기관 자원 404(존재 비노출). 시각은 UTC 저장, 화면 Asia/Seoul.
- fixture/mock 범위: 엔진·근거 선택·STOMP 구독 규칙·imageRef 소유권(Mockito)·프론트 순수 로직(node:test). 실제 연동 필요 범위: Testcontainers MySQL 통합 테스트, 실제 브라우저 카메라·실시간 화면, 실제 공동 DB(미착수).

## 미정 사항과 사용자 답변

| 질문 ID | 필요한 정보·선택지 | 관련 서비스 미정 ID | 질문·답변 근거 | 결론 또는 미정 | 구현 차단 범위 |
| --- | --- | --- | --- | --- | --- |
| Q-01 | 백엔드·DB 스택 | 해당 없음 | 2026-11-06 질문 답변 "Spring Boot", "MySQL" | Spring Boot 3.3·MySQL 8.4, 기존 NestJS 골격 유지 | 없음 |
| Q-02 | 개발 위치 | 해당 없음 | 2026-11-06 답변 "runners_hi_vision_ai 새 브랜치" | `codex/supervisor-dashboard` 브랜치 | 없음 |
| Q-03 | 화면 분류와 카메라 문제·세션 없음의 위치 | 해당 없음 | 2026-11-06 요청 "비몰입/확인 필요=의심/몰입 3개", 답변 "확인 필요에 포함" | 3분류, 카메라·연결 문제는 확인 필요, 세션 없음은 분류 밖 목록 | 없음 |
| Q-04 | 카메라 화면의 카테고리 생성 방식 | 해당 없음 | 2026-11-06 답변 "분석기 연결 지점 + 수동 입력" | `FrameAnalyzer` 인터페이스 + 수동 입력 | 실제 모델 연결 |
| Q-05 | 행동별 임계값(2/5분, 1/3분), 정상 1장 유지·2장 종료, 60초 간격·무수신 기준 | 해당 없음 | 업로드 명세 §3.2 "초기 제안값(팀 승인 전 변경 가능)" | 미정 — 위 값으로 v1 승인 요청 | 운영 기준 확정(설정값 변경으로 대응) |
| Q-06 | 애매 행동의 의심 기준, 대표 사유 선택 방식 | 해당 없음 | 업로드 명세 §3.2 미확정 | 미정 — v1 은 애매 행동 전환 없음, 최장 지속 | 운영 기준 확정 |
| Q-07 | 실제 공동 DB 접속·기관/학생 스키마·인증 체계 | 해당 없음 | 2026-11-06 요청 "실제 DB 하나로 나중에 연결… 준비만" | 미정 — shared 프로파일 준비만 | 실제 DB 연결 검증 |
| Q-08 | 이미지 원본 저장소·보관 기간·개인정보 처리 | 해당 없음 | 업로드 명세 §4·§11 | 미정 — 로컬 폴더 구현만, 삭제 정책 없음 | 운영 저장·보관 |
| Q-09 | Vision AI 실제 출력 형식·캡처 간격 | 해당 없음 | 업로드 명세 §11 | 미정 — 20초 제안 | 실제 모델 연결 |
| Q-10 | 비몰입도 점수 데이터 계약 | 해당 없음 | 업로드 명세 §1 "다른 팀원 담당" | 미정 — `nonFocusScore` null 표시 | 점수 표시 |
| Q-11 | 클라이언트 imageRef 허용 범위 | 해당 없음 | 2026-11-07 사용자 수정 요청(학생 토큰 imageRef 금지·소유 검증) | 학생 금지, 수집 서비스는 서버 저장·같은 학생 이미지만 | 없음 |

## 기능 완료 조건

| ID | 입력·전제 | 관찰 가능한 기대 결과 | 검증 방법·필요 환경 | 담당 workitem |
| --- | --- | --- | --- | --- |
| AC-01 | 5개 카테고리 프레임열 | 해석·캡처 시각 기준 지속 시간·임계값 경계(직전/정확/직후)·정상 1장 유지/2장 종료·복합·대표 사유·애매 행동 단독 비몰입 불가가 위 기준과 일치 | 엔진 단위 테스트(`./gradlew engineTest`) | SPEC-003-WI-01 |
| AC-02 | 분석 불가 프레임·무수신·긴 간격 | CHECK_REQUIRED·확인 필요로 분류, 비몰입 이벤트 종료, 60초 초과 간격에서 구간 끊김 | 엔진 단위 + 통합 테스트 | SPEC-003-WI-01, SPEC-003-WI-03 |
| AC-03 | 수신 요청 | 202 접수·입력 검증·중복·역순·세션 휴식/종료·학생별 순서 비동기 처리·재기동 PENDING 재처리 | Testcontainers MySQL 통합 테스트 | SPEC-003-WI-03 |
| AC-04 | 이미지 업로드·imageRef | 형식·크기 검증, 서버 생성 참조, 학생 토큰 imageRef 403, 남의·타 기관 참조 403, 검증된 참조만 근거, 원본 조회는 이미지 소유 학생·기관 확인 후에만 200 | 단위(Mockito) + 통합 테스트 | SPEC-003-WI-03, SPEC-003-WI-04 |
| AC-05 | 비몰입 진입·해제·재진입 | 이벤트·알림 정확히 1회, 재진입 시 새 알림, 근거 이미지 최대 3장, 확인 처리 | 엔진 단위 + 통합 테스트 | SPEC-003-WI-01, SPEC-003-WI-04 |
| AC-06 | 타 기관 감독관·구독 | 학생·이벤트·알림·이미지 404, 타 기관 STOMP 구독 거부, 커밋 후 전송, 재접속 HTTP 재동기화 | 통합·단위 테스트 + 실제 브라우저 | SPEC-003-WI-04, SPEC-003-WI-06 |
| AC-07 | local·test·shared 프로파일 | Flyway 로 스키마 생성·`ddl-auto=validate` 통과, 대역 테이블은 local·test 에서만, shared 는 환경 변수 없으면 시작 실패 | 통합 테스트 + local 기동 | SPEC-003-WI-02 |
| AC-08 | 학생 카메라 화면 | 권한·캡처·분석기·전송 대기열(순서·재시도·용량·전송 중 보호·동시 send 없음)·처리 결과 확인·휴식/종료 | node 테스트 + 실제 브라우저 카메라 | SPEC-003-WI-05 |
| AC-09 | 감독관 대시보드 | 3분류+세션 없음 목록, 카드·상세·현재 카메라 이미지·근거 이미지, 알림 확인·토스트, 경과 시간 표시 없음, 점수 null 은 "집계 전", 서버 판정 재계산 없음 | node 테스트 + 실제 브라우저 | SPEC-003-WI-06 |
| AC-10 | 전체 연결 | 실제 MySQL·백엔드·프론트·카메라 연결에서 AC-01~09 확인, 독립 verifier 통과·reviewer 승인 | 실제 로컬 실행 + 독립 역할 | SPEC-003-WI-07 |

기능 전체 검증에서는 위 조건을 모두 대조합니다. 단위·통합 테스트 통과만으로 실제 브라우저 연결과 독립 검증·리뷰를 대신하지 않습니다.

## workitem

상세 범위·결과의 원본은 개별 문서, 배정·상태의 원본은 [TODO](../todo.md)입니다.

### 개발 의존성과 병렬 범위

- 반드시 순차인 구간과 이유: 판정 엔진(WI-01)·스키마(WI-02) → 수신·비동기 판정(WI-03). 수신 데이터가 있어야 감독관 조회(WI-04)의 실제 연결을 검증할 수 있다. 마지막 통합(WI-07)은 WI-03~06 산출물이 필요하다.
- 병렬 착수 가능한 작업: WI-01·WI-02 는 독립. WI-05(학생 화면)·WI-06(대시보드)은 `packages/contracts` 계약과 fixture 로 백엔드와 병렬 개발 가능(fixture 는 각 담당이 준비).
- 완료 전 실제 통합이 필요한 지점: WI-04 는 WI-03 의 실제 수신 데이터, WI-05 는 WI-03 의 실제 업로드 API, WI-06 은 WI-04 의 실제 API·STOMP 로 확인한다.
- 공유 수정 영역·조율 사항: `packages/contracts/src/supervisor.ts`, `V1__supervisor_schema.sql`, `application*.yml`, `frontend/package.json`, 스펙·TODO 는 부모 한 명이 수정한다.

| workitem 문서 | 작업명 | 연결한 기능 완료 조건 |
| --- | --- | --- |
| [SPEC-003-WI-01](workitem/wi-01.md) | 판정 엔진·근거 이미지 선택 | AC-01, AC-02, AC-05 |
| [SPEC-003-WI-02](workitem/wi-02.md) | DB 스키마·로컬/공동 DB 연결 준비 | AC-07 |
| [SPEC-003-WI-03](workitem/wi-03.md) | 프레임 수신·이미지 저장·비동기 판정 | AC-02, AC-03, AC-04 |
| [SPEC-003-WI-04](workitem/wi-04.md) | 감독관 조회·알림·실시간 API | AC-04, AC-05, AC-06 |
| [SPEC-003-WI-05](workitem/wi-05.md) | 학생 카메라 캡처·전송 화면 | AC-08 |
| [SPEC-003-WI-06](workitem/wi-06.md) | 감독관 대시보드 화면 | AC-06, AC-09 |
| [SPEC-003-WI-07](workitem/wi-07.md) | 실제 연결 통합 검증·독립 리뷰 | AC-01, AC-02, AC-03, AC-04, AC-05, AC-06, AC-07, AC-08, AC-09, AC-10 |

## 기능 전체 완료 기록

- 마지막 통합 workitem과 검증·리뷰 결과 링크: 미수행 — [SPEC-003-WI-07](workitem/wi-07.md) 미착수(pending).
- 모든 workitem 완료 확인: 미확인. WI-01~06 은 승인 전 사전 구현물과 자체 테스트 결과가 있고 독립 검증 대기(verifying)이다.
- 기능 AC별 최종 충족 여부·남은 제한: 미판정. 실행한 자동 테스트 결과는 각 WI 구현 결과에만 기록한다.
- 부모 세션의 완료 판단·일시·공유 위치: 미판정.

## 변경 영향과 승인

### 요구사항 변경 이력

| 요구사항 버전 | 변경 내용·이유 | 영향받는 스펙·workitem·계약 | reviewer 판단·필요 재검증 | 이전 승인으로 진행 가능한 범위 | 이전 승인 본문 참조 |
| --- | --- | --- | --- | --- | --- |
| 1 | 최초 계획. 2026-11-06 사용자 요청(업로드한 감독관 기능 개발 명세·project 3 화면 구성 기반 개발, 실제 DB 연결 준비·3분류·카메라/이미지 송수신·비동기 처리·경과 시간 표시 제거)과 2026-11-07 imageRef 소유권·업로드 대기열 수정 요청을 사전 구현 이후 정식 문서화 | SPEC-003 WI-01~07, `packages/contracts/src/supervisor.ts`, supervisor-api 스키마·API; SPEC-001·002 불변 | 미수행 — 독립 reviewer 의 초안 영향 리뷰 필요 | 해당 없음(이전 승인 없음) | 해당 없음 |

### 사람의 승인 기록

| 승인자 | 날짜 | 요구사항 버전 | 승인 대상 범위 | 실제 승인 근거 |
| --- | --- | --- | --- | --- |
| 사용자 | 2026-11-07 | 1 | SPEC-003 v1 전체: 목적·범위·동작과 계약(카메라 플로우, 수신·판정 API, 이벤트 분류 기준과 임계값 — 자리 비움 120/300초, 엎드림·휴대폰 60/180초, 정상 1장 유지·2장 종료, 60초 간격·무수신, 애매 행동 단독 전환 없음, 최장 지속 대표 사유 —, 감독관 API·실시간, DB 스키마)·AC-01~10·WI-01~07 계획 | 2026-11-07 부모가 "SPEC-003 v1 을 지금 범위와 임계값(자리 비움 2/5분, 엎드림·휴대폰 1/3분)으로 승인하실지, 고칠 부분이 있는지" 질문 → 사용자 답변 "2.승인". 사전 구현물의 완료 판정·커밋·원격 게시는 포함하지 않음 |

부모 세션이 위 사용자 답변을 확인해 기록했습니다. 이전의 개발 요청("개발을 진행해줘" 등)은 작업 요청 근거일 뿐이며 승인으로 기록하지 않았습니다. Q-05·06 의 임계값은 v1 값으로 승인되었고, 바꾸려면 요구사항 버전을 올려 다시 승인받습니다. Q-07~10 은 승인 범위 밖의 후속 미정으로 남습니다.
