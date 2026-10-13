# 최초 기반 세팅

## 요청과 허용 범위

2026-10-10 사용자가 저장소를 `https://github.com/kjyook/runners_hi_vision_ai.git`으로 지정하고, 인수인계를 바탕으로 모노레포 초기 세팅·docs 에이전트 하네스·스펙 템플릿과 활용법·subagent 규칙을 구성하라고 요청했습니다.

이 직접 요청은 workspace·로컬 실행 골격·검증 명령·문서/역할/템플릿 구성의 근거입니다. 별도 기능 스펙을 자기 승인한 것으로 기록하지 않습니다. 실제 Vision AI·사진 입력·DB·교사 브리핑 기능·원격 게시/보호 설정은 이 작업의 범위 밖이며 미정입니다.

## 작업 경계와 확인 조건

- 루트: pnpm·Turborepo·공통 TypeScript/정적 검사·lockfile·CI 및 문서 검사.
- 실행 골격: Next.js 프론트엔드와 NestJS 백엔드, 공유 health 계약, 실제 HTTP health 검증.
- 하네스: docs 원본·진입 연결·planner/implementer/verifier/reviewer·스펙/workitem/TODO/ADR/PR 템플릿.
- 문서: 러너스 하이 제품 방향·미정·환경 사용법·bootstrap과 원격 base 부재 구분.
- 기존 references/와 전체 인수인계 원본은 보존합니다.

완료 기준은 깨끗한 lockfile 설치, 문서/연결 검사, lint·typecheck·테스트·build, 실제 로컬 서버 응답의 관찰, 독립 verifier와 reviewer 결과 확인입니다. 이는 실제 모델/기존 서비스 검증 기준이 아닙니다.

## 배정과 실행 기록

부모 세션이 공유 설정·문서·계약 범위·lockfile을 관리합니다. 실행 골격 implementer는 frontend/backend/packages 영역을 맡고 공유 설정/게시를 변경하지 않습니다. 이후 verifier와 reviewer는 제품 코드를 수정하지 않고 결과를 부모에게 반환합니다.

실행 골격과 scripts 구현, 독립 verifier의 실제 검증, reviewer의 코드·문서 영향 리뷰와 지적 해결을 마쳤습니다. 로컬 초기 세팅 완료이며 커밋·푸시·PR·원격 설정은 미수행입니다.

## 인수인계와 적용

사용자가 지정한 `모노레포 구조와 백엔드 검토` 채팅(local, 01a1106e-03e0-7210-b418-70d2a13b485b)을 읽고 초기 구조·규칙·역할·스펙 양식·승인·병렬 작업에 관해 직접 질문해 답변을 받았습니다. 그 프로젝트는 문서 기반 준비 상태였으므로 실행 명령의 성공이나 기능 승인을 가져오지 않았습니다.

docs 원본과 연결, 네 역할, spec/workitem/TODO/ADR/PR 구조를 재사용했습니다. 서비스 요구·미정·기술 기본값·빈 TODO·bootstrap을 러너스 하이 기준으로 작성했고 다른 프로젝트의 사업 기능·DB·원격 권한은 적용하지 않았습니다. 실제 기능 SPEC/WI는 0개입니다.

## 관찰한 검증 결과

검증 환경: macOS, Node 24.19.0, pnpm 11.19.0, TypeScript 6.0.3. Node bin을 실행 PATH에 추가했으며 저장소에는 해당 컴퓨터의 절대 런타임 경로를 넣지 않았습니다.

| 조건 | 실제 명령·절차 | 결과 |
| --- | --- | --- |
| lockfile 재현 | 원본 node_modules 없는 임시 workspace에서 pnpm install --frozen-lockfile --offline, 기존 store 지정 | exit 0, lock/manifests 전후 동일 |
| 의존성 호환 | pnpm peers check | exit 0, peer 경고 없음 |
| 루트 통합 검사 | 독립 verifier가 pnpm check 직접 실행 | exit 0: 하네스 20/20, HTTP 1/1, lint·typecheck·build, 전후 docs 검사 |
| 실제 개발 실행 | 독립 verifier가 pnpm dev 직접 실행 | health 200과 공유 계약 일치, 미구현 경로 404, frontend 200/백엔드 연결 완료 |
| 장애·정리 | 위 dev의 Nest listener만 SIGTERM 후 화면 조회, dev 종료 | frontend 200/연결 대기; 소유 PID와 3000·3001 listener 없음 |
| 시작 경계 | 잘못된 PORT와 초기 compile 중 종료 확인 | 오류 시작 exit 1; compile 중 SIGTERM exit 143와 하위 compiler 종료 |
| backend 환경 예제 | 임시 .env에서 start와 같은 Node underlying entrypoint 실행 | health 200, 검증 helper exit 0; backend SIGTERM 종료·listener 없음. pnpm start wrapper/프론트 env 복사 검증과 구분 |
| 게시 gate 부재 처리 | pnpm pre-pr --base develop --mode docs --evidence .local/pre-pr/evidence.json | 예상 exit 1: unborn HEAD, gate 통과로 기록하지 않음 |
| 실제 연결·보존 | docs 검사 및 실행 전후 내용 비교 | 상대 symlink 4개, 역할 원본/TOML 대응, 참고 9개 SHA 보존, SPEC/WI 0개 |
| Codex 진입 | 로컬 codex debug prompt-input, 전체 prompt 출력·저장 없이 JSON/포함 여부만 확인 | exit 0, AGENTS 원본 진입과 common 경로 포함 |

