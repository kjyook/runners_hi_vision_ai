# 감독관 모니터링 아키텍처

이 기능은 학생 기기의 카메라 캡처와 Vision AI 결과를 받아 학생별 상태를 판정합니다. 근거 이미지를 고르고, 기관별 감독관 대시보드에 실시간으로 보냅니다. 2026-11-06 사용자가 업로드한 감독관 기능 개발 명세(CLAUDE.md)와 `project 3` 감독관 데모 화면 구성을 기준으로 작성했습니다. 같은 날 받은 후속 요청(실제 DB 연결 준비, 3분류, 카메라·이미지 송수신, 비동기 처리, 최근 분석 표시 제거)도 반영했습니다.

판정 기준·API 경로·DB 모델은 SPEC-015 로 승인된 값입니다. 정식 요구사항은 [SPEC-015](../spec/015-supervisor-monitoring/spec.md) v4(v1 2026-11-07, v2·v3 2026-11-10, v4 2026-11-12 사용자 승인)입니다. 승인 범위 밖의 미정 사항은 그 스펙의 Q-07~10 을 따릅니다.

## 사용자가 정한 사항

- 백엔드는 Spring Boot, DB 는 MySQL 입니다. 기존 NestJS 골격(`backend/`)은 그대로 두고 `supervisor-api/` 를 별도 모듈로 추가했습니다.
- 데이터는 나중에 실제 DB 하나로 연결합니다. 지금은 연결을 위한 준비만 해 둡니다(`shared` 프로파일).
- 화면 분류는 **비몰입 / 확인 필요 / 몰입** 3개입니다. 확인 필요에는 의심과 카메라·연결 문제가 함께 들어갑니다. 학습 세션이 없거나 휴식 중인 학생은 분류하지 않고 목록 맨 아래에만 표시합니다.
- 카메라 화면의 5개 카테고리 값은 **분석기 인터페이스**로 분리합니다. 실제 모델이 정해지기 전까지는 수동 입력(체크박스)을 씁니다.
- 대시보드에서 "최근 분석 n초 전"과 같은 경과 시간 표시는 뺐습니다.
- (v2, 2026-11-10) AI 모델은 카테고리마다 값(true/false/`unknown`)과 신뢰값(0~1)을 함께 보낼 수 있습니다. 신뢰값은 저장하고 감독관 학생 상세에 표시만 하며 판정에는 쓰지 않습니다. `unknown` 은 그 행동의 판단을 보류합니다.
- 비몰입도 점수 계산은 다른 팀원 담당이며, 화면은 `nonFocusScore` 를 표시만 합니다(없으면 "집계 전").

## 전체 구조

```text
학생 기기 /student (카메라)                                 감독관 /supervisor
  getUserMedia → 20초마다 JPEG 캡처                            ▲ HTTP(최초·재접속·30초)  ▲ STOMP
  → 분석기(현재 수동 입력) → 전송 대기열(순서 유지·재시도)       │                          │
        │ POST /api/vision/frames (multipart: metadata + image)  │                          │
        ▼                                                        │                          │
┌──────────────────────────── supervisor-api (Spring Boot) ─────────────────────────────────┐
│ [동기] FrameIngestService: 검증 → 권한 → frameId 중복 → 이미지 형식·크기 확인 → ImageStore 저장 │
│        → vision_images·vision_frames(PENDING) 저장 → 202 ACCEPTED                          │
│ [비동기] FrameDispatcher: 학생별 레인(단일 스레드 N개)에서 PENDING 을 캡처 순서대로            │
│        → MonitoringService.applyPending: 학생 행 잠금 → 세션 확인 → MonitoringEngine          │
│        → 상태·구간 저장 → 비몰입 신규 진입 시 이벤트 + 근거 이미지 3장 + 알림 1건               │
│ realtime: 커밋 후 /topic/institutions/{id}/students · /alerts                              │
│ scheduler: 수신 끊김 → CHECK_REQUIRED(10초) · 남은 PENDING 재처리(30초)                     │
└────────────────────────────────────────────────────────────────────────────────────────────┘
        │ JPA/Flyway                       │ ImageStore
        ▼                                  ▼
   MySQL (local: docker / shared: 실제 DB)   로컬 폴더(local-dir) / 실제 저장소(추후 구현)
```

## 데이터 처리 흐름

### 1. 카메라 캡처와 전송 (`frontend/app/student`, `frontend/lib/student`)

