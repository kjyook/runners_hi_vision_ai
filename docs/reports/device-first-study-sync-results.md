# 단말 15분 동기화와 학습관 요약 검증

이 문서는 [SPEC-012 v1](../spec/012-device-first-study-sync/spec.md)과 [ADR-0008](../adr/0008-device-first-aggregation-and-batched-sync.md)의 개발 결과를 모은다. WI01~06은 develop에 병합됐고, [WI07 전체 검증](../spec/012-device-first-study-sync/workitem/wi-07.md)은 구현 중이다. 부하 실측은 확보했으며 전체 종단과 최종 독립 판정은 진행 중이다. 작은 준비 실행과 본 측정을 구분하며 아래 계획을 통과 결과로 읽지 않는다.

## 구현한 흐름

학생 단말은 기존 20초/60초 촬영마다 A의 다섯 관찰을 저장한다. 원본은 학생이 선택한 기기 폴더, 상세 판독은 IndexedDB에 각각 7일 보관한다. 모든 관찰을 충분통계·공동 상태 run·연속성 자료로 계산해 15분마다 전송하고, 종료 때 마지막 부분 구간을 고정한다. 응답이 유실되면 같은 내용을 재전송해 원 ACK를 복구한다.

서버는 구간과 receipt·필요한 episode/근거만 저장한다. 사진별 raw 원장으로 다시 확장하지 않는다. 교사는 수신된 자료만으로 15분 시간축·최근30분 상태와 운영일 보고를 읽는다. 최근 cache를 하루 합계에 더하지 않는다. 22시 첫 보고와 변경된 자료에 대한 02시 보완은 불변 버전으로 남고 교사 확인도 해당 버전에 귀속된다.

선정 근거는 학생 운영일당 성공한 고유 사진 최대3장이다. 원본의 기기 보관7일과 서버 최초 저장 후7일을 구분하며, 사진 삭제로 성공 quota·통계·보고를 지우지 않는다. 서버 통계/보고 보관 일수와 기간 자동삭제는 이번 개발에서 정하지 않았다. 숫자형 집중값은 null이며 모델 B는 별도 연구다.

## 실제 반영한 작업

