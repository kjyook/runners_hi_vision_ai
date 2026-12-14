# 일일 보고 문장·발행·조회 구현 결과

2026-11-04 후속 source350은 앞으로 보고 입력이 소비할 실제 계획의 서버 정책 영수증 기반을 추가했다. 기존 stream에는 cadence snapshot이 없으므로 과거 정책을 현재 값으로 소급 생성하지 않는다. 정책 준비는 실행 중인 계획·세션 지속의 증명이 아니며, START/STOP/명시 확인과 cutoff projection이 연결되기 전에는 `MysqlReportInput`의 계획/연속성 미확보 상태를 유지한다. [학생 촬영 후속 결과](student-study-capture-results.md)를 참조한다. 아래 source337은 당시 입력 연결 검증 기록이다.

## 2026-11-04 마감 시점 명부·관찰·세션 입력 연결

독립 source-v1 검사에서 V-ROSTER-SNAPSHOT-CLOCK-01을 발견했다. 실제 명부 변경 callback이나 초기 설치 잠금 대기 중 시계가 진행돼도 시작 시각을 post-mutation journal에 재사용해, 중간 cutoff에 나중 명부가 노출됐다. 일반 변경과 bootstrap의 원 FAIL 두 재현을 보존했다. source-v2는 변경 전·후의 fresh Clock을 각각 사용하고 명령 시각과 snapshot 시각을 분리한다. Bootstrap 내부 helper에는 명시적 Clock을 요구하며 stale 시각 fallback을 두지 않는다. 역행 시각은 명부와 이력을 함께 rollback한다. 제품3/시험1파일만 변경하고 source337 중333파일을 보존했다. 추가3검사를 포함한 자체206 PASS이며 같은 원재현2와 실제 입력 생성자/저장소 조합10을 합쳐 독립12/12 PASS다. 원TS 정책 hash51/51도 일치했고 신규 미해결 필수 지적은0이다.

최신 합류 소스는 `.local/report-batch-2026-11-04/source-v2.json`, 337파일 SHA `f36d094888e5d4a765481d895a508de8dc0c347455d387cb020c3db416799cf0`다. 이번부터 실제 컴파일한 Java main130/test89 전체와 모든 Java resource/migration도 식별 목록에 포함했다. 초기 v1은 이전 선택 목록254 중250파일을 보존하고 4파일을 변경했다. 추가 식별83개는 기존 의존 코드도 포함하므로 신규 구현83개라는 뜻이 아니다. 초기 v1의 제품·시험 신규12파일과 기존 제품5/격리 fixture10파일, 이후 v2 시각 교정4파일의 변경 범위를 별도 근거에 보존한다. 아래 source254/252 결과는 당시 기록이다.

`MysqlRosterHistoryRepository`와 V13은 명부에 필요한 학생·시설·계정 상태와 membership/담당 기간만 보존한다. 비밀번호·로그인 ID·사진 경로/bytes는 저장하지 않는다. 실제 최초 anchor 이전은 미확보이며, 현재 명부를 과거 시각으로 소급 생성하지 않는다. 명부 변경/초기 bootstrap과 같은 트랜잭션에서 이력을 저장하고 revision 공백·현재 원본 불일치·해시/연결 손상·역행 시각은 차단한다. 해당 cutoff의 이름/상태/유효 담당을 복원하며 비밀번호만 바뀐 경우 명부 내용 버전은 유지한다. 과거 담당 기록은 현재 열람 권한이 아니다.

`MysqlObservationRepository.batchForJob`은 같은 job/디렉터리 트랜잭션과 잠근 intake watermark에서 capture 및 분석의 captureId/studentId 합집합을 읽는다. 사진 선도착·분석 선도착·여러 분석 revision·지연 연결을 기존 검증/투영기로 처리한다. 성공 라벨이나 대표 사진만 선택하지 않는다. 세션의 모든 관련 revision도 검증하고 수신 cutoff를 적용한다. 명령 소유 이벤트는 intake commit이 없으므로 완전한 명령/이벤트/상태 재구성과 같은 디렉터리 트랜잭션으로 검증하며 intake watermark로 증명했다고 표시하지 않는다.

모든 batch 검증 SQL과 명령 이력 RowMapper 조회에 명시적인 행 예산을 적용한다. 한 행 더 요청해 초과를 감지하고 실패하며 일부만 정상 자료로 반환하지 않는다. 초기 검사에서 명령 이력이 예산을 우회하는 문제와 예산 오류가 일반 dependency 오류로 바뀌는 문제를 발견했다. 공통 `MetadataReadBudget`과 bounded 명령 이력 경로로 교정했고, 같은14개 시험·기대값·fixture를 바꾸지 않고 11PASS/3FAIL→14PASS를 확인했다. 원 로그는 `batch-tests/`에 보존했다.

