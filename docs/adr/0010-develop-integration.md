# ADR-0010: 팀 develop과 감독관·학생 내비게이션 기능 통합 기준

## 상태와 근거

- 상태: accepted
- 기록일: 2026-11-23
- 결정 참여자·수용 근거: 사용자(황예원)가 2026-11-23 통합 질문 15개에 직접 답변했다. 요청 원문은 "UI 디자인은 모두 내가 만들걸로 가져갈거야. 백엔드 로직이랑 알고리즘에서 겹쳐서 하나로 통일해야하는게 있으면 나한테 다 물어본다음에 하나로 정하자"이며, 통합 계획 제시 후 "커밋했고 진행해줘"로 작업 단계 진행을 지시했다.
- 관련 서비스 문서·스펙: [SPEC-017](../spec/017-develop-integration/spec.md), [SPEC-014](../spec/014-supervisor-monitoring/spec.md), [SPEC-015](../spec/015-supervisor-ui-revamp/spec.md), [SPEC-016](../spec/016-student-learning-navigation/spec.md), [감독관 모니터링 아키텍처](../service/supervisor-monitoring.md)
- 대체하는/대체한 ADR: 없음. [ADR-0007](0007-service-stack-and-account-auth.md)·[ADR-0008](0008-device-first-aggregation-and-batched-sync.md)·[ADR-0009](0009-local-photo-references-only.md)를 유지하고 그 위에 실시간 최신 상태 보고와 수치 표시를 추가한다.

## 문제와 제약

`main`(`5509ce8`) 이후 두 갈래가 따로 개발됐다. 팀 develop은 `backend/`(Spring Boot 4.1·JDBC·Spring Security 세션·Flyway `rhv_*`), React+Vite 화면, 다섯 관찰 항목, 단말 중심 15분 동기화, 단말 사진 보관을 만들었다. 사용자 브랜치 `codex/supervisor-dashboard`는 `supervisor-api/`(Spring Boot 3.3·JPA·Bearer 토큰), Next.js 감독관·학생 화면, 네 카테고리 프레임 판정, 이미지 업로드, 학생 학습 내비게이션을 만들었다. 같은 학생·세션·판정·사진을 서로 다른 구조로 다루므로 하나로 정해야 한다.

공용 DB 규칙(`DROP`·`TRUNCATE`·`ALTER` 금지, 새 테이블 이름 사전 공유, `.env` 비공개)은 그대로 적용한다. 원격 develop은 이 환경에서 받을 수 없어(프록시 403) 사용자가 전달한 develop zip을 기준으로 한다.

## 결정

| # | 주제 | 결정 |
| --- | --- | --- |
| 1 | 기준 백엔드 | 팀 `backend/`. `supervisor-api/` 로직은 JDBC·`rhv_` 명부·세션 인증 구조로 옮기고 이관 후 제거 |
| 2 | 프론트 구조 | React+Vite. 사용자 화면 디자인·CSS를 Vite로 옮기고 팀 Vite 화면은 사용자 디자인으로 교체 |
| 3 | 인증 | 팀 아이디/비밀번호 + 서버 세션. 감독관 = `teacher`(담당 학생)·`facility_admin`(학습관 전체), 학생 = `student`. Bearer 토큰 제거 |
| 4 | 관찰 항목 | 팀 다섯 항목 `person_visible`·`phone_interaction`·`head_down`·`reading_or_writing`·`desk_resting` |
| 5 | 전송 | 보고·통계 원본은 팀 15분 구간. 감독관 실시간용 가벼운 최신 상태 보고를 따로 받음 |
| 6 | 사진 | 팀 정책(단말 보관·서버는 참조만). 감독관 화면에 카메라 사진을 띄우지 않고 상태 카드만, 근거는 사진 ID·시각 |
| 7 | 판정 기준 | 실시간 상태·알림 = 지속시간 기준(의심/비몰입 전환: 이탈 120/300초, 엎드림·폰 60/180초, 알림 10분 쿨다운). 하루 보고·관리 후보 = 팀 15분 기준. 둘 다 설정값이며 화면에 어떤 기준인지 표시 |
| 8 | 수치 | "몰입 관찰 비율(AI 추정)" 이름과 측정 비율(coverage)을 함께 표시. 팀 정책의 "수치 미제공"을 이에 맞게 갱신 |
| 9 | 보고서 | 팀 일일 보고(22시 발행·02시 보완·revision 확인) 유지 + 사용자 디자인의 "일일 보고" 화면. 실시간 대시보드·학생 리포트는 팀 데이터 위로 이관 |
| 10 | 명부·반 | 팀 명부만 사용. 반은 `rhv_facility` 아래 새 테이블(이름은 팀 공유 후 확정) |
| 11 | 학습 세션 | 팀 학습 세션 하나. 계획·과목·자습/수업은 확장 테이블, 휴식 = 팀 일시정지. `monitoring_sessions`·`nav_study_sessions` 제거 |
| 12 | 문서·환경 | 사용자 SPEC-003/004/005 → SPEC-014/015/016 재번호(승인 기록 보존). 실행은 팀 compose(MySQL 39732)·backend 39731·frontend 39730 |
| 13 | 판정 매핑 | `person_visible=NO` → 이탈, `phone_interaction=YES` → 폰 사용, `desk_resting=YES` → 엎드림, 그 외 → 몰입. `head_down`·`reading_or_writing`은 저장·표시만. unknown·분석 실패만 "의심(판단 불가)" |
| 14 | 실시간 전달 | 학생 기기가 1분마다 최신 상태 전송, 감독관 화면은 15초 폴링. WebSocket 추가 없음(STOMP 제거) |
| 15 | 작업 위치 | 새 브랜치 `integration/develop-merge`. develop 스냅숏 커밋 위에 사용자 브랜치를 병합 |