1. 학생 기기 토큰으로 연결하고 `GET /api/vision/me` 로 학생을 확인합니다.
2. "학습 시작"을 누르면 카메라 권한을 요청하고, 새 `sessionId` 로 즉시 1장, 이후 20초마다 1장을 캡처합니다(테스트용 5·10초 선택 가능). 긴 변 640px, JPEG 품질 0.7 입니다.
3. 분석기(`FrameAnalyzer`)가 5개 카테고리를 돌려줍니다(각 값은 true/false/`"unknown"` 또는 `{ value, confidence }`). 카메라가 끊기거나 분석할 수 없으면 이미지 없이 `frameStatus=UNAVAILABLE` 로 보냅니다.
4. (v4) 이미지는 행동이 감지되었거나(자리 비움·엎드림·휴대폰·손 미검출) 판단할 수 없는(`unknown`) 프레임에만 붙입니다(`shouldAttachImage`). 평소 프레임은 분석 결과만 보내므로 전송·저장 용량이 크게 줄고, 근거 이미지가 되는 프레임에는 항상 이미지가 있습니다.
5. 전송 대기열(`UploadQueue`)이 캡처 순서대로 한 장씩 보냅니다. 네트워크·5xx 오류는 남겨 두었다가 같은 `frameId` 로 다시 보내므로 서버가 중복을 걸러 냅니다. 4xx 는 버리고, 대기열이 30장을 넘으면 오래된 것부터 버립니다.
6. 접수된 프레임은 1.5초 뒤 `GET /api/vision/frames/{frameId}` 로 판정 반영 여부를 확인해 전송 기록에 표시합니다.
7. 휴식·재개·종료는 `PATCH /api/vision/sessions/{sessionId}` 입니다. 휴식 중에는 캡처하지 않고, 서버도 그 세션 프레임을 판정하지 않습니다.

### 2. 수신(동기) — 202 로 바로 응답

1. 캡처 시각이 서버 시각보다 2분 이상 미래면 400, 분석된 프레임에 `categories` 가 없으면 400 입니다.
2. 권한: 학생 토큰은 자기 학생만, 수집 서비스 토큰은 자기 기관 학생만 보낼 수 있습니다. 다른 학생의 세션 ID 면 409 입니다.
3. `frameId` 는 DB UNIQUE(`uk_vision_frames_frame_id`, 전체 학생 기준)입니다. 이미 있으면 처음 받은 내용과 비교합니다.
   - 다른 학생의 frameId → 409 `FRAME_ID_CONFLICT`(그 프레임 정보는 알려 주지 않음)
   - 세션·캡처 시각(1ms 미만 차이 무시)·분석 상태·카테고리·이미지(원본은 SHA-256, 지정 참조는 값)가 같음 → 200 `DUPLICATE`, 아무것도 저장하지 않음(재전송 멱등)
   - 내용이 다름 → 409 `FRAME_ID_CONTENT_MISMATCH`. 처음 받은 내용을 유지하고 새 내용은 버립니다(학생 기기는 4xx 를 재시도하지 않음).
   - 같은 frameId 가 동시에 들어와 저장 단계에서 제약 위반이 나면, 새 트랜잭션에서 먼저 커밋된 프레임을 찾아 같은 규칙으로 판단합니다. 그 프레임이 없으면 frameId 와 무관한 제약 위반이므로 `DUPLICATE` 로 감추지 않고 409 `DATA_CONFLICT` 로 실패시킵니다.
4. 이미지는 매직 바이트로 JPEG·PNG·WebP 인지 확인합니다(415). 2MB 를 넘으면 413 입니다. 통과하면 `img_<UUID>` 참조값으로 ImageStore 에 저장하고 메타데이터를 `vision_images` 에 남깁니다. 저장소가 꺼져 있으면(`none`) 프레임만 접수하고 `imageStored=false` 로 알립니다.
   - **이미지·DB 정합성**: 원본을 먼저 쓰고 같은 트랜잭션에서 `vision_images`·`vision_frames` 를 저장합니다. 트랜잭션이 커밋되지 않으면(중복 경합·DB 오류 등) 방금 쓴 원본을 바로 지웁니다. 원본 저장과 커밋 사이에 서버가 멈춰 남은 원본·임시 파일은 `ImageOrphanCleaner` 가 `supervisor.images.orphan-sweep-interval`(기본 1시간)마다, 저장한 지 `orphan-grace`(기본 10분)가 지났는데 `vision_images` 에 없는 것만 지웁니다. DB 에 기록된 이미지(근거 이미지 포함)는 지우지 않습니다. 보관 기간이 지난 이미지 삭제(보존 정책)는 아직 정하지 않았습니다.
