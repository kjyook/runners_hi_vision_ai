# 단말 15분 동기화와 학습관 요약 검증

현재 WI07은 **Mac 잠금 해제 대기**다. 사진3장 표시·확인·서버7일과 비용 측정, 일반 저장소 검사는 통과했다. 학생 단말의 main 폴더 선택 이후 복구/발행/정리 연결은 미검증이며 PR·병합 전이다. [공유 작업 브랜치](https://github.com/kjyook/runners_hi_vision_ai/tree/codex/device-first-study-rehearsal)에서 코드와 이 기록을 확인할 수 있다.

[SPEC-012 v1](../spec/012-device-first-study-sync/spec.md)과 [ADR-0008](../adr/0008-device-first-aggregation-and-batched-sync.md)의 개발 결과다. WI01~06은 develop에 병합됐다. WI07은 실측·사진 후반·일반 검사 통과와 아직 남은 실제 연결/최종 역할·게시 상태를 구분한다.

## 구현한 흐름

학생 단말은 기존20초/60초 촬영마다 A의 다섯 관찰을 계산한다. 모든 사진을 집계하며 대표 사진으로 대체하지 않는다. 원본은 학생이 선택한 폴더, 상세 판독은 IndexedDB에 각각7일 보관한다. 단말은 충분통계·공동 상태 run·연속성 자료를15분마다 보내고 종료 때 마지막 부분 구간을 고정한다. 응답이 유실되면 같은 내용을 재전송해 원 수신 확인을 복구한다. 사진별 원장은 서버에 복제하지 않는다.

서버는 compact 구간·원 수신 확인·revision·필요한 행동 구간/근거만 저장한다. 최근30분 cache는 하루 합계에 더하지 않는다. 교사는 서버에 도착한15분 시간축과 사유·자료 부족·보고를 읽으며 단말이 꺼져도 확정 자료를 조회한다.22시 첫 보고와 변경 자료에 대한02시 보완은 불변 버전이고 교사 확인도 정확한 버전에 귀속된다.

학생 운영일당 성공한 고유 근거 사진은 최대3장이다. 기기 원본7일과 서버 최초 저장 후7일을 구분하고 사진 삭제로 성공 한도·통계·보고를 지우지 않는다. 서버 통계/보고 보관 일수는 미정이며 기간 자동삭제는 활성화하지 않았다. 숫자형 집중값은null이고 모델B는 별도 연구다.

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
| WI07 실제 종단·용량/부하 | PR 미생성·작업 브랜치 공유 | 미병합·AC14 환경 차단 |


## 전체 완료 조건 대조

| 조건 | 직접 확인한 범위와 인계 | 남은 범위·판정 |
| --- | --- | --- |
| AC01~06 관찰 의미·단말/서버 | 원 WI·실제1000초/닫힌45/원양ACK, offline04 실제 재접속/원본문 ACK, 일반 회귀 | 원 source별 통과를 인계 |
| AC07~08 보고·불변 발행 | 실제 job/HTTP·변경02/원보고·확인 회귀 | 새 기본 App의 firstlate→changed02 연결은 차단 |
| AC09~11 사진·교사 조회 | photo03 실제 A18/3asset/OS-server hash, 새 실제 UI3/decode/hash/확인/D+7 GET410/TTL삭제/quota 유지 | 검증한 범위 통과 |
| AC12 단말 상세/사진7일 | 기존 native IDB47→0·오류/다른학생 경계 | 새 기본 App의 main OS/IDB 정리·foreign 보존 연결 차단 |
| AC13 raw 공존 | 원 HTTP/MySQL/Chrome·일반 저장소 회귀 | 원 source와 영향 대조 |
| AC14 전체 실제 연결 | A/45·3asset·복구의 원 실행, 새 사진 후반과 other ACKloss/neverACK | main native 선택 이후 미도달·전체 미충족 |
| AC15 용량/부하 | 아래 전건 직렬화·실제 paired HTTP/DB·변경02·재시도 | 실측한 범위 통과, 1만 실제접속/SLA 아님 |

기존 WI의 직접 실행과 이번 신규 전체 실행을 구분한다. AC01~13의 기존 제품은 원 source·명령·판정과21개 시험의 영향 범위를 대조했다. 이번 변경의 controller/관련 시험은 별도38회귀와 실제 UI, 일반 검사로 갱신했다. 이를 새 실행 수로 합산하지 않는다. 이번 제품 변경은 선정 사진 controller의 병렬 읽기를 순차 읽기로 바꾼 한 곳이다. 기존 교사·보고 adapter의 원 결과와 영향 범위를 대조하고 관련 회귀/실제 UI를 새 코드에서 확인한다.

## 실제 연결 검증과 증거 재사용

사진 표시 후반은 source e3db7df95b9831ae6ad72b75ff2b97b09c3357a7 / base94098e77b19fada79cc42e6ca03c160305eca21d에서 짧은 실제 App/Spring/MySQL 시험27.802초·JUnit1/실패error skip0을 통과했다. 합성 JPEG3장의 DOM표시·decode·blob/서버hash·정확발행본확인, 가상7일후 freshlogin/GET410·동일refs/확인, 소유3blob의 기존TTL-aware삭제·최초storedAt/만료/성공quota3/원보고JSON불변을 확인했다. 원 proof SHA256은c8c8b146c765232b62a102d036b173b4c24358584dbe59d5c5039d4681653e6a. 합성compact 입력과 실제API/브라우저를 구분하며 A/OS폴더 촬영의 대체 근거로 쓰지 않는다.

같은 e3 source의 continuation01은 다른 학생의 실제 원ACK 응답 유실→동일 본문/원양ACK 복구와 별도 neverACK 자료를 만들었다. 주 학생의 native 폴더 선택 직전에 Mac이 잠겨 CUA 접근이 거부됐다. 사용자의 직접 잠금 해제를 요청한 뒤 정식 manual-abort로 중단했으며533.717초·source1370 전후 동일, main go/사진0이다. 기존102파일 SHA는 불변이고 새 foreign2파일은 보존했다. 소유PID4/컨테이너2/39722를 반납했다. 환경 중단을 제품 실패나 전체 성공으로 바꾸지 않는다. 원 proof SHA256은259af946625d9405ece6bec0445b8c33ceb9cfbb27af8ac6b8750e134f2298fb다.

남은 경로는 main 실제 촬영/원본문 고정→오프라인22시 발행·확인→만료된 원 profile의01:59 첫 지연 수신→변경02/원확인 불변→D+1 foreign 큐 만료→D+7 main OS/IDB 정리·foreign 보존이다. 잠금이 풀리면 짧은 continuation으로 확인하며 통과한1000초 촬영·3사진 시험·대규모 부하는 반복하지 않는다.

짧은 복구 시험은 source a6141b6bb82d977b3fa9dfba198f57ad11e561e3에서153.667초·JUnit1/실패error skip0으로 통과했다. 실제 OS JPEG14,742bytes·A판독1건·원frozen본문/owner/hash·원양ACK1·같은기기/SID/writer·새stream/clock200·compact1/raw0·검증된START/STOP2행을 대조했다. 기존64파일은 불변이고 새JPEG1개를 보존했다. 이 시험을45관찰/사진3장/changed02/전체 성공으로 읽지 않는다.

통과한 촬영 구간은 원 source와 함께 인계하고, 미검증 후반은 짧은 continuation으로 분리한다. 별도 학생의 실제 ACK-loss 복구와 neverACK를 만든 뒤 주 학생의 실제 A/JPEG·offline STOP·원 frozen 본문을 고정한다. 단말이 꺼진 상태의22시 무관찰 첫 보고·정확 버전 확인, 원 profile 만료 후01:59 첫 지연 수신/원양ACK, 변경02·첫 보고/확인 불변, D+1 별도학생 큐 만료, D+7 주학생 OS/IDB 정리와 다른학생 자료 보존을 연결한다. main plan 전체의 최초 ACK가 없고22시 전 서버 main 구간0임을 확인하며, 각 복구 완료 뒤 새 카메라 호출0을 단정한다. 이 실행을45관찰 또는3사진 촬영으로 표시하지 않는다.

실제 PC Chrome for Testing·React App·A/WASM·native IndexedDB·OS 테스트 폴더·Spring/HTTP/MySQL을 연결했다. 카메라 입력만 기존 합성PNG를 canvas stream으로 공급했으며 JPEG 촬영·A 추론·파일/DB/API·교사 화면은 실제 경로를 사용한다. 물리 카메라/실학생 정확도 시험은 아니다. 촬영 중 clock 변경·A 결과 주입·IDB 권한 위조는 사용하지 않는다.

## 1학생8시간 실제 HTTP/MySQL 비교

가상 학습8시간의 관찰을 실제 HTTP/MySQL에 재생한 결과이며8시간 wall-clock 운용 시험과 구분한다.

13:59:00.001 KST 시작의 경계 부분을 포함해 compact는33묶음이다. 다음은 인증·검증·저장·종료 및 fixture 관측을 포함한 수신 구간이고 초기 로그인/bcrypt/CSRF·START는 별도다. 본문은 UTF-8 JSON이며 헤더·TLS·사진 비용은 제외했다.

| 간격·모드 | 실제 관찰 | 데이터 POST | body bytes | 수신 구간 실측 초 | JDBC execute 호출 | 22시 job ms | 무변경02시 job ms |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 20초 raw | 1,440 | 2,880 | 1,983,810 | 165.015 | 511,355 | 144.397 | 92.602 |
| 20초 compact | 1,440 | 33 | 408,850 | 4.057 | 5,970 | 277.929 | 221.546 |
| 60초 raw | 480 | 960 | 660,170 | 57.018 | 170,554 | 123.802 | 102.947 |
| 60초 compact | 480 | 33 | 407,019 | 4.004 | 5,970 | 283.272 | 220.890 |


compact의 사진별 raw 원장은0행, root/revision/recent receipt는각33개, 최근 projection은1개였다. 작은 자료량이 일일 job 개선을 보장하지는 않는다. 이1학생 사례에서는 compact job이 더 느렸다. 실행마다 새 MySQL을 사용하고 자동 보고 worker를 끈 뒤 같은 실제 job을 호출했다.

20초 두 실행의 compiled class 지문은 미저장이므로 나중 지문을 소급하지 않는다. 60초 두 모드는 같은12클래스 지문을 확인했다. 원 source8파일·명령·로그/XML을 보존하고 후속 동시성 source와 혼합하지 않는다. 후속 source88의5개 사례와 최종8be 재시도는 실제14클래스이며, 원 인계문서의15개 표기를 결과에 소급하지 않는다.

## 전건 직렬화와 축소 다학생 실측

다음은 base940과 frozen8 manifest `88a996c583e651e79de58a6d7e9c4806968b761ae559c10337171544103effd7`에 귀속된다. worker HEAD940은 기반만 가리키며 실행한8파일 전체의 source는 각 실행의 input-files/source snapshot이다. 원1학생8시간과 새동시성 source를 소급 혼합하지 않는다.

| 간격 | 실제 관찰 | raw 본문 수 | compact 구간 수 | raw 본문 bytes | sync 본문 bytes | 실제 계산 초 |
| --- | --- | --- | --- | --- | --- | --- |
| 20초 | 14,400,000 | 28,800,000 | 320,000 | 18,466,917,600 | 3,765,328,860 | 879.766 |
| 60초 | 4,800,000 | 9,600,000 | 320,000 | 6,144,639,200 | 3,747,028,860 | 529.146 |

두 간격을 합쳐 실제 관찰 19,200,000, raw 본문 38,400,000, compact 구간 640,000을 전건 생성·직렬화·UTF-8 byte/해시 계산했다. 총 1408.912초다. 학생 완료 지점에서 샘플링한 최대 RSS는 223,608,832bytes이며 OS의 실제 peak RSS가 아니다. 정렬된 시작점이므로 각 촬영 간격별 학생당32구간이다. 전송 본문 계측이며 실제 HTTP/DB에1만명이 접속한 결과나 원본 사진·헤더/TLS 비용은 아니다. 재생 입력은 고정된 합성 라벨/시각이며 실제 촬영의 시각 흔들림·행동 전환에 따라 run 길이와 압축 크기는 달라질 수 있다.

실제 DB 측정 환경은 Mac OS X·Java21.0.11·JVM에서 보이는 processor15·heap512MiB·DB pool5다. 프로젝트의 heavy 실행을 순차 배정하고 실행별 소유 자원/종료를 기록했다.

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

## 재시도 burst 직접 결과

새 frozen8 manifest `8be24631000427833c24c5588bdd5fdd53a10e8a341981109ca7d8e59717156e`는 위88 source에서 opt-in 재시도 시험만 추가했다.10학생·15분·20초·최대4병렬의 마지막 원 envelope를 그대로3회씩 보내30개의 HTTP200을 받았다. 원 batch/recent 수신 확인을 shared strict codec으로 정규화해 모두 동일함을 확인했고, root20/revision20/day10/receipt20/latest10의 입력 원장 hash는 전후 같았다. 재시도 구간 실제0.557초·본문326,454bytes·JDBC execute2,550회·최대 동시HTTP4이며 새관찰 기여는 늘지 않았다. 재시도는 최초 intake/STOP 후22시 전 별도 phase로 측정해 이전 paired 수신 시간과 섞지 않았다.

첫재시도는 같은 JSON 숫자의 Java Integer/Long 자료형 차이를 시험이 그대로 비교해 실패했다. 원 HTTP20010개와 XML/소스a55/원본문을 보존하고 양쪽 ACK를 같은 strict wire codec으로 정규화한 후 새 source/출력 경로에서 재실행했다. 서버 실패나 원ACK 값 변화로 기록하지 않는다. 전체부하 source/실행별 원 proof를 보존하고 소유 Node1·DB실행7의 Java/컨테이너14/포트7 종료를 확인했다.


## 준비 실패와 교정

| 실행 | 실제 관찰과 종료 원인 | 교정/보존 |
| --- | --- | --- |
| worker 준비01~05 | seed·시계·준비 순서·native 창 인계 문제로 각각 실패 | 원 source/로그/XML 보존, 시험 하네스 교정 |
| worker 준비06 | native 취소/선택·실제 JPEG/A·구간ACK 확인, 자동 정지 후 중지 버튼 대기로 실패 | 전체 성공으로 집계하지 않음 |
| independent full01 | 실제201응답 유실→약61초 후 동일 본문200/원양ACK 복구, 시험의 inline receipt 전제로 실패 | 분리된 ACK archive를 owner/id/hash/schema로 엄격 결합 |
| independent full02 | Mac 잠금으로 첫 native 선택 전 중단·신규 JPEG0 | 사용자가 직접 잠금 해제, 환경 중단으로 구분 |
| independent full03 | warmup JPEG/A/양ACK 성공, reload 후 이전writer 보호로 긴 촬영 미착수 | 실제 학습 END→reload→새 START/현재writer를 명시 |
| independent full04 | 실제1000초·닫힌15분45관찰·원양ACK 성공, offline STOP 후 즉시 준비의90초 대기로 전체실패 | 원상세main52/foreign1·기존10파일 보존, online 재확인 경계를 별도 검증 |
| scoped offline01 | native 선택 조작 중 도구timeout, 선택완료확인실패·촬영0 | 취소/거부로 단정하지 않고 원UI/IDB/로그 보존 |
| scoped offline02 | 초기clock commit200 응답body를 CDP가 읽지 못해 중단·촬영0 | 실제navigation 원인으로 단정하지 않음 |
| scoped offline03 | 실제브라우저 복구·원양ACK 통과, Java진단 SQL의없는record_json 조회로 전체FAIL | V16의submission_json/receipt_json으로1줄 교정, offline04 전체PASS |
| photo-tail01 | 실제 A18·18JPEG·3자산/refs/source/OS/서버hash 성공, DOM count1에서실패 | refs1 주장은정정. API는3개였음 |
| photo-tail02 |16.483초에 wall/monotonic 차이171.7ms를 보호가 감지해 조기 정지 | 외부원인미확정·시계보호유지·재실행03에서는재발0 |
| photo-tail03 | 실제341409.714ms·339 active·A18/3자산/hash 성공, 세번째DOM45초timeout | UI3동시/서버한도2의503확인. 제품 순차읽기·진단GET후순서로교정 |
| three-photo01 |18.814초·Java실제compile/test실패, Chrome진입전후보0 | absence=null인명시fixture에부재를넣어qualitylimited. 정책유지·phone/reading/rest3episode로fixture만교정 |
| three-photo02 |25.918초·실제UI3/decode/hash/asset3HTTP200 성공, 신규 요청알림counter==1에관찰2로실패 | 알림미완료수와source.read 동시성은별도지표. 원2를보존하고잘못된단정만제거,capacity1은deferred회귀로검증 |
| three-photo03 |52.911초·실제UI3/직접GET/교사확인통과, D+7 freshlogin204→session401로후반실패 | 실제HttpSession wall clock+72h와서비스가상+7d 불일치. opt-in실험에만14d idle예산,absolute12h/freshlogin/제품설정유지 |
| three-photo04 |99.498초·UI3/hash/정확HTTP2003 성공, 후속ERR_ABORTED 알림의status없음을200과비교해실패 | 진단알림은보존하고 응답200 검사는실제응답이벤트로분리. 05 전체PASS |
| continuation01 |other 실제ACKloss/BOTHACK·neverACK 생성 뒤 main선택 전 Mac 잠금 | 정식환경중단·원파일102불변/foreign2보존·main0, 이후후반미실행 |

원 실패에 없는 성공을 소급하지 않는다. 공개26회귀는 합성 metadata의 A 결과·정확45관찰·고정 구간 복구·분리 ACK·완료 조건·owner/hash/schema를 검사한다. 공개 로그인 parser는 원 실제 응답의 RED/GREEN 근거, native 신호는 별도 정적검토와 실제 전체 실행으로 확인한다. 각 실행의 소유 프로세스/컨테이너/포트 정리를 확인하고 이전 파일을 보존했다. full08은 공개 auth 응답을 공식 parseLoginSession으로 검증하고 prelong 재승인 때 writer를 유지한다. 시험을 통과시키려고 제품 보안·선정·시계 보호·운영 정책을 완화하지 않았다. 실제 UI503은 제품 결함으로 확인해 읽기 순서를 교정했다.

## 재현과 한계

일반 검사는 독립 verifier가 source e3db7df95b9831ae6ad72b75ff2b97b09c3357a7 / fetched base94098e77b19fada79cc42e6ca03c160305eca21d에서 literal `pnpm check`를 직접 실행했다. exit0·761.932초, 추적1370파일 전후 동일이다. lint/typecheck/test/build와 마지막 docs160/1090이 통과했다. Node 시험 출력은1422건(일부 Turbo cache 포함), Java는 실제 test task의130suites·1838tests·실패error0·opt-in7skip이다. 관련38회귀는 별도 직접 실행/실패skip0으로 구분했다. 새3JPEG opt-in은 별도 실제27.802초 PASS이며 일반 검사의skip을 새 실제 성공으로 세지 않는다.

실행 증거는 `.local/pre-pr/device-first-study-rehearsal/`의 `literal-check-01`, `independent-three-photo-05`, `independent-continuation-01` 등에 source/명령/로그/XML/hash와 함께 보존했다. 결과문서4개만 후속 변경하며 제품/시험과 원 실행 결과는 바꾸지 않는다. 사전 정적 검토의 새 중요 지적은0이나 최종 verifier 통과·reviewer 승인·feature gate·PR/CI/병합은 AC14 후반 확인 전 미부여/미실행이다.

Node24·Java21·고정 pnpm·Docker·실제 Chrome이 필요하다. 일반 검사는 literal `pnpm check`, 새 순수 회귀는 `node --test scripts/*.test.mjs`다. 대규모·실제 폴더 시험은 opt-in이므로 일반 검사의 skip과 실제 별도 실행을 구분한다.

촬영/복구 runner `scripts/service/rehearse-device-first-sync.mjs`에 `--source`, `--base-sha`, `--assets-root`, `--output`의 실제 절대경로와 `--case continuation`을 주면 짧은 나머지 시간/귀속 경계를 확인한다. 기존 긴 촬영은 `--case full`, 단독 복구는 `offline-resume`, 반복 A/사진 후반은 `photo-tail`이다. 어느 모드도 다른 모드의 성공으로 표시하지 않는다. 검토 후 `RHV_WI07_REVIEWED_FULL=1`, `RHV_CHROME_NODE`, `RHV_PLAYWRIGHT_MODULE`, `RHV_CHROME_PATH`를 지정한다. Git 밖의 고정 A manifest/ONNX/runtime/합성PNG6개와 승인된 테스트 폴더가 필요하다. 호출별 고유 native go/done 신호로 실제 취소/선택/재승인/거부를 구분한다. 정렬 대기0~15분, 실제16분40초 촬영과 setup/후반 시험은 별도이며 촬영 중 시계를 바꾸지 않는다.

전건 직렬화는 contracts 빌드 후 `node scripts/service/measure-device-first-storage.mjs --run --students 10000 --hours 8 --cadences 20,60 --output /absolute/private-output`을 실행한다. 실제 DB는 `RHV_DEVICE_FIRST_LOAD=1`, `RHV_LOAD_MODE=raw` 또는 compact, `RHV_LOAD_STUDENTS=10`, `RHV_LOAD_DURATION_SECONDS=900`, `RHV_LOAD_CADENCE_SECONDS=20` 또는60, `RHV_LOAD_CONCURRENCY=4`, `RHV_LOAD_OUTPUT`을 지정하고 `./backend/gradlew -p backend test --tests '*StudyIntervalLoadMysqlTest' --rerun-tasks --offline --no-daemon --max-workers=1`를 쓴다. 변경 보완은1학생/120초와 `RHV_LOAD_SUPPLEMENT=changed`, 재시도는 compact의 `RHV_LOAD_RETRY_BURST=1`이다.

개발 가상시계의22/02·7일과 lab TTL은 운영 시간·기본 설정의 무인 촬영/SLA를 증명하지 않는다.1만명 전건 직렬화는1만명 실제 HTTP/DB 접속 시험이 아니다. binlog는 fixture에서 꺼져 미측정, 서버 내부 admission queue·OS peak RSS도 미측정이다. table/index 추정·물리 파일 할당·payload는 별도다. 원본 사진 비용은 실제 선정 파일만 확인한다. 서버7일 물리 삭제의 전체 시험은 기존 TTL-aware EvidenceBlobStore.deleteExpired를 소유3개에 직접 호출한 범위이며 자동/전역 GC는 기존 scoped proof로 인계한다. 실제 학습관 사진·태블릿·운영 배포는 포함하지 않는다. 사진3장 opt-in의14d idle예산은 Spring Session 실제시계와가상서비스7일을함께쓰는기술설정이며운영인증값이아니다. 원세션absolute12h는유지하고7일후새context에서실제재로그인한다.
