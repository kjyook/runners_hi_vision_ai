# 집중 참고·학습 관찰 공통 집계 구현 결과

## 2026-11-04 고정 cutoff의 실제 저장소 입력 소스

후속 source337은 실제 명부 이력·capture/분석 합집합·세션 provenance를 한 job 트랜잭션에서 읽는 `MysqlReportInput`을 추가한다. 최초 명부 anchor 이전은 unavailable이며, 계획·학습 지속 확인·완전성 anchor를 사진에서 추정하지 않는다. source337의 Java main130/test89 전체를 직접 컴파일했고 기존 보고/근거와 새 입력의 순수·scripted JDBC206개 검사가 통과했다. 독립12/12·원TS 정책 hash51/51 일치이며 실제 DB/HTTP/운영·전체 AC는 미완료다. [상세 발행 기록](report-publication-results.md), `.local/report-batch-2026-11-04/`를 따른다. 아래 source225는 당시 순수 집계 검증 기록이다.

## 2026-11-04 Java 공통 집계 이전·오프라인 비교

현재 합류 checkout은 `.local/worktrees/observation-intake`, source-v2는 225파일 SHA `8f5e13f4afd1a13f0662a0b6b51f55f7d0136958a889b267a385a86ea6f58735`다. 이전 서비스근거 source210 전체를 보존하고 Java 집계/읽기계약/시험/golden15파일을 추가했다. 원TypeScript 집계 source-v6의10파일은 원위치에서 불변이며 기존 R1~R7 수정과 명시적 정책 계약을 그대로 이전했다.

`AggregationInput`은 cutoff 이후 기록을 본문 충돌 검증 전에 제외하고 명시된 정책을 검사한다. `StudySessionReplay`는 실제 이벤트 revision·수신cutoff·누락/시각신뢰를 보존하며 사진만으로 active 구간을 만들지 않는다. `AggregationPreparation`은 세션/계획·컨텍스트revision/예정누락·고유capture·최신revision과연속성을 만든다. `AggregationEpisodes`는 관리묶음과 독립이석이력을 나눠 창/날짜/계획변경에 새유예를 주지 않고 정확히15분 이후 관찰만 charged로 구분한다. `AggregationMetrics`와 `StudyAggregator`는 각항목/재석의 분모·모델/보정/coverage·낮은집중단독관리금지·명부전원 결과를 계산한다. 기간 입력이 하루/30분/60분을 공유하며 겹치는 창 평균으로 하루를 만들지 않는다.

원소스와 계약을 별도 tsc한 실제TypeScript 함수에 원98개시험의 복사본을 적용했고98/98이 통과했다. 기대값을Java로재구현하지 않고 actual 함수의173호출과추가계약66개로 golden239사례를 생성했다. 집계63·입력11·준비10·묶음42·지표36·기간13·명부14·세션22·focus28이며 반복 생성 SHA `4fbfb99a77b43040e431c9340fa04895d09ae756a73045ff10bbe875625e21ed`가 같았다.

현재 actual Java main112/test72를 cached JDK21/기존JAR로 직접 컴파일했다. 초기 새JUnit34개가 통과했으며 그안에서 golden239개 모든출력/manifest/예외가 일치했다. 준비모듈의 추가 actualTS oracle44개도 일치했다. 순열/전송중복·다른capture의같은픽셀·이석유예/복귀확인/누락·동일버전다른cadence·모델hash/보정불일치·0분모/null·단일긴구간/시간대반복·입력별칭/비JSON순환도 검증했다. 첫의존성컴파일 실패(부모의중복변수3개·아직없는Replay)와 수정/후속검사로그를 `.local/aggregation-java-2026-11-04/`에보존했다. 독립검증에서 발견한 숫자/hash 불일치를 source-v2로 고쳤으며 동일원재현 해결을 확인했다.