`ReportInputConfiguration`은 운영일/두 cutoff/집계·선정 정책을 명시적으로 받고 발행기와 같은 policy hash를 계산한다. `MysqlReportInput`의 실제 생성자는 명부·관찰·세션·보조 자료를 한 job 트랜잭션에서 읽는다. 보조 공급자 장애는 빈 context로 대체하지 않는다. 촬영 계획·학습 지속 확인·세션 완전성 anchor의 실제 생산자는 아직 없으므로 이를 현재 설정·사진·접속 상태로 만들지 않는다. 명시적으로 미확보 자료를 제공하는 경우 `plans=null`, `completeFrom=null`, 확인목록 빈 값과 제한을 보존한다. 자동 Bean/scheduler/운영 등록은 하지 않았다.

cached JDK와 실제 JAR만으로 main130/test89 전체를 컴파일하고 순수·scripted JDBC206개 검사를 통과했다. 새 범위는 batch14·명부19·입력8이며 기존 보고서/근거165도 통과했다. V13의 실제 MySQL 업그레이드·기존 데이터 보존·무소급 생성·멱등·anchor/rollback 시험1개는 작성/컴파일만 했고 실행하지 않았다. 기존 실제 DB fixture10개의 초기화에 journal 삭제만 추가했으며 과거 버전 migration7개 및 권한 회수 기대값은 바꾸지 않았다. 초기 시험 import 컴파일 오류는 보존 후 수정했다. 독립12/12·원TS 정책 hash51/51 일치·신규 미해결 필수0이다.

실제 MySQL/Flyway·로그인/HTTP·학생 사진 채널·촬영 계획/연속성 생산자·운영 등록·교사 UI/기록·용량/성능·전체 AC/최종 리뷰/PR은 남아 있다. 현재 batch는 시설의 저장 이력을 읽는 명시적 예산 방식이며, 장기 이력의 조회/명부 journal 용량·성능을 검증한 운영 완료로 해석하지 않는다.

## 2026-11-04 보고서 선정 사진의 내부 job 요청 연결

최신 소스는 `.local/report-input-2026-11-04/source-v2.json`의 254파일, SHA `fc38f95376702edddf19b68c5ecefa301cb4de102e4b8228deb443afb72cee50`다. 초기 합류 v1은 직전 source252의 245파일을 보존하고 7파일을 수정했으며 `JobEvidenceService`와 시험을 추가했다. v2는 독립 지적을 반영해 서비스/시험 2파일만 수정하고 252파일을 보존했다. 아래 source252 결과는 당시 검증 기록이다.

`JobEvidenceService.forReport`는 한 학습관·운영일의 명시적 내부 제공자다. 실제 job 트랜잭션으로 현재 설정·학습관 상태와 저장된 보고서·선정 work/resolution/intent·정책 hash를 확인한다. 전달받은 intent 전체가 저장된 intent와 같아야 한다. 공개 jobId나 JSON은 권한이 아니다. Metadata 조회는 정확한 사진 hash·크기·MIME·로컬 보관 정책을 대조하고 bytes나 경로를 반환하지 않는다. 발행 후에는 실제 intent ID를 멱등 키로 써서 `EvidenceAcquisitionKernel.createForJob`에 연결한다.

각 metadata 단계는 새 권한 트랜잭션에서 commit 직전에 재확인하고, 파일 검증은 밖에서 수행한다. `accessJob`·`readIntentForJob`·`selectedForJob`·`asOfForJob`는 동일 DataSource의 살아 있는 job Context를 요구한다. Job으로 학생 로컬 참조를 쓰거나 신규 사진 receipt를 만들 수 없다. 기존 서버 사진 재사용은 최초 영속 저장 시각과 7일 만료를 연장하지 않는다. 자동 Bean·scheduler·HTTP route는 활성화하지 않았다.

cached JDK/JAR로 actual main125/test83을 직접 컴파일하고 기존 보고서·interactive 근거·job 저장 경계와 새 provider/kernel 조합을 포함한 순수·scripted JDBC 165개 검사를 통과했다. 초기 runner의 resource 경로·class 이름 오류 로그를 보존하고 시험 import 컴파일 오류는 관찰한 도구 출력과 수정 내역을 기록했다. 실제 MySQL·Flyway·HTTP·브라우저 실행 결과가 아니다. 독립22/22 PASS·동일 원 FAIL 해결·신규 미해결 필수0이다.

