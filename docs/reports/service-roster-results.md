# 학생 명부·담당 배정 구현 진행 결과

2026-11-04 후속 합류 source337에는 보고용 명부 journal과 DirectoryTransactions/초기 bootstrap hook·V13이 추가됐다. 명부 변경과 이력의 원자성·실제 최초 anchor·과거 cutoff·담당 기간·현재 원본/chain 검증을 순수/scripted JDBC19개에서 확인했다. 기존 DB fixture10개는 새 journal도 초기화하도록 수정했다. main130/test89 직접 컴파일와 보고/근거/입력206개가 통과했으나, 새 합류의 실제 MySQL/Flyway/HTTP·기존 인증/명부 실제 회귀는 아직 실행하지 않았다. [상세 발행 기록](report-publication-results.md)을 따른다.

아래는 **source-v4 당시 로컬 검증/리뷰 PASS** 기록이다. 필수지적0이며 운영/PR·전체서비스 완료는 아니다. 새Node172와 당시 불변Java758·하네스31 근거를 구분한다.

2026-11-03, [SPEC-006 v1 WI-03](../spec/006-service-access-and-roster/workitem/wi-03.md)의 구현 진행 기록이다. 작업은 `.local/worktrees/service-roster`, `codex/service-roster`에서 수행하며 원격 게시/배포는 하지 않았다. 선행은 인증 source-v2 61파일·최종 독립 PASS를 동일 해시로 인수했다.

## 구현한 기반

- 공통 요청/응답 검증과 V4 명부 snapshot 저장 구조를 추가했다. 기존 identity/access/roster wire와 V1~V3 migration을 유지한다. 공통 계약 build/lint·42 tests(신규10) PASS.
- DirectoryTransactions가 원장 잠금 후 같은 연결에서 현재 principal/권한/버전을 검사하고 저장을 원자적으로 반영한다. 기존 fresh REQUIRES_NEW 권한 API는 유지하며 중첩 연결 고갈을 피한다. 실제 MySQL8검사 PASS: rollback·만료·타 학습관·버전 충돌·잠금 대기 중 회수·pool2/동시4.
- 실제 V3→V4 업그레이드1검사 PASS. 기존 identity6테이블·세션 행/attribute bytes 보존과 재실행0건을 확인했다. 이 검사는 완성 중인 새 서버 코드도 함께 컴파일했다.
- 실제 Java HTTP 응답을 TypeScript 공통 parser에 대조하는 `scripts/service/verify-roster-wire.mjs`를 추가했다. 실제 HTTP 응답9개/7종류를 공통TypeScript parser로 대조해 PASS했다.

## 현재 진행과 남은 검증

역할별 UI 구현 담당은 반환/쓰기 종료했고 신규20 tests·typecheck/lint/Vite build PASS했다. 서버 담당도 실제HTTP11검사 PASS 후 반환했다. 전체 pnpm check는 Java755+Node165+하네스31=951 PASS. source-v1 30파일을 고정했다. 등록·학생 수정/활성 상태·복수 담당·교사 소속 종료/재활성·제한된 계정 reset·본인 비밀번호 변경을 같은 계약으로 연결한다. Chrome에서 실제 가상 학생/교사 발급·담당 배정·교사1/2범위·학생본인1/2범위를 확인했다. `browser-verification.json`과 세 역할 사진을 보존했다. 독립 검증에서 V01(첫snapshot행 누락 시 다음학생을 정상페이지로 반환)을 재현하여 수정 중이며, 독립 reviewer는 아직 배정 전이다. 최초 서버 검사7/8 PASS 중 CSRF 첫 동시조회503이 명부저장 전에 관찰되어, 실제UI의 post-login CSRF 순서를 반영한 명부 경쟁 검증과 CSRF 자체 경계 근거를 별도로 보존 중이다.

운영 설정·실학생 이관/기기·전체 서비스 소비자·PR/develop 반영은 후속 조건을 유지한다. 이 기반 결과를 전체10스펙/38WI 완료로 표시하지 않는다.

근거는 `.local/service-roster-2026-11-03/`의 contracts-result.json, transactions-test-result.json, migration-test-result.json과 각 실제 로그/XML이다. 아직 구현자가 작업 중이므로 최종 소스 해시를 고정하지 않았다.