독립 source-v1 검증에서 V-AGG-NUMERIC-01을 확인했다. Java 최단숫자표기의 subnormal 선택이 Node와 달라 MIN_VALUE/1e-323을 포함한 유효focus 입력의 manifest가 달라졌다. 원신규87case의81통과/6실패·별도rawbit8941중12실패를 보존했다. source-v2는 exact IEEE 값에서 최소자릿수의 round-trip 후보를 비교해ECMAScript와 같은 표기를 선택하며, Java포맷을 단순문자치환하지 않는다. 제품Support1·시험1파일만수정하고 원actualNode28회귀resource를 추가했다. actualmain112/test72 재컴파일·현재JUnit35(239+numeric28 actualoracle포함)가 통과했고 동일원독립87/87·numeric8941/8941 모두통과했다.

이 결과는 순수계산 이전이며 실제인증된MySQL read adapter·촬영계획/세션연속성 공급자·발행/스케줄러·보고선정사진 ledger/provider·교사화면/운영 품질·전체AC/최종review/PR은 남는다. 연구정책을운영기본값으로 활성화하거나 새B모델을채택하지 않았다. Gradle/Docker/DB/SQL/서버/socket/HTTP/브라우저/네트워크/nativeML은 이번에 실행하지 않았다. 아래는 이전TypeScript source-v6의 당시 결과다.

독립 evidence_java_verifier는 actualmain112를 새로 컴파일하고 source-v2 225파일/모드/SHA·v1대비222보존/2수정/1추가·실행후내용불변을 확인했다. 새로운 실제TS oracle87과 rawbit/수치8941개를 같은 기대값으로 직접 실행해 총9028/9028 PASS·신규미해결필수0이었다. 이 중 극소수의 유효focus 입력에서도 전체집계manifest가 원TS와 일치해 V-AGG-NUMERIC-01을 해결했다. 원TS98검사와golden239재생성도 직접 통과/동일SHA를 확인하고 원TS10/의존9파일을 보존했다. `.local/aggregation-java-2026-11-04/verification/result-v2.json`에 원FAIL/수정후결과를 구분한다. DB·인증·발행·선정ledger·현장품질·전체AC/최종review/PR은 이검증으로 완료되지 않는다.

2026-11-03 KST. [SPEC-003 v6 WI-02](../spec/003-daily-study-report/workitem/wi-02.md)의 순수 집계 엔진을 `.local/worktrees/study-aggregation`에 구현했다. R1~R7와 후속 경계를 source-v6까지 수정했고 독립 검증98/41·전체315검사 PASS를 확인했다. 최종 로컬 리뷰도 PASS이며 필수 지적은0건이다. 실제 운영 모델이나 기본 관리 임계값을 활성화한 결과가 아니다.

## 구현 범위

- `validation.ts`는 기간/정책/명부 입력과 서버 기록의 형식을 검사한다. cutoff 이후 기록은 충돌 병합 전에 제외한다. 미정 정책을 기본 숫자로 채우지 않는다.
- `preparation.ts`는 실제 세션·분석 예정 이벤트·고유 촬영·최신 분석 revision을 연결한다. 예정 이벤트는 누락 확인용이며 대표 사진을 고르는 칸이 아니다. 같은 픽셀의 다른 captureId도 별도 실제 촬영으로 센다. 전송 중복은 중복 집계하지 않는다.
- `episodes.ts`는 관리 사유의 최대 관찰 묶음과 점수용 이석 이력을 별도로 관리한다. 이석 처음부터 정확히15분까지는 유예, 이후 관찰만 감점 분모에 포함한다. 창/운영일 변경·단일 재석 오판으로 새 유예를 주지 않는다. 누락/불명확한 연결은 판단 유보이며 확인된 복귀 뒤 새 이석은 별도 유예다.
- `metrics.ts`는 재석·항목별 분모·같은 사진의 긍정 조합·시간대/촬영 정책별 지표를 계산한다. 보정된 호환 B 값과 유예 초과 이석을 연구 산식에 사용한다. raw 자신감·unknown·실패를 집중값이나0점으로 바꾸지 않는다. 낮은 집중값은 관리 사유가 아니다.
- `aggregate.ts`는 명부 전원을 반환한다. 자료 없음·학생별 처리 실패·명부 미확보를 구분하고 고유 관리 인원과 사유별 중복 인원을 분리한다. 공통 `types.ts`는 내부 서버 읽기 입력이며 인증된 공개 API가 아니다.

