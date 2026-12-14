# SPEC-015: 감독관 실시간 모니터링(카메라 수신·비몰입 판정·기관별 대시보드)

## 기본 정보

| 항목 | 값 |
| --- | --- |
| 스펙 ID | SPEC-015 |
| 요구사항 버전 | 4 |
| 승인 상태 | approved |
| 계획 담당 | 부모 Claude(Cowork) 세션 — 사용자 요청을 기록하고 승인 요청안을 작성 |
| 관련 서비스 문서·ADR | [감독관 모니터링 아키텍처](../../service/supervisor-monitoring.md), [서비스 개요](../../service/overview.md#현재-구현-상태), [백엔드 규칙](../../agent/rules/backend.md), [프론트 규칙](../../agent/rules/frontend.md) |
| 선행 스펙·workitem | 없음. SPEC-001·SPEC-002 의 실험 코드·계약(`packages/contracts/src/vision.ts`)을 변경하지 않는다 |
| 기능 전체 검증 담당 workitem | SPEC-015-WI-07 |

> **v4 승인됨(2026-11-12).** v4 는 이미지 전송 줄이기입니다. 평소(행동 미감지) 프레임은 분석 결과만 보내고, 행동이 감지되었거나 판단할 수 없는 프레임에만 이미지를 붙입니다. 감독관 상세는 '마지막 저장 이미지'와 캡처 시각을 보여 줍니다([변경 이력](#요구사항-변경-이력)).
>
> **v3 승인됨(2026-11-10).** v3 는 DB 테이블·컬럼 축소(감독관 알림·근거 이미지 테이블을 비몰입 이벤트에 합침)와 데이터 유형 정리(이미지 참조값 64자 통일, 신뢰값 0~1 DB 제약)입니다([변경 이력](#요구사항-변경-이력)).
>
> **v2 승인됨(2026-11-10).** v2 는 AI 모델 카테고리 값에 `unknown`(판단 보류)과 카테고리별 신뢰값(0~1, 저장·표시만)을 추가한 개정입니다([변경 이력](#요구사항-변경-이력)). v2 구현 세부 중 사용자가 직접 정하지 않은 부분은 Q-15 로 확인 대기입니다.
>
> **v1 승인됨(2026-11-07).** 아래 동작·계약은 저장소에 구현된 내용을 그대로 기술한 v1 본문이며, 사용자가 이 범위와 임계값으로 승인했습니다([사람의 승인 기록](#사람의-승인-기록)). 구현은 승인보다 먼저 이루어졌으므로(사전 구현) 각 workitem 은 독립 verifier 검증·reviewer 리뷰를 거친 뒤에만 완료로 기록합니다.

## 목적과 범위

- 사용자 또는 시스템이 달성할 목적: 학생 기기 카메라의 캡처 이미지와 Vision AI 5개 카테고리 결과(값 true/false/unknown + 선택적 신뢰값)를 받아 학생별 상태를 판정하고, 비몰입으로 바뀐 학생을 근거 이미지와 함께 기관별 감독관 화면에 실시간으로 알려 감독관이 직접 확인하게 한다.
- 포함 범위: 학생 카메라 화면(`/student`)의 캡처·전송, 프레임 수신 API·비동기 판정, 판정 엔진(행동별 지속 시간·3분류), 비몰입 이벤트·알림·근거 이미지, 기관 범위 감독관 조회 API·STOMP 실시간 전송, 감독관 대시보드(`/supervisor`), MySQL 스키마(Flyway)·로컬/공동 DB 연결 준비, 임시 토큰 인증.
- 제외 범위: Vision AI 모델 학습·추론 구현(분석기는 인터페이스와 수동 입력만), 비몰입도 점수 계산(다른 팀원 담당, 표시만), 자동 제재, 학생 실제 집중력 진단, 일간·주간 통계·과목 추천, 실제 공동 DB·운영 인증·운영 이미지 저장소 연결, 배포·원격 게시.

## 동작과 계약

계약 원본: API·메시지 형태는 [`packages/contracts/src/supervisor.ts`](../../../packages/contracts/src/supervisor.ts), 판정 설정값은 [`supervisor-api/src/main/resources/application.yml`](https://github.com/kjyook/runners_hi_vision_ai/blob/ed96116d51c5afa86b2fad2a0d92dc53181dcac8/supervisor-api/src/main/resources/application.yml) 의 `monitoring.*`, DB 는 [`db/migration/V1__supervisor_schema.sql`](https://github.com/kjyook/runners_hi_vision_ai/blob/ed96116d51c5afa86b2fad2a0d92dc53181dcac8/supervisor-api/src/main/resources/db/migration/V1__supervisor_schema.sql). 흐름 설명은 [아키텍처 문서](../../service/supervisor-monitoring.md)를 함께 봅니다.

### 카메라 플로우(학생 기기)

- 학생 기기 토큰으로 연결 → `GET /api/vision/me` 로 학생 확인 → "학습 시작" 시 카메라 권한 요청, 새 `sessionId`, 즉시 1장 후 20초마다 캡처(긴 변 640px JPEG 0.7).
- 분석기(`FrameAnalyzer`)가 5개 카테고리를 낸다. v1 은 체크박스 수동 입력이며 실제 모델 결과 형식이 정해지면 같은 인터페이스로 교체한다. 카메라가 끊기면 이미지 없이 `frameStatus=UNAVAILABLE`.
- (v4) 이미지 첨부 기준(학생 기기, `shouldAttachImage`): 그 프레임의 분석 결과에서 `presence≠true`, `lyingDown≠false`, `phoneUsage≠false`, `handVisible≠true` 중 하나라도 해당하면(행동 감지 또는 `unknown`) 이미지를 붙인다. 그 외 평소 프레임과 분석 불가 프레임은 결과만 보낸다. `headDown` 은 판정에 쓰이지 않으므로 기준에서 뺀다. 이 기준이면 근거 이미지(최초 감지·중간·확정)가 되는 프레임에는 항상 이미지가 있다. 서버 판정 규칙은 바뀌지 않는다.
- 전송 대기열: 캡처 순서대로 한 장씩 `POST /api/vision/frames`(multipart `metadata` + 기준에 해당할 때만 `image`). 전송 중·재시도 대기 프레임(head)은 대기열과 분리해 용량·overflow 의 영향을 받지 않는다. 대기열 용량 30장, 넘치면 가장 오래된 대기 프레임부터 버린다. 네트워크·5xx·429 는 같은 frameId 로 재시도(최대 5회), 그 외 4xx 는 버린다. send 는 동시에 하나만 실행한다.
- 접수 후 `GET /api/vision/frames/{frameId}` 로 판정 반영 여부를 보여 준다. 휴식·재개·종료는 `PATCH /api/vision/sessions/{sessionId}`(목표 상태 지정·멱등: 200 APPLIED/UNCHANGED, 대기 30초 초과 시 시작 전이면 취소 후 503 SESSION_CHANGE_NOT_APPLIED, 실행 중이면 202 IN_PROGRESS → `GET /api/vision/sessions/{sessionId}` 로 재조회). 이미지 원본은 수신 트랜잭션이 커밋되지 않으면 지우고, DB 에 없는 원본은 주기 점검으로 정리한다.

### 수신·판정 API

- `POST /api/vision/frames`·`POST /api/vision/results`: 동기 구간에서 캡처 시각(미래 2분 초과 400)·카테고리(분석 프레임 필수 400)·권한(학생=자기 학생, 수집 서비스=자기 기관)·세션 소유(409)·frameId 중복(DB UNIQUE. 같은 내용이면 200 DUPLICATE, 내용이 다르면 409 FRAME_ID_CONTENT_MISMATCH, 다른 학생의 frameId 는 409, frameId 와 무관한 제약 위반은 409 DATA_CONFLICT)·이미지(JPEG/PNG/WebP 매직 바이트 415, 2MB 413)를 확인하고 `PENDING` 저장 후 202 `ACCEPTED`.
- (v2) `categories` 의 각 값: `true`·`false`·`"unknown"`(또는 `"yes"`·`"no"`) 또는 `{ "value": …, "confidence": 0~1 | null }`. 기존 true/false 형식도 그대로 받는다. 형식이 틀리거나 신뢰값이 0~1 밖이면 400 `INVALID_REQUEST`. 같은 frameId 재전송 비교에 값·신뢰값을 포함한다.
- 이미지 참조값: 업로드 이미지는 서버가 `img_<UUID>` 로 만들고 `vision_images` 에 소유 학생과 함께 저장한다. 학생 토큰은 `imageRef` 를 직접 지정할 수 없다(403 `IMAGE_REF_NOT_ALLOWED`). 수집 서비스 토큰은 이 서버에 저장된 같은 학생의 이미지 참조만 지정할 수 있다(그 외 403 `IMAGE_REF_NOT_OWNED`).
- 비동기 판정: 커밋 후 학생별 레인(단일 스레드 N개, 기본 4)에서 PENDING 을 캡처 순서대로 처리. 학생 행 잠금 트랜잭션. 결과 `APPLIED`·`IGNORED_OUT_OF_ORDER`·`IGNORED_SESSION_PAUSED`·`IGNORED_SESSION_ENDED`·`REJECTED_SESSION_MISMATCH`·`FAILED_INVALID_DATA`(데이터 형식 오류, 재시도 없음)·`FAILED_RETRY_EXHAUSTED`(일시 오류 재시도 한도 초과, 재시도 대기 중 같은 학생 뒤 프레임은 대기)·`FAILED`(분류 안 된 오류). 실패 프레임은 판정에 반영하지 않으며 관찰 누락으로 취급(구간 DATA_GAP·수신 끊김 규칙 적용). 상세는 감독관 모니터링 아키텍처 문서. 세션 변경도 같은 레인에서 실행. 기동 시·30초마다 남은 PENDING 재처리.

### 이벤트 분류 기준(판정 엔진)

- 해석: `presence=false` → 자리 비움; `lyingDown`/`phoneUsage` → 각각 추적(동시 가능); 위 행동 없음+`handVisible=false` → 애매(단독 비몰입 불가); 그 외 추적 없음.
- (v2) 카테고리 값 `unknown` = AI 모델이 판단할 수 없다고 답한 값. 그 값으로 정해지는 행동은 **판단 보류**: 감지로도 미검출로도 세지 않아 진행 중인 구간을 늘리지도 끝내지도 않고, 새 구간도 시작하지 않는다.
  - 구현 세부(Q-15 확인 대기): `presence=unknown` 이면 자리 비움과 애매를 보류한다. 애매는 엎드림·휴대폰·손 보임이 모두 false 로 확정될 때만 감지한다. 보류가 이어져 그 행동을 마지막으로 판단한 뒤 60초(`maxFrameGap`)를 넘기면 그 구간을 `DATA_GAP` 으로 끊는다(보류 기간이 지속 시간에 쌓이지 않게).
- (v2) 카테고리별 신뢰값(0~1)은 저장하고 감독관 학생 상세에 표시만 한다. 판정(지속 시간·임계값)에는 쓰지 않는다.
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
- (v2) `GET /api/supervisor/students/{id}` 에 `latestObservation`(현재 세션 최근 프레임의 카테고리별 `value`(YES·NO·UNKNOWN)·`confidence`)을 추가한다.
- 근거 이미지 원본은 이벤트의 기관뿐 아니라 이미지의 소유 학생(=이벤트 학생)과 그 학생의 기관(=감독관 기관)까지 확인한 뒤 `Cache-Control: no-store, private` 로 바이트만 준다.
- STOMP `/ws`: CONNECT 에 감독관 토큰, SUBSCRIBE 는 `/topic/institutions/{자기 기관}/(students|alerts)` 만. 메시지는 DB 커밋 후 전송. 화면은 최초·재연결·30초마다 HTTP 로 다시 동기화.

### DB 스키마

| 위치 | 테이블 |
| --- | --- |
| `db/migration` (모든 프로파일) | `api_tokens`, `monitoring_sessions`, `vision_frames`, `vision_images`, `student_monitoring_states`, `behavior_episodes`, `non_focus_events` (v3: 7개. `event_evidence_images`·`supervisor_alerts` 는 V4 에서 `non_focus_events` 로 합침) |
| `db/directory` (local·test 전용) | `institutions`, `students`, `supervisors` — 공동 DB 의 기존 테이블 대역 |
| `db/dev`·`db/testseed` | 개발·테스트용 기관·학생·토큰 시드 |

(v2) `V3__category_unknown_confidence.sql`: `vision_frames` 카테고리 5개를 BOOLEAN → `'YES'|'NO'|'UNKNOWN'` 문자열로 바꾸고(기존 1→YES, 0→NO), 카테고리별 `*_confidence DOUBLE NULL` 5개, `behavior_episodes.last_observed_at` 을 추가한다.

(v3) `V4__merge_alerts_evidence_and_align_types.sql`: 알림은 비몰입 이벤트와 1:1 이므로 알림 ID = 이벤트 ID 로 두고 이벤트에 `acknowledged_at`·`acknowledged_by` 만 추가한다(알림 문구는 사유로 생성, 발생 시각 = `confirmed_at`). 근거 이미지는 이벤트의 `start_image_ref`·`middle_image_ref`·`confirm_image_ref` 컬럼에 두고 캡처 시각은 `vision_images` 에서 읽는다. 기존 데이터를 옮긴 뒤 두 테이블을 지운다. 이미지 참조값 컬럼은 `vision_images.image_ref` 기준 `VARCHAR(64)` 로 통일(요청 `imageRef` 도 최대 64자), 신뢰값 컬럼에 0~1 CHECK 제약을 둔다. API 응답 형태(`alertId`·`eventId`·`images[]`)는 그대로다.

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
| Q-12 | 신뢰값 형태 | 해당 없음 | 2026-11-10 요청 "AI 모델에서 신뢰값을 함께 받는 구조로 수정", 질문 답변 "카테고리별 0~1 (권장)" | 카테고리마다 값 + 신뢰값(0~1, 생략 가능) | 없음 |
| Q-13 | 신뢰값 용도 | 해당 없음 | 2026-11-10 답변 "저장·표시만 (권장)" | 저장·감독관 상세 표시만, 판정 기준 불변 | 없음 |
| Q-14 | 모델의 unknown 처리 | 해당 없음 | 2026-11-10 답변 "unknown도 받기 (권장)" — 질문 설명 "unknown은 그 행동을 '감지 안 됨'으로 세지 않고 판단을 보류" | 값 true/false/unknown, unknown 은 판단 보류 | 없음 |
| Q-16 | DB 테이블·컬럼 축소 범위와 유형 불일치 처리 | 해당 없음 | 2026-11-10 요청 "최대한 데이터테이블과 컬럼을 줄이고 있는것을 활용… 데이터 유형이 맞는지 파일들마다 확인", 질문 답변 "알림→이벤트 합치기", "근거 이미지→이벤트 컬럼", "바로 고치기" | 두 테이블 합침, 유형 통일. 현재 상태→세션 합치기·카테고리 JSON 화는 미적용(설계 문서의 축소 가능안) | 없음 |
| Q-17 | 이미지 전송 빈도 | 해당 없음 | 2026-11-12 요청 "평소에는 결과만 보내고, 의심이나 비몰입 구간에서만 이미지를 함께 보내는 방식으로 바꿀게", 질문 답변 "행동이 감지된 프레임만 (권장)", "마지막 이미지 + 캡처 시각 표시 (권장)" | 학생 기기가 프레임 분석 결과로 판단해 행동 감지·판단 불가 프레임만 이미지 첨부. 감독관 상세는 '마지막 저장 이미지' + 캡처 시각 + 안내 문구 | 없음 |
| Q-15 | v2 구현 세부: 보류 60초 초과 시 구간 끊기, presence unknown 시 자리 비움·애매 보류, `"yes"`/`"no"` 문자열 허용, 표시 위치(학생 상세 현재 카메라 이미지 아래) | 해당 없음 | 부모 세션이 Q-14 를 구현하며 정한 세부. 사용자 답변 없음 | 미정 — 구현은 했으나 사용자 확인 대기(승인 아님) | 운영 기준 확정(바꾸면 엔진·테스트 수정) |

## 기능 완료 조건

| ID | 입력·전제 | 관찰 가능한 기대 결과 | 검증 방법·필요 환경 | 담당 workitem |
| --- | --- | --- | --- | --- |
| AC-01 | 5개 카테고리 프레임열 | 해석·캡처 시각 기준 지속 시간·임계값 경계(직전/정확/직후)·정상 1장 유지/2장 종료·복합·대표 사유·애매 행동 단독 비몰입 불가가 위 기준과 일치 | 엔진 단위 테스트(`./gradlew engineTest`) | SPEC-015-WI-01 |
| AC-02 | 분석 불가 프레임·무수신·긴 간격 | CHECK_REQUIRED·확인 필요로 분류, 비몰입 이벤트 종료, 60초 초과 간격에서 구간 끊김 | 엔진 단위 + 통합 테스트 | SPEC-015-WI-01, SPEC-015-WI-03 |
| AC-03 | 수신 요청 | 202 접수·입력 검증·중복·역순·세션 휴식/종료·학생별 순서 비동기 처리·재기동 PENDING 재처리 | Testcontainers MySQL 통합 테스트 | SPEC-015-WI-03 |
| AC-04 | 이미지 업로드·imageRef | 형식·크기 검증, 서버 생성 참조, 학생 토큰 imageRef 403, 남의·타 기관 참조 403, 검증된 참조만 근거, 원본 조회는 이미지 소유 학생·기관 확인 후에만 200 | 단위(Mockito) + 통합 테스트 | SPEC-015-WI-03, SPEC-015-WI-04 |
| AC-05 | 비몰입 진입·해제·재진입 | 이벤트·알림 정확히 1회, 재진입 시 새 알림, 근거 이미지 최대 3장, 확인 처리 | 엔진 단위 + 통합 테스트 | SPEC-015-WI-01, SPEC-015-WI-04 |
| AC-06 | 타 기관 감독관·구독 | 학생·이벤트·알림·이미지 404, 타 기관 STOMP 구독 거부, 커밋 후 전송, 재접속 HTTP 재동기화 | 통합·단위 테스트 + 실제 브라우저 | SPEC-015-WI-04, SPEC-015-WI-06 |
| AC-07 | local·test·shared 프로파일 | Flyway 로 스키마 생성·`ddl-auto=validate` 통과, 대역 테이블은 local·test 에서만, shared 는 환경 변수 없으면 시작 실패 | 통합 테스트 + local 기동 | SPEC-015-WI-02 |
| AC-08 | 학생 카메라 화면 | 권한·캡처·분석기·전송 대기열(순서·재시도·용량·전송 중 보호·동시 send 없음)·처리 결과 확인·휴식/종료 | node 테스트 + 실제 브라우저 카메라 | SPEC-015-WI-05 |
| AC-09 | 감독관 대시보드 | 3분류+세션 없음 목록, 카드·상세·현재 카메라 이미지·근거 이미지, 알림 확인·토스트, 경과 시간 표시 없음, 점수 null 은 "집계 전", 서버 판정 재계산 없음 | node 테스트 + 실제 브라우저 | SPEC-015-WI-06 |
| AC-11 | (v2) 값·신뢰값 형식의 프레임 | true/false/"unknown"/{value, confidence} 수신·저장, 신뢰값 0~1 밖·잘못된 형식 400, unknown 은 구간을 늘리거나 끝내지 않음(판단 보류), 신뢰값은 판정에 영향 없음, 학생 상세에 값·신뢰값 표시 | 엔진·DTO 단위 + 통합 테스트 + 실제 브라우저 | SPEC-015-WI-08 |
| AC-12 | (v3) 기존 데이터가 있는 v2 스키마 | V4 마이그레이션 후 알림 목록·미확인 수·확인 처리·근거 이미지 조회가 v2 와 같은 응답 형태로 동작(알림 ID = 이벤트 ID), 이미지 참조값 64자 초과 요청 400, 신뢰값 0~1 밖 값은 DB 가 거부, `ddl-auto=validate` 통과 | 단위 + Testcontainers 통합 테스트 | SPEC-015-WI-09 |
| AC-13 | (v4) 평소·행동 감지·판단 불가·분석 불가 프레임 | 평소 프레임과 분석 불가 프레임은 이미지 없이, 행동 감지·unknown 프레임만 이미지와 함께 전송. 비몰입 이벤트의 근거 이미지가 v3 와 같이 남음. 감독관 상세에 '마지막 저장 이미지'와 캡처 시각·안내 표시 | node 테스트 + 실제 브라우저 | SPEC-015-WI-10 |
| AC-10 | 전체 연결 | 실제 MySQL·백엔드·프론트·카메라 연결에서 AC-01~09·AC-11~13 확인, 독립 verifier 통과·reviewer 승인 | 실제 로컬 실행 + 독립 역할 | SPEC-015-WI-07 |

기능 전체 검증에서는 위 조건을 모두 대조합니다. 단위·통합 테스트 통과만으로 실제 브라우저 연결과 독립 검증·리뷰를 대신하지 않습니다.

## workitem

상세 범위·결과의 원본은 개별 문서, 배정·상태의 원본은 [TODO](../todo.md)입니다.

### 개발 의존성과 병렬 범위

- 반드시 순차인 구간과 이유: 판정 엔진(WI-01)·스키마(WI-02) → 수신·비동기 판정(WI-03). 수신 데이터가 있어야 감독관 조회(WI-04)의 실제 연결을 검증할 수 있다. 마지막 통합(WI-07)은 WI-03~06·WI-08~10 산출물이 필요하다. (v2) WI-08 은 WI-01·03·04·05·06 의 코드를 함께 바꾸므로 그 WI 들의 검증과 같은 코드 대상으로 묶어 검증한다.
- 병렬 착수 가능한 작업: WI-01·WI-02 는 독립. WI-05(학생 화면)·WI-06(대시보드)은 `packages/contracts` 계약과 fixture 로 백엔드와 병렬 개발 가능(fixture 는 각 담당이 준비).
- 완료 전 실제 통합이 필요한 지점: WI-04 는 WI-03 의 실제 수신 데이터, WI-05 는 WI-03 의 실제 업로드 API, WI-06 은 WI-04 의 실제 API·STOMP 로 확인한다.
- 공유 수정 영역·조율 사항: `packages/contracts/src/supervisor.ts`, `V1__supervisor_schema.sql`, `application*.yml`, `frontend/package.json`, 스펙·TODO 는 부모 한 명이 수정한다.

| workitem 문서 | 작업명 | 연결한 기능 완료 조건 |
| --- | --- | --- |
| [SPEC-015-WI-01](workitem/wi-01.md) | 판정 엔진·근거 이미지 선택 | AC-01, AC-02, AC-05 |
| [SPEC-015-WI-02](workitem/wi-02.md) | DB 스키마·로컬/공동 DB 연결 준비 | AC-07 |
| [SPEC-015-WI-03](workitem/wi-03.md) | 프레임 수신·이미지 저장·비동기 판정 | AC-02, AC-03, AC-04 |
| [SPEC-015-WI-04](workitem/wi-04.md) | 감독관 조회·알림·실시간 API | AC-04, AC-05, AC-06 |
| [SPEC-015-WI-05](workitem/wi-05.md) | 학생 카메라 캡처·전송 화면 | AC-08 |
| [SPEC-015-WI-06](workitem/wi-06.md) | 감독관 대시보드 화면 | AC-06, AC-09 |
| [SPEC-015-WI-08](workitem/wi-08.md) | (v2) 카테고리 unknown·신뢰값 수신·저장·표시 | AC-11 |
| [SPEC-015-WI-09](workitem/wi-09.md) | (v3) DB 테이블 축소·유형 정리 | AC-12 |
| [SPEC-015-WI-10](workitem/wi-10.md) | (v4) 행동 감지 프레임만 이미지 전송 | AC-13 |
| [SPEC-015-WI-07](workitem/wi-07.md) | 실제 연결 통합 검증·독립 리뷰 | AC-01, AC-02, AC-03, AC-04, AC-05, AC-06, AC-07, AC-08, AC-09, AC-10, AC-11, AC-12, AC-13 |

## 기능 전체 완료 기록

- 마지막 통합 workitem과 검증·리뷰 결과 링크: 미수행 — [SPEC-015-WI-07](workitem/wi-07.md) 미착수(pending).
- 모든 workitem 완료 확인: 미확인. WI-01~06 은 승인 전 사전 구현물과 자체 테스트 결과가 있고 독립 검증 대기(verifying)이다.
- 기능 AC별 최종 충족 여부·남은 제한: 미판정. 실행한 자동 테스트 결과는 각 WI 구현 결과에만 기록한다.
- 부모 세션의 완료 판단·일시·공유 위치: 미판정.

## 변경 영향과 승인

### 요구사항 변경 이력

| 요구사항 버전 | 변경 내용·이유 | 영향받는 스펙·workitem·계약 | reviewer 판단·필요 재검증 | 이전 승인으로 진행 가능한 범위 | 이전 승인 본문 참조 |
| --- | --- | --- | --- | --- | --- |
| 4 | 이미지 전송 줄이기: 평소 프레임은 결과만, 행동 감지·판단 불가 프레임만 이미지 첨부(학생 기기 판단). 감독관 상세 '마지막 저장 이미지'. 2026-11-12 사용자 요청(Q-17) | WI-10 추가, WI-07 범위에 AC-13 추가; `frontend/lib/student/capture.ts`(`shouldAttachImage`), `frontend/app/student/student-capture.tsx`, `frontend/app/supervisor/student-detail.tsx`; 서버·API·DB 불변 | 미수행 — 독립 reviewer 영향 리뷰 필요. WI-05·06 재검증 | v3 의 나머지 계약 그대로 | v3 행 |
| 3 | DB 테이블·컬럼 축소와 유형 정리: `supervisor_alerts`·`event_evidence_images` 를 `non_focus_events` 에 합침(9→7 테이블), 이미지 참조값 64자 통일, 신뢰값 0~1 CHECK. 2026-11-10 사용자 요청(Q-16) | WI-09 추가, WI-07 범위에 AC-12 추가; V4 마이그레이션, `NonFocusEvent`·`NonFocusEventRepository`·`AlertService`·`MonitoringService`·`SupervisorQueryService`, 삭제 `SupervisorAlert`·`SupervisorAlertRepository`·`EventEvidenceImage`·`EventEvidenceImageRepository`; API·계약 타입 형태 불변 | 미수행 — 독립 reviewer 영향 리뷰 필요. 알림·근거 이미지 경로로 WI-03·04·06 재검증 | v2 의 나머지 계약 그대로 | v2 행 |
| 2 | AI 모델 카테고리 값에 unknown(판단 보류)과 카테고리별 신뢰값(0~1, 저장·표시만) 추가. 2026-11-10 사용자 요청 "AI 모델에서 신뢰값을 함께 받는 구조로 수정"과 질문 답변(Q-12~14) | WI-08 추가, WI-07 범위에 AC-11 추가; `VisionResultRequest`·`Categories`·`FrameClassifier`·`MonitoringEngine`·`VisionFrame`·V3 마이그레이션·`StudentDetailResponse`·`packages/contracts/src/supervisor.ts`·학생 분석기 타입·학생 상세 화면; SPEC-001·002 불변 | 미수행 — 독립 reviewer 영향 리뷰 필요. 엔진 변경으로 WI-01 재검증, 수신·저장으로 WI-03, 상세 응답으로 WI-04·06 재검증 필요 | v1 의 나머지 계약·임계값 그대로 | v1 행 |
| 1 | 최초 계획. 2026-11-06 사용자 요청(업로드한 감독관 기능 개발 명세·project 3 화면 구성 기반 개발, 실제 DB 연결 준비·3분류·카메라/이미지 송수신·비동기 처리·경과 시간 표시 제거)과 2026-11-07 imageRef 소유권·업로드 대기열 수정 요청을 사전 구현 이후 정식 문서화 | SPEC-015 WI-01~07, `packages/contracts/src/supervisor.ts`, supervisor-api 스키마·API; SPEC-001·002 불변 | 미수행 — 독립 reviewer 의 초안 영향 리뷰 필요 | 해당 없음(이전 승인 없음) | 해당 없음 |

### 사람의 승인 기록

| 승인자 | 날짜 | 요구사항 버전 | 승인 대상 범위 | 실제 승인 근거 |
| --- | --- | --- | --- | --- |
| 사용자 | 2026-11-07 | 1 | SPEC-015 v1 전체: 목적·범위·동작과 계약(카메라 플로우, 수신·판정 API, 이벤트 분류 기준과 임계값 — 자리 비움 120/300초, 엎드림·휴대폰 60/180초, 정상 1장 유지·2장 종료, 60초 간격·무수신, 애매 행동 단독 전환 없음, 최장 지속 대표 사유 —, 감독관 API·실시간, DB 스키마)·AC-01~10·WI-01~07 계획 | 2026-11-07 부모가 "SPEC-015 v1 을 지금 범위와 임계값(자리 비움 2/5분, 엎드림·휴대폰 1/3분)으로 승인하실지, 고칠 부분이 있는지" 질문 → 사용자 답변 "2.승인". 사전 구현물의 완료 판정·커밋·원격 게시는 포함하지 않음 |
| 사용자 | 2026-11-10 | 2 | SPEC-015 v2 변경분: 카테고리별 값 + 신뢰값(0~1), 신뢰값은 저장·표시만(판정 불변), unknown 수신·판단 보류(Q-12~14), WI-08 추가 | 2026-11-10 부모가 4개 질문(신뢰값 형태·용도·unknown 처리·기록 방식) → 사용자 답변 "카테고리별 0~1 (권장)", "저장·표시만 (권장)", "unknown도 받기 (권장)", "이 답변을 v2 승인으로 기록". Q-15 구현 세부·완료 판정·커밋은 포함하지 않음 |
| 사용자 | 2026-11-10 | 3 | SPEC-015 v3 변경분: 알림·근거 이미지 테이블을 비몰입 이벤트에 합침, 데이터 유형 불일치 바로 수정, WI-09 추가(Q-16) | 2026-11-10 부모가 3개 질문(축소 범위·유형 불일치 처리·기록 방식) → 사용자 답변 "알림→이벤트 합치기 (권장), 근거 이미지→이벤트 컬럼 (권장)", "바로 고치기 (권장)", "이 답변을 v3 승인으로 기록". 현재 상태→세션 합치기·카테고리 JSON 화는 선택하지 않음. 완료 판정·커밋은 포함하지 않음 |
| 사용자 | 2026-11-12 | 4 | SPEC-015 v4 변경분: 행동 감지·판단 불가 프레임만 이미지 전송, 감독관 상세 '마지막 저장 이미지' + 캡처 시각, WI-10 추가(Q-17) | 2026-11-12 부모가 3개 질문(보낼 시점·카메라 이미지 표시·기록 방식) → 사용자 답변 "행동이 감지된 프레임만 (권장)", "마지막 이미지 + 캡처 시각 표시 (권장)", "이 답변을 v4 승인으로 기록". 완료 판정·커밋은 포함하지 않음 |

부모 세션이 위 사용자 답변을 확인해 기록했습니다. 이전의 개발 요청("개발을 진행해줘" 등)은 작업 요청 근거일 뿐이며 승인으로 기록하지 않았습니다. Q-05·06 의 임계값은 v1 값으로 승인되었고, 바꾸려면 요구사항 버전을 올려 다시 승인받습니다. Q-07~10 은 승인 범위 밖의 후속 미정으로 남습니다.