5. 클라이언트가 `imageRef` 를 직접 보내면, 학생 토큰은 403 `IMAGE_REF_NOT_ALLOWED` 입니다. 수집 서비스 토큰은 `vision_images` 에 있는 같은 학생 소유 이미지일 때만 허용하고, 그 외는 403 `IMAGE_REF_NOT_OWNED` 입니다(2026-11-07 보안 수정).
6. 프레임을 `PENDING` 으로 저장하고 202 `ACCEPTED` 로 응답합니다. 커밋된 뒤에만 판정 작업을 예약합니다.

### 3. 판정(비동기) — 학생별 순서 보장

- 레인은 단일 스레드 실행기 N개(기본 4)입니다. 같은 학생은 `studentId mod N` 레인에서만 처리되므로 순서가 섞이지 않고, 다른 학생끼리는 병렬입니다.
- 작업은 "그 학생의 PENDING 을 캡처 순서대로 모두 처리"입니다. 예약 신호가 여러 번 와도 한 번으로 합칩니다. 조금 늦게 도착한 프레임도 큐에 함께 있으면 캡처 순서대로 처리됩니다.
- 프레임마다 학생 행을 `SELECT … FOR UPDATE` 로 잠근 트랜잭션에서 판정합니다. 결과는 `APPLIED`, `IGNORED_OUT_OF_ORDER`, `IGNORED_SESSION_PAUSED`, `IGNORED_SESSION_ENDED`, `REJECTED_SESSION_MISMATCH` 로 기록합니다.
- 판정 중 오류는 종류를 나눠 처리합니다(`FrameFailureClassifier`, 예외 원인 사슬 전체를 봄).

  | 종류 | 예 | 처리 | 최종 상태 |
  |---|---|---|---|
  | 데이터 형식 오류 | OK 프레임의 카테고리 누락, 없는 학생, 엔진 입력 검증 실패, 제약 위반 | 재시도 없음, 다음 프레임 계속 | `FAILED_INVALID_DATA` |
  | 일시적 서버 오류 | DB 연결 실패·커넥션 획득 실패, 잠금 대기·교착, 쿼리/트랜잭션 타임아웃 | `PENDING` 유지, 지수 대기 후 재시도(기본 최대 3회: 2초 → 4초) | 한도 초과 시 `FAILED_RETRY_EXHAUSTED` |
  | 분류되지 않은 오류 | 프로그램 오류 등 | 재시도 없음, 다음 프레임 계속 | `FAILED` |

  - 재시도를 기다리는 동안 **같은 학생의 뒤 프레임도 기다립니다**. 먼저 넘기면 재시도한 프레임이 `IGNORED_OUT_OF_ORDER` 가 되어 사실상 버려지기 때문입니다. 대기는 타이머로 예약해 레인 스레드를 막지 않으므로 같은 레인의 다른 학생은 영향을 받지 않습니다.
  - 세션 변경(PATCH) 직전에는 대기 중인 프레임도 즉시 한 번 더 시도하고, 다시 일시 오류면 `FAILED_RETRY_EXHAUSTED` 로 닫은 뒤 세션을 바꿉니다(앞선 프레임을 먼저 확정).
  - 실패 자체를 DB 에 기록하지 못하면(DB 응답 없음) 그 학생 처리를 멈추고, 프레임은 `PENDING` 으로 남아 주기 점검에서 다시 처리합니다.
  - `vision_frames.attempt_count`·`next_attempt_at`·`last_error`("종류:원인 예외 클래스명", 메시지 미저장)로 추적합니다. 설정: `monitoring.async.retry.*`.
- **실패한 프레임이 이후 판정에 미치는 영향**: `FAILED_*` 프레임은 엔진에 넣지 않으므로 그 시각의 관찰이 없는 것과 같습니다.
  - 상태·구간은 바뀌지 않습니다. 실패를 비몰입·정상·확인 필요 어느 쪽으로도 세지 않습니다.
  - 다음 유효 프레임까지 간격이 `max-frame-gap` 을 넘으면 진행 중 구간이 `DATA_GAP` 으로 끊깁니다(실패가 이어져도 비몰입이 쌓이지 않음).
  - 실패가 `stale-after` 이상 이어지면 마지막 수신 시각이 갱신되지 않아 수신 끊김 점검이 `CHECK_REQUIRED` 로 바꿉니다.
  - 근거 이미지 후보(`APPLIED` 만)에서 빠집니다.
