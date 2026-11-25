# 러너스 하이 Vision AI

학생 자리의 사진 관찰을 누적하고, 정해진 주기에 교사가 먼저 확인할 학생과 근거를 제공하는 기능을 위한 모노레포입니다.

저장소: [kjyook/runners_hi_vision_ai](https://github.com/kjyook/runners_hi_vision_ai). 학생 서비스는 웹앱이며 태블릿 브라우저의 로컬 추론을 우선 검토합니다. 백엔드·DB·기존 서비스 연동·운영 배포 계약은 아직 미정입니다. 아래 Next.js·NestJS는 초기 연결 검증용 골격이며 최종 스택 선정이 아닙니다.

개발 주력 구조는 [EfficientNet-B0 + 행동 분류기](docs/adr/0002-efficientnet-behavior-classifier.md)로 정했고, 비교·학습 기록은 [보고서 목록](docs/reports/README.md)에 모았습니다. 최신 결과와 한계는 [v6 재개 학습 보고서](docs/reports/efficientnet-training-v6-resume-results.md), 승인 범위와 진행 상태는 [스펙과 TODO](docs/spec/README.md)에서 확인합니다. 실험 결과를 실제 학생 서비스 품질이나 태블릿 적합성 확정으로 확대하지 않습니다.

```text
frontend/             Next.js 교사용 화면의 초기 실행 골격 (/supervisor 감독관 대시보드·/student 학생 카메라 포함)
backend/              NestJS API의 초기 실행 골격
supervisor-api/       감독관 모니터링 API (Spring Boot·MySQL, 판정 엔진·알림·실시간 전송)
packages/contracts/   프론트·백엔드 공유 계약
docs/                 프로젝트 지침·서비스·실행·스펙·결정·결과 보고
experiments/          비교·학습·웹 평가 실험 코드와 재현 안내
scripts/              문서 및 게시 전 기술 검증
references/           기존 HTML 프로토타입·발표자료 원본
.claude/ .codex/      Claude·Codex 도구 등록(본문 없음, 역할·규칙은 docs/agent 로 연결)
.local/               Git 제외 로컬 자료(모델·사진·검증 근거·작업 미리보기)
```

## 시작

Node.js 24.19.0과 pnpm 11.19.0을 준비한 뒤 저장소 루트에서 실행합니다.

```sh
pnpm install --frozen-lockfile
pnpm dev
```

프론트는 `http://localhost:3000`, 백엔드 health는 `http://127.0.0.1:3001/health`입니다. 서버가 없는 경우 시작 화면에 연결 대기 상태를 표시합니다. 실제 학생 데이터나 모델 결과를 나타내는 화면이 아닙니다.

```sh
pnpm check
```

환경 변수·개별 명령·검증 결과는 [로컬 실행 안내](docs/setup/local-development.md), 현재 설정 범위와 제한은 [bootstrap](docs/reports/bootstrap.md)을 확인합니다.

## 작업 안내

- [문서 지도](docs/README.md)와 [에이전트 하네스](docs/agent/README.md)
- [서비스 방향과 미정](docs/service/overview.md)
- [감독관 모니터링 아키텍처](docs/service/supervisor-monitoring.md)와 [통합 서비스 명세](docs/spec/018-develop-integration/spec.md)
- [스펙 템플릿 활용법](docs/spec/README.md)과 [TODO](docs/spec/todo.md)
- [웹 실험 실행·실제 독서실 사진 준비](docs/setup/web-vision-lab.md)
- [모델 비교·학습·설정 검증 보고서](docs/reports/README.md)
- [중요 결정 기록](docs/adr/README.md)
- [참고 프로토타입](references/prototype/runners-high.html)과 [최종 10장 발표자료](references/presentation/runners-high-presentation.html)

관찰 추가와 브리핑 발행을 분리합니다. 기존 데모 수치와 관찰 비율을 승인된 운영 임계값·집중도·실제 행동 시간으로 취급하지 않습니다. 기능 구현은 사람의 스펙 승인을 따르고, 초기 실행 환경 준비는 실제 AI·기존 서비스 연동 완료와 구분합니다.