입력 조사에서는 과거 명부 이력과 촬영 계획·학습 지속 확인·승인 맥락의 영속 공급자 공백을 확인했다. 현재 명부나 TTL pagination cache를 과거 명부로 소급 사용하지 않는다. 촬영·분석에는 같은 cutoff/watermark의 batch API가 필요하다. 준비 전에는 `plans=null`, `activeConfirmations=[]`, `completeFrom=null`과 해당 제한을 유지하고, 명부 미확보는 `roster_unavailable`로 발행을 멈춘다. 승인 맥락 공급자 장애를 빈 목록으로 감추지 않는다. 상세 조사와 24개 소스 해시는 `.local/report-input-2026-11-04/audit/`에 보존했다.

남은 것은 실제 입력 이력 공급자, 운영 job/policy/store 등록, 학생 poll·사진 업로드·ACK 복구, HTTP/CSRF·화면·교사 기록·실제 환경·전체 AC와 최종 리뷰/PR이다. 전체 WI 완료로 처리하지 않는다.

위 job 연결 source-v1의 독립 검사에서 V-JOB-METADATA-CACHE-01을 발견했다. 학생 로컬 사진이 삭제/만료됐어도 서버의 같은 사진이 아직 유효하면 요청 재사용은 성공하지만 metadata 조회가 이를 누락했다. v2는 정확한 binding·현재 canonical 시각/신뢰·크기/MIME와 서버 자산 상태/기한을 대조하고 commit 직전에 다시 확인한다. 최초 receipt나 서버 만료는 변경하지 않는다. 원 FAIL 재현은 `.local/report-input-2026-11-04/verification/cached-metadata-v1.log`에 보존했으며 수정 후 동일 원재현1·실제 생성자 조합8·추가 cache 경계13을 합쳐 독립22/22 PASS다. main125/test83도 새로 컴파일했고 source254의 내용·모드·해시와 실행 후 불변을 확인했다. 신규 미해결 필수 지적은0이다. 실제 SQL 엔진·DB·HTTP·학생 전달·전체 AC/최종 리뷰는 미실행이며 `.local/report-input-2026-11-04/verification/result-v2.json`을 따른다.

## 2026-11-04 Java 발행·현재 교사 조회·영속 선정 ledger

현재 합류 checkout은 `.local/worktrees/observation-intake`, source-v2는 252파일 SHA `2394c3dda12fd68a1a54d4014338ca49754c874edc37581c8d8995e4ccd41c3b`다. 이전 집계 source225 중224파일을 보존하고 공통 index에 원 `report-content.ts`의 export를 추가했다. 신규27파일에 공통 계약 원문, Java 문장·시각·발행, job/교사 권한, MySQL 저장·선정, 시험·golden·V12가 포함된다. 기존 TypeScript 발행 source-v2의11파일은 원위치에서 보존했다.

- 문장과 시각: `ReportRenderer`와 `ReportSchedule`이 supportingFacts·문장별 factPaths, 반복/긴 단일 구간, 품질·분모·이석 유예, KST22시/02시와 고정 cutoff를 보존한다. 원TS60시험을 통과했고 실제 문장·시각 oracle101개와 일치했다. 연도0000~9998, 과거 Seoul 표준시와 binary toFixed 경계도 확인했다.
- 발행: `ReportPublicationEngine`이 원TS32시험에서 기록한82개 port trace와 동일하게 동작한다. 불변 센터/학생 revision, 재시도 중복 제거, 무변경02시 보완 생략, 지연1차 복구, 정책 변경 보류, metadata 후속과 원 건수·byte 예산을 보존한다. Provider 호출은 명시된 동시성·기한·취소를 사용하며, 무응답 작업이 남아 있는 동안 처리 slot을 재발급하지 않는다.
- 내부 job: `ReportJobRegistry`와 `ReportJobTransactions`가 서버에 등록한 시설·운영일·정책 hash·유효 구간과 현재 active 시설을 같은 outer RC transaction에서 확인하고 commit 직전에 다시 검사한다. 공개 jobId/role은 권한이 아니다. 기본 job, 자동 scheduler/Bean은 만들지 않았다. 외부 provider는 DB transaction 밖에서 호출한다.
- 저장과 선정: `MysqlReportPublicationRepository`와 V12가 센터·학생 보고서, 발행 슬롯, 근거 work/intent를 원자적으로 저장한다. Metadata 지연은 원 보고서와 초기 intent snapshot을 고치지 않고 별도 work/resolution/intent만 보완한다. 정확한 capture/device/hash/report revision과 문서의 지원 사실을 대조한다. 내부 Java dispatch port에도 시설·운영일을 명시해 SQL 조회 전에 현재 job 범위를 검사한다.
- 현재 조회: `SessionReportReadService`는 실제 SessionBoundTransactions의 report.read로 읽고, 담당 학생만 반환하며 합계도 같은 범위로 다시 계산한다. 전체 명부·숨은 학생·내부 정책은 반환하지 않는다. 실제 EvidenceSelectionAuthority 구현은 저장된 보고서/work/resolution/intent를 조회한다. 현재 report target만 지원하며, 별도 episode dashboard 선정 provider는 미구현으로 false다.

