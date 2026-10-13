# 공동 작업 지침

이 문서는 Codex와 Claude가 함께 사용하는 프로젝트 진입 지침입니다. 저장소는 `https://github.com/kjyook/runners_hi_vision_ai.git`이며, 하네스의 규칙·역할·검사 기준은 `docs/`의 Markdown에서 관리합니다. 도구가 요구하는 TOML·JSON 설정 파일은 루트 도구 폴더에만 둡니다. 아래 작업 경로는 저장소 루트 기준입니다.

## 작업 시작

1. `docs/agent/common.md`, `docs/agent/workflow.md`, `docs/agent/coordination.md`를 읽고 승인 범위·현재 배정·수정 책임자를 확인합니다.
2. 제품 방향과 미정은 `docs/service/overview.md`, 설치·명령은 `docs/setup/local-development.md`를 확인합니다.
3. 맡은 `docs/agent/subagents/` 역할과 작업 영역의 `docs/agent/rules/`를 읽습니다. 공통 계약 작업은 프론트·백엔드 규칙을 함께 읽습니다.
4. 기능 작업은 `docs/spec/README.md`, `docs/spec/todo.md`, 해당 스펙·WI·사람의 승인 기록을 대조합니다. 해당 버전과 범위의 명시적 승인 후 구현하며, 미정·데모 수치를 운영 계약으로 바꾸지 않습니다.
5. 스펙·WI·TODO·ADR·PR을 작성하기 직전에 현재 양식 전체를 읽고 필수 항목을 유지합니다. 문서 정비도 reviewer가 기존 스펙·계약과 대조합니다.
6. 이번 저장소의 최초 기반 세팅 권한과 검증은 `docs/reports/bootstrap.md`에 보존합니다. 초기 세팅 권한을 사업 기능·외부 모델 호출·커밋·게시 권한으로 확대하지 않습니다.

## 무엇을 어디에서 바꾸는가

| 원본 | 책임 |
| --- | --- |
| [common.md](common.md) | 승인·역할 책임·구현 근거·외부 변경의 공통 원칙 |
| [workflow.md](workflow.md) | 계획→구현→검증→리뷰, Git 절차, 병렬 배정과 인수인계 |
| [coordination.md](coordination.md) | 현재 조율자·세션·수정 파일 배정; 기능 상태는 TODO/WI가 원본 |
| [naming.md](naming.md) | ID·파일·브랜치·커밋·PR 명명 |
| [planner](subagents/planner.md) · [implementer](subagents/implementer.md) · [verifier](subagents/verifier.md) · [reviewer](subagents/reviewer.md) | 네 역할의 수행 절차와 결과물 |
| [프론트](rules/frontend.md) · [백엔드](rules/backend.md) | 작업 영역별 개발 규칙 |
| [harness.md](harness.md) | 필수·금지 파일, 연결, 역할·상태·문서 구조 검사 기준 |
| `.codex/agents/*.toml`, `.claude/settings.json` | 도구가 읽는 최소 역할 등록·프로젝트 설정; 업무 규칙은 위 Markdown 참조 |
| [스펙 양식](../spec/README.md) · [ADR 양식](../adr/template.md) · [PR 양식](../pull_request_template.md) | 작성 양식과 활용법 |