- 세션 변경(PATCH)도 같은 레인에서, 먼저 도착한 프레임을 다 처리한 뒤 실행합니다.
  - **멱등성**: 목표 상태를 지정하는 요청이라 같은 요청을 반복해도 결과가 같습니다. 이미 그 상태면 아무것도 바꾸지 않고 200 `change=UNCHANGED`, 바꿨으면 200 `change=APPLIED` 입니다. 같은 학생의 요청은 한 레인에서 차례로 실행되므로 동시에 와도 한 번만 반영됩니다. `ENDED` 에서 다른 상태로는 409 입니다.
  - **대기 시간 초과와 작업 취소**: `monitoring.async.session-change-timeout`(기본 30초)을 넘기면
    - 아직 시작 전 → 작업을 취소하고 대기열에서 뺍니다. 나중에도 실행되지 않습니다. 503 `SESSION_CHANGE_NOT_APPLIED`(반영 안 됨, 같은 요청을 다시 보내면 됨).
    - 이미 실행 중 → DB 트랜잭션 중간에 끊지 않고 끝까지 실행합니다. 202 `change=IN_PROGRESS` + `Location: /api/vision/sessions/{sessionId}`.
    - "시작"은 앞선 프레임을 모두 반영한 뒤 상태 변경을 부르기 직전입니다. 시작과 취소는 하나의 상태 값 비교·교체로 정하므로, 취소로 응답했는데 실행되거나 실행 중인데 취소로 응답하는 경우가 없습니다.
  - **타임아웃 후 상태 재조회**: `GET /api/vision/sessions/{sessionId}` 로 실제 상태(`state`, `stateChangedAt`)를 확인합니다. 202 를 받은 뒤 같은 요청을 다시 보내도 멱등이라 안전하지만, 확인은 GET 으로 합니다.
- 대기열이 넘치거나 서버가 재시작되어도 프레임은 DB 에 PENDING 으로 남습니다. 기동 시와 30초마다 다시 예약합니다.
- 연결 끊김 판단은 수신 시각(`receivedAt`) 기준이므로 판정이 잠시 밀려도 영향받지 않습니다.

### 4. 판정 엔진 (`monitoring/engine`, Spring·DB 의존 없음)

| 조건 | 추적 행동 |
| --- | --- |
| `presence=false` | `ABSENCE` (다른 값 무시) |
| `lyingDown=true` / `phoneUsage=true` | `LYING_DOWN` / `PHONE_USAGE` (동시 감지 시 둘 다) |
| 위 행동 없음 + `handVisible=false` | `AMBIGUOUS` (단독 비몰입 불가) |
| 그 외 | 추적 없음 — 실제 몰입의 확정 증거가 아님 |
| (v2) 값이 `unknown` | 그 값으로 정해지는 행동은 판단 보류 — 구간을 늘리지도 끝내지도 않고 새로 시작하지도 않음 |

- (v2) `presence=unknown` 이면 자리 비움과 애매를 보류합니다. 애매는 엎드림·휴대폰·손 보임이 모두 false 로 확정될 때만 감지합니다.
- (v2) 보류가 이어져 그 행동을 마지막으로 판단(`lastObservedAt`)한 뒤 60초를 넘기면 그 구간을 `DATA_GAP` 으로 끊습니다. 보류 기간이 지속 시간에 쌓여 비몰입이 되는 것을 막습니다. 보류가 없으면 v1 과 결과가 같습니다. 이 세부 규칙은 SPEC-015 Q-15 로 사용자 확인 대기입니다.

- 지속 시간은 최초 감지 캡처 시각부터 마지막 감지 캡처 시각까지입니다. 프레임 수 × 20초로 계산하지 않습니다.
- 1장 미검출이면 구간을 유지하고, 연속 2장이면 끝냅니다. 행동마다 따로 계산하고, 그중 가장 강한 수준이 상태가 됩니다. 수준이 같으면 가장 오래 지속된 행동이 대표 사유입니다.
- 유효 프레임 간격이 60초를 넘으면 구간을 끊습니다. 분석 불가 프레임이나 60초 무수신이면 `CHECK_REQUIRED` 입니다.