초기 연구 산식은 `100 × 재석 관찰의 보정 q 합 / (q가 산출된 재석 관찰 수 + 유예 초과 이석 관찰 수)`다. 유예 관찰은 분자/분모 모두 제외한다. 가시성/자료량/모델/보정/세션 조건을 충족하지 못하면 null과 사유를 반환한다. 숫자가 정신적 집중력의 측정값이라는 의미는 아니다.

30분·60분 또는 하루를 같은 함수의 기간 입력으로 계산한다. 하루를 겹치는 창의 평균으로 만들지 않는다. 관리 반복은 별개 묶음과 서로 다른 설명 시간대에 근거하고, 하나의 긴 묶음은 `single_prolonged`로 따로 남긴다. 실제 운영 기준이 없는 항목은 명시적 시험 정책으로만 검증했다.

## 현재 검증

| 검사 | 관찰 결과 | 범위 |
| --- | --- | --- |
| TypeScript | contracts/backend build PASS | 현재 로컬 모듈 |
| 자체 관찰 묶음·유예 |37/37 PASS|15분·복귀·누락·창/운영일·반복/긴 구간·비대상 혼입|
| 자체 지표/집중 |27/27 PASS|분모·보정·품질 gate·관리 정책 분리·실제/예정 창 교집합|
| 자체 준비→전체 집계 |34/34 PASS|cutoff·중복·명부·최신 실패·15분·혼합 주기·실제 세션/예정 이벤트 연결|
| 관련 소스·검사 ESLint |PASS|영향 파일만|
| 독립 verifier |v6 PASS·남은 필수0|제품98·독립41(243조합·8개 창 위치·R1~R7),10파일/선행11파일 해시 대조|
| 전체 workspace |PASS, exit0|하네스31·계약84·backend120·frontend80=315, lint/typecheck/build. 일부 캐시 재사용|
| 독립 reviewer |v6 PASS·남은 필수0|원래 R3/R4/R5 재현4개 및 추가4개 직접 PASS·source/선행/문서 대조|

첫 통합 검사에서 producer slot ID에 공통 ID 계약이 허용하지 않는 `:`를 사용한 fixture/준비 구현 오류를 발견해 `_` 형태로 고쳤다. 명부 페이지 순서는 기존 계약대로 유지하고 촬영·관찰·세션 순열을 검사한다. ESLint의 structuredClone 전역 설정 차이도 기존 설정 변경 없이 명시적으로 참조하도록 수정했다. 최종 자체73검사는 `own-tests-v1.log`에 보존한다.

독립 검증에서 R1/P1(예정 시각은 창 밖이나 실제 촬영은 창 안인 사진이 coverage 분자를 초과시켜 학생 처리 실패)과 R2/P2(분석 비대상 일반 사진이 유예 이력을 끊음)를 재현했다. v2는 coverage를 창 안 예정 이벤트 ID 집합과 교차하고, 일반/CCTV/수동/분석 비대상 사진은 원지표의 제외 수에는 보존하면서 분석 시간 이력에서 건너뛴다. 실제 분석의 실패/unknown/미검증은 계속 이력을 끊는다. 부모가 별도로 확인한 예정 이벤트 작업 한도는 허용 휴식으로 제외하는 이벤트에도 적용한다. `own-tests-v2.log`의84개 통과와 독립 지적 해결은 별개로 기록한다.

전체 검사는 해당 worktree에서 bundled Node v24.22.1·로컬 pnpm11.19.0으로 `pnpm_config_verify_deps_before_run=warn pnpm check`를 실행했다. 기존 설치와 enableGlobalVirtualStore 설정 차이 경고는 보존했고 의존성 재설치/버전 변경은 하지 않았다. 로컬 HTTP 검사 때문에 좁은 권한 확장을 사용했다. 현재 source-v6 전체 검사의 원문은 `workspace-check-v6.log`이며 v2/v3/v4 이전 결과도 보존한다.

