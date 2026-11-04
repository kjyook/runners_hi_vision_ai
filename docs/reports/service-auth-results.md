# 계정 인증·현재 권한·Vite 접속 결과

2026-11-03, [SPEC-006 v1 WI-02](../spec/006-service-access-and-roster/workitem/wi-02.md)의 로컬 구현 결과다. 사용자가 지정한 React·TypeScript·Vite / Java·Spring Boot·Gradle / MySQL에 맞춰 Spring Security와 Spring Session JDBC를 연결했다. [실행 방법](../setup/service-auth.md).

## 구현과 코드 대상

- checkout `.local/worktrees/service-auth`, branch `codex/service-auth`, HEAD `5509ce8d530b4aab514476c872c44d79c54d346f`. 미커밋 작업이며 원격 base fetch·게시·배포는 하지 않았다.
- `.local/service-auth-2026-11-03/source-v2.json`: 61파일, SHA-256 `3362eea850e5923f9450c9b32160c776fe1886884e24ab404e0c7996a06a5035`. 파일별 해시와 원문은 `source-v2/`, 착수 기준은 `baseline-files.json`에 보존한다.
- WI-01의 기존 TypeScript 권한 정책을 보존해 708개 golden 사례를 생성하고 Java 정책과 실제 MySQL 현재 조회를 대조했다. 이전 Node/SQLite 검증을 Java 검증으로 바꾸어 적지 않는다.
- 아이디·비밀번호 로그인, CSRF, 세션 교체·폐기, 유휴/절대 만료, 계정 회수, 현재 membership/교사 담당, 요청 제한과 빈 설치의 초기 관리자 생성 기능을 구현했다. 비밀번호는 BCrypt12를 사용하며 브라우저에는 서버 세션 쿠키만 전달한다.
- Vite 화면은 실제 접속/로그아웃과 현재 계정·학습관·역할, 권한 없음, 연결 장애를 구분한다. 학습·관리 화면은 연결 전임을 표시한다. 로그인/로그아웃 경합이나 늦은 응답으로 이전 학생 정보가 복구되지 않도록 처리했다.
- 서버·세션 DB 장애는 503, 계정/세션 만료는 401이다. 세션 저장 실패 전에 204/성공 JSON이 브라우저에 전달되지 않도록 인증 응답을 commit 완료까지 보류한다.

## 실행한 검증

| 검사 | 관찰 결과 | 근거 |
| --- | --- | --- |
| 실제 `pnpm check` | exit0. Java735, 프론트102(기존80+인증22), 계약32, 하네스31, 기존HTTP1 = 총901 tests 통과. lint/typecheck/Vite build/bootJar·문서 검사 통과 | `full-check-v2.log`, `test-results-full-v2/` |
| Java 정책 | JUnit712: 기존 golden708+추가4 | `AccessPolicyTest` XML |
| 실제 MySQL 현재 권한 | JUnit7. 그중 한 메서드가 golden708 사례를 순회하며 동일 결과 확인 | `AccessServiceMysqlTest` XML |
| 실제 MySQL+Spring HTTP 인증 | JUnit13, 세션 저장·조회 장애와 bootstrap 원자성 포함 | `AuthenticationIntegrationTest` XML |
| 요청 제한·입력 경계 | JUnit3 | `LoginAdmissionFilterTest` XML |
| Chrome 실제 화면 | 잘못된 비밀번호·관리자/학생/교사 로그인·역할 전환·새로고침 유지·로그아웃·권한 회수·계정 비활성화 반영 | `browser-verification.json`, `browser-authenticated.png`, `browser-student.png` |
| 독립 verifier | source-v2 PASS. 신규13(v1 HTTP6+UI5, v2 upgrade/HTTP2)·제품회귀4 직접 재실행. 제품 수정0 | `verification/report-v2.md`, `verification/result-v2.json` |
| 독립 reviewer | source-v2 PASS. 이전 실패128자 실제HTTP1개를 그대로 재실행해 해결 확인, 추가 필수0 | `review/report-v2.md`, `review/result-v2.json` |

Chrome 조작은 source-v1에서 수행했다. source-v2에서 변경된 파일은 V3 migration과 Java 회귀 테스트 두 개뿐이며 UI/HTTP 구현은 동일하다. 이전 source-v1의 원문·해시·검증/리뷰 실패 근거를 보존한다.

모든 로그·원문·이미지는 `.local/service-auth-2026-11-03/`에 있다. 테스트 계정과 DB는 이 작업의 가상 데이터이며 운영 계정/실학생 정보는 사용하지 않았다. 원격 GitHub Actions에는 실행 구성을 작성했으나 게시·실행 성공을 확인하지 않았다.

## 수정한 실패와 한계

1. 최초 Testcontainers 이미지 표기가 digest를 잘못 파싱하게 한 문제를 `mysql@sha256:...`로 수정했다. 첫 실패 로그/XML은 남겼다.
2. bootstrap rollback 테스트의 DB 관리자 권한을 요구하는 trigger를 실제 CHECK 제약 위반으로 교체해 트랜잭션 롤백을 검증했다. 운영 DB 권한은 넓히지 않았다.
3. 실제 Vite 개발 서버에서 CommonJS workspace 연결이 빈 화면을 만든 문제를 의존성 사전 변환 설정으로 해결하고 Chrome에서 다시 검증했다.
4. sandbox의 HTTP socket 제한은 같은 명령을 필요한 권한으로 재실행했다. pnpm 설치 설정 불일치는 해당 설치 방식과 맞췄으며, 격리 폴더에서 누락된 기존 HTML 보고서 3개는 정확한 원문을 복사했다.
5. Java21·Gradle9.8.2·Boot4.1.2·MySQL8.4·Vite8.3.5를 사용했다. Gradle10 관련 deprecated 안내는 있지만 이번 빌드 실패는 아니다. 프로젝트는 Gradle9.8.2로 고정되어 있다.

6. 독립 리뷰 R1: 공통 accountId는128자를 허용하지만 세션 principal 컬럼은100자여서 정상128자 로그인에503이 발생했다. V2 원문/checksum을 유지하고 V3 전진 migration으로128자로 확장했다. 신규101/128 회귀와 실제기존DB V2→V3 업그레이드를 통과했고 기존 identity5테이블 checksum은 동일하다. `upgrade-result.json`, `upgrade-before.txt`, `upgrade-after.txt`에 보존했다.

## 남은 범위

source-v2 최종 독립 검증·리뷰 PASS이며 필수 로컬 지적은 없다. 개발 서버·전용 MySQL·브라우저 시험 탭을 종료했다. WI-03의 명부 등록·수정·계정 발급/복구 UX 및 전체 접근 통합은 남아 있다. 학습 세션·촬영·라벨 수신·집계·보고·근거 요청의 기존 TypeScript/SQLite 모듈도 새 Java/MySQL·Vite 서비스와 연결해야 한다. 운영 세션 수명/배포/복구·실제 학생 기기/사진 검증, 작업 PR 리뷰·develop 반영은 완료되지 않았다. 전체 10개 스펙·38개 WI의 범위는 유지하며 이 접속 기능을 전체 서비스 완료로 보지 않는다.