| 행동 | 확인 필요(의심) | 비몰입 |
| --- | ---: | ---: |
| 자리 비움 | 120초 | 300초 |
| 엎드림 | 60초 | 180초 |
| 휴대폰 사용 | 60초 | 180초 |
| 고개 숙임·손 미검출 | 설정하지 않음(미확정) | 설정 불가 |

모든 값은 `supervisor-api/src/main/resources/application.yml` 의 `monitoring.*` 에서 바꿉니다.

### 5. 화면 3분류

판정 상태는 엔진 안에서 4개로 유지합니다. 그래야 카메라 문제를 비몰입으로 세지 않습니다. 화면 분류는 서버가 `category` 로 내려줍니다.

| 판정 상태(`status`) | 화면 분류(`category`) | `checkReason` |
| --- | --- | --- |
| NON_FOCUSED | NON_FOCUSED 비몰입 | — |
| SUSPECTED | CHECK_NEEDED 확인 필요 | SUSPECTED_BEHAVIOR |
| CHECK_REQUIRED | CHECK_NEEDED 확인 필요 | CAMERA_OR_CONNECTION |
| FOCUSED | FOCUSED 몰입 | — |
| (세션 없음·휴식·종료) | null — 분류하지 않음 | — |

### 6. 비몰입 이벤트·알림·이미지 확인

- `NON_FOCUSED` 로 **새로 들어갈 때만** 이벤트 1건을 만들고, 그 이벤트가 곧 알림 1건입니다(v3: 알림 ID = 이벤트 ID, 발생 시각 = 비몰입 확정 시각, 문구는 사유로 생성). 해제 후 다시 들어가면 새 이벤트입니다.
- 근거 이미지는 최초 감지·중간·확정 시점의 최대 3장입니다. 참조가 없거나, 서버가 저장했고 그 학생 소유로 확인되지 않은 참조는 건너뜁니다.
- 근거 이미지 원본은 이벤트의 기관뿐 아니라 이미지 소유 학생(=이벤트 학생)과 그 학생의 기관(=감독관 기관)이 모두 맞을 때만 돌려줍니다. 하나라도 다르면 404 입니다.
- 감독관은 학생 상세에서 **마지막 저장 이미지**(현재 세션에서 이미지가 붙은 최근 프레임, 캡처 시각 표시)와 근거 이미지를 봅니다. (v4) 평소 프레임은 이미지가 없으므로 오래된 사진일 수 있다는 안내를 함께 보여 줍니다. 원본은 기관 권한을 확인한 API 로만 바이트를 받고(`Cache-Control: no-store, private`), 브라우저에서는 blob URL 로만 표시합니다.

### 7. 실시간 전송

- 메시지는 DB 커밋 후에만 보냅니다. STOMP CONNECT 에 감독관 토큰이 필요하고, SUBSCRIBE 는 자기 기관 채널만 허용합니다.
- 화면은 최초 진입·재연결·30초마다 HTTP 로 전체 상태를 받고, 그 사이 변경만 메시지로 병합합니다.

## 실제 DB 연결 준비 (`shared` 프로파일)

| 항목 | 준비한 것 |
| --- | --- |
| 접속 정보 | `SUPERVISOR_DB_URL`·`_USERNAME`·`_PASSWORD` 환경 변수(기본값 없음 → 빠지면 시작 실패). `supervisor-api/.env.example` 참고 |
| 테이블 분리 | `db/migration` 에는 감독관 전용 테이블만 있습니다. 기관·학생·감독관 테이블은 `db/directory` 로 옮겼고 local·test 에서만 만듭니다. 감독관 전용 테이블끼리만 외래 키를 겁니다 |
| Flyway | 이력 테이블을 `supervisor_flyway_history` 로 분리했습니다. `baseline-on-migrate` 로 기존 테이블이 있는 DB 에서 시작합니다. DB 관리자가 직접 만들려면 `SUPERVISOR_DB_MIGRATE=false` 로 둡니다 |
| 이름 맞추기 | 공동 DB 의 기관·학생·감독관 테이블 이름이 다르면 `SUPERVISOR_TABLE_STUDENTS` 등으로 바꿉니다. 컬럼까지 다르면 아래 컬럼을 노출하는 뷰를 만듭니다 |
| 검증 | `ddl-auto=validate` 라 이름·형식이 맞지 않으면 시작할 때 바로 실패합니다 |

