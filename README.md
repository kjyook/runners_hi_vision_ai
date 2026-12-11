# 러너스 하이

학생 태블릿에서 사진을 분석해 자리 비움이나 엎드림이 관찰된 시점을 기록합니다.
교사는 학습 종료 보고서에서 먼저 살펴볼 학생과 그 이유를 확인하고, 같은 학습관의 관리자는 촬영 기기에 원본 사진을 요청할 수 있습니다.

**현재 상태** · 서비스 개발을 마쳤고 운영 전입니다. 아직 사용자는 없으며 아래 수치는 모두 로컬에서 합성 데이터로 시험한 결과입니다.

## 관찰에서 보고서까지

```mermaid
flowchart LR
    T[학생 태블릿] --> A[접수 API] --> Q[RabbitMQ] --> W[큐 처리] --> D[(MySQL)]
    D --> R[보고서 발행] --> V[교사 화면]
    D --> E[만료 자료 정리]
```

- [`frontend/src/`](frontend/src/) · React, TypeScript, Vite로 학생·교사 화면을 만들었습니다. 사진 원본은 태블릿에 보관하고 관찰 결과를 서버에 보냅니다.
- [`backend/src/main/`](backend/src/main/) · Java 21, Spring Boot로 접수 API와 큐 소비자, 보고서 발행 및 정리 작업을 구현했습니다. RabbitMQ로 요청을 전달하고 MySQL에 처리 결과를 저장합니다.
- [`packages/contracts/`](packages/contracts/)에는 공통 데이터 형식과 검증 코드가, [`experiments/`](experiments/)에는 모델·부하 실험이 있습니다. Next.js와 NestJS는 초기 골격으로 현재 서비스에서는 사용하지 않습니다.

## 대표 작업

| 문제 | 바꾼 것 | 결과 | 보고서 |
| --- | --- | --- | --- |
| DB 쓰기가 늦어지면 학습 종료도 지연 | [#117](https://github.com/kjyook/runners_hi_vision_ai/pull/117) 종료 요청을 큐에 먼저 접수하고 반영 여부를 따로 조회 | DB 행이 잠겨도 접수 가능 | [종료 검증](docs/spec/027-queued-study-end/workitem/wi-01.md#검증-결과) |
| 관찰이 한꺼번에 들어오면 HTTP 503 발생 | [#119](https://github.com/kjyook/runners_hi_vision_ai/pull/119) 제출과 반영 조회의 대기열·한도를 분리 | 첫 제출 503은 64명 시험에서 0건, 128명 시험에서 43건 | [부하 시험](docs/reports/study-service-load-results.md) |
| 만료 자료를 병렬로 삭제할 때 교착 발생 | [#122](https://github.com/kjyook/runners_hi_vision_ai/pull/122) 학습관별로 작업을 나누고 삭제할 상세 행을 기본 키로 지정 | 워커 4개로 32회 반복 시 교착 4회 → 0회 | [삭제 실험](docs/reports/facility-retention-results.md) |
| 기기 권한 갱신 때 촬영과 이석 기록이 끊김 | [#97](https://github.com/kjyook/runners_hi_vision_ai/pull/97) 촬영 재개, [#99](https://github.com/kjyook/runners_hi_vision_ai/pull/99) 서버가 확인한 자동 갱신 전후의 관찰을 연결 | 갱신 전후에 걸친 긴 이석도 한 번으로 집계 | [촬영](docs/spec/007-student-study-capture/workitem/wi-05.md#검증-결과) · [집계](docs/spec/021-renewal-observation-continuity/workitem/wi-02.md#검증-결과) |
| 동시 종료 시 보고서가 다음 실행까지 대기 | [#134](https://github.com/kjyook/runners_hi_vision_ai/pull/134) 한 번에 최대 128건까지 연속 처리 | 128명 동시 종료 시 발행 p95가 9.891초 → 7.090초로 28.3% 단축 | [발행 실험](docs/reports/end-report-count-cap-handoff.md) |

## 로컬 실행과 테스트

Node.js 24.19.0, pnpm 11.19.0, Java 21, Docker Compose를 준비합니다. 저장소 루트에서 `backend/service/.env.example`을 `.local/service.env`로 복사하고 [실행 안내](docs/setup/service-auth.md)에 따라 DB 비밀번호와 RabbitMQ 연결 정보를 설정합니다. 초기 관리자 생성은 빈 DB에서 한 번만 켭니다.

```sh
pnpm install --frozen-lockfile
pnpm --filter @runners-high/contracts build
docker compose --env-file .local/service.env -f compose.service.yml --profile observation-queues up -d --wait mysql rabbitmq
node --env-file=.local/service.env scripts/service/backend.mjs dev
```

다른 터미널에서 `pnpm --filter @runners-high/frontend dev`를 실행하고 `http://127.0.0.1:39730`을 엽니다. [촬영 모델](docs/setup/service-auth.md#학생-촬영고정-a-모델의-개발-연결)과 [관찰 동기화](docs/setup/service-auth.md#학생-단말의-15분-동기화-모드)는 별도 설정이 필요합니다.

공통 계약 테스트는 `pnpm --filter @runners-high/contracts test`, 전체 검사는 `pnpm check`로 실행합니다.

## 역할 분담

2인 팀에서 **kjyook**은 태블릿 모델 실행, 관찰 자료 접수와 대기열, 보고서 발행, 만료 자료 정리를 맡았습니다. **팀원**은 초기 교사 화면과 실시간 현황 API, 로그인을 맡았습니다. 개발에 사용한 AI 도구는 Codex와 Claude Code입니다.
