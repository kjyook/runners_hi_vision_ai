# 하네스 구조 검사 계약

공통 지침과 역할 원본은 docs의 Markdown 문서로 관리합니다. 도구 실행 설정은 루트의 도구 폴더에 두며 아래 단일 JSON 블록을 문서 검사기가 읽습니다. 역할·승인·상태의 의미는 공통 규칙과 워크플로우를 따릅니다.

```json
{
  "schemaVersion": 3,
  "roles": ["planner", "implementer", "verifier", "reviewer"],
  "approvalStates": ["draft", "approved", "needs-approval"],
  "workStates": ["pending", "implementing", "verifying", "reviewing", "done", "blocked"],
  "requiredHeadings": {
    "spec": ["기본 정보", "목적과 범위", "동작과 계약", "미정 사항과 사용자 답변", "기능 완료 조건", "workitem", "개발 의존성과 병렬 범위", "기능 전체 완료 기록", "변경 영향과 승인", "요구사항 변경 이력", "사람의 승인 기록"],
    "workitem": ["기본 정보", "작업 범위와 완료 조건", "구현 결과", "검증 결과", "리뷰 결과", "PR 기록", "인수인계"],
    "todo": ["공유 기준", "작업 선택 기준", "작업 선택 목록", "필수 순차 구간과 병렬 예시", "의존성·우선순위·담당 변경 기록"]
  },
  "expectedLinks": {
    "AGENTS.md": "docs/agent/README.md",
    "CLAUDE.md": "docs/agent/README.md",
    ".claude/agents/planner.md": "../../docs/agent/subagents/planner.md",
    ".claude/agents/implementer.md": "../../docs/agent/subagents/implementer.md",
    ".claude/agents/verifier.md": "../../docs/agent/subagents/verifier.md",
    ".claude/agents/reviewer.md": "../../docs/agent/subagents/reviewer.md",
    ".claude/rules/frontend.md": "../../docs/agent/rules/frontend.md",
    ".claude/rules/backend.md": "../../docs/agent/rules/backend.md"
  },
  "expectedSettings": {
    ".claude/settings.json": {
      "attribution": { "commit": "", "pr": "", "sessionUrl": false }
    }
  },
  "roleSources": {
    "markdownDirectory": "docs/agent/subagents",
    "codexDirectory": ".codex/agents",
    "requiredInstructions": ["docs/agent/README.md"],
    "codexInstructionTemplate": "저장소 루트의 docs/agent/subagents/{role}.md를 읽고 따르세요."
  },
  "requiredFiles": [
    "AGENTS.md", "CLAUDE.md", ".claude/settings.json", "docs/pull_request_template.md", "docs/README.md", "docs/reports/README.md",
    "docs/agent/harness.md", "docs/agent/common.md", "docs/agent/workflow.md", "docs/agent/naming.md",
    "docs/agent/README.md", "docs/agent/coordination.md", "docs/agent/rules/frontend.md", "docs/agent/rules/backend.md",
    "docs/reports/bootstrap.md", "docs/setup/local-development.md", "docs/service/overview.md",
    "docs/spec/README.md", "docs/spec/todo.md", "docs/spec/templates/spec.md", "docs/spec/templates/workitem.md", "docs/spec/templates/todo.md",
    "docs/adr/README.md", "docs/adr/template.md", "references/manifest.json"
  ],
  "forbiddenFiles": [
    ".claude/CLAUDE.md", "docs/agent/claude.md", "docs/agent/entry.md", "docs/agent/collaboration.md", "docs/agent/adapters",
    "docs/agent/harness.json", "docs/agent/claude-settings.json"
  ],
  "markdownOnlyDirectories": ["docs/agent"]
}
```
