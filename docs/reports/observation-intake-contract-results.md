# 관찰·세션 계약과 수신 처리 구현 결과

2026-11-04 후속 source350에는 실제 계획 검증에 필요한 서버 소유 capture 정책 영수증 wire/저장/현재 권한 서비스가 추가됐다. 기존 관찰·stream wire를 바꾸지 않고 companion으로 당시 cadence/버전/원 만료를 고정한다. 새 Context JDBC 증명은 생성 당시 source/holder/connection/thread에 결합되며 관련 stream/기기 observation 경계에도 적용한다. main134/test93 직접 컴파일·순수/scripted269·공통 계약163·wire TS/Java1,214 동등을 확인했다. 독립 조합16/16·추가 wire208 포함 TS/Java1422/1422 동등·신규 미해결 필수0이며 실제 DB/HTTP·START/STOP/유지 확인 전송은 아직 미구현/미실행이다. [학생 촬영 후속 결과](student-study-capture-results.md)를 따른다.

2026-11-03 KST. [SPEC-003 v6 WI-01](../spec/003-daily-study-report/workitem/wi-01.md)의 schema/port/fixture를 구현하고 독립 검증·리뷰를 통과했다. 원사진 없이 라벨·촬영 정보만 받아 학생·기기·세션에 연결하며, 재전송·재분석·늦은 도착을 구분한다. 실제 인증·DB·기기 연결과 전체 서비스 완료는 남아 있다.

## 현재 metadata 수신 HTTP·공통 응답 계약

2026-11-04 source-v9는100파일, content SHA `bfca72de96d3cfcbdb85bb9f39988298b366fbfffa218ed598c7b59b6a820569`다. 이전86 중 설정3·공통 index export·기존 backend 타입 선언의 공통 타입 인수5파일만 변경하고81파일·기존 V1~V10 migration을 보존했다. 신규14파일은 TS wire/시험/golden4·Java wire/HTTP정책/시험3·HTTP 경계/시험7이다. source-v9.json·source-v9-files·scope-audit·metadata-server/result.json에 근거를 보존한다. 실제 서비스 동작의 검증 완료는 아니다.

- `POST /api/observations/captures`는 촬영 metadata, `/api/observations/analyses`는 scope와 분석 라벨을 기존 실제 수신 서비스에 전달한다. 새 accepted는201·duplicate는200·conflict는409·dependency는503이다. 이미지 bytes·로컬 경로를 받지 않으며 새로운 generic session event 쓰기를 노출하지 않는다. 로그인 principal/현재 HttpSession·기기 proof와 실제 authority/DB 경로를 사용하도록 연결했다.
- TypeScript 공통 Scope/Envelope/ScopedObservation·두 종류의 수신 결과를 원본으로 정의하고 Java와 대조했다. 각 성공 응답은 자기 단계의 record만 허용하고, 오류 reason·선택 issues의 exact key/코드/길이를 검사한다. 성공값은 깊게 복사·고정한다. legacy matched+unverified나 분석보다 앞/뒤에 도착한 capture receipt 의미를 바꾸지 않는다. 원래 backend 공개 타입 이름은 재노출해 기존 소비자 import를 유지했다.
- bounded JSON/UTF8·중복 JSON key/뒤쪽 내용 거부·선언/실제 크기 제한·body부터 응답까지의 공통 deadline·두 route의 admission과 private executor를 연결했다. 다른 route/method의 경계를 바꾸지 않으며 auth/CSRF 뒤에서 동작하도록 등록했다. 같은 이름의 기기 cookie 중복은 거부하고 내부 결과 손상은 사용자 잘못 대신 dependency로 처리한다. timeout만으로 rollback을 판단하지 않고 같은 ID와 내용으로 재시도한다.
- production HTTP 정책3개는 필수 입력, local/test 예시는 별도다. 공통 오류 wire는 실제 auth401/CSRF 계층의 기존 인증 envelope를 대체하지 않는다. 사진 보관·집중 점수·관리 대상 정책은 변경하지 않았다.

actual 최종 main85/test54파일을 cached jars140개만으로 direct javac(`-proc:none`) 컴파일했다. Java wire5메서드 중 실제 TypeScript 원777 JSON사례의 전체 기대값이 일치했고 HTTP mock13메서드도 통과했다. contracts 전체135·backend 수신22회귀·build/영역 lint가 통과했다. golden은 실제 TS에서 두 번 생성해 byte 동일(SHA `11339cec55d5bcf3e12473a431495bb545a8059d55b2fe6e1c62cb2d7f3037f5`)이다. parent 타입 인수 후 남은 unused import2의 초기 lint 실패는 제거 후 통과했고 worker의 초기 fixture/lint 정정 근거도 보존했다.

