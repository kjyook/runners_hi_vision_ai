# 공동 하네스 설정·문서 정비 이력

현재 사용법의 원본은 [공동 작업 지침](../agent/README.md), 전체 위치 안내는 [문서 지도](../README.md)다. 이 문서는 수행한 변경과 검증을 기록하며 별도 규칙 원본으로 쓰지 않는다.

## 2026-10-14 루트 Claude 연결·PR 필수 승인·CI 링크 수정

사용자가 루트 `CLAUDE.md` 추가와 CI 실패 수정을 요청하고, verifier·reviewer는 PR을 올릴 때 필수이며 함께 하는 작은 수정에는 필요하지 않다고 명시했다. 이 요청에 따라 부모가 직접 수정·검사·기록했다. 이번 작업에 독립 verifier·reviewer를 호출하거나 두 역할의 승인을 기록하지 않았다.

- 루트 `CLAUDE.md`를 `AGENTS.md`와 같은 `docs/agent/README.md`의 상대 symlink로 추가했다. 현재 연결은 여덟 개이며 docs 원본은 Markdown으로 유지한다. 아래 과거 기록의 루트 CLAUDE 금지·일곱 개 연결은 당시 상태다.
- 공통 규칙·워크플로우·역할·스펙/실행 안내에 **PR 게시 전 verifier 검증 통과와 reviewer 승인 필수**를 명시했다. PR 없는 작은 공동 수정은 자체 검사·영향 확인·결과 기록으로 진행한다. 사람의 기능 승인과 필요한 테스트는 유지한다.
- [PR 템플릿](../pull_request_template.md)에 두 역할의 수행자·일시·판정·근거·동일 source/base SHA·승인 이후 변경 기록을 추가하고 WI의 PR 기록에도 두 승인 항목을 연결했다.
- [최초 CI 실패](https://github.com/kjyook/runners_hi_vision_ai/actions/runs/38446268080)는 Git에서 제외한 `.local/` 자료의 Markdown 링크 52건 때문이다. 비교 보고서 두 개의 링크를 로컬 경로 표기로 바꾸고 위치·제외 이유를 안내했다. 모델 수치·근거 파일·코드와 링크 검사 기준은 유지했다.

부모 자체 검사에서 최초 커밋 `1c291e1`을 `.local/` 없는 임시 checkout으로 내보내 오류 52건을 재현했다. 수정본의 같은 검사는 **67문서·313내부 링크·8symlink, 오류 0건**으로 통과했다. `pnpm check`도 통과했으며 하네스 **31/31**, 프론트 **80/80**, 백엔드 HTTP **1/1**을 직접 실행했다. lint·typecheck·build는 변경 없는 코드의 Turbo 캐시를 재사용했다. 첫 sandbox 실행의 HTTP listen `EPERM`은 해당 로컬 포트 권한으로 재실행해 확인했다.

근거는 `.local/ci-docs-2026-10-14/`의 `link-migration.json`, `clean-checkout.json`, `clean-before.log`, `clean-after.log`, `pnpm-check-network.log`에 보존한다. 이 절은 로컬 검증 결과이며 게시 후 원격 CI 판정은 [해당 커밋의 Actions 실행 기록](https://github.com/kjyook/runners_hi_vision_ai/actions/workflows/ci.yml)을 확인한다. 실제 Claude 모델 실행·모델 학습·운영 성능 검증은 이번 작업에 포함하지 않았다.

## 2026-10-14 Markdown 지침과 도구 설정 분리

사용자는 docs의 하네스 원본을 Markdown으로만 관리하도록 정정했다. TOML까지 docs에 옮긴 직전 구조를 교체한다. 규칙·역할 본문과 구조 검사 기준은 `docs/agent/`의 Markdown으로 관리하고, 도구가 요구하는 최소 설정 파일은 각 도구 폴더에만 둔다.

- `.codex/agents/*.toml` 네 개는 일반 파일이다. 이름·설명·해당 역할 Markdown을 읽으라는 지침, 세 줄만 남겼다. `docs/agent/subagents/*.toml`은 제거했다.
- 네 역할 Markdown은 기존 책임을 보존하고 공동 작업 시작 절차를 참조한다. Claude 역할 네 개·영역 규칙 두 개와 루트 `AGENTS.md`의 상대 symlink 일곱 개를 유지했다.
- `.claude/settings.json`은 설정 값을 보존한 일반 파일로 바꾸고, docs의 JSON 사본을 제거했다.
- 구조 검사 기준은 [harness.md](../agent/harness.md)의 단일 JSON 코드 블록으로 옮겼다. 검사기는 이 문서를 읽으며 docs에 별도의 TOML·JSON 설정 원본을 두지 않는다.

변경 전 파일과 연결은 `.local/harness-markdown-2026-10-14/baseline.json`, `before/`에 보존했다. 설정 이동 결과는 `migration.json`에 남긴다. 제품 스펙·승인·모델 수치와 기존 HTML 발표자료·인수인계 원문은 이번 정비 대상이 아니다. 구현·독립 검증·리뷰 결과는 같은 폴더의 각 역할 기록에 남긴다.

독립 verifier가 `node scripts/check-docs.mjs`를 직접 실행해 **67문서·361내부 링크·7symlink**, `node --test scripts/harness.test.mjs`로 **31/31** 통과를 확인했다. docs의 TOML은 0개이며 `docs/agent/`의 파일 12개는 모두 Markdown이다. Codex 등록 파일 네 개는 각각 정확히 세 줄이고 Claude 설정의 83바이트와 Markdown 연결 일곱 개를 보존했다. 기존 역할 본문은 공동 시작 절차 참조 한 문장만 추가했으며, 스펙·승인·모델 결과·HTML 등 보호 파일 34개와 기존 핵심 테스트 20개의 본문은 변경 전과 같다. 근거는 `implementation/result.json`, `verification/result.json`에 남긴다.

독립 영향 리뷰는 **PASS, 필수 지적 0건**이다. `review/result.json`에서 검증 근거와 현재 소스의 일치를 확인했다. 이후 이 보고서와 중앙 배정의 실제 결과·종료 기록만 갱신했으며, 최종 문서 검사와 내용 해시는 `closeout.json`에 남긴다. 요청한 로컬 정비와 배정을 완료했다. 이번 파일 구조 검증을 실제 Codex·Claude 모델 실행이나 Git 게시 성공으로 확대하지 않는다.

## 2026-10-14 도구 파일을 docs 원본 링크로 정리

이 절은 직전 시점의 기록이다. docs의 TOML·JSON과 루트 파일 전체 symlink 구조는 위 Markdown 정비로 대체하며 현재 사용법으로 적용하지 않는다.

사용자가 `adapters` 폴더를 없애고, 공통 규칙·역할·설정 내용은 docs에서 관리하며 루트 `.codex`·`.claude`에는 링크만 두도록 명시했다. 원본 다섯 개의 내용은 바꾸지 않고 위치와 연결을 정리했다.

- Codex 등록 TOML 네 개를 각 역할 Markdown 옆인 `docs/agent/subagents/`로 이동했다.
- Claude 설정 원본은 `docs/agent/claude-settings.json`에 둔다.
- `.codex/agents/`의 TOML 네 개, `.claude/agents/`의 Markdown 네 개, `.claude/rules/`의 Markdown 두 개, `.claude/settings.json`은 모두 해당 docs 파일을 가리키는 상대 symlink다. 루트 두 도구 폴더에는 본문이 든 일반 파일을 두지 않는다.
- `AGENTS.md` 연결은 유지한다. 전체 필수 파일 연결은 12개이며 `docs/agent/adapters/`는 제거하고 재생성을 검사한다.

기존 공통 규칙·역할 책임·승인·모델 수치·도구 설정 값은 유지한다. 이번 변경 전 원본과 연결은 `.local/harness-links-2026-10-14/baseline.json`, `before/`에, 이동 전후 내용 해시와 새 연결은 `migration.json`에 남긴다. 검사·독립 검증·리뷰 결과는 같은 폴더의 해당 역할 기록에서 확인한다. 아래 이전 단계의 5개 symlink 검증은 당시 구조의 기록이며 현재 파일별 연결의 검증으로 대체하지 않는다.

독립 verifier가 `node scripts/check-docs.mjs`를 실행해 **66문서·357내부 링크·12symlink**, `node --test scripts/harness.test.mjs`로 **28/28** 통과를 확인했다. 변경 전 64개 파일 중 53개는 같은 경로에서 내용이 같고 5개는 내용 그대로 이동했으며, 나머지 6개만 요청 범위의 안내·배정·구조 계약·검사 용어를 바꿨다. 루트 도구 폴더의 파일 11개는 모두 docs 원본의 상대 symlink이며 일반 파일은 0개다.

독립 리뷰도 **PASS, 필수 지적 0건**으로 반환했다. 결과는 `verification/result.json`, `review/result.json`에 보존하고 종료 문서 확인은 `review/closeout-docs-check.json`, 최종 해시는 `closeout.json`에 연결한다. 로컬 정비와 배정은 완료했다. Codex 로컬 `debug prompt-input`은 공통 지침 본문 포함까지만 확인했다. 이 명령의 출력에는 도구 스키마가 없으므로 역할 설명 포함 여부로 역할 로딩을 판정하지 않는다. Claude 모델/API 호출·학습·제품 빌드·Git 게시를 수행한 결과로 확대하지 않는다.

## 2026-10-14 문서 구조 정리

사용자가 `CLAUDE.md`와 `AGENTS.md`의 분리, 루트/docs의 중복 진입을 지적하고 전체 문서 구조 검토·정리를 요청했다. 단순 경로 연결을 여러 겹 둔 구조를 정리했다. 기능 스펙의 승인·AC·모델 평가 수치는 변경 대상이 아니다.

| 정리 전 | 정리 후 |
| --- | --- |
| AGENTS와 root/.claude/docs의 Claude 진입 파일 | 루트 `AGENTS.md` 하나가 `docs/agent/README.md`를 연결 |
| `entry.md`와 하네스 README에 나뉜 시작 안내 | 하네스 README로 통합 |
| common/workflow/collaboration에 나뉜 협업 절차 | workflow의 협업·인계 절로 통합; common은 원칙과 참조만 유지 |
| setup에 섞인 실행 방법·모델 결과·설정 이력 | setup은 두 실행 안내, 보고서 11개는 reports로 이동 |
| docs 루트의 준비 메모 | 기존 handoff 폴더에 인수인계 원문과 함께 보존 |
| 초기 실험 상태만 담은 문서 지도 | 역할별 지도·전체 보고서 목록·SPEC-001/002 탐색 경로 연결 |

삭제한 파일은 `CLAUDE.md`, `.claude/CLAUDE.md`, `docs/agent/claude.md`, `docs/agent/entry.md`, `docs/agent/collaboration.md` 다섯 개다. 각각 중복 연결이거나 통합된 본문이며 역할 4개·개발 규칙·승인 절차는 유지했다. 구조 계약은 schema v2로 정리하고 폐기 파일의 재생성·깨진 연결을 검사한다. 불필요해진 import 전용 코드를 제거했다.

Claude Code 2.1.296, 상위 폴더에 진입 선택을 가리는 Claude 문서 없음, 개인 AGENTS 플러그인 설정의 명시적 override 없음까지 로컬에서 확인했다. 직접 AGENTS 로딩의 버전·설정 조건은 [공식 안내](https://code.claude.com/docs/en/memory#agentsmd)를 대조했다. 이번에는 외부 Claude 모델 호출을 하지 않았으므로 실제 모델 응답 성공을 주장하지 않는다.

문서 구조를 검토하며 현재 코드에 남은 보고서 생성 기본 경로와 HTML 원문 링크 8개도 갱신했다. HTML 내장 데이터·차트·평가 값·작성 당시 source SHA는 보존한다. 과거 명령·검증 JSON·`.local/` 생성기는 이전 시점 기록이므로 변경하지 않는다. 보고서의 오래된 상태 문장을 현재 학습 상태로 오해하지 않도록 [보고서 목록](README.md)에서 최신 재개 결과와 HTML 작성 시점을 구분했다.

변경 전 67개 파일·연결과 이동 대응·Markdown 링크 교체는 `.local/docs-restructure-2026-10-14/baseline.json`, `before/`, `migration.json`에 보존한다. 보고서 생성 스크립트의 한 경로 변경은 `additional-baseline.json`에 별도로 남겼다. 실제 구조 검사·내용 보존·독립 리뷰 결과는 같은 폴더의 `verification/`, `review/`, 최종 `closeout.json`에 기록한다. 현재 단계를 별도 승인이나 Git 게시 완료로 바꾸지 않는다.

### 이번 정리의 검증과 완료

| 확인 | 실제 결과 |
| --- | --- |
| 현재 문서·연결 | 독립 verifier의 `node scripts/check-docs.mjs` exit 0: Markdown 66 / 내부 링크 356 / symlink 5 / 스펙 2 / WI 10 / 참고 보존 9 |
| 검사기 회귀 | `node --test scripts/harness.test.mjs` 28/28, exit 0. 기존 핵심 테스트 20개의 본문 보존 |
| 승인·계약·수치 보존 | 보호 문서 25개가 변경 전 원문에 기록된 링크 치환만 적용한 내용과 정확히 동일. 보고서 11개 이동, 인계 원문 2개·참고 원본 9개 보존 |
| HTML·생성기 | HTML href 8곳 외 전체 파일 동일, 내장 JSON·차트·수치 보존. 생성기 기본 출력 경로 한 곳만 변경, 구문 검사와 `--help` exit 0 |
| Codex 단일 진입 | 로컬 `codex debug prompt-input` exit 0. 실제 입력에 새 공동 지침 전체와 workflow/coordination 경로 포함; 외부 모델 호출 없음 |
| Claude 적용 조건 | 설치 버전·상위 진입 파일·개인 AGENTS 설정의 선행 조건 확인. 새 구조의 실제 런타임 문맥·모델 응답 시험은 미실행 |
| 독립 영향 리뷰 | PASS, 필수 지적 0건. 검토한 64개 파일을 검증 source와 대조; 검증 이후 차이는 배정 상태 기록뿐 |

검증 결과는 `verification/result.json`, 독립 리뷰는 `review/result.json`과 `review/report.md`에 남겼다. 이후 이 보고서와 중앙 배정의 종료 기록만 추가하고 `review/closeout-docs-check.json`에서 해당 변경을 확인한다. 최종 파일·근거의 해시는 `closeout.json`에서 연결한다. 과거 검증 원문을 덮어쓰지 않고 현재 검증과 구분한다.

이번 요청의 문서 구조 정리와 로컬 검증은 완료했다. 조율·배정을 종료했으며, 실제 Claude 외부 모델 시험·제품 빌드·모델 학습/평가·Git 커밋/푸시·원격 CI는 수행하지 않았다. Claude 모델 시험은 이전 단계의 자동 승인 검토 거부를 우회하거나 재시도하지 않았다.

## 이전 공동 설정 단계의 검증 기록

아래는 문서 단순화 전 구조를 검증한 시점 기록이다. 당시의 Claude import 구조·70개 문서·317개 링크와 source 해시는 이전 검증에만 해당한다. 현재 구조의 성공 근거로 대체하지 않는다.

2026-10-14 사용자가 프로젝트 하네스 통제를 `docs/`에서 관리하고 Claude 설정을 확인·보완해 Codex와 공동 작업하도록 요청했다. 이번 직접 요청 범위는 하네스 원본·연결·협업 절차·검사 정비이며 제품 스펙·학습 모델·Git 게시를 포함하지 않는다.

### 구성

- 공통 지침·네 역할·영역 규칙은 기존 `docs/agent/` 원본을 공유한다.
- Codex는 `AGENTS.md`와 `.codex/agents` 연결을 통해 원본을 읽는다.
- Claude는 두 얇은 `CLAUDE.md`에서 `docs/agent/claude.md`를 import하고, `.claude/agents`·`rules`·`settings.json`도 docs 원본에 연결한다.
- 구조 검사 계약은 `docs/agent/harness.json`으로 모은다. 검사 스크립트는 해당 계약을 해석한다.
- PR 템플릿도 `docs/pull_request_template.md`로 옮겼으며 기존 필수 제목·필드·본문은 바꾸지 않았다. GitHub가 지원하는 위치이며 실제 적용은 기본 브랜치 게시 이후다.
- [현재 공동 작업 절차](../agent/workflow.md#협업과-인수인계)와 [중앙 배정 기록](../agent/coordination.md)에서 조율자·파일 소유권·검증/인계 경계를 관리한다.

### 검증 상태

설치된 Claude Code CLI는 2.1.296이며 `--version`, `--help`, `plugin validate --help`를 실제 확인했다. Node 실행에는 로컬 제공 런타임을 사용했고 저장소 설정에 해당 컴퓨터의 경로를 넣지 않았다.

| 확인 | 실제 결과 | 범위 |
| --- | --- | --- |
| 문서·구조 연결 | 독립 verifier의 `node scripts/check-docs.mjs` exit 0 | 템플릿 이동 후 Markdown 70 / 내부 링크 317 / symlink 5 / 스펙 2 / WI 10 / 참고 보존 9 |
| 회귀 검사 | 독립 verifier의 `node --test scripts/harness.test.mjs` 28/28, exit 0 | 기존 20개와 새 구조/원본/누락/외부 경로/역할·설정 변경 경계 8개 |
| Codex 진입 | `codex debug prompt-input` exit 0, 실제 JSON에서 프로젝트 진입과 협업/배정 문서 경로 확인 | 전체 프롬프트는 저장·출력하지 않고 포함 여부와 해시만 보존 |
| Claude 역할 형식 | 원본과 SHA가 같은 임시 `agents/` 사본에 `claude plugin validate --strict --json` exit 0 | 네 역할의 형식 검사; 사본은 설정 원본이 아님 |
| Claude native 역할 인식 | 프로젝트 `--agent verifier` 실행의 초기화 이벤트에 네 역할 모두 포함 | 실제 `.claude/agents` 연결을 발견했으며 모델 응답 성공과 구분 |
| Claude 인증 | `claude auth status --json`을 scoped 환경에서 재확인해 exit 0, loggedIn true | sandbox의 미로그인 응답을 실제 로그아웃으로 해석하지 않음; 계정 식별 정보 미보존 |
| 실제 Claude 모델 응답 | **미실행: 자동 승인 검토 거부** | 프로젝트 규칙·역할 문서를 인증된 Claude 서비스로 전송하는 별도 허가가 필요하다는 판정. 재시도·우회 없음 |

Claude native 초기화 시험은 Read/Glob/Grep만 열고 외부 MCP·셸·쓰기·세션 보존을 제외했다. sandbox 실행은 초기화까지 성공했으나 인증을 읽지 못해 모델 응답 오류, 호출 비용 0을 반환했다. 정상 로그인 재확인 이후의 외부 모델 시험은 실행 전에 거부됐으므로 Claude가 문서 내용을 이해하고 검증 응답을 완료했다고 기록하지 않는다. 저장소 설정은 구성되어 있고 실제 네 역할 인식까지 확인했다.

`plugin validate`는 symlink 디렉터리 자체를 검사하지 않으며, `subagents/`나 개별 Markdown 경로를 주면 플러그인 manifest로 해석했다. 이 실패를 보존한 뒤 동일 내용의 임시 일반 `agents/` 디렉터리로 형식을 확인했다. 문서 검사·형식 검사·클라이언트 역할 발견·모델 응답은 각각 별개 증거다.

독립 검증과 최종 영향 리뷰는 **PASS, 필수 지적 0건**으로 마무리했다. reviewer는 검토한 42개 파일의 해시를 남겼고 검사 구현 3개 파일이 verifier의 최종 대상과 일치함을 확인했다. 기존 20개 회귀, 제품 스펙·승인 계약·학습 관련 검증 참조를 보존했다. 보고서와 배정 종료 기록만 후속 확인하며 코드 검사를 반복하지 않는다.

이번 요청의 로컬 하네스 정비와 배정은 완료했다. 제품 테스트/전체 빌드·실제 두 도구의 동시 제품 수정·Git 게시·원격 CI 실행은 이번 하네스 검사와 구분한다. 실제 Claude 모델 응답 시험은 위 승인 검토 거부로 미실행이며 로컬 구성 완료와 구분한다.

### 검증 근거와 보존

검증 원문·변경 전 보존본은 Git 제외 경로 `.local/harness-shared-2026-10-14/`에 둔다. 제품 SPEC-001/002, 기존 학습/평가 결과, 발표 HTML과 ADR의 내용은 정비 대상이 아니다.

- 구현 및 회귀: `implementer/result.json`, `implementer/result-attribution-session-url.json`
- 독립 실행: `verification/result.json`, `verification/template-location-addendum.json`과 각각 연결된 명령 원문
- 독립 영향 리뷰: `review/result.json`, `review/report.md`, `review/source-files.json`; 보고서·배정 종료 확인은 `review/closeout-docs-check.json`
- 최종 마무리: `closeout.json`에 최종 source·검증·리뷰 해시와 로컬 완료/외부 시험 미실행/Git 미게시를 기록
- Codex native 진입: `codex-native-02.json`
- Claude native 발견·형식: `claude-native-03.json`, `claude-format-result.json`, `claude-native-validation-attempts.json`
- 인증 상태와 외부 호출 제한: `auth-check-summary.json`, `native-smoke-blocked.json`
- 변경 전 원본: `baseline.json`, `before/`, `implementer/`의 변경 전 파일과 diff
- PR 템플릿 이동: `pr-template-move.json`과 변경 전 보존본; `docs/spec/README.md`는 해당 링크만 갱신

규칙·형식은 [Codex custom agents](https://learn.chatgpt.com/docs/agent-configuration/subagents#custom-agents), [Claude memory](https://code.claude.com/docs/en/memory), [Claude subagents](https://code.claude.com/docs/en/sub-agents), [Claude attribution 설정](https://code.claude.com/docs/en/settings-reference#attribution)을 확인했다. 큰 설정 페이지는 공식 Markdown 원문을 읽었으며, 로컬 참고 사본은 검증 폴더에만 보존한다.

템플릿 위치는 [GitHub 공식 PR 템플릿 안내](https://docs.github.com/en/communities/using-templates-to-encourage-useful-issues-and-pull-requests/creating-a-pull-request-template-for-your-repository)를 따랐다.

현재 로컬 HEAD는 unborn이다. 하네스 파일의 준비와 GitHub 게시를 구분하며, 최초 커밋·푸시·원격 설정 변경은 수행하지 않았다.