엔티티가 읽는 컬럼은 다음과 같습니다.

- `institutions(id, name)`
- `students(id, institution_id, name, seat_label)`
- `supervisors(id, institution_id, name)`

인증(`api_tokens`)은 임시 구현입니다. 실제 계정 체계가 정해지면 `TokenAuthService` 만 교체합니다.

## API

| 메서드·경로 | 주체 | 설명 |
| --- | --- | --- |
| `GET /api/vision/me` | STUDENT, INGEST_SERVICE | 토큰의 학생·기관 확인 |
| `POST /api/vision/frames` | STUDENT, INGEST_SERVICE | multipart: `metadata`(JSON) + `image`(선택). 202 ACCEPTED / 200 DUPLICATE / 409 FRAME_ID_CONFLICT·FRAME_ID_CONTENT_MISMATCH |
| `POST /api/vision/results` | STUDENT, INGEST_SERVICE | JSON 만. (v2) `categories` 값은 true/false/`"unknown"` 또는 `{value, confidence}`, 신뢰값 0~1 밖이면 400. `imageRef` 는 수집 서비스가 이 서버에 저장된 같은 학생 이미지를 가리킬 때만 허용(학생 토큰은 403). 202 / 200 |
| `GET /api/vision/frames/{frameId}` | STUDENT, INGEST_SERVICE | 처리 결과(PENDING → APPLIED 등) |
| `PATCH /api/vision/sessions/{sessionId}` | STUDENT, INGEST_SERVICE | `ACTIVE`·`PAUSED`·`ENDED`. 200 APPLIED/UNCHANGED · 202 IN_PROGRESS · 503 SESSION_CHANGE_NOT_APPLIED |
| `GET /api/vision/sessions/{sessionId}` | STUDENT, INGEST_SERVICE | 세션 상태 재조회(권한 없으면 404) |
| `GET /api/supervisor/me` | SUPERVISOR | 감독관·기관 정보 |
| `GET /api/supervisor/students` | SUPERVISOR | 기관 학생 목록·상태·`category` |
| `GET /api/supervisor/students/{id}` | SUPERVISOR | 상세: 최신 카메라 이미지, (v2) 최근 프레임 AI 분석값 `latestObservation`(값·신뢰값), 행동별 진행, 이벤트·근거 이미지, 기준 |
| `GET /api/supervisor/students/{id}/images/{imageRef}` | SUPERVISOR | 학생 카메라 캡처 원본 |
| `GET /api/supervisor/students/{id}/events` | SUPERVISOR | 비몰입 이벤트 목록 |
| `GET /api/supervisor/alerts?status=OPEN\|ACKNOWLEDGED\|ALL` | SUPERVISOR | 알림 목록 |
| `PATCH /api/supervisor/alerts/{id}/acknowledge` | SUPERVISOR | 확인 처리 |
| `GET /api/supervisor/events/{id}/images[/{type}]` | SUPERVISOR | 근거 이미지 목록·원본 |
| `GET /api/supervisor/classrooms` | SUPERVISOR | (SPEC-016) 기관의 반 목록·인원·최근 10분 몰입률 |
| `GET /api/supervisor/classrooms/{id}/overview` | SUPERVISOR | (SPEC-016) 반 요약 4종·반 비교·학생 행(상태 라벨·주의 여부·10분 몰입률·연속 몰입·오늘 공부·이탈 횟수)·시간대별 몰입률 |
| `GET /api/supervisor/students/{id}/report?minutes=60` | SUPERVISOR | (SPEC-016) 최근 1시간 몰입률·몰입시간·최장 연속·이탈 횟수·1분 60칸 타임라인 |

타 기관 자원은 404 로 응답합니다. 응답 형태의 원본은 `packages/contracts/src/supervisor.ts` 입니다.

## DB (MySQL, Flyway)