새 실제 Security/MySQL/HTTP8메서드를 준비했고 **실행0**이다. accepted/duplicate/alias·analysis-first 늦은 capture/audit·변경 충돌·auth/CSRF/proof/scope·동시 재전송·누락 audit rollback·느린 body를 검사하도록 작성했지만 실제 SQL·물리 transaction·Servlet async/Security·HTTP 성공으로 기록하지 않는다. 독립 verifier는 고정100파일/모드·이전81보존·V1~V10 migration/인과성 수정 보존과 main85/test54 직접 컴파일을 확인했다. 별도 Java601 assertion·JS523경계 및 원TS777 비교/wire5/MockHTTP13도 통과했고 신규 필수 지적0이다. 초기 독립 임시 probe의 숫자 표현 비교는 원실패를 보존하고 canonical freeze한 기대값으로 정정했다. 이는 실제 서버/Security/SQL 성공이 아닌 오프라인 부분 확인이다. 근거는 metadata-server/verification/result.json이다. 기존 실제 실행 확인 대기를 다른 checkout/동등 명령으로 우회하지 않았다.

다음은 학생 촬영기의 촬영 순간 clock reading·로컬 원본/metadata outbox와 실제 cookie/CSRF transport 합류다. 실제 브라우저/DB·집계/발행·교사 화면/기록·운영/현장 검증과 전체10스펙·38WI·최종review/PR 조건은 남는다.

## 현재 역사 촬영 귀속·최초 판정 감사·수신 서비스 소스

2026-11-04 현재 source-v8은86파일, content SHA `2b448ed6b96f37fcad54377384507b5d30efdc3f0112d3aeb5be6f15a283cd9a`다. 이전 source-v7의 causal 판정/시험2파일만 보강하고84파일을 보존했다. v7은 이전72 중 config3만 변경·69파일과 기존 migration을 보존한 단계다. 신규14파일은 역사판정2·감사/저장/DDL/시험6·서비스/정책/provider/순수시험4·실제연결/upgrade시험2다. source-v8.json·source-v8-files 및 이전 source-v7·scope-audit와 assessment-server/result-fixed.json에 근거를 보존한다. 실제 기능 완료 판정은 아니다.

- 실제 SessionBoundTransactions→DeviceService.authorizeObservation→기존 수신 kernel/V7 저장→새 감사 저장을 같은 transaction으로 연결한 `ObservationIntakeService`를 구현했다. accepted 결과와 최초 audit 중 하나가 실패하면 예외를 외부 transaction으로 전달한다. identity conflict는 새 capture를 쓰기 전에 일반409 결정으로 반환한다. 기존 scope 충돌 격리·alias·원 receipt 의미는 유지한다.
- 촬영 당시 binding·원 opening command 이력·connection epoch의 실제 종료점과 시계 profile을 사용한다. 현재 세션/시계가 만료됐다는 이유로 유효한 과거 촬영을 버리지 않는다. 분수 uncertainty를 BigDecimal로 유지하고 전체 오차 구간이 시작 이상·끝 미만에 들어갈 때만 matched로 판정한다. 경계 겹침/빈 구간은 unresolved, 알려진 clock 모순은 quarantined, 모르는 참조는 unverified다. 원학생 scope를 바꿔 오류를 숨기지 않는다.
- 시계 오차에는 원 profile uncertainty+경과 drift+명시한 frame budget+반올림을 포함한다. 이 계산은 학생 집중도나 실제 카메라 정확도를 뜻하지 않는다. 운영 정책은 필수 입력이며 local/test 예시만 있다. local/test의 model registry는 빈 목록이라 미등록 A tuple을 compatible로 승격하지 않는다. B 품질 승인도 아니다.
- V10은 최초 capture 판정·정책/clock 근거와 observation 최초 registry/호환 결정·수신시각을 별도 metadata 원장에 보존한다. 기존 revision 이하를 표시한 singleton legacy watermark로 기존 audit 부재와 신규 audit 유실을 구분한다. 신규 audit 누락은 오류, 기존 미검증 자료는 그대로 legacy다. duplicate/alias는 최초 판정을 재실행하거나 교체하지 않는다. 늦은 captureLink 변화도 최초 observation revision을 바꾸지 않는다. metadata 보관에 사진7일 삭제를 적용하지 않는다.

최종 actual main79/test50 파일을 jars-only140·proc:none direct javac로 컴파일했다. 순수 역사판정14·감사 Records/fakeJDBC11·실제 request-local registry/kernel/audit 투영5의30메서드가 통과했다. parent fixture의 Allowed 타입 cast 누락과 audit 임시 실행의 test-resource classpath 누락은 원실패를 보존하고 수정했다. 실제 runtime 시험은 repository9·service5·V9→V10 upgrade1의 **준비15·실행0**이다. service 시험은 기존 HTTP 로그인/등록과 영속 principal을 사용하도록 작성했지만 실행하지 않았으며 새 public label HTTP endpoint의 검증도 아니다.

