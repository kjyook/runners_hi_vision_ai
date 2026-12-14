# 계정 서비스의 로컬 실행

계정 서비스 실행 명령은 이 구현이 포함된 저장소 루트에서 실행한다. 아래 촬영·보고 이력은 후속 로컬 합류 작업의 기록이다.

후속 합류 작업본 source362에는 촬영 설정 확인 경로가 추가됐다. 합류 checkout에서 `rhv.capture-plan-policies.enabled=true`를 설정하려면 `rhv.capture-plan-policies.` 접두사의 `max-policies`, `max-requests`, `max-json-bytes`, `max-concurrent-requests`, `request-timeout`을 모두 명시해야 한다. 서버와 V14 스키마를 준비한 환경에서만 프론트의 `VITE_CAPTURE_PLAN_POLICY_REQUIRED=true`를 함께 사용한다. 이 모드에서 서버의 현재 촬영 정책을 확인한 뒤 시작 버튼이 열린다. 실행 중인 환경에는 새 설정을 적용하지 않았다. [촬영 설정 연결 및 검증](../reports/student-study-capture-results.md#2026-11-04-촬영-설정-확인을-학생-화면에-연결).

2026-11-04 source350에는 `CapturePlanPolicyService`와 V14 companion 저장소가 추가됐다. 현재 세션/기기/stream으로 준비 시점의 서버 촬영 정책을 고정하는 명시적 구성 요소이며 자동 Bean/HTTP route가 아니다. 기존 stream에도 현재 시점의 준비는 가능하지만 과거 발급 시점이나 이미 지난 계획 구간으로 시각/정책을 소급하지 않는다. 실제 START/STOP/확인 전송은 아직 붙이지 않았다. Context JDBC 증명이 추가되어 관련 stream/observation 기기 경계는 동일 source·holder·connection·thread를 요구한다. 새 MySQL/Flyway/기기·브라우저 검증은 미실행이다. [후속 결과](../reports/student-study-capture-results.md)를 따른다.

2026-11-04 source337의 합류 코드에는 보고용 명부 journal·V13과 기존 DirectoryTransactions/명시 bootstrap의 원자적 이력 hook이 추가됐다. 해당 합류를 실행할 때 V13이 필요하며 과거 명부를 migration에서 소급 생성하지 않는다. 새 `MysqlReportInput`은 실제 job 트랜잭션의 명부/관찰 cutoff 제공자지만 운영 job/정책/보조 생산자 등록 없이 자동 활성화하지 않는다. 새 MySQL/Flyway/인증·명부 실제 회귀는 미실행이다. [현재 발행 결과](../reports/report-publication-results.md)를 따른다.

2026-11-04 후속 합류 checkout `.local/worktrees/observation-intake`의 source254에는 내부 보고서 job용 근거 제공자 `JobEvidenceService`가 추가됐다. 실제 job registry와 저장된 선정 intent·정책을 확인하며, metadata 크기/MIME 조회와 멱등 사진 요청을 연결한다. 명시적 `forReport` 구성은 자동 Bean/스케줄러/HTTP 활성화가 아니다. 운영 policy/store·실제 보고 입력 이력·학생 응답·CSRF/HTTP 연결 및 실제 DB/브라우저 검증이 남아 있다. [발행 결과](../reports/report-publication-results.md)를 따른다.

[ADR-0007](../adr/0007-service-stack-and-account-auth.md), [SPEC-006 WI-02](../spec/006-service-access-and-roster/workitem/wi-02.md)에 따른 React·Vite / Spring Boot·MySQL 접속 기능이다. 아래 계정 서비스 명령은 저장소 루트에서 실행한다. 운영 배포·실학생 계정 발급 절차가 아니다.

## 필요한 환경

- Node 24.x(저장소 지정 범위), pnpm 11.19.0, Java 21, Docker 엔진과 Compose.
- Gradle 9.8.2 wrapper, Spring Boot 4.1.2, Vite 8.3.5와 React plugin 6.1.2를 고정했다. Gradle 배포 SHA-256은 wrapper 설정에서 확인한다.
- MySQL 8.4 이미지는 `compose.service.yml`과 Testcontainers 테스트에서 같은 digest를 사용한다. 첫 실행에는 공식 패키지/이미지 다운로드가 필요하다.
- 로컬 Compose와 일회용 테스트 MySQL은 바이너리 로그를 끈다. 바이너리 로그를 사용하는 환경에서는 V8의 트리거를 만들 권한이 있는 배포 계정으로 마이그레이션을 적용한다.
- 포트 39730(Vite), 39731(Spring Boot), 39732(MySQL). 개발 서버와 DB는 loopback에만 바인딩한다.

```sh
pnpm install --frozen-lockfile
pnpm --filter @runners-high/contracts build
mkdir -p .local
cp backend/service/.env.example .local/service.env
chmod 600 .local/service.env
```

`.local/service.env`에 서로 다른 임의의 DB 사용자/관리자 비밀번호를 설정한다. Git 제외 파일이며 실제 학생 정보·운영 비밀번호는 사용하지 않는다. `JAVA_HOME`은 설치된 Java 21을 가리켜야 한다. 시스템 Gradle 설치는 필요 없다.

## 최초 관리자와 실행

빈 DB의 첫 실행에서만 아래 값을 직접 설정한다. 기본 비밀번호·공개 가입 endpoint는 없다.

| 변수 | 로컬 입력 |
| --- | --- |
| RHV_BOOTSTRAP_ENABLED | 최초 한 번만 true |
| RHV_BOOTSTRAP_LOGIN_ID | 소문자 영문/숫자로 시작, 영문/숫자/점/밑줄/하이픈 3~64자 |
| RHV_BOOTSTRAP_PASSWORD | 12자 이상, UTF-8 기준 72바이트 이하 |
| RHV_BOOTSTRAP_FACILITY_ID | 시험 학습관 식별자 |
| RHV_BOOTSTRAP_FACILITY_NAME | 시험 학습관 표시명 |

```sh
docker compose --env-file .local/service.env -f compose.service.yml up -d --wait mysql
node --env-file=.local/service.env scripts/service/backend.mjs dev
```

별도 터미널에서 다음을 실행한 뒤 `http://127.0.0.1:39730`을 연다.

```sh
pnpm --filter @runners-high/frontend dev
```

최초 생성 성공 후 `.local/service.env`의 `RHV_BOOTSTRAP_ENABLED=false`로 바꾸고 bootstrap 비밀번호를 제거한다. 다음 서버 시작에서는 다시 초기 관리자를 만들지 않는다. 기존 계정이 있는 DB에 bootstrap을 켜면 서버가 실패하며, 생성 중 문제가 생기면 계정·학습관·권한을 함께 롤백한다.

현재 화면은 로그인·현재 학습관/역할 확인·권한 다시 확인·로그아웃을 제공한다. 학생 학습 시작/종료, 촬영, 명부 편집과 교사 보고 화면은 후속 연결 작업이다. 계정 발급 ID는 현재 전역 고유이며 같은 ID를 다른 학습관에서 중복 발급할 수 없다. 초기 계정 전달/복구 운영 UX는 WI-03에서 다룬다.

서버와 Vite는 각각 실행한 터미널에서 종료한다. DB만 멈추려면 다음 명령을 사용한다. 데이터 volume은 보존되며 비밀번호 변경만으로 기존 volume 내부 사용자의 비밀번호가 바뀌지는 않는다.

```sh
docker compose --env-file .local/service.env -f compose.service.yml stop mysql
```

## 관찰 대기열과 학생 종료 보고

15분 관찰과 1분 상태 큐를 개발 환경에서 함께 사용하려면 RabbitMQ를 시작한다.

```sh
docker compose --env-file .local/service.env -f compose.service.yml --profile observation-queues up -d --wait mysql rabbitmq
docker compose --env-file .local/service.env -f compose.service.yml exec rabbitmq rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers
```

`.local/service.env`의 `RHV_RABBITMQ_PASSWORD`에 격리된 개발용 비밀번호를 설정한 뒤 RabbitMQ를 처음 시작한다. Spring 실행 설정에는 `RHV_MESSAGING_ENABLED=true`와 `RHV_MESSAGING_URI`를 함께 설정한다. 개발 주소 형식은 `amqp://rhv_local:<URL 인코딩한 개발 비밀번호>@127.0.0.1:39733/%2f`이다. 기본 큐 이름은 15분 관찰의 `rhv.observations.interval`과 최신 상태의 `rhv.observations.live`다. 대기 메시지 수와 소비자 수를 확인한다.

15분 관찰 메시지는 6시간, 최신 상태 메시지는 3분 동안 큐에 남을 수 있다. 일시적인 처리 실패에는 설정된 재시도 간격을 적용하며, 원래 메시지의 만료 시각은 그대로 유지한다. 만료되거나 형식 오류로 거절된 메시지는 각 큐의 `.failed`에 최대 10분 동안 남는다. 학생 단말은 MySQL 반영을 확인할 때까지 전송 대기열에 같은 관찰 묶음을 보관한다. 6시간이 지나 완료 확인을 받지 못했더라도 묶음이 단말에 있고 같은 기기의 권한이 유효하면 동일한 묶음으로 다시 접수할 수 있다.

RabbitMQ 활성 시 15분 제출의 본문 읽기·작업 대기·처리 중 요청에는 인스턴스별 `RHV_STUDY_INTERVAL_MQ_MAX_IN_FLIGHT`(기본 80, 최대 256)을 적용한다. 제출 작업은 `RHV_STUDY_INTERVAL_MQ_ADMISSION_WORKERS`(기본 4) 이내에서 권한 확인, MySQL 임시 저장, 브로커 확인을 수행한다. 작업 수는 제출 한도와 `RHV_MESSAGING_PUBLISH_CONCURRENCY` 이내로 제한된다. 전달 조회는 별도 실행기를 쓰며 제출 한도와 같은 최대 대기 건수, 제출 작업 수와 기존 `RHV_STUDY_INTERVAL_MAX_CONCURRENT_REQUESTS` 중 작은 값의 작업자를 사용한다. 요청 기한은 기존 `RHV_STUDY_INTERVAL_REQUEST_TIMEOUT`이 적용되며 대기 시간도 포함한다. 제출 한도를 높이면 `RHV_STUDY_INTERVAL_MAX_JSON_BYTES` 및 파싱 자료에 필요한 인스턴스 메모리도 고려한다. 준비 요청과 RabbitMQ 비활성 경로에는 기존 실행 한도를 적용한다.

V49부터 15분 전달 행은 반영되기 전까지 원문을 임시로 보존하며 최초 보관 24시간이 지나면 복구 발행을 중지한다. 학생·운영일별 미반영 본문 예산은 8 MiB다. 한도에 도달하면 서버가 503을 반환하고 단말이 원문을 보존한다. 발행 확인 전에는 기본 30초, 발행 확인 뒤에는 2분이 지나도 반영되지 않은 전달을 재발행 대상으로 검토한다. 복구 스케줄러는 기본 15초 간격에 최대 8건씩 처리한다. 최종 영수증 확정 시 원문을 지운다. 만료 원문은 MQ 설정과 별개로 기본 15초마다 최대 500건 정리한다. 복구 발행은 최초 접수의 확인 상태를 보존한다. 기존 접수 권한이 만료된 원문은 자동 재발행을 멈추고, 현재 인증을 통과한 같은 기기의 원문 재접수를 기다린다.

새 서버의 202 응답에는 `Location: /api/study-intervals/deliveries/<id>`가 들어 있다. 단말은 현재 계정·기기 인증으로 GET을 보내 대기와 최종 영수증을 구분한다. 대기 조회는 지연과 분산을 적용하며, 새 접수가 필요한 응답에서만 기존 원문을 다시 사용한다. Location을 제공하지 않는 이전 서버의 처리 방식도 지원한다.

학습 종료 화면은 `POST /api/study/session/end`로 종료 명령을 보낸다. RabbitMQ가 활성화된 서버는 본문과 현재 계정·기기 권한을 검증한 뒤 `rhv.observations.end`의 발행 확인을 받고 202를 반환한다. 이 응답은 접수 상태다. 단말은 `POST /api/study/session/end/receipt`에 같은 명령을 보내 종료 반영을 확인한다. END 컨슈머가 세션 상태와 종료 보고 예약을 함께 커밋하면 학생은 종료 완료를 확인할 수 있고, 기존 종료 보고 스케줄러가 작업을 처리한다.

END HTTP 접수와 브로커 발행에는 `RHV_STUDY_MAX_CONCURRENT_END_REQUESTS`(기본 128), 접수 제한 시간에는 `RHV_STUDY_END_REQUEST_TIMEOUT`(기본 15초), 컨슈머 수에는 `RHV_MESSAGING_END_CONSUMERS`(기본 2)를 적용한다. 128은 개발 초기 설정으로 운영 처리량을 보장하지 않는다. END 메시지의 큐 보관 한도는 6시간이며 소비 시 현재 권한을 다시 검증한다. 종료 접수 지연, END 큐 대기, 실제 MySQL 종료 반영, 보고 발행 지연을 따로 측정한다. RabbitMQ를 끈 환경에서는 기존 동기 END를 사용한다.

기본 1분 간격의 `observation_queue`는 큐별 대기량과 실패 큐 대기량, 컨슈머 수, 현재 프로세스의 발행 실패·재전달 요청·거절 누계를 기록한다. `interval_recovery_backlog`는 임시 보관 건수와 최고 대기 나이를 기록하고, `live_observation_backlog`는 최신·만료 미반영을 구분한다. `interval_recovery`는 재발행 결과를 기록하며, `interval_delivery_expiry`는 만료 정리 건수를 기록한다. 실패 큐 유입 또는 미반영 증가가 계속되면 같은 시각의 브로커와 MySQL 상태를 대조한다. 로그에는 학생 식별자·원문을 남기지 않는다. 보고서와 분리된 큐 유지보수 스케줄러의 주기는 `rhv.messaging.telemetry.poll-delay`, `rhv.messaging.interval-recovery.poll-delay`로 설정할 수 있다.

이전 개발용 큐에 다른 RabbitMQ 인수가 설정되어 있다면 기존 인수를 바꾸는 대신 `RHV_MESSAGING_QUEUE_PREFIX`에 새 접두사를 지정해 별도 개발 큐를 사용한다.

구간 동기화가 설정된 환경에서 V48 마이그레이션을 적용하고 `RHV_END_REPORT_ENABLED=true`로 실행하면 학생별 종료로 보고서가 시작된다. 이전 개발 일정의 `RHV_INTERVAL_REPORT_PUBLICATION_ENABLED`는 기본값인 `false`로 둔다.

## 검사

```sh
pnpm check
pnpm service:check
```

`pnpm check`는 문서/하네스, TypeScript 계약·기존 연구 모듈, Vite lint/typecheck/test/build와 Java `check bootJar`를 포함한다. `pnpm service:check`는 Java 부분만 실행한다. Java 검사는 Testcontainers의 일회용 실제 MySQL을 사용하며 `.local/service.env`나 수동 실행 DB를 사용하지 않는다. Docker 사용 불가·필수 테스트 실패는 성공으로 생략하지 않는다.

기존 권한 계약의 비교 fixture를 다시 만들 때는 변경 사유와 기존 원본 보존을 먼저 확인한다. 생성기는 기존 TypeScript 정책으로 708개 입력/기대값을 만든다. Java 테스트가 실패했다는 이유로 기대값을 변경하지 않는다.

```sh
pnpm --filter @runners-high/contracts build
node scripts/service/generate-access-golden.mjs
```

`.github/workflows/ci.yml`에서 Java 21을 설정하고 동일한 `pnpm check`를 실행한다. 브라우저 화면 확인과 네트워크 오류·세션 만료 등 실제 관찰 근거는 작업 결과에서 별도로 기록한다.

## 세션과 요청 계약

- `GET /api/auth/csrf`: 변경 요청용 토큰. 로그인·로그아웃 뒤 새로 조회한다.
- `POST /api/auth/login`: form-urlencoded `username`, `password`와 `X-CSRF-TOKEN`. 성공 204.
- `GET /api/auth/session`: 현재 계정과 학습관 membership만 반환한다. 세션 ID·비밀번호 해시를 반환하지 않는다.
- `POST /api/auth/logout`: CSRF 필요, 서버 세션 폐기 후 204.
- 401(인증 실패/만료), 403(CSRF), 429(시도 제한), 503(DB/세션 저장소 장애)를 구분한다. 저장 실패를 로그인 성공이나 빈 권한으로 표시하지 않는다.
- 공통 권한 검사는 서버 인증 principal의 accountId와 현재 MySQL 상태를 사용한다. 클라이언트가 보낸 role/facility/student 주장만으로 접근을 허용하지 않는다.

운영은 HTTPS·동일 출처 라우팅, Secure·HttpOnly·SameSite 쿠키가 기본이다. local profile만 HTTP 연구를 위해 Secure=false이며 유휴 30분·절대 12시간과 요청 제한 수치는 개발값이다. 운영값은 `RHV_SESSION_IDLE_TIMEOUT`, `RHV_SESSION_ABSOLUTE_TIMEOUT`, `RHV_LOGIN_MAX_ATTEMPTS`, `RHV_LOGIN_WINDOW`, `RHV_LOGIN_MAX_TRACKED_ORIGINS`, `RHV_LOGIN_MAX_CONCURRENT`로 명시해야 한다. 운영 보관/배포/확장·복구 검증을 이 로컬 구성의 완료로 간주하지 않는다.


## 학생 촬영·고정 A 모델의 개발 연결

2026-11-04 현재 합류 checkout은 `.local/worktrees/observation-intake`다. 이 checkout에는 학생 세션·촬영·원본 정리·metadata 대기열과 모델 연결 소스가 있다. 아래는 별도 로컬 자산 패키징이며 실제 native 추론·브라우저·서버 통합 검증 완료를 뜻하지 않는다. 새 B 모델은 최신 연구에서도 채택 후보가 없어 미준비 상태를 유지한다.

아래 명령은 합류 checkout 루트에서 실행한다. `STUDY_MODEL_SOURCE_ROOT`는 기존 `.local/vision-classifiers-v15`와 `.local/vision-candidates-v1` 원본 자산이 있는 최초 저장소 경로다. 자산이 없거나 SHA가 다르면 실패하며 다운로드/다른 모델로 대체하지 않는다. 용량·시간 값은 모두 명시해야 하고 아래는 개발 예제다.

```sh
STUDY_MODEL_SOURCE_ROOT=/path/to/runners_hi_vision_ai
node --experimental-transform-types scripts/service/prepare-student-model-assets.mjs \
  --source-root "$STUDY_MODEL_SOURCE_ROOT" \
  --output "$PWD/frontend/public/study-models" \
  --max-image-bytes 8388608 --max-image-pixels 16777216 \
  --prepare-timeout-ms 60000 --inference-timeout-ms 5000
```

명령은 v15 ONNX·고정 runtime 세 파일과 정책/순수 코드 SHA를 확인하고 해시가 포함된 이름으로 자산을 저장한 뒤 manifest를 마지막에 기록한다. `frontend/public/study-models`는 Git 제외다. 기존의 다른 내용이나 symlink를 덮어쓰지 않는다. 이 명령은 서버/브라우저를 실행하거나 환경 변수를 활성화하지 않는다.

엎드림 오판을 줄이는 연구용 보정본은 위 명령에 `--decision-policy desk-margin-v2 --manifest-version v15-desk-margin-v2`를 추가해 만든다. 옵션을 생략하면 기존 v15 정책을 사용한다. 보정본은 가시성 검사를 통과한 엎드림 양성 중 시그모이드 점수가 0.50 이상 0.80 미만인 경우만 `unknown`으로 보류한다. 이 값은 로컬 실험용이며 실제 엎드릴 확률로 해석할 수 없다. 다른 네 항목과 기존 보류는 유지한다.

보정본의 `behavior`에는 새 `decisionPolicyHash`가 들어간다. 검증한 로컬 환경에서는 이 항목을 서버 모델 레지스트리에 별도로 추가하고 레지스트리 버전을 올린다. 기존 항목은 보존한다. 새 manifest로 전환할 때 진행 중인 학습이 끝났는지 확인한다. 기존 관찰값과 발행본은 소급해서 수정하지 않는다.

실행 결과의 `manifestUrl`을 개발자의 `frontend/.env.local`의 `VITE_STUDY_MODEL_MANIFEST_URL`로 명시하고 이후 Vite를 시작할 수 있다. 이 작업에서는 해당 변수를 설정하지 않았다. 설정이 없으면 모델 미설정으로 표시하며 성공/빈자리/집중도0으로 채우지 않는다. 설정 후에도 학생의 명시적 촬영 준비 동작에서만 모델을 읽는다. 모델·runtime bytes는 공개된 같은 origin의 `/study-models/` 경로만 요청하며 사진·계정 인증정보를 보내지 않는다.

현재 A는 두 입력 영역과 v11~v15의 고정 판정 코드를 사용하는 `v15-spatial-repair`다. manifest의 모델 해시와 `preprocessVersion`은 기존 값으로 고정한다. `decisionPolicyHash`는 기본 정책(`behavior-v15-policy.ts`) 또는 별도 보정 정책(`desk-resting-policy.ts`)의 값과 일치해야 한다. 서버 model registry는 별도 권한이며 현재 기본 unverified를 바꾸지 않았다. schema 호환·과거 수치 parity와 실학생 품질·새 B 채택은 별도다. 새 B가 없으면 focus not_run/model_unavailable와 null 값을 기록하고 머리/시선/가시성이나 점수를 만들어내지 않는다.

학생 흐름은 원본 저장 시도 → 촬영 metadata 대기열 → 같은 Blob의 A 판독 → 독립 B 상태 → 분석 metadata 대기열이다. 폴더/용량 실패에도 가능한 A 결과 전송을 계속하며 대기열 저장 실패·권한/학습 중단 때 새 작업을 막는다. 전송 응답 유실은 같은 payload·ID·시각·TTL로 재확인한다. 단계별 모델 시간 제한과 전체 촬영 `processingTimeoutMs`는 별도이며 총 처리 예산은 저장·해시·A/B·대기열 시간을 포함해야 한다. 예제 수치의 실제 기기 적합성은 미검증이다.

현재 물리 브라우저의 Blob module/CSP·WASM 실행·메모리·실제 이미지 수치/판정 parity, 학생 기기 지속 실행, 서버 현재 권한과의 종단 간 검증은 남아 있다. 자세한 상태는 [학생 촬영 결과](../reports/student-study-capture-results.md)와 [WI-03](../spec/007-student-study-capture/workitem/wi-03.md)를 따른다.

## 보고 발행·선정 ledger의 Java 개발 연결

현재 합류 source는 보고Java252 v2다. ReportJobRegistry는 서버가 등록한 시설/운영일/정책hash/validFrom·validUntil만 허용하며 기본job/자동Bean/cron을 만들지 않는다. 발행정책hash는 supplied period·first/supplement cutoff·aggregation/evidence정책·templateVersion에 묶인다. 실제input provider는 요청받은불변cutoff의 일관된명부/세션/계획/촬영/분석snapshot을 읽어야 하며 연구fixture를운영공급자로등록하지 않는다.

MysqlReportPublicationRepository는 명시적ReportJobTransactions로발행하고 현재 SessionBoundTransactions로교사조회/report-target사진선정을확인한다. 실제선정port가생겼어도 report/evidence service·HTTP route가자동활성되지는않는다. 운영policy/store·job입력/사진dispatch·학생전송과auth/CSRF후filter/controller등록이남아있다. details와실제실행여부는 [발행결과](../reports/report-publication-results.md)를따른다. 이번범위에서는actualDB/서버/브라우저를기동하지않았다.


## 학생 단말의 15분 동기화 모드

서버의 `/api/study-intervals/prepare`·`/sync`, 실제 촬영 stream·clock·정책·START/STOP 경로와 학습관 운영일 registry를 준비한 개발 환경에서 Vite를 실행한다. 학생 화면은 V45 기준으로 15분 동기화를 사용한다. 서버의 `RHV_STUDY_INTERVALS_ENABLED` 및 정책/기술 한도는 [서버 연결](local-development.md#단말-15분-동기화의-개발-연결)을 따른다. 촬영 정책과 시작·종료 제어 전송도 필요하다. A 모델 자산 manifest와 모델 provenance 등록은 기존 절차를 적용한다. 설정이 없거나 맞지 않으면 준비 실패를 표시한다.

단말은 A 판독 상세를 먼저 계정·학생·기기별 IndexedDB에 저장한다. 상세는 최초 영속 저장 기준7일이며 원사진의 OS 폴더 보관·선정사진 전송과 별도다. 닫힌15분 구간과 종료 부분 구간을 고정 outbox로 만들고 기기별 분산 시점에 전송한다. START/STOP 제어는 기존 즉시 전송을 유지한다. 이 모드에서는 사진별 capture/analysis HTTP와 기존 전체사진 evidence polling을 실행하지 않는다.

기본 구간 ACK와 최근30분 ACK는 독립 저장한다. 앞선 source나 정정이 미도착하면 기본 ACK를 유지하면서 최근 상태를 재시도한다. 원문·hash·최초 receipt는 재시작/응답 유실에도 바꾸지 않는다. 상세7일 정리는 outbox ACK나 서버 확정분을 삭제하지 않으며 미전송 만료/저장 실패를 성공으로 표시하지 않는다. 브라우저의 영속 저장 승인/용량 확인 결과와 남은 전송·실패 상태를 함께 표시한다.

V45 전환 전에 구형 단말의 미전송 자료를 먼저 동기화하고, 구형 수신 경로와 기존 발행 작업을 정리한다. V29에서 올릴 때는 V30이 쓰기 중지 상태의 구형 단건 판독·서버 전송 자료와 미완료 보고 작업을 첫 영구 스키마 변경 전에 검사한다. V45가 퇴역 직전 같은 조건을 다시 검사한다. 실패하면 우선 백업과 실패한 버전의 변경 여부를 확인한다. 영구 스키마 변경이 시작된 뒤 실패한 경우에는 백업을 복원한 복제본으로 다시 검증한다. 보고/선정사진/교사 구간 조회의 새 후속 WI 완료는 각 WI 결과에 따르며 이 단말 연결만으로 완료로 표시하지 않는다.
