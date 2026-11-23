# 로컬 실행과 검증

사진 원본은 학생 촬영 단말 폴더에 보관한다. 기존 서버 사진 정책을 담은 raw 보고의 예약 발행을 전환할 때는 새 운영일부터 적용한다. 기존 보고의 정책 해시는 그대로 보존한다. 현재 앱은 구간·보고의 선택 근거 ID를 표시하고 촬영 단말의 사진 찾기에서 파일명을 확인한다. 이전 사진 업로드·다운로드 설정은 서비스 실행에서 활성화되지 않는다. [사진 저장 결정](../adr/0009-local-photo-references-only.md)

계정 서비스는 [ADR-0007](../adr/0007-service-stack-and-account-auth.md)의 React·Vite / Java·Spring Boot·Gradle / MySQL을 사용한다. 실행과 시험용 환경 설정은 [계정 서비스 실행 안내](service-auth.md)를 따른다. 아래 Next.js/NestJS 명령은 기존 웹 Vision 연구 환경을 재현할 때 사용한다.

## 런타임과 설치

Node.js 24.19.0(`.node-version`), pnpm 11.19.0(`packageManager`)을 사용합니다. 하나의 pnpm-lock.yaml로 frontend/backend/packages 의존성을 관리합니다. 루트에서 실행합니다.

```sh
pnpm install --frozen-lockfile
pnpm --filter @runners-high/contracts build
pnpm --filter @runners-high/frontend legacy:dev
# 별도 터미널
pnpm --filter @runners-high/backend dev
```

프론트 `http://localhost:3000`, API `http://127.0.0.1:3001/health`. frontend가 연결 상태를 읽으며 API가 꺼져도 실제 분석/학생 결과를 만들지 않습니다. 계정 접속은 위 계정 서비스의 별도 실행 경로에서 확인합니다.

## 환경 변수

웹 로컬 Vision 실험은 `/vision-lab`에서 실행하며 backend에 의존하지 않습니다. 고정 모델 자산·실제 독서실 사진·정답/split·측정 재현은 [웹 실험 안내](web-vision-lab.md)를 따릅니다.

| 영역 | 변수·기본값 | 의미 |
| --- | --- | --- |
| frontend | API_URL=http://127.0.0.1:3001 | 서버에서 health를 읽는 backend 주소; public 변수 아님 |
| backend | PORT=3001 | API 포트 |
| backend | HOST=127.0.0.1 | API listen 주소 |

기본 실행에는 별도 env 파일이 필요하지 않습니다. 설정을 바꿀 때 각 영역의 예제를 복사합니다.

```sh
cp frontend/.env.example frontend/.env.local
cp backend/.env.example backend/.env
```

Next.js가 frontend/.env.local을 읽고, backend의 dev/start 명령은 Node의 `--env-file-if-exists=.env`로 backend/.env를 읽습니다. backend/.env 변경 후에는 프로세스를 다시 시작합니다. 실제 key·이미지·학생 데이터는 넣지 않습니다. PORT는 backend 범위에만 설정하고 두 앱에 같은 포트 값을 공유하지 않습니다. API 포트를 바꾸면 frontend의 API_URL도 해당 주소에 맞춥니다.

## 검증 명령

| 명령 | 범위 |
| --- | --- |
| pnpm docs:check | 문서 링크/역할/템플릿/의존성·참고 파일 무결성 |
| pnpm lint | workspace ESLint |
| pnpm typecheck | workspace TypeScript |
| pnpm test | backend 등 실제 정의된 테스트; 모든 영역의 UI 검증을 의미하지 않음 |
| pnpm build | 공유 계약 선행 후 frontend/backend build |
| pnpm check | 문서·하네스, lint/typecheck/test/build, Java check/bootJar, 마지막 문서 연결 재검사. Java 21과 Docker 필요 |