독립 source-v7 부분 검증은 당시 **V-ASSESSMENT-01/P2로 FAIL**을 반환했다. known stream 발급 시각 또는 clock 첫 assessment 시각이 수신 시각보다 미래인 두 원재현을 정상 unknown/quarantined로 흡수했다. directory 직렬화 뒤 receipt를 고정하는 실제 경로에서는 trusted 서버 역행/손상이므로 dependency_failure여야 한다. 원소스/재현/result-v7을 보존하고 identity 검사 뒤 서버 인과 순서를 검사하도록 pure/시험2파일을 보강했다. 서버 발급/첫 평가 시각이 원 수신보다 늦으면 dependency_failure이며 equality와 identity 우선순위는 유지한다. 수정 source-v8에서 원 재현 코드를 변경하지 않고 실행해 첫 비정상 입력이 dependency_failure로 차단되는 것을 관찰했다(원 probe는 버그 동작을 기대하므로 수정본에서는 exit1). 별도8검사로 두 원입력 거절·equality 허용·identity 우선순위를 확인했다. 이전 독립13경계329assertion도 재통과했다. source86/모드·이전84보존·main79/test50 컴파일을 독립 확인했으며 신규 필수 지적0이다. 이는 V-ASSESSMENT-01의 오프라인 해결 확인이고 실제 서버 clock fault/SQL/rollback 증명은 아니다. 근거는 assessment-server/verification/result-v8.json이며 v7 FAIL/원재현을 보존했다. 별도13경계329assertion과main79/test50컴파일은 통과했지만 이 지적을 대체하지 않는다. 실제 SQL/Flyway·현재 권한/기기·물리 transaction/동시성/rollback·Spring/HTTP·전체gate·최종review/PR은 미완료다. 실제 실행 확인 대기를 우회하지 않았다. 다음은 공통 수신 결과 wire·bounded metadata HTTP·학생 producer의 촬영 순간 ClockReading/outbox와 실제 연결이다. 전체10스펙·38WI의 집계/발행·대시보드·교사 확인·운영/현장 검증도 유지한다.

## 현재 시계 challenge·terminal receipt·HTTP 연결 소스

2026-11-04 후속 source-v6는72파일, content SHA `d1d996d67ad3e0a5bab5925a3edde5210a7e5e03a41499b890303bf436fb6dec`다. 이전55 중 설정3파일만 변경하고52파일과 V1~V8 migration을 보존했다. source-v6.json·source-v6-files에 고정했다. 아래는 구현과 오프라인 검사 결과이며 실제 서비스 동작의 완료 판정은 아니다.

- `POST /api/observations/clock/probe`와 `/commit`을 실제 SessionBoundTransactions·DeviceService·stream 저장소와 같은 authority transaction에 연결했다. 원 소유자·stream·generation·nonce가 맞는 최초 확인은 성공뿐 아니라 invalid_measurement/stream_inactive의 최종 거절도 receipt로 저장한다. 잘못된 소유자/nonce/구조는 소모하지 않는다.
- 같은 account/request/body의 재시도는 최초 challenge 또는 최초 terminal 결과를 반환한다. 다른 요청의 재사용은 challenge_consumed, 같은 요청의 내용 변경은 idempotency_conflict다. 첫 s4·원 정책·당시 binding 끝·보정 profile은 불변이다. 유효성은 현재 stream 상태로 별도 판단한다. timeout만으로 rollback을 단정하지 않는다.
- V9 challenge/receipt와 scalar consumption anchor를 준비했다. receipt 누락으로 nonce가 재사용되지 않게 anchor 양방향을 확인하고 내부 record를 원 정책/첫 평가 시각으로 재계산한다. 정상 terminal 실패는 일반 반환값으로 commit하고, 저장 장애·손상·서버 시각 역행은 예외로 rollback 경로에 보낸다. 실제 SQL/원자성 동작은 미실행이다.
- 공개 응답은 stage별 wire로 검사하고 bounded JSON/UTF8·전체 deadline·admission·private executor를 사용한다. production 정책14개는 필수 입력이며 local/test 수치는 개발 예시다. 사진 보관7일을 metadata 원장 삭제 정책으로 적용하지 않는다.

실제 main73/test43파일을 cached dependency JAR140개만으로 direct javac(`-proc:none`) 컴파일했다. 이전 service class나 signature stub 없이 최종 소스에서 privateRecords5/servicePolicy8/JDBC guard3/MockServlet HTTP13의 **순수29메서드**를 직접 호출해 통과했다. 이 결과는 실제 인증·DB·nonce 소비·commit/rollback·Spring/HTTP 검증이 아니다. 근거는 clock-server/result.json과 각 final 로그다.

V9 repository8·실제 HTTP8·V8→V9 upgrade1의 **17메서드를 준비했고 실행0**이다. upgrade 시험은 기존 V7 관찰/alias/미검증 호환값·V8 binding/archived connection epoch 보존을 검사하도록 작성했다. 실제 Gradle/Testcontainers/DB 실행 확인은 아직 미응답이며 동등 명령이나 다른 worktree로 우회하지 않았다. 독립 verifier도 source72 내용/모드·이전52 보존/config3변경·actual main73/test43 직접 컴파일을 확인했다. 별도 순수15경계(정규 nonce64사례·terminal 재표시·원 정책/s4 손상·receipt 누락 anchor 차단)가 통과했고 신규 필수 지적0이다. 임시 probe의 무변경 정책 대입과 반올림상 같은 값을 내는 s4+1ms 기대2건은 원실패를 보존하고 fixture만 수정했다. 제품 결함이나 DB 불변성의 실증으로 기록하지 않는다. 근거는 clock-server/verification/result.json이다. 전체 WI·최종 리뷰·PR·운영 완료는 아니다.