actual main124/test82 전체를 cached JDK21과 기존 JAR로 직접 컴파일했다. 현재 JUnit67개가 통과했다: 문장/시각8, 발행/호출 예산13, job 경계9, 문서/교사 조회12, engine→job→SQL adapter 조합4, ledger/저장소21. 공통 계약157, contracts tsc, index/report-content lint, frontend service tsc도 통과했다. MySQL/Flyway/Testcontainers5개 시험은 작성·컴파일만 했고 실행하지 않았다. SQL 조합은 실제 클래스와 scripted JDBC를 사용했으며 드라이버·SQL 엔진·실제 로그인의 증명이 아니다.

독립 source-v1 검사에서 필수3건을 발견했다. V-REPORT-COUNTS-01은 센터 합계 불일치를, V-REPORT-SLOT-01은 필수 발행 슬롯 누락을, V-REPORT-REASON-01은 전화 묶음에 이석 사유를 연결하는 모순을 허용했다. source-v2는 제품2/시험2파일만 수정하고248파일을 보존했다. 학생 문서와 묶음으로 센터 인원을 정확히 재계산하고, reason-kind와 모든 episode.reason을 대조한다. 저장된 supportingFacts로 같은 renderer를 실행해 문장·비율·경로 전체의 일치도 검사한다. 새 revision은 같은 발행 시각/cutoff/hash/revision을 가진 정확한 published slot이 없으면 전체 rollback한다. 이전 revision을 가리키는 unchanged 보완은 허용한다.

독립 verifier가 main124/test82를 새로 컴파일하고 source252의 내용·모드·SHA와 실행 후 불변을 확인했다. 동일 원재현3, 기존 독립9, 정합성 추가8, 저장 본문/할당 경계3을 합쳐23/23이 통과했고 신규 미해결 필수 지적은0이다. 정상 원TS 보고서43개도 새 boundary를 통과했다. 원TS60시험과101개 oracle 재생성도 직접 통과·같은 SHA를 확인했으며 원TS11/의존16파일을 보존했다. `.local/report-java-2026-11-04/verification/result-v2.json`에 원FAIL3와 수정 후 결과를 구분했다. 초기 시험 컴파일 오류도 별도로 보존했다.

남은 것은 인증된 일관된 MySQL input 공급자(명부·관찰·계획·세션 연속성), 운영 job/policy/store 등록, 실제 근거 job dispatch와 학생 poll/사진 응답/ACK 복구, HTTP/CSRF, 교사 UI·기록, 운영 품질과 전체 AC/최종 review/PR이다. 이번에 Gradle/Docker/DB/SQL/서버/socket/HTTP/브라우저/네트워크/nativeML을 실행하지 않았다. 아래는 이전 TypeScript 발행 source-v2의 당시 결과다.

2026-11-03 KST. [SPEC-003 v6 WI-03](../spec/003-daily-study-report/workitem/wi-03.md)의 로컬 문장 생성·발행·조회 모듈을 `.local/worktrees/report-publication`에 구현했다. source-v2 자체60개·독립14개와 전체 검사375개가 통과했다. 독립 최종 리뷰도 PASS이며 남은 필수 지적은0건이다. 실제 인증·DB·학생 기기 사진 전달·운영 scheduler를 연결한 결과는 아니다.

## 구현과 사용자 동작