당시 source-v1은 V01 지적으로 최종통과가 아니었다. V01 수정본을 별도 고정해 영향 검증과 독립 재검증/리뷰를 이어간다. 부모의 브라우저 서버·전용DB·탭은 종료했으며 다른 작업 프로세스는 변경하지 않았다.

## V01·CSRF 보완 source-v2

32파일 SHA-256 `b625eab31bc39e2ff509f797045ca5acd290d24ad66c1701b0364bc5488e313b`를 고정했다. source-v1 원문/독립실패 근거는 보존한다. V01 수정은 고정row count/연속offset/중복·SQL와payload ID·시설/현재권한·authoritative학생 소속을 확인해 누락을503으로 반환하며, scoped3검사에서7변조상황을 확인했다.

첫 동시CSRF503은 [Spring Session JDBC의 공식 SQL customization](https://docs.spring.io/spring-session/reference/configuration/jdbc.html)과 설치4.1.1의 MySqlJdbcIndexedSessionRepositoryCustomizer를 사용해 보완했다. 기존 인증 보호는 유지한다. 같은 강제경합 시험의 수정 전200/503과 수정 후5회200/200, stale token403·fresh token명부생성201·로그아웃/실제삭제실패503·재시도204를 확인했다. 동시 생성된 최초token 모두가 계속 유효하다고 보장하지 않으며 새token조회로 복구한다.

source-v2 실제 pnpm check954 PASS(Java758+Node165+하네스31), wire9응답/7종 수용 PASS. 근거 full-check-v2.log/result 및 full-test-results-v2, csrf-race-before/after.log와XML이다. 수정 영향 독립HTTP6 전부PASS·V01/C01 해결확인(verification/report-v2.md,result-v2.json). 최종리뷰 진행 중이다.

## reviewer R1: CSRF 대기 중 종료된 변경 요청

source-v2의954검사/독립6 PASS 후 리뷰에서 새 오류를 재현했다. PasswordController 또는 명부 화면을 종료해도 CSRF 조회 뒤 변경 POST를 새로 보낼 수 있었다. 계정 전환 시 새로운 세션 쿠키로 이전 화면의 작업을 전송할 수 있어 수정한다. source-v2는 최종 승인 전이다.

취소 신호를 컨트롤러→CSRF조회→실제변경전송까지 연결하고 종료 시 취소·전송 직전 재확인을 구현했다. 실제 workspace 호출도 신호를 전달한다. 이미 서버에 도착한 요청의 취소는 성공/실패를 추정하지 않으며 늦은 결과를 새 계정 화면에 적용하지 않는다. 신규24프론트검사는 통과했고 수정본 반환/재검증/리뷰 해결 확인을 기다린다. 이전 리뷰 실패 재현은 review/late-mutation.test.mjs/log에 보존한다.

## R1 최종 보완 source-v4

source-v4 32파일 SHA-256 `b05c9bd4035e94a1bb88c157001754ffe061ddf296b3c6ec8a0c6d6ed92d363e`. source-v2 대비 프론트7파일만 변경하고 backend/공통계약25파일을 보존했다. source-v3에서는 request 등록이 끝난 뒤 token/send 사이의 legacy callback 취소 빈틈이 추가로 재현됐다(32 microtask순서 중5/6). transport가 cancelPending 때 generation을 올리고 token조회 뒤 POST직전 및 응답완료 때 이전generation을 거부하도록 보완했다.

부모의 원래32순서 probe는 현재늦은POST0이며 source-v3 실패 관찰을 parent-microtask/에 보존했다. 구현자 프론트27검사/tsc/lint, 부모 Node전체172 및Vite build PASS. 변경되지 않은Java758/하네스31·독립HTTP6은 이전 범위 근거를 유지하며 이번에 literal pnpm check를 다시 실행한 것으로 기록하지 않는다.

독립 source-v4 검증 PASS: 기존 gate/reviewer재현11, 원래microtask32순서, 추가password/JSON/empty96순서·새generation정상사용 확인. 이미 전송한 요청은 취소됐다는 이유만으로 성공이나 미실행으로 추정하지 않는다. 최종 reviewer가 원래2재현+actual signal/새generation1 직접PASS, 원래32순서 재실행 latePOST0으로 R1해결을 확인해 최종PASS했다. 이전source-v1/v2/v3 실패/판정·원문은 그대로 보존한다.