첫 assessment 감사·historical capture 귀속·bounded 라벨 수신 API는 다음 V10 연결 범위다. 학생 producer의 촬영 순간 clock reading/outbox, 실제 기기/브라우저, Java 집계/발행·대시보드·교사 확인·운영 전체 연결도 남는다. 전체10스펙·38WI 범위는 유지한다.

## 현재 서버 stream 발급·영속·HTTP 연결 소스

2026-11-04 후속 source-v5는55파일, content SHA `61886c0ceb9639703ef4c9200888cc3e9ef1a6b2188c5421ab2194ef39345b15`다. 이전28파일 중 clock 공통 export를 추가한 index1 외27파일을 보존했다. V1~V7 migration도 변경하지 않았다. 실제 제공자의 클래스들을 연결한 코드이며, 아직 실제 인증/DB/HTTP 동작 검증을 마친 서비스는 아니다. 원본·사본·범위 감사는 `.local/observation-intake-java-2026-11-03/source-v5.json`·source-v5-files·source-v5-scope-audit.json이다.

- `POST /api/observations/capture-streams`: bounded JSON/UTF8·전체 deadline·admission·private executor·쿠키 proof 중복 거부를 적용한다. 현재 principal/HttpSession과 기기 proof를 실제 SessionBoundTransactions→DeviceService.authorizeObservation→V6 학습 원장→새 repository에 전달한다. 권한을 허용하는 fixture bean을 등록하지 않는다. 현재 active session/revision/device/writer를 확인하고 서버 ID의 binding을 저장한다.
- 동일 account/requestId/body는 원 binding을 반환하고 현재 usable만 다시 판단한다. 이미 만료되거나 pause/reconnect로 쓸 수 없는 duplicate도 원 요청의 ACK로 반환한다. 새 발급의 만료는 명시 TTL과 로그인·membership·등록·연결 만료 중 최솟값이다. insert 후 commit 전 재조회도 같은 authority transaction에서 수행한다. timeout 응답만으로 rollback 여부를 확정하지 않는다.
- 실제 V5 코드는 연결 행을 재사용/수정하고 cleanup에서 삭제한다. V8은 불변 binding과 OLD connection epoch를 별도 저장하고 UPDATE/DELETE trigger 두 개를 준비했다. epoch에는 live connection/device/session FK를 두지 않아 정리를 막지 않으며 selected binding의 원 snapshot과 대조한다. binding에는 필요한 account/device/명부/명령 참조를 유지한다. 같은 ms의 재연결·단절·삭제 후에도 과거 구간 끝을 보존하는 설계다. trigger 문법·동작은 실제 MySQL에서 아직 검사하지 않았다.
- 내부 snapshot은 membership/등록/연결/원 opening command·event/정책을 보존한다. 64-bit auth version은 decimal string으로 보존해 JSON 숫자의 정밀도 손실을 피한다. 해당 내부 hash/authority metadata를 public 응답으로 내보내지 않는다. production 정책 값은 필수 입력이며 local/test 예시만 별도로 추가했다. 사진7일 보관을 이 원장 삭제 정책으로 적용하지 않는다.

부모가 최종 합류한 실제 main65파일·test35파일을 cached dependency JAR140개만으로 direct javac(`-proc:none`) 컴파일했다. 자체 임시 signature stub이나 이전 compiled service를 섞지 않았다. 최종 compiled source에서 Records3·service7·JDBC guard6·HTTP mock12 순수 메서드와 clock wire952 TS 원사례를 실행해 통과했다. 공통 계약 Node129/build/영역 lint도 통과했다. **이는 Gradle/실제 Spring 기동/권한·JDBC/SQL/HTTP 성공이 아니다.**

이번 실제 DB 시험은 repository9·Security/HTTP6·V7→V8 upgrade1의16메서드를 준비했고 실행0이다. upgrade source에는 기존 계정/명부/등록/세션과 V7 capture·linked/pending 관찰·alias·첫 호환값 보존, 실제 테이블 UPDATE/DELETE의 epoch 생성 검사를 포함했다. 앞선 intake10개 준비 시험과 구분한다.

독립 verifier도 고정55파일·이전27 보존·V1~V7 불변을 확인하고 실제 main65를 jars-only/proc:none로 다시 컴파일했다. 새 순수 stream/clock/capability26경계와 controller/MockServlet10경계를 통과했으며 신규 필수 지적은 없었다. 첫 임시 probe가 정상 불변성 예외를 잡지 못한 fixture 오류는 초기 소스/로그를 보존하고 기대 예외 처리만 정정했다. 이는 실제 HTTP/Security·SQL/trigger·epoch 저장/rollback 증명이 아니다. 근거는 stream-server/verification이다.

