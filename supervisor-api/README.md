# supervisor-api

감독관 모니터링 백엔드(Spring Boot 3.3 · Java 21 · MySQL 8.4 · Flyway). 구조·데이터 흐름·판정 규칙은 [감독관 모니터링 아키텍처](../docs/service/supervisor-monitoring.md)를 봅니다. 판정 기준은 모두 팀 승인 전 제안값입니다.

## 실행 (로컬)

Docker Desktop 을 켠 뒤 아래 명령을 한 줄씩 실행합니다.

```sh
cd supervisor-api
docker compose up -d
./gradlew bootRun
```

`http://127.0.0.1:8080` 에서 `local` 프로파일로 뜹니다. 개발용 기관·학생·토큰 시드가 들어가고, 캡처 이미지는 `./local-images` 에 저장됩니다.

이전 버전을 실행한 적이 있어 Flyway 오류(checksum mismatch 등)가 나면, 로컬 DB 를 한 번 비우고 다시 실행합니다.

```sh
docker compose down -v
docker compose up -d
```

프론트(저장소 루트에서):

```sh
pnpm install
pnpm --filter @runners-high/contracts build
pnpm --filter @runners-high/frontend dev
```

| 화면 | 주소 | 토큰 |
| --- | --- | --- |
| 감독관 대시보드 | http://127.0.0.1:3000/supervisor | `dev-supervisor-a` |
| 학생 카메라(개발용) | http://127.0.0.1:3000/student | `dev-student-101` ~ `dev-student-108` |

## 실제 DB 연결 (shared 프로파일, 준비만 됨)

```sh
cp .env.example .env
```

`.env` 에 실제 값을 채운 뒤 실행합니다. `.env` 는 Git 에 올리지 않습니다.

```sh
set -a; source .env; set +a
./gradlew bootRun
```

- 접속 정보는 `SUPERVISOR_DB_URL`·`SUPERVISOR_DB_USERNAME`·`SUPERVISOR_DB_PASSWORD` 환경 변수로만 받습니다.
- Flyway 는 감독관 전용 테이블(`db/migration`)만 만듭니다. 이력 테이블은 `supervisor_flyway_history` 로 따로 둡니다.
- 기관·학생·감독관은 실제 DB 의 테이블을 읽습니다. 이름이 다르면 `SUPERVISOR_TABLE_*` 로 바꾸고, 컬럼이 다르면 같은 컬럼을 노출하는 뷰를 만듭니다. 필요한 컬럼은 [아키텍처 문서](../docs/service/supervisor-monitoring.md#실제-db-연결-준비-shared-프로파일)에 있습니다.
- 시작할 때 스키마를 검증(`ddl-auto=validate`)하므로, 맞지 않으면 바로 오류로 알려 줍니다.

## 개발용 토큰 (local 시드, 실제 계정 아님)

| 토큰 | 주체 | 범위 |
| --- | --- | --- |
| `dev-supervisor-a` / `dev-supervisor-b` | 감독관 | A 독서실(학생 101~108) / B 학원(201~202) |
| `dev-student-101` ~ `dev-student-108` | 학생 기기 | 자기 학생의 프레임·이미지만 전송 |
| `dev-ingest-a` / `dev-ingest-b` | 수집 서비스 | 각 기관 학생의 프레임 전송 |

## 가상 프레임 (선택)

카메라 없이 8명의 흐름을 보려면 백엔드를 켠 상태에서 저장소 루트에서 실행합니다. 실제 AI·학생 데이터가 아닙니다.

```sh
node supervisor-api/scripts/simulate-frames.mjs --speed 20
```

## 요청 예

이미지와 결과를 함께 보냅니다(202 접수 → 비동기 판정).

```sh
curl -X POST http://127.0.0.1:8080/api/vision/frames \
  -H 'Authorization: Bearer dev-student-102' \
  -F 'metadata={"studentId":102,"sessionId":"session-abc","frameId":"frame-001","capturedAt":"2026-11-06T14:30:00+09:00","categories":{"presence":true,"lyingDown":false,"phoneUsage":true,"headDown":true,"handVisible":true}};type=application/json' \
  -F 'image=@frame.jpg;type=image/jpeg'
```

AI 모델의 신뢰값과 판단 불가(`unknown`)를 함께 보낼 때는 카테고리 값을 `{ "value", "confidence" }` 로 씁니다(SPEC-014 v2). 신뢰값은 0~1 이고 생략할 수 있으며, 저장·표시만 하고 판정에는 쓰지 않습니다.

```sh
curl -X POST http://127.0.0.1:8080/api/vision/results \
  -H 'Authorization: Bearer dev-ingest-a' -H 'Content-Type: application/json' \
  -d '{"studentId":102,"sessionId":"session-abc","frameId":"frame-002","capturedAt":"2026-11-06T14:30:20+09:00","categories":{"presence":{"value":true,"confidence":0.97},"lyingDown":{"value":false,"confidence":0.9},"phoneUsage":{"value":"unknown","confidence":0.41},"headDown":"unknown","handVisible":true}}'
```

처리 결과를 확인합니다.

```sh
curl -H 'Authorization: Bearer dev-student-102' http://127.0.0.1:8080/api/vision/frames/frame-001
```

## 테스트

```sh
./gradlew engineTest
```

```sh
./gradlew test
```

`engineTest` 는 순수 판정 엔진 단위 테스트라 Docker 가 필요 없습니다. `test` 는 Testcontainers MySQL 통합 테스트까지 돌리므로 Docker 가 필요합니다.

| 테스트 | 확인 내용 |
| --- | --- |
| `MonitoringEngineTest` | 행동별 임계값 경계, 정상 1장/2장, 복합·번갈아 감지, 애매 행동, 역순·지연·누락·분석 불가·수신 끊김·세션 초기화, 알림 1회·재진입, 학생별 분리 |
| `EvidenceSelectorTest` | 근거 이미지 3장 선택, 참조 누락, 중복 참조 |
| `StompAuthChannelInterceptorTest` | 자기 기관 채널만 구독 허용 |
| `SupervisorFlowIntegrationTest` | 202 접수 → 비동기 판정 → 비몰입 알림 1회·근거 3장, 3분류(의심=확인 필요), 중복·역순, 권한 차단, 이미지 업로드·감독관 확인·형식 거부, 휴식 세션, 입력 검증 |
