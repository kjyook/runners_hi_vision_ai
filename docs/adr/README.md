# 중요한 결정 이력

관리자 근거 사진 중계, RabbitMQ의 두 수신 대기열, 학생별 종료 보고는 [ADR-0012](0012-on-demand-photos-queues-and-student-end-reports.md)에서 확정했다.

서버 보관 기간과 출시 범위는 [ADR-0010](0010-retention-and-release-scope.md)에서 확정했다. 상세 타임라인은 30일, 일일 보고와 교사 확인은 90일이며 출시 후보에서 예전 화면과 JPEG 업로드를 비활성화한다.

최신 사진 저장 결정은 [ADR-0009](0009-local-photo-references-only.md)이다. 아래 ADR-0008의 15분 동기화 설계를 사용하며 사진의 서버 사본 정책은 ADR-0009를 따른다.

최신 저장·집계 방향은 [ADR-0008](0008-device-first-aggregation-and-batched-sync.md)이다. 2026-11-18 사용자 수용에 따라 단말 상세 기록·15분 전송·서버 구간 통계/행동 구간·하루 최대 근거 3장으로 정리했다. 아래 과거 결정의 변경 범위와 현재 구현/미정은 새 ADR에서 구분한다.

여러 기능에 영향을 주거나 바꾸는 비용이 큰 구조 선택의 배경을 기록합니다. 작성 직전에 [ADR 템플릿](template.md)을 읽고 필수 항목을 유지합니다.

ID는 ADR-NNNN, 파일명은 NNNN-kebab-case.md입니다. 상태는 proposed/accepted/superseded입니다. 수용 근거 없이 accepted로 표시하지 않으며 기술 결정 수용은 기능 스펙 승인과 별개입니다. 변경 결정은 이전 ADR을 연결하고 서비스·스펙 영향 리뷰를 수행합니다.

| ID | 결정 | 상태 |
| --- | --- | --- |
| [ADR-0001](0001-monorepo-bootstrap.md) | 최초 실행 모노레포와 공유 계약 기본값 | proposed; 초기 요청 범위의 실행 골격에 적용 |
| [ADR-0002](0002-efficientnet-behavior-classifier.md) | EfficientNet-B0와 행동 분류기를 개발 주력으로 선택 | accepted; 2026-10-12 사용자의 구조 확정·추가 학습 요청 |
| [ADR-0003](0003-observation-scope-and-posture-deferral.md) | 현재 다섯 관찰 요소와 추가 자세 분류 보류 | accepted; 2026-10-15 현황·보류 기록 요청. 새 자세 항목과 운영 계약은 미정 |
| [ADR-0004](0004-parallel-focus-analysis-and-reports.md) | 기존 관찰·새 집중 추정 분류기와 30/60분 대시보드·운영일 보고 | accepted; 2026-10-29 사용자 방향 확정. 한국 시간 22시 1차·지연 자료가 있으면 02시 새 버전 보완. 반복 관찰 사유로 관리 대상 선정·집중 점수는 참고. 세부 산식·임계값은 미정 |
| [ADR-0005](0005-local-evidence-and-direct-observations.md) | 시간 칸별 대표 선택 제거·학생 촬영 기기 폴더 원본·라벨 중심 집계·선택 근거 요청 | accepted; 2026-11-02 사용자 정정과 저장 기기 답변. 세부 구현/운영 값은 draft |
| [ADR-0006](0006-evidence-acquisition-and-local-retention.md) | 보고/관리 근거 선정 시 서버 요청·선택 자산 보관·기기 사진 자동 정리 | accepted; 2026-11-02 사용자 후속 지시. 로컬 기본 7일 후속 확정. 서버 보관 기간과 운영 한도는 별도 결정 |

- [ADR-0007: 서비스 개발 스택과 학습관 발급 계정](0007-service-stack-and-account-auth.md) — React/Vite·Spring Boot·MySQL과 Spring Security/서버 세션 개발 기준.
- [ADR-0008: 단말 영속 기록·15분 동기화와 서버 요약 보관](0008-device-first-aggregation-and-batched-sync.md) — accepted; 2026-11-18 사용자 추천안 수용. IndexedDB 상세 7일, 서버 15분 통계·행동 구간, 운영일당 근거 최대 3장. 새 구조 구현·부하 검증과 서버 통계/보고 보관 일수는 별도다.
- [ADR-0011: 팀 develop과 감독관·학생 내비게이션 기능 통합 기준](0011-develop-integration.md) — accepted; 2026-11-23 사용자 통합 질문 15개 답변. 팀 backend·Vite·계정 세션·다섯 관찰·단말 사진 기준, 실시간 1분 최신 상태와 몰입 관찰 비율 표시 추가.