clock probe/commit 공개 TS·Java 계약6종도 추가했다. 실제 TS952사례·불변2/비정상 수치6 직접 경계를 통과했고 fixture를 두 번 생성해 byte 동일성을 확인했다. nonce 형식 검증을 실제 nonce 소유/1회 사용 검증으로 취급하지 않는다. 시계 profile/challenge/첫 assessment 감사 저장은 V9, 역사 capture 귀속·라벨 수신 API·학생 producer 연결은 후속이다. 실제 DB/HTTP/브라우저·전체 gate·독립 최종 검증/리뷰·PR/운영은 미완료다.

## 촬영 귀속·시계 제공자의 공통 기반

2026-11-04 후속 source-v4는28파일, content SHA `1c2234a5233e207ea540db9aa79ca8aa3405da0db851498ba655dea486983482`다. 이전 source-v3의17파일은 모두 보존했다. 새11파일은 모델 registry2·공통 stream wire2·Java wire/시계 계산과 시험4·TS 기준자료/생성기2·공유 index1이다. 사본/범위 감사는 `.local/observation-intake-java-2026-11-03/source-v4.json`·source-v4-files·source-v4-scope-audit.json이다.

- `ObservationModelRegistry`: 서버가 명시한 registry 문서의 A 모델 ID·파일 SHA·전처리 버전·판정 정책 해시 전체를 대조한다. 미등록 tuple은 unverified, 명시한 부적합 tuple은 incompatible이며 손상/중복/미제공 registry를 빈 허용 목록으로 바꾸지 않는다. 결정에 registryVersion을 함께 반환한다. B 모델·보정 품질이나 실제 학생 성능의 승인은 아니다.
- stream 발급 request/binding/result의 공통 TypeScript와 Java wire를 추가했다. 만료 끝은 exclusive이며, 만료 전이라도 현재 세션이 일시정지됐으면 duplicate usable=false일 수 있다. 이 응답은 기존 요청의 ACK를 끝내고 현재 host 상태를 다시 확인해 새 requestId를 발급하기 위한 것이다. 실제 서버 발급·권한 검증을 validator가 대신하지 않는다.
- `ObservationClockCalibration`: 필수 정책을 받은 순수 계산이다. nonce 응답을 보낸 서버 시각과 첫 확인 요청을 평가한 서버 시각 사이의 causal 범위로 수신 지점/오차를 계산한다. 클라이언트 RTT 신고로 이 오차를 축소하지 않는다. wall/monotonic 점프·서버 역행·만료·RTT/오차 상한을 검사하며 운영값을 기본 채택하지 않는다. nonce 소유·1회 사용·실제 clock profile의 영속 발급은 아직 별도 구현이 필요하다.

새 registry5개 메서드·시계5개 메서드·Java wire2개 메서드를 순수 실행했다. stream wire는 실제 TS validator의314사례(request84/binding122/result108)와 Java 결과를 대조했다. 이 사례 수를 JUnit 메서드 수로 부풀리지 않는다. 공통 계약 전체 Node121검사·TypeScript build와 지정 영역 lint가 통과했다. root에 ESLint config가 없는 최초 명령과 생성기의 URL 전역 누락은 올바른 기존 config/명시 import로 정정했으며 설정을 새로 만들지 않았다.

독립 verifier가 고정28파일 내용/모드·기존17 보존과 새 main3의 direct javac를 확인했다. 별도 Java26경계와 같은 stream6경계의 TypeScript 대조도 통과했으며 신규 필수 지적은 없었다. 시계의 홀수 폭 midpoint/uncertainty 반올림, 오차 상한의 equality, profile 나이 경계와 짧은 client RTT의 오차 축소 방지도 확인했다. 원314사례 전체를 중복 실행했다는 주장은 아니다. 근거는 provenance-core/verification이다.

구체적인 server stream/clock wire·V8·역사 active interval·membership/등록/연결 기간 검증·원자적 frame clock reading 합류 계획은 provenance-planning에 보존했다. 실제 nonce/challenge·binding/profile 저장·첫 compatibility 감사·수신 API/생산자·MySQL/HTTP/브라우저/전체 gate·최종 WI/PR는 여전히 미완료다. 계획/순수 계산을 실제 제공자 성공으로 표시하지 않는다.

## Java/MySQL 저장 연결 준비

2026-11-04: Java 수신 결정 로직과 MySQL adapter·V7 migration·실제 DB 회귀 소스를 준비했다. 현재 source-v3는17파일, content SHA `521e40fa62e30935ab0dc692d7ef397e42dd381bed8f5632f9da9870ef3493fb`다. 앞선 core9파일·kernel4파일은 그대로이며 저장3파일과 업그레이드 시험1파일을 더했다. 이전 source-v2의 지적을 저장소/시험2파일에서 보강했고15파일·DDL은 보존했다. 사본과 범위 감사는 `.local/observation-intake-java-2026-11-03/source-v3.json`·source-v3-files·source-v3-scope-audit.json이며 이전v2 사본도 보존한다.