v2 리뷰의 R3/P2는 자동·사유 미상 pause 이후 좋은 관찰만으로 안정적 하루를 만드는 오류, R4/P2는 무관한 이전 세션 사진/귀속 전 관찰이 현재창의 품질·manifest를 오염시키는 오류, R5/P2는 같은 버전 문자열 아래 서로 다른 주기를 합치는 오류다. `review/report-v2.md`·독립4개 실패 재현을 보존하고 v3에서 수정한다. v2의 테스트 통과를 이 지적의 해결로 표시하지 않는다.

## 인계와 미완료

source10파일 해시/사본·기준 해시·배정·실행 로그는 `.local/study-aggregation-2026-11-03/`에 있다. 선행 WI-01 source-v3 11파일은 변경하지 않는다. 브랜치는 `codex/study-aggregation`, 로컬 출발 HEAD는 `5509ce8d530b4aab514476c872c44d79c54d346f`다. 원격 base fetch·커밋·PR·develop 반영은 수행하지 않았다.

다음 소비자는 일일 보고 문장/발행과 최근30/60분 조회다. 실제 인증·DB·HTTP·촬영 기기·교사 화면·사진 확보/삭제·실학생 품질 검증은 각각 기존 WI에 남아 있다. 순수 집계 통과를 전체 서비스나 운영 성능 완료로 기록하지 않는다.

source-v3는 위 세 리뷰 지적을 수정했다. 자동/미상 pause의 겹치는 범위 제한을 표시하고, 현재 창/관련 active 이력에 속하지 않는 과거 capture와 촬영 귀속이 없는 관찰은 현재 판단에 넣지 않는다. 창 밖의 같은 세션 유예 이력은 보존한다. 실제 cadenceMs를 지표 구분에 포함해 버전명이 같아도 서로 다른 주기는 분리하고 결합 점수를 유보한다. 자체90검사와 원래 리뷰 probe의 수정 결과를 확인했으며 독립 재검증/리뷰는 별도 갱신한다.

source-v3 독립 추가 범위 검사에서 과거의 세션/계획/맥락 충돌3변형과 plan·active·window의 세 교집합이 없는 주기를 세는1변형이 남았다. v4는 관련성 확인을 충돌 처리보다 앞에 두고 세 교집합을 계산한다. 현재 맥락/계획 충돌은 계속 실패로 표시하며, 최신 맥락 revision이 범위 밖으로 이동해도 옛 제외를 되살리지 않는다. 같은 제공 이력 안의 세션 재시작을 새 이석 유예의 근거로 삼지 않는 경계도 추가했다. 자체94개 PASS, 독립 결과 갱신 중이다. v4 첫 검사에서는80에 대한 부동소수점 등치 assertion만 실패해 허용오차로 수정했고 원로그를 보존했다.


source-v5는 관련된 planId의 과거/미래 범위 충돌 변형이 필터로 숨겨지던 R6을 고쳤다. 이후 부모가 같은 captureId의 다른 시각/세션 변형에서도 같은 문제가 남는 것을 발견했고 verifier가 v5 원재현2개 실패·대조2개 통과를 별도 보존했다. v5 기존37개 통과는 이 추가 오류의 해결 근거로 쓰지 않는다.

source-v6는 cutoff까지 받은 모든 촬영 변형을 ID별로 확인한다. 현재 창이나 필요한 선행 이력에 속한 ID가 하나라도 있으면 과거/미래·다른 귀속의 충돌 변형을 숨기지 않는다. 현재 관찰 행을 진단용으로 남기되 집계에서 제외하고 안정 문구/집중값을 유보한다. 무관한 다른 ID와 cutoff 이후 수신은 현재 결과를 바꾸지 않는다. 자체98개·독립41개 PASS, 전체315개/lint/typecheck/build PASS. 이 검증은 실제 사진/모델 품질·DB·학생 기기·정각 발행 성능을 측정한 것이 아니다.

최종 리뷰 근거는 `review/report-v6.md`와 `summary-v6.json`이다. 직접8개 리뷰 검사·source10/보존사본10/선행11 해시·문서 정합성을 확인했다. 공유 TODO는 로컬 완료/PR 미게시의 reviewing을 유지하며 WI-03 소비자는 별도 worktree에서 source-v6를 확보했다.