| 작업 | PR | 실제 squash |
| --- | --- | --- |
| 계획·승인 기록 | [#77](https://github.com/kjyook/runners_hi_vision_ai/pull/77) | `2260c857f083188e40865c8e9fec23022f4c7171` |
| WI01 공통 충분통계·행동 의미 | [#78](https://github.com/kjyook/runners_hi_vision_ai/pull/78) | `8b7f2124d608f387b741d5ba2bdd02be0fe91d8e` |
| WI03 compact 수신·원 ACK | [#79](https://github.com/kjyook/runners_hi_vision_ai/pull/79) | `d4525e06f9dd8b9dc05e4abb15c25937667876b7` |
| WI02 단말 영속·15분 전송·복구 | [#80](https://github.com/kjyook/runners_hi_vision_ai/pull/80) | `b56229cf2d7128c939cee65456940e417cd2c87c` |
| WI04 하루 보고·불변 발행 | [#81](https://github.com/kjyook/runners_hi_vision_ai/pull/81) | `475e4c5e33f25f3ba932a4e0b5f8d06f8346c856` |
| WI05 선정 사진·하루3장 | [#82](https://github.com/kjyook/runners_hi_vision_ai/pull/82) | `551f9e0bb253ba9f2f6ea2b122cc9327d1728ec8` |
| WI06 교사 시간축·최근 조회 | [#83](https://github.com/kjyook/runners_hi_vision_ai/pull/83) | `94098e77b19fada79cc42e6ca03c160305eca21d` |
| WI07 실제 종단·용량/부하 | 미생성 | 미병합 |

WI06 최종 검증 source는 `ee207c8c8cf746a3f07939da62c27f51b9cab50a`이고 실제 squash와 tree가 같다. 독립54건은 Chrome3사례를 포함해 실패/skip0이다. 제품 source7da의 일반 `pnpm check`는747.387초·Java127suites/1832tests·실패/error0·opt-in4skip이다. 결과문서3개 외1353파일 동등성을 확인해 최종 source로 인계했고, 최종 gate21.155초와 같은 head의 CI44297510601·새 리뷰 지적0·두 스레드 해결을 확인해 병합했다. 이 수치는 WI07의 새 종단/부하 실행 결과가 아니다.

## 전체 검증에서 연결할 조건

| 조건 | 기존 범위에서 확보한 근거 | WI07에서 더 연결할 범위 | 현재 판정 |
| --- | --- | --- | --- |
| AC01~02 관찰 의미·episode·이석 유예 | 원 A 집계 oracle·TS/Java golden·구간 경계/공백/unknown 비교 | 실제 JPEG의 A 출력이 같은 단말 집계로 들어가는 경계 | 기존 범위 통과, 새 연결 전 |
| AC03~06 영속·전송·권한·구간 저장 | 실제 native IDB 재시작·원 ACK·MySQL/HTTP·동시성·cutoff·mode 거부 | 기본 App의 자동 tick·STOP·응답 유실·새 로그인 첫 지연 수신 | 기존 범위 통과, 새 연결 전 |
| AC07~08 하루 보고·22/02·확인 | 실제 job/DB·무변경/변경 보완·기존 보고/확인 보존 | 실제 A 자료를 받고 단말 오프라인 상태로 발행·재연결 | 기존 범위 통과, 새 연결 전 |
| AC09~10 선정·최대3장·양쪽7일 | 실제 quota 경쟁·파일/HTTP·단조 TTL·보고 불변 | 기본 App의 선정과 실제 OS 폴더 JPEG·서버 자산 hash 연결 | 기존 범위 통과, 새 연결 전 |
| AC11 교사 조회 | 현재 권한·15분축·최근 비가산·2160 episode/129기간·조회 경쟁·실제 Chrome | 자동 A 입력을 받은 조회·보고·사진의 같은 학생 귀속 | 기존 범위 통과, 새 연결 전 |
| AC12 상세·큐·사진 정리 | native IDB 상세47→0·outbox/ACK/server 보존과 단위 오류 주입 | 실제 OS 폴더 만료/다른 파일 보존·핸들 복구·기본 App 유지보수 | 기존 범위 통과, 새 연결 전 |
| AC13 raw 공존·전환·기존 보고 | 실제 migration/HTTP·mode guard·기존 보고/확인 화면 | 새 전체 실행과 연결한 공존 회귀 | 기존 범위 통과, 새 연결 전 |
| AC14 실제 학생 흐름 전체 | 실제16분40초·정확45관찰/원양ACK 확보 | 이후 offline→online 준비 race를 교정하고 보고/사진/만료 연결 | 부분 통과·전체 실패 |
| AC15 용량·부하·전후 비교 | 전건1만명×8시간의 두 간격 직렬화, 1학생8시간/10학생15분 실제 paired HTTP/DB와 변경02 확보 | 재시도30HTTP200/원ACK·기여불변 확보, 최종 독립 검증·범위 대조 | 실측 확보, 최종 판정 대기 |

기존 범위는 각 WI의 원 source·명령·판정을 유지한다. 새 source에서 영향이 없는 검사를 합산해 새 실행이라고 표시하지 않는다. 원본 AC 매핑과21개 시험 파일 지문은 `.local/preflight-device-first-rehearsal/ac-existing-evidence-map.json`에 보존했다.

## 종단·측정 실행 기록

신규 종단 runner·실제 Chrome/Java 시험과 serializer/HTTP/SQL 계측을 분리 구현했다. Node 회귀6건과 DataSource 단위1건이 통과했다. 실제 HTTP/MySQL에서는 1학생의 8시간을 20초/60초 각각 raw/compact로 재생한 네 사례가 통과했다. 아래는 데이터 POST의 UTF-8 JSON body bytes이며 헤더·TLS·사진 비용을 포함하지 않는다. 13:59:00.001부터의 시작이므로 compact는 경계 부분을 포함한33묶음이다.

| 간격·모드 | 실제 관찰 | 데이터 POST | body bytes | 수신 구간 실측 초 | JDBC execute 호출 | 22시 job ms | 무변경02시 job ms |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 20초 raw | 1,440 | 2,880 | 1,983,810 | 165.015 | 511,355 | 144.397 | 92.602 |
| 20초 compact | 1,440 | 33 | 408,850 | 4.057 | 5,970 | 277.929 | 221.546 |
| 60초 raw | 480 | 960 | 660,170 | 57.018 | 170,554 | 123.802 | 102.947 |
| 60초 compact | 480 | 33 | 407,019 | 4.004 | 5,970 | 283.272 | 220.890 |

수신 시간은 실제 HTTP 인증·검증·저장·종료와 fixture 관측 오버헤드를 포함하며, 초기 로그인/bcrypt/CSRF·START는 별도다. 실행별로 새 MySQL을 사용했고 자동 보고 worker를 끈 뒤 같은 실제 job을 수동 호출했다. compact의 raw 사진별 원장 행은0이고 구간 root/revision과 최근 receipt는 각각33개, 최근 projection은1개다. 더 작은 데이터 크기가 일일 job 지연 개선을 뜻하지는 않는다. 이 소규모 실행에서는 compact job이 더 느렸다. 원 테이블/인덱스 추정과 물리 파일 할당량, 전체 route/control·heap 측정은 원 결과에 구분했다. binlog는 fixture에서 꺼져 있어 비용 미측정이며 peak RSS·서버 내부 대기열도 미측정이다.

실행 source8파일은 각각 동결했다. 20초 raw 당시 compiled class 지문은 저장되지 않았으므로 추후 생성한 class를 당시 증거로 소급하지 않는다. 60초 두 모드는 같은 source와 사전 class 지문으로 실행했다. 후속 동시 재생 변경은 새 source로 다시 측정하며 이 네 결과의 원 hash·로그·XML을 보존한다. 원자료는 Git 제외된 `device-first-load-replay/.local/wi07-load-implementation/`에 있다.

종단 준비01~05의 실패 XML은 그대로 보존했다. 시험 seed/시계/준비 순서와 native 창 인계 문제를 교정했다. 06에서는 독립 Chrome for Testing의 실제 폴더 선택 취소·선택을 확인했고, 승인된 OS 테스트 폴더에 실제 JPEG15,496bytes를 저장해 native 인덱스/IDB의 SHA-256 일치를 확인했다. 실제 A/WASM submission의 success와 정확한 모델·전처리·정책 tuple, 다섯 관찰의 유효값을 확인했다. B와 숫자 집중값은 null이다. 최종 화면의 저장사진5/판독5/구간ACK2를 관찰했으나 이후 카메라 준비 필요·촬영 오류도 표시되어 전체 성공으로 기록하지 않는다. 이 준비 실행과 약17분의 전체 실행은 구분한다.

| 남은 측정 범위 | 현재 판정 |
| --- | --- |
| 전체 기본 App→A→실제 OS 폴더→15분→복구→22/변경02→교사 확인·사진/만료 | 독립 첫 실행의 raw/분리ACK 조회 가정 오류 교정 중. 실제 JPEG·원응답유실/동일ACK복구는 확인, 전체 미완료 |
| 1만명·8시간·20초/60초 전건 직렬화 | 아래 전건 실측 완료 |
| 축소 다학생 실제 HTTP/MySQL 및 변경02시 | 10학생·15분·최대4병렬 paired4사례와 변경02 통과. 별도 재시도30HTTP200·원ACK/기여불변 통과 |

직렬화 전건 수와 실제 DB에 넣은 학생 수를 구분한다. 실제 DB 규모를 줄이면 머신·heap/pool·디스크·경쟁 작업과 실행 시간/증가량을 근거로 남긴다. HTTP body bytes는 TLS/HTTP header 비용이 아니며, table/index 통계와 물리 파일 할당량도 구분한다. binlog를 비활성화한 fixture는 그 비용을 측정했다고 표시하지 않는다.

실제 A의 연구 미검증 정책과 사진 선정을 확인하는 합성 기능 정책을 구분한다. 명시한 lab TTL·가상22/02/7일·합성 카메라 입력은 실학생 정확도·태블릿·기본 설정의 무인 연속 촬영·운영 성능/SLA를 증명하지 않는다.

## 전건 직렬화와 축소 다학생 실측

다음은 base940과 frozen8 manifest `88a996c583e651e79de58a6d7e9c4806968b761ae559c10337171544103effd7`에 귀속된다. worker HEAD940은 기반만 가리키며 실행한8파일 전체의 source는 각 실행의 input-files/source snapshot이다. 원1학생8시간과 새동시성 source를 소급 혼합하지 않는다.

| 간격 | 실제 관찰 | raw 본문 수 | compact 구간 수 | raw 본문 bytes | sync 본문 bytes | 실제 계산 초 |
| --- | --- | --- | --- | --- | --- | --- |
| 20초 | 14,400,000 | 28,800,000 | 320,000 | 18,466,917,600 | 3,765,328,860 | 879.766 |
| 60초 | 4,800,000 | 9,600,000 | 320,000 | 6,144,639,200 | 3,747,028,860 | 529.146 |

두 간격을 합쳐 실제 관찰 19,200,000, raw 본문 38,400,000, compact 구간 640,000을 전건 생성·직렬화·UTF-8 byte/해시 계산했다. 총 1408.912초다. 학생 완료 지점에서 샘플링한 최대 RSS는 223,608,832bytes이며 OS의 실제 peak RSS가 아니다. 정렬된 시작점이므로 학생당32구간이다. 전송 본문 계측이며 실제 HTTP/DB에1만명이 접속한 결과나 원본 사진·헤더/TLS 비용은 아니다.

다음 실제 HTTP/MySQL 네 사례는 별도10학생·15분·최대4병렬이다. 가상 관찰 시점의 cohort를 모두 처리한 뒤 다음 시점/종료/보고로 진행했다. 비정렬 시작으로 학생당2구간이며 실제 HTTP의 권한·CSRF·기기·START/STOP을 생략하지 않았다.

| 간격·모드 | 관찰 | 데이터 POST | 본문 bytes | 수신 실측 초 | JDBC execute | InnoDB lock waits | 누적 lock wait ms |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 20초 compact | 450 | 20 | 166,366 | 1.904 | 5,450 | 0 | 0 |
| 20초 raw | 450 | 900 | 616,420 | 48.074 | 161,281 | 855 | 111,158 |
| 60초 compact | 150 | 20 | 165,796 | 1.954 | 5,450 | 0 | 0 |
| 60초 raw | 150 | 300 | 205,140 | 16.480 | 54,780 | 285 | 37,342 |

InnoDB 대기는 동시 요청의 누적값이며 wall-clock이나 JDBC 실행 시간과 다르다. 전송 executor 대기·HTTP 지연 histogram·Hikari 완료 시점 샘플과 서버 내부 admission queue를 구분했다. 후자의 queue는 계측하지 않았다. 기존1학생8시간 raw20의 수신165초에서10학생8시간을 단순 비례하면27분 이상이라는 계획상 부담과 JVM heap512MiB/DB pool5/다른 시험과의 자원 격리를 고려해 실제 DB의 다학생 재생 시간을15분으로 줄였다. 이 산술을 실측 성능으로 표시하지 않는다. 1학생8시간과 전건1만명 직렬화는 별도로 실제 수행했다.

변경02시 별도 사례는1학생·120초·20초다. 22시 revision1을 발행하고 원 첫 구간의 revision2/previousRevisionHash와 재계산한 통계를 실제 POST한 뒤02시 revision2를 발행했다. 실제 job151.753ms/111.856ms, 기존 발행 revision1 원문은 불변이다. 무변경02 네 사례와 혼합하지 않는다.

서버 저장량도 전송량과 다르다. 기존1학생8시간20초 raw의 TEXT/BLOB4종 합은6,353,413bytes이고 compact의 base packed42,010bytes+최근 cache packed1,347bytes였다. 60초는 raw2,115,604bytes 대 base41,828bytes+cache1,337bytes다. 고정 identity/receipt컬럼·행 overhead·인덱스는 이 payload 합에서 제외했다. 원자료에는 실제 rows, canonical/packed, 테이블/인덱스 추정과 schema 디스크 할당량을 따로 보존했다. 전체 DB가 이 비율로 줄었다거나1만명 DB를 실측했다고 주장하지 않는다.

## 재현 절차와 보존 근거

Node24·Java21·pnpm·Docker와 실제 Chrome이 필요하다. 일반 검사는 `pnpm check`, Node 측정 회귀는 `node --test scripts/device-first-storage.test.mjs`다. 전건 직렬화는 contracts를 빌드한 후 다음 CLI를 쓴다. 출력은 비어 있는 Git 제외 경로로 지정한다.

```sh
node scripts/service/measure-device-first-storage.mjs --run --students 10000 --hours 8 --cadences 20,60 --output /absolute/private-output
```

실제 DB는 `RHV_DEVICE_FIRST_LOAD=1`과 `RHV_LOAD_MODE=raw` 또는 `compact`, `RHV_LOAD_STUDENTS=10`, `RHV_LOAD_DURATION_SECONDS=900`, `RHV_LOAD_CADENCE_SECONDS=20` 또는60, `RHV_LOAD_CONCURRENCY=4`, `RHV_LOAD_OUTPUT` 절대경로를 설정하고 `./backend/gradlew -p backend test --tests '*StudyIntervalLoadMysqlTest' --rerun-tasks --offline --no-daemon --max-workers=1`를 실행한다. 변경 보완은1학생/120초와 `RHV_LOAD_SUPPLEMENT=changed`, 재시도는 별도compact 사례의 `RHV_LOAD_RETRY_BURST=1`이다. 실제 source와 환경·컴파일 지문·XML·로그를 실행별 새 경로에 보존한다.

전체 촬영은 `scripts/service/rehearse-device-first-sync.mjs`에 `--source`, `--base-sha`, `--assets-root`, `--output`의 실제 절대경로와 `--case full`을 전달한다. 실제 A manifest/ONNX/runtime/합성PNG6개는 고정 descriptor/hash에 맞춰 Git 밖에서 준비한다. 예전 비공개 research JSON은 필수 입력이 아니다. 검토 후 `RHV_WI07_REVIEWED_FULL=1`과 `RHV_CHROME_NODE`, `RHV_PLAYWRIGHT_MODULE`, `RHV_CHROME_PATH`를 설정한다. 실제 폴더 권한은 자동 위조하지 않고 정확한 origin/선택 폴더를 사람이 확인한다. 현재 허용된 폴더는 원 assets root 아래 전용 테스트 폴더 하나다. 호출마다 고유한 native go/done 신호를 사용하고 취소·거부·abort를 구분한다.

독립 전체 첫 실행은 source d4ab1da에서282.343초·JUnit1FAIL이었다. 실제 원응답 유실 후61초에 같은 본문의200 duplicate·원ACK복구는 성공했으나 하네스가 raw queue의 inline receipt를 요구해 실패했다. 제품은 ACK를 별도 namespace에 보관하는 계약이며 raw 값은 의도적으로null이다. 원 IDB/JSON/JPEG/로그/XML·1368파일 전후동일·소유자원 정리를 보존했고, 원소유자/id/hash를 검증해 ACK archive를 합치는 시험 read adapter를 full04에서 교정하고 full05에서 필요한 batch/recent 양ACK의 완료·복구 조건을 함께 검증했다. 누락/foreign owner·key/hash·schema·중복/변조를 거부하고 동일원자료의 raw 조건 RED→strict projection GREEN을 확인했다. recent ACK 누락을 완료로 읽는04 소비자 조건도 RED로 재현해 교정했고 full05 Node26/26이 통과했다. 원proof6 hash도 같고 제품/정책변경은0이다. 새 full 재검증 전이며 실제17분 촬영은 미착수다. 초기 짧은 촬영을 멈춘 뒤 수동 관찰하고, 자연15분 정렬을 기다린 다음 실제16분40초를 촬영한다. 정렬 대기0~15분과 setup/후반 권한·보고·7일 시험이 별도이므로 전체 소요는30~50분 이상일 수 있다. 촬영 중 clock을 바꾸지 않는다. 서버의7일 사진 물리 삭제는 TTL-aware blob 메서드를 직접 호출하는 범위이며 자동/전역 GC worker 검증은 기존 scoped 증거를 인계한다.

## 재시도 burst 직접 결과

새 frozen8 manifest `8be24631000427833c24c5588bdd5fdd53a10e8a341981109ca7d8e59717156e`는 위88 source에서 opt-in 재시도 시험만 추가했다.10학생·15분·20초·최대4병렬의 마지막 원 envelope를 그대로3회씩 보내30개의 HTTP200을 받았다. 원 batch/recent 수신 확인을 shared strict codec으로 정규화해 모두 동일함을 확인했고, root20/revision20/day10/receipt20/latest10의 입력 원장 hash는 전후 같았다. 재시도 구간 실제0.557초·본문326,454bytes·JDBC execute2,550회·최대 동시HTTP4이며 새관찰 기여는 늘지 않았다. 재시도는 최초 intake/STOP 후22시 전 별도 phase로 측정해 이전 paired 수신 시간과 섞지 않았다.

첫재시도는 같은 JSON 숫자의 Java Integer/Long 자료형 차이를 시험이 그대로 비교해 실패했다. 원 HTTP20010개와 XML/소스a55/원본문을 보존하고 양쪽 ACK를 같은 strict wire codec으로 정규화한 후 새 source/출력 경로에서 재실행했다. 서버 실패나 원ACK 값 변화로 기록하지 않는다. 전체부하 source/실행별 원 proof를 보존하고 소유 Node1·DB실행7의 Java/컨테이너14/포트7 종료를 확인했다.

## 독립 전체 재실행의 준비 교정

실제 full02는 Mac 잠금 때문에 첫 native go 이전에 중단했다. UI 조작/신규 JPEG0이며 기존8파일과 소유자원 정리를 확인했다. 사용자가 직접 잠금을 해제한 뒤 같은 source로 full03을 새 경로에서 실행했다.

full03은 source2902에서1,248.472초·JUnit1FAIL이었다. 초기 actualJPEG/A·동일 본문의 양원ACK복구·큐1일과문서/상세/사진7일은 확인했으나, 자연정렬뒤 reload가 이전 writer의 학습세션을 그대로 이어가려 해 정상 소유권 경계에 막혔다. 실제 DOM의 다른 탭/기기 안내와 새stream/clock0을 보존했고, 긴 촬영은 미착수였다. 1368 source전후/기존8파일 불변·신규JPEG2 보존·소유PID/컨테이너/포트 정리를 확인했다.

full06 하네스는 warmup 촬영STOP/양ACK 뒤 실제 학습 END200·종료UI를 확인하고, reload 후 실제 START200·새clientInstanceId/새SID·현재writer/학습중을 확인한 다음 새stream/clock을 준비한다. 같은 계정·학생·기기·폴더를 유지하며 원 소유권 보호·제품 코드는 바꾸지 않았다. 시험 초기시각만20:23으로 바꿔 다음30분 경계 전7분의 준비여유를 두었다. 실제1000000ms 촬영·정확45관찰·halflease/22시cutoff와 촬영중clockjump금지는 그대로다. Node26/26과 원실패DOM/순서 확인을 통과했으며 새 Java/전체 실행은 독립 검증 전이다.

full07는 새학습 START 뒤 원폴더 권한이 없는 분기도 현재 writer를 유지해 재승인한다. 이 분기에는 reload·UI 상태refresh를 사용하지 않으며 실제 auth/session200·CSRF/cookie의 study read·현재 SID/client/revision·stream/clock·documentTimeOrigin으로 전후를 대조한다. 원 폴더 owner는 실제3필드(facility/student/device)로 검증하고 account는 auth/study/outbox4필드로 별도 확인한다. 이전 full06의 추가reload 분기와 없는accountId를folder에서 요구하던 시험 전제를 교정한 것이며 제품 계약/권한은 바꾸지 않는다. 뒤쪽 실제 revoke→reload→regrant 흐름은 유지한다. Node26/26과 실제원folder raw 대조만 수행했고 새전체실행 전이다.

full08에서는 공개 `/api/auth/session` 응답의 검증기를 공식 `parseLoginSession`으로 맞췄다. 내부 sessionId/issuedAt/revokedAt DTO 검사기를 사용하던 시험2곳을 교정했고 원full03의 공개other/student 응답으로 RED→GREEN을 직접 확인했다. 별도 읽기전용 audit에서 촬영stream·clock·학습query/command·보고target/sourceManifest·사진refs·folder3/outbox4의 다른 wire shape 불일치는 발견하지 못했다. 새 실제실행의 성공을 뜻하지 않는다.

엄격 관찰·ACK 회귀26개를 공개 `scripts/device-first-rehearsal.test.mjs`로 옮겨 표준 검사에서 실행한다. 모델/사진·원실행JSON·개인절대경로는 필요없고 contracts를 각시험의 독립임시 ESM 출력에 컴파일한다. worker의 표준wildcard57/57과 storage6+새26 병렬32/32가 통과했고 기존공용dist128 지문은 같았다. 정본은공개1파일을더한1369파일로동결해후속독립검증하며 기존부하8소스/실측귀속은바꾸지않았다.

## 독립 전체04의 실제 촬영과 재접속 실패

source `24a6f32e4e0958c5b5dc6f194f4a0d694607e501` / fetched base `94098e77b19fada79cc42e6ca03c160305eca21d`에서2417.234초·JUnit1FAIL이었다. 실제1000904.787ms 촬영과 닫힌15분의45관찰/원batch·recent ACK는 통과했다. 모든 A 추론이success였으나 재석판독known39/unknown6을 구분했고 phone14·desk_rest10·reading15의 분모39를 유지했다. activeTrace997회가 모두촬영중이었다.

그 다음 offline STOP은 기기 journal과 실제서버201에 남았고 상세main52/foreign1도 보존됐다. online 이벤트 뒤 계정/기기 재확인 중 즉시 촬영준비를 클릭한 후 새stream/clock응답을 기다리다90초timeout이 발생했다. Java의40분 상한도 겹쳤다. 시험 준비 race인지 현재직접분리중이며 전체성공/제품장애로 단정하지 않는다. 기본App의 공개 준비/현재writer 확인을 사용해 재검증한다.

1369소스 전후동일, 기존OS파일10개 SHA불변·이번JPEG53개보존, 소유PID/컨테이너2/39722종료를 확인했다. 후반보고/사진/7일 시험과 literal pnpm check·최종독립승인·PR은 미완료다. 원closed-quarter-witness/IDB/HTML/요청응답/로그/XML은 실행별Git제외경로에 보존했다.

## 하네스09 재접속·소유자별 만료 경계

준비 중 클릭 race는 online 전에 공개auth/connect/studyread 응답을 대기하고 원owner/device/currentwriter를 검증한 뒤 새protocol을 준비하도록 교정했다. 원full04를 순수 재계산하면 warmup과long의공백 때문에품질limited/interval_gap/후보0이었다. 같은plan 연속부분만의반사실진단에서 실제JPEG3후보가 확인됐으며 이필터를제품입력에적용하지는않았다.

새full은other의ACK-loss warmup을먼저양ACK로확정한뒤별도neverACKplan을만들고, main은사진0의END/reload/새START후원1000초입력만연속촬영한다. main의별도expiry촬영0이다. D+1실제other로그인으로미수신만료/원본문/서버기여0을확인한뒤main의원양ACK를확인한다. D+7otherACK는만료된자료의물리보존이며현재유효성주장이아니다. expiry의lastError/lease/docrevision변화와payload/owner/TTL/receipt불변을구분한다.

scoped `offline-resume`와340초의 `photo-tail`을새로분리했다. 후자는실제A·3사진·보고/확인·7일의연결시험이며full45/changed02/firstlate완료가아니다. 실제실행은사전리뷰후순차수행한다. full기술budget60분은촬영조건1000초/45·halflease/clock실경과를바꾸지않는다. 선택Gradle test는매번 `--rerun`으로실행하여다른mode/output의UP-TO-DATE/XML재사용을막는다.

동결09의구문/공개26/ESLint/불변조건/Puregap검사는통과했다. 마지막rerun literal 뒤runner구문을확인했으며새Java타입컴파일/Chrome/MySQL/scoped/full은아직미실행이다. exact3 manifest SHA256은 `a5440ce94a35159675334db5a7f050f4d0a1c165d5d55323f2474fb993ba3315`다. 제품/공통계약/모델/임계값변경0, 기존load8·public26파일은그대로다.

하네스10은사전리뷰의prelong빈outbox P2만교정했다. main사진0일때원폴더를재승인하는한호출은정확0을전후검증하고기본nonempty·실구간frozen/recoveryguard를유지한다. 소스09독립검증은literal Node63/63·실패/skip0·문서160/1090·1369파일전후동일이었다. 부모의Java661f compileTestJava는실제EXECUTED·exit0/4.997초(제품/resources UP-TO-DATE), test실행0이며잔존full04 XML을새검사로읽지않는다. 10은같은Java/runner와좁은browser변경을인계한다. 새scoped/full은정적해소확인전미실행이다. preserveForeign은실제로검사한원payload/hash/owner/TTL/receipt·상세/파일보존만주장하고모든retry메타데이터완전불변으로확대하지않는다.

## 2026-11-19 사진 표시 실패 진단과 남은 검증

source09411e6의 photo-tail03은 실제341409.714ms/339 active 표본·A18 성공·18 JPEG·고유3자산의 API refs/source/candidate/OS/서버 hash를 통과했다. 교사 DOM 세 번째 사진 대기는 실패했다. 원 JUnit에는 UI 이미지 GET 503이 남았으며 UI의3개 동시 읽기와 서버 읽기 한도2의 불일치를 확인했다. 진단용 직접 GET도 경쟁했다. API refs는3개였고, 초기 refs1 설명은 잘못되어 정정했다. 실패를 통과로 바꾸지 않는다.

기존 AC11/14 복구로 controller 순차 읽기와 대기 중 취소/TTL 회귀를 배정했다. harness는 UI 완료 뒤 진단 GET을 보내고 교사 DOM/HTTP 실패 증거를 보존한다. 서버 한도·보안·시계 보호·모델/계약은 완화하지 않는다. 사용자의 검증 지연 피드백에 따라 영향 없는 실제촬영·A·ACK·저장/부하 근거는 재사용하고 미검증 표시·확인·만료 및 필수 통합 조건만 우선 실행한다. literal pnpm check·최종 독립 검증/리뷰·PR/병합은 아직 미수행이다.