- 단일 observation ID 공간에서 canonical/alias 충돌과 같은 촬영/revision의 중복을 막는다. 최초 payload·receipt·호환 판정은 보존한다. 사진 bytes/로컬 경로는 저장하지 않는다.
- link/quarantine 상태는 서버 시각·commit watermark와 함께 별도 이력에 추가하고, cutoff와 watermark 당시 상태를 복원한다. 최신 상태 포인터와 이력 수를 대조해 마지막 격리 이력의 누락을 정상 대기로 숨기지 않는다. watermark의 범위는 capture/observation이며 V6 서버 명령 원장 전체를 고정하는 값이 아니다.
- 기존 authoritative JDBC transaction에서만 호출하고 현재 Context의 action·scope·연결·callback 수명을 검사한다. observation-first 연결 중 일시 상태는 이번 callback의 신규 capture에만 허용하고 반환 전 전체 연결을 엄격히 검사한다. V6 command event는 기존 명령 원장 무결성 검사도 재사용한다.
- 저장 main/준비 test·부모 upgrade test의 direct javac가 통과했다. v2의 fake JDBC 조기 guard/깊은 불변15개에 이어 수정본의 연결 경계24개가 자체 순수 검사에서 통과했다. 실제 MySQL9메서드와 V6→V7 업그레이드1메서드는 **준비10·실행0**이다. SQL/Flyway·Spring 기동·DB 원자성/동시성·실제 권한·HTTP·브라우저·전체 gate를 통과했다는 뜻이 아니다.

독립 verifier는 v2의17파일 보존과 순수 Snapshot/projection10경계를 확인했으나 **V-STORAGE-01/P2로 부분 FAIL**을 반환했다. 전역 transaction flag만 검사해 자기 datasource resource가 없어도 첫 JDBC 쿼리를 시도하는 원재현을 동결v2 source로 보존했다. 수정본은 SQL보다 먼저 자기 datasource의 synchronized·실제 transaction-active holder와 non-autocommit connection을 검사하고 callback 내 동일 holder/connection을 고정한다. Spring의 protected 확장 지점으로 기존 transaction 유무만 읽으며 새 transaction을 시작하거나 production reflection을 사용하지 않는다. public guard만 보강한 중간본의 추가 실패도 보존했다.

수정 source-v3의 독립 부분 확인에서17파일 일치·15파일 불변 및 main compile을 확인했다. **원재현 기대값을 그대로 유지한 재실행에서 자기resource가 없을 때 SQL 접근0회**, 별도 연결7경계도 통과했다. 다른 datasource만 존재하거나 잘못된/비활성/동기화되지 않은 holder·autoCommit 연결은 거부하고 정상 proxy fixture만 첫 쿼리 경계에 도달했다. 이는 V-STORAGE-01의 오프라인 조기 차단 해결 확인이다. 실제 connection·SQL·transaction 시작/commit/rollback을 실행한 검증이나 전체 WI의 독립 PASS는 아니다.

초기 가짜 probe의 오버로드 누락과 classpath/fixture compile 오류는 고친 뒤 통과했으며 실패 로그를 보존했다. actual attribution/stream/clock/model·수신 API/전송·background 권한 및 directory→intake 잠금 순서 합류는 후속이며, 기존 실행 확인 대기를 다른 작업 공간에서 우회하지 않았다. 전체 WI/서비스·최종 verifier/reviewer·PR/develop 완료가 아니다.

## Java 수신 결정 로직 연결

2026-11-04 후속: 필수 assessment·동기 transaction 인터페이스와 수신 kernel의 새4파일을 구현했다. 원 TypeScript oracle의8개 trace·36단계에서 전체 반환값과 commit된 시험 저장 상태가 일치했다. 서버 명령이 소유한 event/session의 새 revision·새 사건을 거부하고 완전히 같은 재전송만 중복으로 확인한다. 제공자/저장소 예외는 바깥 transaction으로 전파하며, 격리 변경을 남기는409 결과는 예외로 바꾸지 않는다.

direct javac main/test와 순수 probe가 통과했다. 추가5개 명령 소유 경계와 필수 제공자/null·손상 자료 경계를 확인했으며, 기존 core5파일과 oracle 해시를 보존했다. 독립 verifier도 kernel4파일 내용/모드와 기존 core 보존을 확인하고 별도15경계그룹을 통과했다. 신규 필수 지적은 없으며 원8trace/36단계 전체를 중복 재실행한 결과는 아니다. 시험용 권한/기기 판단과 memory store를 사용하는 결과이므로 실제 로그인·기기 허용·MySQL commit/rollback 성공을 뜻하지 않는다. 근거는 `.local/observation-intake-java-2026-11-03/kernel/`의 result.json·verification이다. MySQL 저장 adapter를 진행 중이며 전체 WI 완료는 아니다.

부모는 V6→V7 업그레이드 회귀도 준비했다. 기존 계정·세션·명부·기기 자료와 실제 StudyTransition이 만든 명령 원장이 보존되고, 새 metadata 원장만 빈 상태로 추가되는지 검사한다. 시험 소스의 direct javac와 기존V1~V6 migration6파일 해시 보존을 확인했으나 Flyway/MySQL 실행은 하지 않았다. `upgrade/result.json`에 구분해 기록했다.

## Java 수신 core 첫 단계

