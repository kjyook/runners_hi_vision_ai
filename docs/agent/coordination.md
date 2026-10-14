# 중앙 배정 기록

이 문서는 [공동 작업 절차](workflow.md#협업과-인수인계)에 따른 도구/세션 배정 원본이다. 기능 우선순위·승인·진행 상태는 [TODO](../spec/todo.md)와 각 WI가 원본이며 여기에서 중복 정의하지 않는다.

## 조율 기준

| 항목 | 현재 값 |
| --- | --- |
| 중앙 원본 | 현재 최초 checkout의 `docs/agent/coordination.md`. 다른 checkout의 사본은 배정 권한이 없다. |
| 조율자 | 현재 없음. CI-DOCS-20261014의 작은 공동 수정·자체 검사를 완료했으며 역할별 배정은 만들지 않았다. |
| 다른 도구의 참여 | Claude도 같은 규칙·역할로 참여 가능. 실행하지 않은 Claude 세션을 활동 중으로 기록하지 않는다. |
| 수정 방식 | 조율자만 공유 배정·TODO·승인을 갱신한다. 역할별 결과 영역은 명시적으로 위임 가능하다. |
| 별도 checkout 참여 | 조율자가 중앙 원본의 절대 경로와 최신 source/base 또는 내용 해시를 인계한다. 접근하지 못하면 관련 파일을 독립 배정하지 않는다. |

서브에이전트나 여러 세션에 일을 나눌 때 조율자가 아래 표에 요청 범위·도구/세션·파일 소유권을 기록하고 배정한다. 작은 공동 수정은 부모의 변경·검사 기록으로 충분하며 역할별 배정을 만들지 않는다. 공유 파일은 중복 소유하지 않는다. 반환·인계 후 배정을 종료하고 다음 작업에 조율자를 영구 예약하지 않는다.

## 배정 기록

| 작업 | 요청 근거 | 도구·세션·역할 | 수정 영역 | 배정 상태·다음 행동 |
| --- | --- | --- | --- | --- |
| CI-DOCS-20261014 | 사용자: 루트 CLAUDE 연결·CI 실패 해결, verifier/reviewer는 PR 게시 전 필수로 명시 | Codex `/root`, 부모·문서 정비 | 루트 CLAUDE symlink, 하네스 규칙·역할·사용법·PR/WI 양식, 로컬 근거 링크 2개 보고서·정비 기록 | 로컬 정비 완료; 새 checkout의 문서 검사·pnpm check 통과. 역할별 승인은 미수행이며 PR 없는 작은 공동 수정으로 기록. 근거는 `.local/ci-docs-2026-10-14/`, 원격 CI는 게시 커밋의 Actions 결과로 확인 |
| INIT-PUBLISH-20261014 | 사용자: 현재 상태로 이니셜 커밋·푸시 | Codex `/root`, 부모·Git 게시 | 현재 전체 비제외 파일·main 초기 커밋·origin/main 푸시; 원격 설정 변경·PR 생성은 제외 | 최초 커밋 `1c291e1`·origin/main 게시 완료. 원격 CI의 로컬 자료 링크 52건 실패는 CI-DOCS-20261014에서 수정. 근거는 `.local/initial-publish-2026-10-14/` |
| INIT-PUBLISH-20261014-VERIFY | 최초 게시 전 전체 검사 | Codex `bootstrap_verifier`, verifier | `.local/initial-publish-2026-10-14/verification/`만 작성 | 반환 완료·배정 종료; pnpm check exit 0, 실제 하네스31·프론트80·HTTP1 통과, 실행 소스·lockfile·링크 동일 |
| INIT-PUBLISH-20261014-REVIEW | 동일 source의 최초 게시 범위·검증 근거 리뷰 | Codex `shared_harness_reviewer`, reviewer | `.local/initial-publish-2026-10-14/review/`만 작성 | 반환 완료·배정 종료; 현재350파일·검증소스·초기게시 범위 PASS, 필수 지적0건 |
| MD-20261014 | 사용자: docs는 Markdown, Codex TOML은 루트 도구 폴더에서만 관리 | Codex `/root`, 부모·설정/문서 정비 | 최소 TOML 4개·Claude JSON 이동·공동 안내·역할 시작 참조·결과 기록 | 로컬 정비 완료·배정 종료; 독립 검증·리뷰 PASS. docs의 TOML 0개, 하네스 문서 12개 모두 Markdown |
| MD-20261014-CHECK | 위 요청에 맞는 검사 원본·도구 경로 갱신 | Codex `shared_harness_implementer`, implementer | `docs/agent/harness.md`/기존 harness.json 제거, `scripts/docs-lib.mjs`, `scripts/harness.test.mjs`; `.local/harness-markdown-2026-10-14/implementation/` | 구현 반환·배정 종료; 문서 검사와 회귀 31/31 자체 통과, 독립 검증에 인계 |
| MD-20261014-VERIFY | Markdown 하네스와 최소 도구 설정의 독립 검증 | Codex `shared_harness_verifier`, verifier | `.local/harness-markdown-2026-10-14/verification/` 근거만 작성 | 반환 완료·배정 종료; 67문서/361링크/7symlink·회귀31/31·보호 파일34개 보존 PASS |
| MD-20261014-REVIEW | 검증 후 Markdown 원본·최소 도구 설정의 영향 리뷰 | Codex `shared_harness_reviewer`, reviewer | `.local/harness-markdown-2026-10-14/review/` 근거만 작성 | 반환 완료·배정 종료; Markdown 원본·최소 등록·기존 계약 보존 PASS, 필수 지적 0건 |
| LINKS-20261014 | 사용자: adapters 제거, 원본은 docs·루트 도구 파일은 링크만 유지 | Codex `/root`, 부모·문서/연결 정비 | 원본 5개 이동·`.codex`/`.claude` 연결·현재 안내·결과 기록 | 로컬 정비 완료·배정 종료; 독립 검증/리뷰 PASS, 원본 내용 보존·도구 폴더의 일반 파일 0개 |
| LINKS-20261014-CHECK | 위 요청의 구조 검사 경로 갱신 | Codex `shared_harness_implementer`, implementer | `docs/agent/harness.json`, `scripts/docs-lib.mjs`, `scripts/harness.test.mjs`; `.local/harness-links-2026-10-14/implementation/` | 반환 완료·배정 종료; 파일 링크 12개·새 원본 위치 반영, 회귀 28/28 |
| LINKS-20261014-VERIFY | 이동·파일 링크·설정 보존의 독립 검증 | Codex `shared_harness_verifier`, verifier | `.local/harness-links-2026-10-14/verification/`만 작성 | 반환 완료·배정 종료; 66문서/357링크/12symlink·회귀28/28·이동5개 내용 보존 PASS |
| LINKS-20261014-REVIEW | 검증 후 문서·구조 영향 확인 | Codex `shared_harness_reviewer`, reviewer | `.local/harness-links-2026-10-14/review/`만 작성 | 반환 완료·배정 종료; 원본 단일 관리·파일 링크·기존 계약 보존 PASS, 필수 지적 0건 |
| HARNESS-20261014 | 사용자: 하네스 통제를 docs에서 관리하고 Codex/Claude 공동 작업 세팅 | Codex `/root`, 조율·문서/연결 정비 | agent 공통/진입/협업 문서·도구 연결·템플릿 이동·결과 보고·`.gitignore` | 로컬 정비 완료·배정 종료; 독립 검증·리뷰 PASS. 실제 Claude 모델 응답 시험과 Git 게시 미실행은 보고서에 구분 |
| HARNESS-20261014-CHECK | 위 요청의 검사 구현 위임 | Codex `shared_harness_implementer`, implementer | `scripts/docs-lib.mjs`, `scripts/harness.test.mjs`, `docs/agent/harness.json` | 반환 완료·배정 종료; PR 템플릿 위치 보완까지 독립 검증 통과 |
| HARNESS-20261014-VERIFY | 위 요청의 독립 검증 배정 | Codex `shared_harness_verifier`, verifier | 제품/하네스 수정 없음; `.local/harness-shared-2026-10-14/verification/` 근거만 작성 | 반환 완료·배정 종료; 문서 검사·28개 회귀·계약 경계 5조건 통과 |
| HARNESS-20261014-REVIEW | 위 요청의 최종 영향 리뷰 배정 | Codex `shared_harness_reviewer`, reviewer | 제품/하네스 수정 없음; `.local/harness-shared-2026-10-14/review/` 근거만 작성 | 반환 완료·배정 종료; 필수 지적 0건. 검토 source와 한계는 review/result.json에 기록 |
| DOCS-20261014 | 사용자: 중복 진입과 전체 문서 구조 검토·정리 | Codex `/root`, 부모·문서 통합 | docs 문서·도구 진입 연결·보고서 위치/링크·보고서 생성 기본 경로 | 로컬 정비 완료·배정 종료; 독립 검증·리뷰 PASS. 모델 수치·승인 보존, Claude 실제 실행·Git 게시 미실행은 보고서에 구분 |
| DOCS-20261014-CHECK | 위 정리 범위의 검사 구현 | Codex `shared_harness_implementer`, implementer | `scripts/docs-lib.mjs`, `scripts/harness.test.mjs`, `docs/agent/harness.json` | 반환 완료·배정 종료; 단일 진입·중복 재생성 검사, 회귀 28/28 |
| DOCS-20261014-AUDIT | 보고서 이동의 실행 의존성 조사 | Codex `docs_path_audit`, 읽기 전용 탐색 | 파일 수정 없음 | 반환 완료·배정 종료; HTML 링크·생성 기본 경로·역사적 해시 구분 확인 |
| DOCS-20261014-VERIFY | 정리한 전체 문서와 검사 코드의 독립 검증 | Codex `shared_harness_verifier`, verifier | `.local/docs-restructure-2026-10-14/verification/` 근거만 작성 | 반환 완료·배정 종료; 66문서/356링크·회귀 28/28·보호 문서 25개·HTML 데이터 보존 PASS |
| DOCS-20261014-REVIEW | 독립 검증 이후 문서 구조·기존 계약 영향 리뷰 | Codex `shared_harness_reviewer`, reviewer | `.local/docs-restructure-2026-10-14/review/` 근거만 작성 | 반환 완료·배정 종료; 승인·역할·협업·기존 스펙과의 영향 리뷰 PASS, 필수 지적 0건 |

과거 기반 정비 요청을 제품 기능 승인·게시 권한으로 확대하지 않는다. INIT-PUBLISH-20261014는 별도 사용자 요청으로 최초 커밋과 푸시가 승인된 범위다. 원격 게시 완료는 실제 원격 ref와 커밋을 대조한 결과로 확인하며 이전 로컬 검증을 게시 성공으로 기록하지 않는다.