부모 세션이 배정·승인·공유 상태·역할 호출·결과 통합을 관리합니다. 서브에이전트는 지정 영역만 수정하고 부모에게 반환하며 다음 역할을 호출하거나 공유 TODO를 변경하지 않습니다. 준비된 독립 WI는 병렬로 진행하고, 자세한 파일 소유권·작업 공간·검증 근거 인계는 [협업 절차](workflow.md#협업과-인수인계)를 따릅니다.

## 단일 진입과 도구 연결

```text
AGENTS.md ──→ docs/agent/README.md  (이 문서)
.claude/agents/<역할>.md ──→ docs/agent/subagents/<역할>.md
.claude/rules/<영역>.md ──→ docs/agent/rules/<영역>.md

.codex/agents/<역할>.toml  (최소 등록 파일; 역할 Markdown을 읽도록 지시)
.claude/settings.json     (도구 전용 설정 파일)
```

`docs/agent/`에는 Markdown만 둡니다. 역할 본문은 `subagents/*.md` 네 개가 원본이며, TOML·JSON 사본이나 별도 `adapters/` 폴더를 두지 않습니다. 위 화살표로 표시한 Markdown 진입 파일 일곱 개는 상대 symlink입니다.

Codex 역할 등록은 `.codex/agents/*.toml`의 일반 파일로만 관리합니다. 필수 이름·설명과 해당 역할 Markdown을 읽으라는 지침, 총 세 줄만 둡니다. 역할 Markdown은 이 문서의 작업 시작 절차를 연결합니다. 예를 들어 implementer 등록 내용은 다음과 같습니다.

```toml
name = "implementer"
description = "승인된 기능 스펙과 지정된 workitem을 기준으로 코드를 작성합니다."
developer_instructions = "저장소 루트의 docs/agent/subagents/implementer.md를 읽고 따르세요."
```

Claude 역할·영역 규칙은 Markdown symlink로 공유하고, `.claude/settings.json`만 도구가 요구하는 일반 JSON 파일로 둡니다. 공통 규칙이나 역할 본문을 도구 폴더에 복제하지 않습니다.

루트·`.claude/`·docs의 `CLAUDE.md` 계열 문서와 별도 `entry.md`를 두지 않습니다. Codex와 Claude의 공동 진입은 `AGENTS.md` 하나이며, 스크립트는 docs의 검사 기준을 실행합니다.

Claude Code는 `AGENTS.md` 직접 로딩을 지원하는 버전을 사용합니다. 이번 확인 버전은 2.1.296입니다. 2.1.281 이상을 기준으로 하며, 프로젝트와 상위 폴더에 `CLAUDE.md`·`.claude/CLAUDE.md`·`CLAUDE.local.md`를 추가하면 기본 로딩 선택이 달라질 수 있습니다. 새 세션의 `/context`에서 실제 로딩을 확인하고, 개인 설정으로 가려진 경우 `/config`의 Project instructions를 확인합니다. 이 개인 설정을 프로젝트 JSON에 넣어 강제 적용된다고 가정하지 않습니다. [Claude 공식 AGENTS.md 안내](https://code.claude.com/docs/en/memory#agentsmd).

Codex는 기본 `AGENTS.md` 탐색을 사용합니다. 모델·추론 강도·권한·동시 실행 수는 도구별 실행 환경을 따릅니다. [Codex 공식 AGENTS.md 안내](https://learn.chatgpt.com/docs/agent-configuration/agents-md), [역할 TOML 필수 형식](https://learn.chatgpt.com/docs/agent-configuration/subagents#custom-agents).

Claude 설정은 기존 Git 작성 규칙에 맞춰 commit/PR attribution과 세션 링크 첨부를 끕니다. 모델·인증·권한 우회·외부 서버·자동 실행 hook을 추가하지 않습니다. 개인 메모·로컬 설정은 프로젝트 규칙 원본으로 사용하지 않고 Git에서 제외합니다.

## 구조 확인

루트에서 `pnpm docs:check`와 `node --test scripts/harness.test.mjs`를 실행합니다. [로컬 실행 안내](../setup/local-development.md)의 Node/pnpm을 사용합니다. 폐기한 중복 진입 파일이 다시 생기거나 원본 연결이 깨지면 검사가 실패합니다. 구조 검사는 모델 응답·실제 공동 제품 개발·원격 CI 성공과 구분합니다.

Turborepo의 `agentGuidance: false`, Next.js의 `agentRules: false`를 유지해 도구가 별도 AGENTS를 생성하거나 연결을 덮어쓰지 않게 합니다. 관련 설정을 바꿀 때는 설치된 버전의 문서를 확인합니다. Codex 명령 허용 `.rules`와 Markdown 개발 규칙도 별개이므로 Markdown을 `.codex/rules`에 복사하지 않습니다.

설치·실험 실행은 [setup](../README.md), 수행한 검증과 변경 이력은 [보고서 목록](../reports/README.md)에서 찾습니다. 보고서는 당시 결과를 보존하며 현재 규칙을 덮어쓰지 않습니다.