- 집계 사실과 판정 사유로 한국어 보고를 만든다. 여러 시간대 반복과 긴 단일 구간을 구분하고, 수치의 분모·판독 불가·이석 유예 관찰을 남긴다. 낮은 집중값만으로 관리 사유를 만들거나 엎드림을 수면으로 단정하지 않는다.
- 운영일 범위와 수신 cutoff를 명시적으로 받아 22시 1차·다음 날 02시 보완을 실행한다. 02시에 의미 있는 지연 입력 변화가 없으면 새 보고를 만들지 않는다. 실패한 1차본 복구는 원래 cutoff와 지연 발행 표시를 보존한다.
- 전체 명부 manifest·학생 보고·발행 슬롯·근거 요청 기록을 같은 transaction에서 저장하도록 한다. 경쟁 실행·중간 실패·재시도에서 일부 학생만 노출하거나 중복 revision을 만들지 않는다. 영속 DB adapter는 아직 연결하지 않았다.
- 학생별 수치와 문장에 사용한 보조 사실·정확한 시간대·원래 판정 사유를 불변 revision에 저장한다. 새 관찰·사진 확보·교사 확인 상태로 과거 보고를 바꾸지 않는다.
- 근거 선정 시 특정 학생·촬영·기기·해시의 요청을 준비한다. metadata 지연도 저장해 이후 같은 보고 revision에서 재시도한다. 건수/byte 한도는 재시도마다 초기화하지 않으며 요청 등록과 사진 확보를 구분한다.
- 조회 때 현재 권한으로 담당 학생만 반환하고 인원·사유별 요약·근거 목록도 같은 범위로 다시 계산한다. 특정 revision 요청을 최신본으로 조용히 대체하지 않는다.

## 검증과 수정

| 단계 | 관찰 결과 |
| --- | --- |
| source-v1 자체 | renderer14·schedule4·read9·publication27 = 54개 PASS |
| source-v1 독립 | 8 PASS / 2 FAIL. 문장 사실 참조 유실(R1), 비대상 촬영의 근거 결박 대체(R2) 재현 |
| source-v2 수정 | R1: supportingFacts 보존·저장 문서 기준 경로·template v2. R2: 실제 적격 관찰과 episode/stable 근거 촬영에 결박·정확 metadata 식별 |
| source-v2 자체 | renderer14·schedule4·read10·publication32 = 60개 PASS |
| source-v2 독립 | 원래 재현10개 및 추가4개 = 14개 PASS, 필수 지적0 |
| 전체 검사 | pnpm check exit0: 하네스31·계약84·백엔드180·프론트80 = 375개, lint/typecheck/build·문서 검사 PASS. 일부 작업은 유효한 cache 재사용 |

독립 검증은 여러 자료 상태의 저장 후 사실 경로, 시간대 끝 경계, 새 revision과 과거 수치 분리, 여러 학생의 같은 이미지 포인터, 잘못된 기기 metadata와 동시 복구·누적 예산도 확인했다. source11파일과 보존 사본, 선행20파일의 해시가 일치했다. 선행 index 변경은 보고 계약 export 1행 추가다.

최초 전체 검사는 격리 worktree에 기존 문서가 참조하는 Git 제외 HTML3개가 없어서 실패했다. 원본 산출물을 그대로 복사해 재실행했고 문서 규칙을 완화하지 않았다. 이전 실패 로그와 복사 근거도 보존한다.

## 근거와 남은 범위

근거 폴더는 `.local/report-publication-2026-11-03/`이다. `source-v1.json`·`source-v2.json`과 각 사본, `own-tests-v2.log`, `workspace-check-v2.log`, `verification/report-v1.md`·`report-v2.md`·`summary-v2.json`에 정확한 명령·해시·실패·수정 확인을 보존한다. 로컬 HEAD는 `5509ce8d530b4aab514476c872c44d79c54d346f`이며 원격 base를 fetch하지 않았다.

실제 DB·인증/기기 등록·HTTP·SPEC-008 사진 저장/권한/만료·SPEC-009 교사 기록 연결·정각 운영 성능·교사 화면은 미완료다. 시험용 명시 정책을 운영 기본값으로 채택하지 않았다. Git 게시/PR/develop도 남아 있으므로 전체 WI 또는 서비스를 완료로 표시하지 않는다.

최종 리뷰는 기존 독립14개 재확인과 추가3개(늦은 허용 휴대전화 맥락·역순 재전송 no-op·현재 담당 해제 후 과거 보고 권한) 총17개 PASS다. source11/선행20·검증 근거 보존과 문서 동기화 D1 해결을 확인했다. `review/report-v2.md`·`summary-v2.json`에 범위와 한계를 기록했다. 최초 리뷰 wrapper의 zsh readonly 변수 오류는 검사17개 통과와 구분해 보존했고, 정확한 Node 명령을 다시 실행해 exit0을 확인했다.