앱 implementer는 Node의 compiler/ESLint 실제 entrypoint로 자체 검사를 실행했습니다. 이 결과를 루트 pnpm check 실행으로 바꾸지 않았으며, 위 루트 명령은 독립 verifier가 별도로 실행했습니다. 하네스 회귀의 Git origin·승인·근거 fixture와 stub check는 실제 GitHub/제품/사람 승인으로 취급하지 않습니다.

## 실패와 해결 기록

- TypeScript 7.0.2는 설치된 typescript-eslint 지원 범위 밖이고 lint에서 실패했습니다. 6.0.3으로 맞춘 뒤 peer·lint·타입 검사·빌드가 통과했습니다.
- sandbox의 pnpm store 접근과 loopback listen 제한 때문에 clean install/HTTP 검사가 처음 실패했습니다. 필요한 cache 접근/로컬 포트 권한으로 동일 검증을 실행해 실제 결과를 확인했습니다.
- 실제 Turbo 실행이 루트 AGENTS symlink를 일반 파일로 교체했습니다. turbo.json의 agentGuidance를 false로 두고 연결을 복원했습니다. Next의 agentRules도 false로 두었고, check 마지막의 docs 재검사와 dev 전후 비교에서 연결·원본 유지 및 frontend/AGENTS 미생성을 확인했습니다.
- TODO 템플릿의 상대 링크는 복사 위치에 따라 달라졌습니다. 템플릿과 활용법에 복사 후 경로 보정 절차를 명시했으며 현재 실제 TODO의 링크는 정상입니다.
- 별도 단일 backend fixture의 pnpm start는 workspace 계약을 찾지 못해 실패했습니다. 제품 코드/설정을 바꾸지 않고 동일 Node entrypoint와 임시 env로 환경 읽기만 재검증해 통과했습니다. 해당 fixture 실패 로그도 보존하고 실제 wrapper 성공으로 기록하지 않았습니다.

## source 식별과 근거 위치

현재 Git은 unborn HEAD이며 source commit/base SHA가 없습니다. 다른 저장소 SHA를 빌리거나 임의 SHA를 만들지 않았습니다. 독립 check 시작/종료의 실행 파일·설정·lock 목록 내용 SHA-256은 동일합니다.

```text
4719ca9d01239ee930a4549d37e622ed36a8ff95d1e0a4369ea296ace23d309c
```

파일별 목록·내용 해시와 명령 로그는 Git 제외된 `.local/bootstrap-verifier/`에 보존합니다: source-at-check.json(전체 84개/실행 파일 38개), clean-install-result.json, pnpm-check-final-result.json, report.md 및 로그. 검사 후 문서 결과·수동 통합 gate를 보완했고 source-at-final.json에 최종 파일별 해시를 남겼습니다. 실행 파일 38개의 내용은 검증 시점과 동일합니다. 게시를 요청받으면 실제 commit과 fetch한 target을 기준으로 verifier/reviewer 근거를 새로 작성합니다.

## 리뷰와 남은 범위

문서 초기 리뷰에서 TODO 템플릿 복사 링크 지적을 받아 보정했습니다. 최종 리뷰에서 wrapper가 develop → main 통합을 지원하지 않는 적용 공백을 확인해 지원 범위를 명시하고 정확한 main/develop SHA·포함 WI·전체 검증·독립 리뷰·게시 직전 재확인을 포함한 동등한 수동 gate를 문서화했습니다. reviewer가 두 지적의 해결과 실행 source·검증 근거 일치를 확인했으며 남은 제품·gate 문제를 찾지 못했습니다. env 검증 helper의 exit 0과 backend SIGTERM 종료도 구분해 기록했습니다. 실제 PR 리뷰는 수행하지 않았습니다.

원격 CI는 구성 파일만 만들었고 실행하지 않았습니다. Codex custom role의 native 자동 호출과 Claude 실행은 확인하지 않았으며, 이번 역할 위임은 역할 원본을 명시적으로 전달해 구현·검증·리뷰 결과를 받았습니다. 실제 모델·사진 API·DB·학생 데이터·교육 효과·배포는 이 결과의 검증 범위가 아닙니다. 다음 기능은 서비스 미정을 확인해 스펙과 WI를 계획하고 해당 범위의 사람 승인을 받습니다.
