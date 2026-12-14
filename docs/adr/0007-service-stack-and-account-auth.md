# ADR-0007: 서비스 개발 스택과 학습관 발급 계정

## 상태와 근거

- 상태: accepted
- 기록일: 2026-11-03
- 결정 참여자·수용 근거: 사용자가 React·TypeScript·Vite / Java·Spring Boot·Gradle / MySQL / Docker·Flyway·Testcontainers·Playwright·GitHub Actions에 맞는 인증을 요청하고 학생 최초 로그인은 학습관 발급 아이디·비밀번호를 선택했다. 이에 맞는 인증 구현 방식은 부모가 위임 범위에서 선정했다. 외부 계정 생성·결제·운영 배포 승인은 아니다.
- 관련 서비스 문서·스펙: [전체 계획](../service/development-plan.md), [SPEC-006](../spec/006-service-access-and-roster/spec.md), [SPEC-007](../spec/007-student-study-capture/spec.md), [SPEC-010](../spec/010-service-operations-and-pilot/spec.md)
- 대체하는/대체한 ADR: [ADR-0001](0001-monorepo-bootstrap.md)의 임시 실행 골격에 대한 서비스 채택 미정만 구체화한다. 기존 실험·초기 검증 기록은 보존한다.

## 문제와 제약

현재 로컬 실행 골격은 Next.js·NestJS이고 신규 서버 모듈은 TypeScript port/fixture 및 일부 SQLite 구현으로 검증했다. 이 결과는 새로 지정한 Java·Spring Boot·MySQL 구현 완료가 아니다. 이미 정한 관찰/집계/권한/원본 보관 계약과 10개 스펙·38개 WI의 전체 범위는 유지한다.

별도 서비스 계정이며 학습관이 학생 아이디를 발급한다. 학생의 이메일/문자 인증을 초기 필수로 만들지 않는다. 사진·메타데이터 접근은 로그인 성공 외에 현재 학습관·담당·학생·기기 권한을 다시 확인해야 한다.

## 결정

| 영역 | 개발 기준 |
| --- | --- |
| 프론트 | React·TypeScript·Vite |
| 서버 | Java·Spring Boot·Gradle |
| 데이터 | MySQL·Flyway migration |
| 실행·검증 | Docker·Testcontainers·Playwright·GitHub Actions |
| 초기 인증 | Spring Security의 아이디/비밀번호 인증과 Spring Session JDBC의 서버 세션. 계정·권한·세션을 MySQL에서 관리 |

초기 흐름은 학습관 관리자의 계정 발급 → 아이디/비밀번호 로그인 → 서버의 역할/담당 확인 → 학생/교사 화면 진입이다. 비밀번호는 Spring Security PasswordEncoder로 저장·검증하며 평문을 저장하지 않는다. 로그인 세션 쿠키는 운영 HTTPS의 Secure·HttpOnly와 요청 구성에 맞는 SameSite를 적용하고, 변경 요청의 CSRF 보호를 유지한다. 세션 만료/로그아웃/계정 회수와 현재 membership 검사는 기존 접속 계약을 실제로 충족해야 한다.

로그인 UI·학습관별 아이디 중복 정책·최초 관리자/초기 비밀번호 전달·변경/재설정의 세부 UX는 SPEC-006 WI-02/03 구현에서 구체화한다. 사용자 제공 비밀번호나 실제 학생 계정을 임의로 만들거나 외부로 보내지 않는다.

## 이유와 대안

[Spring Security DaoAuthenticationProvider](https://docs.spring.io/spring-security/reference/servlet/authentication/passwords/dao-authentication-provider.html)는 사용자 조회와 PasswordEncoder를 이용한 아이디/비밀번호 인증을 제공한다. [Spring Session JDBC](https://docs.spring.io/spring-session/reference/guides/boot-jdbc.html)는 관계형 DB에 HttpSession을 저장한다. [CSRF의 SPA 처리](https://docs.spring.io/spring-security/reference/servlet/exploits/csrf.html)를 함께 적용한다.

선택 이유는 사용자가 정한 Spring Boot·MySQL 및 학습관 발급 아이디 방식에 직접 연결할 수 있기 때문이다. Supabase Auth와 Firebase Authentication은 앞서 관리형 대안으로 비교했지만 사용자가 제공자를 확정하지 않았으며, 이번 선택을 Supabase/Firebase 운영 가입으로 해석하지 않는다. 대규모 통합 로그인·다른 서비스와 SSO가 필요해지면 OIDC 제공자 도입을 다시 평가한다.

## 영향과 한계

- 브라우저 카메라·선택 폴더·IndexedDB·Web Locks·정지사진 처리 코드는 프레임워크에 독립적인 TypeScript로 유지한다. React 화면은 Vite에서 실제 동작을 재검증한다.
- 기존 TypeScript 서버의 계약/경계 사례와 golden fixture를 보존하고 Java로 옮겨 같은 입력·출력을 대조한다. 이전 Node·SQLite PASS를 Java·MySQL PASS로 기재하지 않는다.
- Flyway로 스키마를 재현하고 Testcontainers의 실제 MySQL에서 명령/수신/집계/발행/근거/권한의 원자성·동시성·시각 경계를 확인한다.
- 기존 Bearer 연구 transport는 운영 쿠키 세션 adapter와 구분한다. Vite 개발 프록시와 배포 시 동일 출처 라우팅 또는 명시한 CORS/CSRF를 함께 검증한다.
- Playwright 종단 간 검증과 GitHub Actions에 새 실행 명령을 연결한다. 현재 컴퓨터 사용은 세션 도구의 권한·브라우저 제약을 그대로 따른다.
- 최초 확인 시 JDK가 없었으나, 이후 프로젝트 내부에 Temurin 21.0.13+9를 설치하고 `java -version` 실행을 확인했다. 공식 배포본 SHA-256/크기를 대조했으며 시스템 설정은 변경하지 않았다. Docker 엔진은 29.7.2로 응답했다. Gradle 9.8.2도 공식 SHA-256 대조와 버전 실행을 확인했다. 후속 WI-02에서 Spring Boot 4.1.2·Gradle wrapper 9.8.2·Java21·MySQL8.4 digest·Vite8.3.5/plugin6.1.2를 고정하고 실제 MySQL/HTTP·Chrome 연결 및 전체901검사를 확인했다. 세부 근거와 독립 검증 상태는 [인증 결과](../reports/service-auth-results.md)를 따른다.

## 남은 결정과 재검토 조건

초기 계정 발급·비밀번호 복구 세부 흐름, 운영 배포/저장소/용량/세션 수명 정책, 실제 학생 기기·현장 시험은 남는다. 현재 문서는 기술 선택과 전환 근거이며 구현/검증/배포 완료 기록이 아니다.