2026-11-04: 기존 v6 수신 port를 Java로 옮기는 첫 단계를 구현했다. 현재 source-v1은9파일이며 content SHA `b6cbc1e62dcf82fa651bd32e2ee1ac836ea9e9bca8cb6342d1000567c4d1b06a`다. Java wire/selector4파일·영구 core test1, 원 TS의 배열 enum 판독 오류 수정2파일, TS oracle 생성기/자료2파일로 구성된다. 기존 TypeScript source-v3 11파일 사본은 `.local/observation-intake-java-2026-11-03/pre-java-intake-source-v3/`에 보존했다. 현재 worktree는 후속 Java 작업 공간이므로 이전 manifest와 비교할 때 이 사본/새 manifest를 구분한다.

- 기존 다섯 라벨·별도 Focus·Capture/SessionEvent의 exact 필드, null/실패/미검증, 실수 capture 시계 오차와 정수 event counter를 보존했다.
- 현재 TS를 실행해 wire298·selector360 기준과 수신 trace8/36단계를 추출했다. 두 번 생성한 artifact는 동일하며 SHA `4c9cb451a6bf8074316cf37b21bf5d7828a0a4241a848afd5addc7d9082ad29a`다. 최초 trace의 시각 입력 문제는 입력을 바로잡고 TS를 재실행했으며 이전 artifact와 core658건의 동일성을 보존했다. Java 출력으로 기대값을 만들지 않았다.
- Java main/test direct javac와 wire298+selector360+직접4=662 오프라인 **사례**가 통과했다. 영구 JUnit 메서드는5개이며662개 메서드가 아니다. service trace8/36은 이 core 검사에서 소비하지 않았고 후속 저장/service 비교를 위한 자료다.
- 기존 TS 내부 captureLink 검사가 배열을 문자열로 바꿔 ‘자료 없음’으로 숨기던 오류를 string union에 맞춰 수정했다. 원재현3개·수신22회귀·TS build/lint가 통과했고 이전 원문/실패 출력은 보존했다.
- 기기 제공자 source-v3의 observation.write 전용 진입점을 선행으로 인수했다. 기존 study.write 전용 경계와 검증 본문은 유지하며 서로 다른 권한 문맥을 대신 쓰지 않는다.

독립 verifier도 source9파일 SHA/모드와 기존 enum 원재현3개를 확인했다. 별도로 명시한 wire11·선택8을 TS/Java에서 비교하고 중첩 Focus 복사/불변2개를 검증했으며 신규 필수 지적은 없었다. 이는 오프라인 부분 확인이며, 기존662사례를 기계적으로 다시 실행하거나 실제 수신/DB 성공으로 기록하지 않았다. 독립 결과는 같은 E폴더 `verification/result.json`에 보존했다.

이 core 첫 단계에는 영속 저장·촬영 stream binding·clock/model registry·HTTP 수신/전송을 포함하지 않았다. 이후 위의 V7 adapter 소스를 준비했으나 actual DB 검증·나머지 제공자 연결은 여전히 남으며 pure core를 서비스 fallback으로 쓰지 않는다. 실제MySQL/API/브라우저·전체gate/독립 최종 승인·PR/develop은 남는다. 자동 승인 검토의 시간 초과 뒤 요청한 실행 확인은 계속 대기하며 다른 작업 공간으로 실제 검사를 우회하지 않았다. 근거는 `.local/observation-intake-java-2026-11-03/`의 core/oracle/source manifests와 로그다.

아래의217개/독립리뷰는 이전 TypeScript source-v3 port 범위의 당시 결과다.

## 구현한 범위

구현 위치는 최초 checkout 아래 `.local/worktrees/observation-intake`이며 `codex/observation-intake` 브랜치다. 원본 checkout의 선행 identity 계약과 연구 코드는 보존한다.

- `packages/contracts/src/service/observation.ts`: 촬영 정보, 기존 다섯 판독, 별도 집중 관찰, 분석 revision을 검증한다. unknown·실패·미실행·비호환을 구분하며 이미지 bytes·기기 로컬 경로·클라이언트가 꾸민 서버 수신 필드를 거부한다.
- `study-session.ts`: 시작/일시정지/재개/종료의 순서·정정·고정 cutoff를 처리한다. 이벤트 누락이나 시각 불신 구간을 정상 학습 구간으로 연결하지 않는다.
- `study-read-models.ts`, `study-fixtures.ts`: 명부 전원, 항목별 분모, 자료 부족·미산출 사유, facts/report/dashboard/episode 계약과 정상·오류 예시를 제공한다. 예시 점수/관리 후보는 시험용이며 운영 정책이나 집계 엔진이 아니다.
- `backend/src/observations/intake.ts`: 현재 계정 권한과 등록기기 확인 port, 촬영 당시 귀속/시계 assessment, 원자적 저장 port를 사용한다. 이미지 없이 수신·ACK할 수 있다. 메모리 저장소는 `backend/test/support/`에만 있다.