## 이유와 대안

- 백엔드·프론트·인증은 팀 쪽이 ADR-0007로 이미 확정했고 실제 MySQL·Chrome 검증과 PR 이력이 있다. 사용자 쪽은 독립 검증 전 상태였으므로 팀 구조를 기준으로 하고 사용자 로직을 옮기는 편이 재검증 범위가 작다. 대안(사용자 `supervisor-api`를 기준으로 팀 기능을 옮김, 두 백엔드 병행)은 사용자가 선택하지 않았다.
- 화면은 사용자가 직접 "모두 내가 만든 것"으로 정했다.
- 판정은 팀 다섯 항목을 입력으로 하되, 사용자 지속시간 판정이 실시간 감독에 필요하므로 용도별로 두 기준을 둔다. 엄격한 매핑(`head_down`도 비몰입) 대안은 사용자가 고르지 않았다.
- 실시간 전달은 팀 15분 동기화만으로는 감독관 실시간 화면이 불가능해 1분 최신 상태를 추가했다. 대안(15분만 사용, WebSocket 유지)은 선택하지 않았다.

## 영향과 한계

- ADR-0008의 15분 동기화 외에 1분 최신 상태 보고 API가 생긴다. 이 보고는 사진을 포함하지 않으며 보고·통계 원본이 아니다.
- 사용자 기능의 시간대별 몰입도·일/주/월 리포트는 과거 데이터가 15분 구간 통계로만 남으므로 계산 단위가 바뀐다(세부는 SPEC-017 Q-01).
- `supervisor-api`의 이미지 업로드·근거 이미지·STOMP·토큰 인증은 제거된다. 기존 사용자 스펙(SPEC-014/015/016)의 해당 계약은 새 버전으로 갱신해야 한다.
- 새 테이블은 모두 CREATE만 사용하며 팀 기존 테이블을 바꾸지 않는다. 공용 DB 적용 전 이름·용도를 팀과 공유한다.
- develop zip에는 git 기록이 없어 develop 부분은 커밋 하나다. 원격 develop을 받으면 그 위로 rebase해 이력을 맞춘다.

## 남은 결정과 재검토 조건

- 일간 히트맵 칸 크기(15분 고정 또는 오늘만 1분 최신 상태로 세분) — SPEC-017 WI-04 착수 전.
- 팀 일일 보고 화면과 감독관 대시보드의 메뉴 배치, 반 관리 화면 필요 여부 — WI-05 착수 전.
- 공용 DB(`herestudy`) 적용 — 별도 결정.
- 실제 실시간 부하나 정확도가 부족하면 전송 주기·판정 기준을 다시 검토한다.
