# 접속·역할·명부 공통 계약 구현 결과

2026-11-03 KST. 사용자 “전체 작업 목록에 있는 일을 전부 마무리하는게 너의 목표야” 지시로 [SPEC-006 v1](../spec/006-service-access-and-roster/spec.md)의 [WI-01](../spec/006-service-access-and-roster/workitem/wi-01.md)을 구현했다. 계약/fixture 범위의 독립 검증·리뷰는 통과했다. 실제 로그인·DB·학생/교사 화면과 기능 전체 완료는 후속 작업이다. TODO는 PR 미게시를 구분해 reviewing으로 유지한다.

## 구현과 연결 조건

- identity.ts (`../../packages/contracts/src/service/identity.ts` · 후속 작업에서 게시): 계정·학습관·학생·소속·교사 담당 관계와 유효 기간, 중복/참조/기간 검증, 촬영 당시 귀속 snapshot.
- access.ts (`../../packages/contracts/src/service/access.ts` · 후속 작업에서 게시): 학생 자신·교사 현재 담당·관리자 소속 학습관의 역할별 동작/조회 범위, 만료·회수·비활성·위조 입력 거부.
- roster.ts (`../../packages/contracts/src/service/roster.ts` · 후속 작업에서 게시): 같은 명부 snapshot의 버전/범위/시각/페이지 일관성, 빈 명부·미확보·부분 수신 구분.
- fixtures.ts (`../../packages/contracts/src/service/fixtures.ts` · 후속 작업에서 게시)와 계약 테스트 (`../../packages/contracts/test/service-access.test.mjs` · 후속 작업에서 게시): 실제 학생/인증을 사용하지 않는 재현 자료. index export·workspace test script를 연결했다.

`createServerAccessContext`는 인증 제공자를 대체하지 않는다. WI-02는 실제 제공자 세션과 최신 권한/회수 상태를 확인한 뒤 context를 만들어야 하며, 자원 API는 반환된 학생/학습관 scope를 쿼리에 적용해야 한다. 시각은 UTC 밀리초 표준형으로 정규화한다. 현재 접근 권한과 과거 촬영 귀속을 분리한다.

## 실제 검증

| 검사 | 실제 결과 | 범위/한계 |
| --- | --- | --- |
| 구현자 자체 build·ESLint·계약 테스트 | PASS, 27/27 | 공통 계약/fixture |
| identity_verifier 독립 검증 | PASS, 기존27+독립9 | 역할·학습관·학생 대상384개 조합, 담당 변경/기간/명부 경계, 고정7파일·기존 vision.ts 보존 |
| identity_reviewer 로컬 리뷰 | PASS, 필수 지적0 | 복수 역할의 권한 혼합 추가4검사 PASS. 실제 제공자/DB/UI 및 PR exact-base 리뷰 제외 |
| workspace `pnpm check` | PASS, exit0 | 하네스31·계약27·backend HTTP1·frontend80, lint/typecheck/build. 일부 Turbo 캐시 재사용 |

실행 환경은 macOS, bundled Node v24.22.1과 저장소 로컬 pnpm11.19.0이다. 첫 기본 pnpm은11.25.0으로 엔진 조건에 걸렸고, 고정11.19.0은 `enableGlobalVirtualStore` 설정 차이로 모듈 재설치를 시도하다 비대화식 보호에서 중단됐다. 패키지 의존성/lockfile 변경 없이 `pnpm_config_verify_deps_before_run=warn`으로 기존 설치의 불일치 경고를 보존하고 실제 check를 실행했다. 첫 check의 기존 HTTP 테스트는 sandbox localhost listen EPERM으로 실패했으며 같은 명령을 좁은 권한 확장으로 재실행해 통과했다. 기본 환경 그대로의 깨끗한 재설치/원격 CI 통과로 주장하지 않는다. 실패 로그도 보존했다.

재현 명령은 루트에서 다음과 같다.

```sh
env PATH="$PWD/.local/toolchain/bin:/Users/kjyook/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/bin:$PATH" pnpm_config_verify_deps_before_run=warn pnpm check
```

## 범위·근거·남은 일

작업 브랜치는 `codex/access-roster-contract`, 기준 HEAD는 `5509ce8d530b4aab514476c872c44d79c54d346f`다. 커밋·푸시·PR·원격 base fetch·배포는 하지 않았다. 독립 검증/리뷰는 동일한 미커밋7파일의 내용 해시를 대상으로 했으며 PR용 정확 base 증거를 대신하지 않는다.

`.local/service-implementation-2026-11-03/`에 변경 전597파일 해시, 원문, source-v1/고정7파일, 검증·리뷰 보고/JSON, 전체 검사 시도별 로그, 범위 감사와 diff를 보존했다. 전체 TODO의10스펙·38WI·82AC는 requirements-inventory.json에 대조 대상으로 기록했으며 완료를 전제하지 않았다.

다음은 이 계약을 소비하는 관찰/세션 수신 계약과 실제 인증 연결이다. 로그인 제공자와 서버에 확보한 근거 사진 보관 기간의 답변은 별도로 대기한다. 시선 자료 감사·시연4장 생성은 [분류기 연구 보고](focus-observation-pilot-results.md)에 기록했으며 모델 개선/실사용 성능 완료와 구분한다.