동일 capture/revision의 재전송은 최초 정규 ID·수신시각을 유지하며, 다른 ID를 붙여 재전송해도 중복 관찰로 만들지 않는다. 같은 사진 해시라도 서로 다른 실제 촬영 ID는 합치지 않는다. 라벨이 먼저 도착하면 연결 대기로 보관하고, 나중에 온 촬영 정보의 학생·기기가 일치할 때 연결한다. 고정 cutoff 이후의 연결을 과거 보고에 소급하지 않는다. 최신 revision이 실패했어도 과거 성공을 임의로 대신 선택하지 않는다.

## 검증 근거

| 검사 | 결과 | 범위 |
| --- | --- | --- |
| v1 자체 계약/수신 | 계약81·수신16, TypeScript·lint PASS | 단위·fixture |
| observation_verifier v1 | 위97개 재현·독립12개 PASS | 5요소243조합·세션24순열·권한/기기·alias rollback·다중 pending 원자 연결·cutoff |
| v2 fixture 보완 | 영향9개·독립4개·TypeScript·lint PASS | 정상/판독 불가/실패/B 비호환, 참조 정합성, 명부 미확보·학생별 실패 |
| v1 workspace check | PASS, exit0 | 하네스31·계약81·backend17·frontend80, lint/typecheck/build; 일부 캐시 재사용 |
| v3 최종 workspace check | PASS, exit0 | 하네스31·계약84·backend22·frontend80 =217, lint/typecheck/build; 일부 캐시 재사용 |
| v3 독립 영향 검증 | 수신21·독립6·TypeScript PASS | 24순열×6cutoff, 미래5종 변경 비소급·연결 수신시각/최신 실패 보존 |
| observation_reviewer 최종 리뷰 | PASS, 필수 지적0 | 원래 재현 양쪽 순서 일치·독립 영향4개 PASS·고정11파일 해시 일치 |

v1에서 공유 예시가 자료 없는 경우에 치우친 누락을 발견해 fixture와 관련 테스트2파일을 보강했다. observation_verifier가 source-v2 11파일을 대조하고 지적 해결을 확인했다. v2의 다른9파일은 v1과 같다. 이어 독립 리뷰에서 같은 revision의 연결 전·후 기록을 함께 받으면 입력 순서에 따라 결과가 달라지는 R1/P2를 발견했다. source-v3는 cutoff 이전에 수신한 기록만 결정적으로 병합하고 관찰 최초 수신과 사진 연결 시각을 각각 보존한다. 첫 수정 중 미래 동일 revision의 내용을 과거 cutoff에 반영하는 회귀도 부모가 재현해 바로잡았다. 수신 코드/테스트2파일만 바뀌었으며 독립6개 영향 검사에서 24순열×6cutoff와 미래 payload/compatibility/소유권/격리/사진 연결 시각의 비소급을 확인했다. 실제 인증·등록기기·역사 귀속 제공자·영속 DB의 원자성·HTTP 연결을 fixture 성공으로 대체하지 않는다.

첫 전체 검사는 격리 작업 폴더에 기존 ignored HTML3개가 없어 문서 링크에서 중단됐다. 원본 그대로 복사한 두 번째 시도는 외부 node_modules symlink를 Next/Turbopack이 workspace 경계 밖으로 판단해 빌드에 실패했다. 같은 설치 패키지를 APFS clone으로 작업 폴더 안에 배치하고 기존 상대 링크를 복원한 세 번째 시도가 통과했다. 패키지 설치·버전/lockfile·제품 Next 설정은 변경하지 않았다. 실패 로그를 함께 보존한다.

재현은 해당 worktree에서 bundled Node v24.22.1·로컬 pnpm11.19.0으로 실행한다. 기존 설치와 pnpm 설정 차이 경고를 보존하기 위해 `pnpm_config_verify_deps_before_run=warn`을 사용했으며, HTTP 테스트의 localhost listen에는 좁은 권한 확장이 필요했다.

```sh
env PATH="$PWD/.local/toolchain/bin:/Users/kjyook/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/bin:$PATH" pnpm_config_verify_deps_before_run=warn pnpm check
```

## 인수인계와 남은 일

근거는 최초 checkout의 `.local/observation-intake-2026-11-03/`에 있다. source-v1/v2/v3 사본·해시, baseline603파일, 검증/리뷰, 각 검사 시도, 의존성 배치·기존 HTML 복사 내역, 변경 범위 감사를 보존한다. 원본 identity7파일과 worktree identity6파일/index 이전 부분·vision.ts를 대조한다.

로컬 출발 HEAD는 `5509ce8d530b4aab514476c872c44d79c54d346f`다. 원격 base fetch·커밋·push·PR·배포는 미수행이며 이번 증거는 원격 exact-base 검증이 아니다. 전체 WI는 실제 인증·영속 저장·기기 귀속·HTTP 연결과 게시 조건이 남아 implementing을 유지한다.

다음 소비자는 공통 집계, 학생 촬영/모델 실행, 라벨 전송이다. 로그인 제공자와 서버 근거 사진 보관 기간의 미정은 별도로 유지한다. 학생 기기 원본 **7일 보관 후 자동 삭제**는 이미 확정된 정책이며 다시 결정할 항목이 아니다.
