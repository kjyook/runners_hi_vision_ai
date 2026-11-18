# 단말 15분 동기화와 학습관 요약 검증

이 문서는 [SPEC-012 v1](../spec/012-device-first-study-sync/spec.md)과 [ADR-0008](../adr/0008-device-first-aggregation-and-batched-sync.md)의 개발 결과를 모은다. 2026-11-18 현재 WI01~06은 develop에 병합됐고, [WI07 전체 검증](../spec/012-device-first-study-sync/workitem/wi-07.md)은 구현 중이다. 새 전체 종단과 부하 측정은 미완료다. 작은 준비 실행과 본 측정을 구분하며 아래 계획을 통과 결과로 읽지 않는다.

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
| AC14 실제 학생 흐름 전체 | 개별 흐름의 검증을 전체 성공으로 대신하지 않음 | 기본 React App→실제 A→OS 폴더/IDB→15분→22/02→사진/확인/만료 | 미실행 |
| AC15 용량·부하·전후 비교 | 45표본 직렬화와 작은 DB/index 사례만 존재 | 전체1만명 재생과 축소 실제 HTTP/DB의 비용·지연 측정 | 미실행 |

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
| 전체 기본 App→A→실제 OS 폴더→15분→복구→22/변경02→교사 확인·사진/만료 | 작은 준비 검증 후 경계 보완 중, 전체 미완료 |
| 1만명·8시간·20초/60초 전건 직렬화 | 미실행 |
| 축소 다학생 실제 HTTP/MySQL 및 변경02시 | 미실행. 10학생·15분·최대4병렬로 별도 측정 예정 |

직렬화 전건 수와 실제 DB에 넣은 학생 수를 구분한다. 실제 DB 규모를 줄이면 머신·heap/pool·디스크·경쟁 작업과 실행 시간/증가량을 근거로 남긴다. HTTP body bytes는 TLS/HTTP header 비용이 아니며, table/index 통계와 물리 파일 할당량도 구분한다. binlog를 비활성화한 fixture는 그 비용을 측정했다고 표시하지 않는다.

실제 A의 연구 미검증 정책과 사진 선정을 확인하는 합성 기능 정책을 구분한다. 명시한 lab TTL·가상22/02/7일·합성 카메라 입력은 실학생 정확도·태블릿·기본 설정의 무인 연속 촬영·운영 성능/SLA를 증명하지 않는다.