CI는 [ci.yml](../../.github/workflows/ci.yml)에 같은 lockfile 설치·check 흐름을 정의합니다. 현재 로컬 성공과 원격 CI 실행 결과는 구분합니다. 외부 모델 API·실사진 성능 검증은 포함되지 않습니다. 실제 수행/한계는 [bootstrap](../reports/bootstrap.md)에 기록합니다.

## 게시 전 확인

이 절은 **PR 게시 전**에 적용합니다. 사용자와 함께 하는 작은 수정은 필요한 자체 검사와 결과 기록으로 진행하며, PR을 올리지 않는 동안 verifier·reviewer 호출과 pre-pr 실행은 필수가 아닙니다. 작은 수정이라도 PR로 올릴 때는 두 역할의 승인을 받아 [PR 템플릿](../pull_request_template.md)에 기록합니다.

pre-pr는 원격 target fetch·정확한 base·깨끗한 committed source·현재 verifier/reviewer 근거·스펙/작업 범위와 실제 check를 확인하는 기술 검사입니다. 아직 commit/base가 없으면 실패하는 것이 정상이며 최초 게시 절차는 [workflow bootstrap](../agent/workflow.md#빈-저장소-bootstrap)을 따릅니다. 검사 통과는 게시·상태 변경·병합 권한이 아닙니다.

```sh
pnpm pre-pr --help
pnpm pre-pr --base develop --mode feature --workitem docs/spec/001-feature/workitem/wi-01.md --evidence .local/pre-pr/evidence.json
pnpm pre-pr --base develop --mode docs --evidence .local/pre-pr/evidence.json
```

위 feature 경로는 사용법 예시이며 현재 해당 기능 문서는 없습니다. feature 모드는 승인된 현재 버전과 WI, TODO의 reviewing 상태, 필수 의존성의 실제 base 반영까지 확인합니다. docs 모드는 문서와 하네스 연결만 허용하며 코드·실행 설정 변경에는 사용할 수 없습니다. `--base`는 develop 또는 main입니다.

커밋과 fetch한 base가 있는 뒤 verifier/reviewer의 실제 결과를 아래 형식으로 모읍니다. 보고서와 JSON은 Git 제외된 `.local/pre-pr/` 안 일반 파일로 둡니다. 표시된 자리표시자를 실제 값으로 바꿔야 하며, 파일이 존재하는 것만으로 검증·리뷰를 대신할 수 없습니다.

```json
{
  "schemaVersion": 1,
  "mode": "feature",
  "sourceSha": "<검증한 source commit SHA>",
  "baseSha": "<fetch한 target commit SHA>",
  "specId": "SPEC-001",
  "workitemId": "SPEC-001-WI-01",
  "requirementsVersion": 1,
  "verifier": {
    "status": "pass",
    "sourceSha": "<동일 source SHA>",
    "baseSha": "<동일 base SHA>",
    "reportPath": ".local/pre-pr/verifier.md"
  },
  "reviewer": {
    "status": "pass",
    "sourceSha": "<동일 source SHA>",
    "baseSha": "<동일 base SHA>",
    "reportPath": ".local/pre-pr/reviewer.md"
  }
}
```

docs 모드는 mode를 docs로 바꾸고 specId/workitemId/requirementsVersion을 생략합니다. 검사는 실제 pnpm check 후 source·근거 파일·원격 base가 그대로인지 다시 확인합니다. base가 바뀌면 fetch와 필요한 verifier/reviewer 근거 갱신 후 전체 gate를 다시 실행합니다. sandbox의 Git network 실패는 자격증명 변경 전에 좁은 권한으로 재시도합니다.

### develop → main 통합 검사

현재 pre-pr wrapper는 단일 workitem과 문서 정비를 지원합니다. 완료된 WI를 모은 develop → main 통합 PR은 아래 동등한 수동 gate를 사용합니다. done을 reviewing으로 되돌리거나 제품 변경을 docs 모드로 통과시키지 않습니다. 아직 실제 통합 PR에 실행한 절차가 아니며, 현재 unborn HEAD에는 적용할 수 없습니다.

1. 부모가 게시 요청 범위와 포함 WI 목록을 확정하고 PR 템플릿 전체를 읽습니다. 각 WI의 승인 버전·done·실제 PR 리뷰·병합/squash SHA와 기능 전체 통합 검증 기록을 확인합니다. 포함 목록과 제외한 후속 작업을 기록합니다.
2. 아래 명령을 같은 shell에서 순서대로 실행해 main/develop을 각각 fetch하고 즉시 SHA를 기록합니다. 작업 공간은 깨끗해야 합니다. 일반 경로의 HEAD는 실제 원격 develop과 일치해야 하며, 이력이 갈라졌다면 3번의 출시 후보 절차로 이어갑니다. Git network는 필요한 scoped 권한으로 실행합니다.

```sh
git fetch --no-tags origin refs/heads/main
release_main_base_sha="$(git rev-parse --verify 'FETCH_HEAD^{commit}')"
git fetch --no-tags origin refs/heads/develop
release_develop_sha="$(git rev-parse --verify 'FETCH_HEAD^{commit}')"
release_source_sha="$release_develop_sha"
test -z "$(git status --porcelain=v1 --untracked-files=all)"
git merge-base --is-ancestor "$release_main_base_sha" "$release_develop_sha"
```

3. main base 포함 여부가 실패하면 squash 뒤 이력·tree와 필요한 동기화를 검토합니다. 동기화의 커밋·게시·원격 강제 갱신은 별도 권한이며, 허가된 방법으로 해결한 뒤 SHA 확보부터 다시 시작합니다. 변경이 없으면 통합 PR을 만들지 않습니다. 각 포함 WI의 실제 squash SHA가 release_develop_sha의 ancestor인지 `git merge-base --is-ancestor`로 확인하고, base와 source 사이 전체 코드·문서 diff가 요청한 통합 범위와 일치하는지 리뷰합니다.

   분기 이력이 갈라졌고 현재 기능 트리를 출시하도록 승인받았다면 정확히 fetch한 develop과 main을 순서대로 부모로 하는 출시 후보를 사용할 수 있습니다. 후보를 별도 브랜치에 만들고, 검증할 checkout을 이 브랜치로 전환한 뒤 다음을 확인합니다. 입력 해시 중 하나가 달라지면 두 원격 기준부터 다시 확인합니다.

```sh
release_source_sha="$(git rev-parse --verify 'HEAD^{commit}')"
test "$(git show -s --format=%P "$release_source_sha")" = "$release_develop_sha $release_main_base_sha"
test "$(git rev-parse "$release_source_sha^{tree}")" = "$(git rev-parse "$release_develop_sha^{tree}")"
```

   어느 경로에서든 PR 변경의 기준은 main이고 검증·리뷰 대상은 `release_source_sha`입니다. `git merge-base --is-ancestor "$release_main_base_sha" "$release_source_sha"`와 `git diff --name-status --no-renames "$release_main_base_sha" "$release_source_sha"`를 확인합니다.
4. 독립 verifier가 해당 source와 main base를 기준으로 pnpm check와 필요한 전체 AC·실제 통합 검증을 직접 실행합니다. reviewer가 같은 두 SHA와 그 근거로 포함 WI·범위·문서·미해결 지적을 대조합니다. 두 보고서에 sourceSha/baseSha, 포함 WI의 ID·요구사항 버전·squash SHA, 명령·결과·한계·통과 판정을 남깁니다. 근거는 Git 제외된 `.local/pre-pr/`에 두고 이 절차가 수동 gate임을 표시합니다.
5. 게시 직전에 HEAD·작업 공간과 두 원격 SHA를 다시 확인합니다. 검증·리뷰 보고서의 내용도 그대로여야 합니다. 아래 확인 중 하나라도 달라지면 이전 통과를 재사용하지 않고 fetch·범위/영향 검토·근거 갱신·전체 gate를 다시 실행합니다.

```sh
test "$(git rev-parse --verify 'HEAD^{commit}')" = "$release_source_sha"
test -z "$(git status --porcelain=v1 --untracked-files=all)"
git fetch --no-tags origin refs/heads/main
test "$(git rev-parse --verify 'FETCH_HEAD^{commit}')" = "$release_main_base_sha"
git fetch --no-tags origin refs/heads/develop
test "$(git rev-parse --verify 'FETCH_HEAD^{commit}')" = "$release_develop_sha"
```

6. PR 템플릿에 정확한 main base·develop source·포함 WI·위 실제 결과와 리뷰 근거를 채웁니다. gate 통과와 커밋·푸시·PR 생성/상태 변경·병합의 권한은 각각 확인합니다. PR이 생긴 뒤 실제 PR 검사·리뷰도 별도로 기록합니다.

## 현재 환경의 실행 확인

### 단말 15분 동기화의 개발 연결

[SPEC-012](../spec/012-device-first-study-sync/spec.md)의 구간 수신은 `rhv.study-intervals.enabled=true`인 별도 경로다. 기본 비활성화 상태에서 기존 원장·보고를 유지하며 V18의 입력 모드 검사는 비활성화 뒤에도 유지한다. 같은 촬영 스트림의 raw/interval 전환으로 기여를 중복 생성하지 않는다. 새 단말 연결은 실제 capture stream·clock·capture-plan-policy·verified START 경로가 함께 필요하며, 관련 기능을 끈 상태에서는 사용할 수 없다.

- `POST /api/study-intervals/prepare`: 현재 로그인/학생/기기와 설정된 운영일을 확인하고 서버 소유 집계·최근 상태 정책, 모델 registry 판정, 확정된 최근 구간을 돌려준다. 운영일 미설정은 `policy_unavailable`이며 임의 기본값을 적용하지 않는다.
- `POST /api/study-intervals/sync`: 기본 구간의 영속 ACK와 선택적 최근30분 상태의 결과를 분리해 반환한다. 단말은 동일 ID·동일 원문을 보관해 재전송하며, 최근 상태 실패를 기본 구간 실패로 바꾸지 않는다. 최근 상태는 마지막 관찰 기준 두15분 칸 및 부분 구간이고 하루 기여로 재합산하지 않는다.
- `POST /api/study-intervals`: 기본 구간만 수신하는 계약 경로다. 같은 권한·시각·버전 검증과 원 영수증을 적용한다. JSON/시간/동시 요청 예산은 새 경로에 별도 적용하며 허용치를 넘으면 명시 실패한다.

운영일 registry의 모양은 `{schemaVersion:1, version, entries:[{schedule, aggregationPolicy, evidencePolicy, recentAnalysisPolicy}]}`다. `schedule`/하루 집계/근거 설정은 기존 `ReportInputConfiguration`, 최근 분석 설정은 공통 `StudyIntervalAnalysisPolicy`를 따른다. 운영일은 학습관·날짜별로 중복하거나 겹칠 수 없고 숫자 focus는 이 A 경로에서 허용하지 않는다. 기존 모델 registry의 정확한 provenance tuple과 일치해야 compatible 판독을 집계한다. 예제·합성 자료의 판정은 실제 학생 정확도 승인이 아니다.

활성화 시 `application.properties`의 `RHV_STUDY_INTERVAL_*` 정책/저장/읽기/HTTP 예산과 `RHV_STUDY_INTERVALS_ENABLED`를 명시 제공한다. HTTP JSON 상한은 최대1MiB, 기본 batch는 최대512KiB인 공통 기술 한도 안에서 선택한다. 학습관 gate는 설정 초기화 때 생성하며 학생별 정상 수신에서는 전역 행을 새로 생성하지 않는다. 서버 통계와 보고의 만료는 [보관 적용 절차](local-photo-pilot-release.md#보관-적용-준비)를 따른다. 단말 사진은 각 촬영 기기의 7일 처리를 따른다.

### 구간 자료로 하루 보고 발행·조회

개발용 발행은 `interval-report-development` profile과 `RHV_INTERVAL_REPORT_PUBLICATION_ENABLED=true`를 함께 명시한다. 기존 `report-development`·`report-publication-development` profile과는 함께 활성화하지 않는다. 구간 수신, 실제 인증·현재 명부·촬영 제어와 MySQL/Flyway V19가 선행하며 운영 배포를 자동 활성화하지 않는다.

`RHV_INTERVAL_REPORT_JOBS_JSON`은 `{schemaVersion:1, version, entries, limits}` 형태다. 각 entry에는 `jobId`, `validFrom`, `validUntil`, `schedule`, `aggregationPolicy`, `evidencePolicy`, `sessionCatalogCompleteFrom`을 제공한다. 앞의 세 정책은 해당 학습관·운영일의 수신 registry와 같은 `ReportInputConfiguration`이어야 하며 policyHash 불일치는 시작 시 거부한다. A 개발 경로는 research·검증 상태 명시·focus=null을 유지한다. 세션 원장이 운영일 처음부터 완전하다는 근거가 없으면 `sessionCatalogCompleteFrom`을 null 또는 실제 확보 시작 시각으로 둔다. 사진이 없다는 이유만으로 `not_started`라고 판정하지 않는다.

limits의 필수 필드는 `pageSize`, `maxMembers`, `payloadBytes`, `maxMemberAttempts`, `maxJobAttempts`, `leaseMs`, `maxPagesPerTurn`, `rosterHistoryRows`, `rosterEntryBytes`, `rosterTotalBytes`, `directoryRows`, `maxCaptureBindings`, `maxSessionIds`, `maxJdbcRows`다. 이는 처리·저장 예산이며 학생 행동 임계값과 별개다. `RHV_INTERVAL_REPORT_POLL_DELAY`에는 1초~5분 범위의 명시 Duration을 제공한다. 고정 지연 재시도와 한국 시간22/02시 trigger는 같은 영속 job/lease를 사용하며 학생별 payload를 나눠 확정한다. 현재 정책이 가리키는 운영일이 지나면 임의로 다음 날짜를 만들지 않는다. 실제 격리 개발 설정과 연결 사례는 [Source/HTTP 통합 검사](../../backend/src/test/java/com/runnershigh/service/observations/IntervalReportSourceHttpMysqlTest.java)에서 확인한다.

교사 화면은 `GET /api/reports/{facilityId}/{serviceDate}/index`를 먼저 조회한다. 새 보고는 schema2 학생 문서와 실제 구간 timeline을 읽고, 기존 보고의 `status=legacy`만 원 조회 화면으로 연결한다. 페이지는 facilityRevision과 afterStudentId를 고정하며, `X-RHV-Directory-Version`·현재 허용 범위가 바뀌면 이전 학생 상세/확인을 폐기하고 다시 읽는다. 확인 기록은 원래의 정확한 reportId/revision에 남는다. 구간 보고를 구형 전체 bundle JSON으로 변환하거나 가짜 사진별 행을 만들지 않는다.

발행은 동결 cutoff·원 수신 시각·source revision을 보존한다. 02시에는 의미 있는 하루 자료가 달라진 경우 새 버전을 만들며, 영수증 재전송이나 사진 후보만의 변화로 기존 보고 수치를 덮어쓰지 않는다. 명부의 과거 JSON 한 행은 명시 byte/row 예산 안에서 해석하므로 그 비용과 1만명 실측은 최종 통합 검증에서 별도로 보고한다. 사진 확보 여부와 통계·보고 보관 일수는 이 발행 설정에서 정하지 않는다.

이 작업의 shell 기본 PATH에는 Node 명령이 없었으며 검증에는 로컬 제공 Node 24.19.0의 bin을 PATH에 추가합니다. 해당 절대경로를 repository 설정이나 CI에 하드코딩하지 않습니다. 다른 환경에서는 위 런타임을 준비합니다. 실제 검증 결과·실행 환경은 bootstrap 보고에 남깁니다.