| 테이블 | 위치 | 역할 |
| --- | --- | --- |
| `institutions`, `students`, `supervisors` | `db/directory` (local·test 전용) | 실제 공동 DB 의 것을 대신하는 로컬 대역 |
| `api_tokens` | `db/migration` | 임시 인증(토큰 SHA-256 해시) |
| `monitoring_sessions` | `db/migration` | 학습 세션 경계·상태 |
| `vision_frames` | `db/migration` | 프레임 결과(카테고리 `YES`·`NO`·`UNKNOWN`, (v2) 카테고리별 신뢰값)·처리 상태(PENDING…)·이미지 참조 |
| `vision_images` | `db/migration` | 업로드 이미지 메타데이터(형식·크기·SHA-256) |
| `student_monitoring_states`, `behavior_episodes` | `db/migration` | 현재 상태, 행동 구간 |
| `non_focus_events` | `db/migration` | 비몰입 구간 = 감독관 알림 1건(알림 ID = 이벤트 ID). 근거 이미지 참조 3개(`start/middle/confirm_image_ref`)·알림 확인 시각·확인자 포함. (v3) 예전 `event_evidence_images`·`supervisor_alerts` 를 V4 에서 합침. (SPEC-016, V5) `kind`(NON_FOCUSED·CHECK_NEEDED)·`notified`(10분 쿨다운으로 알리지 않은 행은 false) |
| `classrooms`, `classroom_students` | `db/migration` V5 | (SPEC-016) 반과 반 소속. 로컬 테스트 반은 개발 시드 `V1001` (이름에 `[테스트]`) |

## 감독관 화면 구성 (`/supervisor`, SPEC-016)

- 공통 틀(`layout.tsx`·`supervisor-shell.tsx`): 왼쪽 사이드바(대시보드·카메라 모니터링·학습 현황 분석·이상행동 기록·설정), 상단바(화면 제목·반 선택·로컬 테스트 데이터 표시·날짜와 시간·알림 벨·계정). 반 현황은 30초마다, 실시간 변경이 오면 2초 모아서 다시 불러옵니다.
- 상태 라벨: 최근 프레임 기준 몰입·엎드림·폰 사용·이탈·확인 필요(+학습 안 함). "주의 학생"과 위쪽 정렬은 서버 판정(의심·비몰입·확인 필요)으로 정합니다.
- 대시보드: 요약 4종(학습 중 학생, 반별 평균 몰입률 비교, 주의 학생, 평균 연속 몰입시간) → 왼쪽 탭(실시간 학생 현황 표 / 학생 리포트 60칸 타임라인) → 오른쪽 카드는 기본이 시간대별 학급 몰입도 꺾은선, 학생을 누르면 학생 상세 카드로 바뀌고 X 로 돌아갑니다. 반을 바꾸면 선택이 풀립니다.
- 카메라 모니터링: 상태별 인원 카드·필터·이름 검색·3/4/6열·페이지 나눔. 기본은 상태 카드이고, 주의 학생이면서 최근 2분 안에 저장된 이미지가 있을 때만 사진을 보여 줍니다.
- 이상행동 기록: 알림(비몰입 지속·상태 확인 필요) 미확인/전체, 확인 처리, 학생별 비몰입 기록과 근거 이미지 3장. 같은 학생·같은 종류 알림은 10분 안에 다시 알리지 않습니다.
- 학습 현황 분석·설정: 준비 중 안내만 있습니다.
- 데이터 부족(최근 10분 판정 가능 프레임이 예상의 절반 미만)은 0% 가 아니라 "-" 로 표시합니다.

## 남은 확인 사항

- 실제 공동 DB 의 접속 정보, 기관·학생·감독관 테이블 구조, 인증 체계.
- 이미지 원본을 둘 실제 저장소(기존 학생 시스템·객체 저장소), 보관 기간, 개인정보 처리 기준. 지금은 로컬 폴더 구현만 있고 삭제 정책이 없습니다.
- Vision AI 실제 출력 형식(분석기 구현 교체), 실제 캡처 간격. 수신 형식은 v2 로 값·신뢰값·unknown 을 받도록 준비했습니다.
- SPEC-015 Q-15: v2 판단 보류 세부 규칙(60초 초과 시 구간 끊기, presence unknown 처리) 사용자 확인.
- 판정 기준·정상 복귀 기준·간격·타임아웃·대표 사유 방식 승인.
- 점수 담당 팀원의 데이터 계약(`NonFocusScoreProvider`).
- 다중 서버로 늘릴 때 레인(현재 서버 내 실행기)을 공용 큐로 바꿀지 여부.
- [SPEC-015](../spec/015-supervisor-monitoring/spec.md) WI-01~07 의 독립 verifier 검증·reviewer 리뷰.

## 실행과 검증

실행 방법·개발용 토큰·시뮬레이터는 [supervisor-api README](https://github.com/kjyook/runners_hi_vision_ai/blob/ed96116d51c5afa86b2fad2a0d92dc53181dcac8/supervisor-api/README.md)를 봅니다.
