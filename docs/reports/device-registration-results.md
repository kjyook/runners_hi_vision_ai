# 등록 기기 권한 제공자 진행 결과

2026-11-03 [SPEC-008 v3 WI-01](../spec/008-observation-delivery-and-evidence/workitem/wi-01.md)의 실제 기기 등록/현재 연결 자격 구현이다. 전체 WI의 근거 저장·사진 요청 Java 통합과 전체 서비스 완료는 별도다. 코드위치는 `.local/worktrees/device-registration`, branch `codex/device-registration`, HEAD5509ce8 위 미커밋이다.

## 현재 관찰 전송 권한 연결

2026-11-04 source-v3 20파일(content SHA `21bc75329820573d33a7d754ca936ee011c4d38cefd94c0e38e347275cc8fee7`)로 고정했다. 기존18파일과 검증 본문을 보존하며 DeviceService의 study.write 전용 authorizeCurrent와 observation.write 전용 authorizeObservation이 private 공통 구현만 공유한다. public API/role/policy/JSON action 입력은 추가하지 않았다.

변경 main/test의 direct javac와 내부 action/scope/Context 수명 fixture12건이 통과했다. 이 fixture는 올바른 action에서 proof_required까지 도달하는 경계만 확인하며 실제 권한/등록증명/SQL 성공을 증명하지 않는다. 실제 HTTP 회귀19개와 입력/쿠키5개 등24검사는 미실행이다. source-v2 이전 부분 결과는 보존하고 실제 검사/전체gate/최종PASS는 실행 확인 후 갱신한다. 근거는 `.local/device-registration-2026-11-03/observation-auth/`다.

관찰 전용 entry의 독립 검증은 source20개/기존18개 보존·공유 본문 동일성을 확인하고 내부 action/scope/수명/노출 경계9개를 검사했다. 신규 필수 지적은 없으나 올바른 action이 proof_required까지 가는 fixture의 결과이며 실제 등록증명·MySQL 권한 성공/24회귀 통과를 의미하지 않는다. 근거는 `observation-auth/verification/result.json`에 보존했다.

## 인수와 구현

명부 source-v4 32파일 최종 검증/리뷰와 관찰 intake source-v3 11파일을 해시 확인해 인수했다. intake 원문10파일을 그대로 복사하고 기존 index exports를 보존해 합쳤다. baseline699와 선행 manifests를 `.local/device-registration-2026-11-03/`에 보존했다.

등록증명은 서버 발급 HttpOnly 쿠키이며 DB에는 digest만 보관한다. 공개 deviceId·requestId만으로 승인하거나 잃은 credential을 재발급하지 않는다. 현재 로그인·학생/학습관 소유·등록 상태·현재 세션 grant·만료를 함께 검사한다. 카메라/파일 읽기 성공이나 물리 하드웨어 신원 증명과는 다른 권한 경계다.

SessionBoundTransactions는 기존 원장 잠금 안에서 실제 Spring Session 행을 잠그고, 잠금 대기 후·callback 후 현재 로그인/권한/만료와 소비자 validator를 재검사한다. directory revision은 불필요하게 증가하지 않는다. 등록/연결 이력과 과거 촬영 귀속을 덮어쓰지 않는다.

## 현재 관찰한 검사

| 검사 | 결과/실제범위 |
| --- | --- |
| 공통계약 | build/lint·108 tests PASS(신규9) |
| 세션권한 helper | 이전 소스 실제 MySQL12 PASS·pool2/동시4·잠금대기 만료/권한축소/validator rollback. source-v2 action 보강 후 갱신 검사 대기 |
| migration | V4→V5 기존10테이블/바이너리session/JSON명부보존·재실행0, 기존V3→V4범위유지·총2 PASS |
| Java↔TS wire | 실제public API응답4개·등록/연결2종 parser수용 PASS |
| 기기HTTP | 초기 실제11 PASS. 추가21 검사 첫 실행17 PASS/4 실패·시험 시계/CSRF 순서/로그인 제한 간섭 수정. 다음 실행20/21 PASS의 정밀도 fixture도 보정. 현재 신규 보강 포함23개 및 전체 Java 검사 대기 |
| Node 통합 | lint/typecheck/test/build PASS·계약108/백엔드22/프론트129·하네스31. 일부 Turbo 캐시 사용 |
| v2 독립 오프라인 검증 | source20파일 SHA/모드 일치·변경 main3클래스 javac·숫자 원재현10개·내부 action fixture3개 통과. 실제 MySQL/HTTP 대체 아님 |
| Java 전체/실제 독립/브라우저 | 전체 Java·독립 MySQL HTTP4·브라우저 미실행. source-v2 고정, 최종 PASS 보류 |

근거는 같은 E폴더의 contracts-result.json/session-guard-result.json/migration-result.json/wire-result.json과 각 로그/XML이다. helper 첫 fixture의 JDBC timezone 불일치 실패는 보존하고 기존 서비스와 동일UTC설정으로 수정했다. 실제schema/정책 기대값을 완화하지 않았다.

## 남은 확인

현재 live 로그인과 같은 session의 grant는 만료돼도 안전하게 보존해 reconnect revision을 이어가고, stale disconnect가 새연결에 적용되지 않는지 검사한다. 초정밀 server clock과 TIMESTAMP(3)의 정규화·DB변조/실제권한회수·작은pool/경합 및 정확한cookie속성도 추가검사한다. source-v1 20파일을 고정한 뒤 독립 검증을 시작했다. V01은 Java가 `1.0`/`1e0`을 거부하지만 TypeScript 공통계약은 정수1로 수용하는 불일치로 재현됐다. 현재 공통계약대로 수정 중이다. 별도로 내부 권한 Context가 어떤 action으로 허가됐는지 보존해, 명부 조회 권한을 학습 쓰기 권한으로 오용하지 못하도록 보강한다. 변경본 source-v2(20파일, content SHA `9f2d2415b120dc73f56934721f1798708955c1bccb933041c8a12d0bce76fa01`)에서 Java 전체 회귀와 독립 해결 확인 후 리뷰한다. 전체 Java 검사·JAR 빌드 요청은 자동 승인 검토의 두 차례 시간 초과로 실제 실행되지 않았다. 사용자에게 해당 로컬 검사 실행 확인을 요청한 상태이며 통과로 기록하지 않는다.

운영 TTL/등록수/승인정책은 확정하지 않았다. local/test의 cookie·TTL·lease·용량값은 개발설정이다. 실제 이미지 상시전송 없이 등록 자격만 다루며 학생폴더·사진응답/근거저장·학습세션 실제소비자는 후속 연결이다. 운영 배포·실학생/실기기·PR/develop/원격CI는 완료하지 않았다.
