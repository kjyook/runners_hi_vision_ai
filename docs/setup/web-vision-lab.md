# 웹 Vision 실험 재현과 사진 준비

이 문서는 [SPEC-001 v1](../spec/001-web-vision-comparison/spec.md)의 로컬 실험 실행 안내입니다. 모델 채택·학생 서비스 API·백엔드 선정·배포 계약은 정하지 않습니다. 실제 구현/검증 단계는 [TODO](../spec/todo.md)와 각 workitem에서 확인합니다.

## 실행

Node.js 24.19.0, pnpm 11.19.0을 준비하고 저장소 루트에서 실행합니다.

```sh
pnpm install --frozen-lockfile
pnpm --filter @runners-high/contracts build
pnpm vision:assets lightweight small-vlm gemma
```

마지막 명령은 선택한 공개 모델 파일을 공식 주소에서 `.local/vision-assets/`로 받습니다. 두 VLM revision과 MediaPipe 파일 버전은 스크립트에 고정되어 있고, 다운로드한 파일 크기·SHA-256을 manifest에 기록합니다. 학생 사진이나 외부 추론 요청을 보내는 명령이 아닙니다. 모델과 런타임에 약 3.8GB의 디스크 공간이 필요하며 브라우저 캐시가 추가로 차지할 수 있습니다. 추론 RAM과 다른 값입니다.

서로 다른 터미널에서 실행합니다.

```sh
pnpm vision:serve
```

```sh
pnpm --filter @runners-high/frontend dev
```

`http://127.0.0.1:3000/vision-lab`을 엽니다. 모델 주소 기본값은 `http://127.0.0.1:8765/`입니다. 자산 서버는 해당 로컬 폴더의 GET/HEAD만 제공하며 두 로컬 3000 origin의 CORS/Resource Timing을 허용합니다. 모델은 준비 버튼을 누른 후보만 적재합니다. backend health 서버는 실험에 필요하지 않습니다.

로컬 파일 묶음을 선택하거나, 아래 manifest가 준비된 뒤 **로컬 재현 표본 가져오기**를 누릅니다. 사진을 불러왔다는 화면을 확인한 다음 준비/평가 구간과 반복 횟수를 정합니다. 개발 중 공유 모듈을 바꿨다면 기존 결과를 내보내고 모델을 해제한 뒤 페이지를 새로고침합니다.

## 실제 독서실 사진 확보

사용자는 학생들이 독서실에서 웹캠을 켜고 학습하며 그 사진이 서버에 올라온다고 설명했습니다. 이미 저장된 사진의 사용 가능한 표본을 확보하면 되며 새 촬영은 필수가 아닙니다. 서버 주소·API·샘플 접근 방법은 아직 제공되지 않았습니다. 이 실험은 학생 서비스에 접근하거나 수집 API를 만들지 않습니다.

표본을 받을 때 다음 정보를 함께 확보합니다.

- 실제 촬영 각도·해상도·조명·가림을 유지한 사진. 얼굴만 잘린 사진은 손·휴대전화·책 관찰을 평가하기 어렵습니다.
- 독서/필기, 휴대전화 상호작용, 머리 숙임, 실제 빈 촬영 범위, 가림/흐림 장면의 포함·누락 기록.
- 같은 학생·카메라·촬영 연속 구간/유사 사진을 묶는 익명 group. 같은 group은 준비와 평가에 나누지 않습니다.
- 모델 출력을 보기 전에 사람이 확인한 네 축 `yes/no/unknown` 정답. 정답이 없으면 availability=false이며 사람이 불명확하다고 확인한 unknown과 구분합니다.
- 로컬 실험·발표 이미지의 사용 가능 범위. 기본 결과 내보내기에는 사진을 포함하지 않습니다.

100장(준비 20/평가 80)은 제안 수량입니다. 실제 확보한 수를 그대로 기록하며 적은 수·특정 학생/구도 편중을 전체 서비스 정확도로 확대하지 않습니다. 준비 사진은 조정에 예약하고 평가 사진은 프로파일을 고정한 뒤 사용합니다. Stanford40 공개 12장 중 개발 중 확인한 사진은 최종 품질 평가에서 제외했습니다. 기본 로컬 manifest는 원래 준비 사진 네 장만 제공하며 새 사람 정답 평가용 manifest는 별도 경로에 보존합니다. 원래 준비 사진은 **실행 확인용**이며 독서실 학생 사진 평가셋이 아닙니다. 원본 클래스 라벨은 네 축 사람 검토를 대체하지 않습니다.

### 재현용 책상 사진 후보

실제 학원 표본이 없어도 승인 스펙은 재현용 책상 장면의 가능성 비교를 허용하며 학원 사진 성능을 미측정으로 남깁니다. 사용자의 사진 검색·다운로드 요청으로 Pexels 원본 네 장을 확보했습니다. [출처·구도 한계·현재 상태](../reports/web-vision-results.md#새-평가-사진의-출처와-범위)를 확인하세요. sample-013~016, 두 group의 출력 전 사람 정답 16개를 받은 뒤 세 모델의 고정 평가 36회와 별도 준비 사진 워밍업 12회를 실행했습니다. 실제 독서실 학생 사진·태블릿 구도의 성능은 미측정입니다.

후보 확인용 manifest는 `.local/vision-assets/front-desk-candidates-v1/dataset/manifest.json`, 사진은 `.local/vision-assets/dataset/samples/sample-013.jpg`~`sample-016.jpg`입니다. 자산 주소를 `http://127.0.0.1:8765/front-desk-candidates-v1/`로 입력하고 **로컬 재현 표본 가져오기**를 누르면 후보 네 장이 보입니다. 가져온 뒤 모델 준비에 사용할 주소는 `http://127.0.0.1:8765/`로 복원합니다. 사진은 이미 불러온 상태로 유지됩니다. 기본 manifest를 교체하거나 모델 추론을 시작하는 절차가 아닙니다.

초기 후보 manifest와 결합 초안 `.local/vision-assets/dataset/manifest.front-desk-v1.pending.json`은 당시 미정답 상태 그대로 보존했습니다. 사람의 실제 답변과 아래 human manifest 기준을 채운 고정 평가 입력은 `.local/vision-assets/front-desk-evaluation-v1/dataset/manifest.json`입니다. SHA-256은 `4d3031db395e712b5193063ea9b32de58a8de4e760c12acb70186e51c4ddd130`이며 기본 manifest를 교체하지 않았습니다. 정답·프로파일을 모델 출력에 맞춰 바꾸지 않습니다.

고정 평가를 재현하려면 자산 주소를 `http://127.0.0.1:8765/front-desk-evaluation-v1/`로 설정하고 **로컬 재현 표본 가져오기**를 눌러 준비4와 평가4, 총8장을 확인합니다. 가져온 뒤 자산 주소를 `http://127.0.0.1:8765/`로 복원합니다. 한 모델씩 준비한 뒤 실행 구간 **워밍업 (준비셋)**에서 준비4를 1회, **평가셋**에서 새4를 3회 실행하고 결과를 내보낸 다음 해제합니다. 실제 실행 순서는 경량→Smol→Gemma였으며 원본·순서·v4를 유지했습니다. 사진이 네 장이어도 반복을 독립 사진 수로 합산하지 않습니다. 새48회 원문과 집계는 `.local/vision-evaluation/front-desk-v1/`에 보존합니다.

## 로컬 manifest

아래 구조를 Git에서 제외한 `.local/vision-assets/dataset/`에 준비합니다. 모델 준비 명령은 사진을 자동 다운로드하거나 이 manifest를 만들지 않습니다.

```text
.local/vision-assets/dataset/
├── manifest.json
└── samples/
    ├── sample-001.jpg
    └── sample-002.jpg
```

익명화한 group/ID, 파일 SHA-256, 사전 정답을 기록합니다. imageUrl은 자산 주소와 같은 origin의 경로여야 하며 파일 해시와 group split을 입력 시 검사합니다.

```json
{
  "samples": [
    {
      "sampleId": "sample-001",
      "groupId": "capture-group-001",
      "split": "preparation",
      "sha256": "<실제 파일 SHA-256>",
      "imageUrl": "dataset/samples/sample-001.jpg",
      "groundTruth": {
        "person_visible": "unknown",
        "head_down": "unknown",
        "phone_interaction": "unknown",
        "reading_or_writing": "unknown"
      },
      "labelAvailability": {
        "person_visible": false,
        "head_down": false,
        "phone_interaction": false,
        "reading_or_writing": false
      },
      "labelProvenance": {
        "person_visible": null,
        "head_down": null,
        "phone_interaction": null,
        "reading_or_writing": null
      }
    }
  ]
}
```

현재 File 입력 화면의 기본 ‘보류’는 미기입입니다. 같은 기본값을 그대로 선택하면 변경 이벤트가 없어 사람의 unknown 정답으로 확정되지 않습니다. 사전 사람 정답이 있는 평가에는 아래 기준을 채운 manifest를 사용하세요. 화면에서 unknown을 명시적으로 확정하는 조작은 후속 UX 보완 항목이며 누락 정답을 자동으로 unknown 정답으로 계산하지 않습니다.

이 예제는 미정답 placeholder입니다. 실제 사람의 사전 검토 후 값·availability·근거를 채웁니다. 사람 검토가 없는 상태에서 unknown 정답을 만들지 않습니다. 원래 파일명·학생 이름·서비스 ID는 manifest/export의 익명 식별자로 사용하지 않습니다. 공개 표본에도 부분 출처 정답과 없는 축을 구분해 둡니다.

사람이 출력 전에 네 축을 모두 검토한 manifest는 `labelSource: "human"`, 각 축 `labelAvailability: true`, `labelProvenance: "human_visual_label_before_output"`를 명시합니다. 네 축 중 기록이 빠지면 입력을 사람의 완전한 사전 검토로 승격하지 않습니다. 이 메타데이터는 제공자의 기록이며 검토가 실제로 이루어졌는지 자동 증명하지 않습니다.

화면에서 사전 정답을 표시할 수도 있습니다. 분석 시작 후 동일 사진 SHA/group의 정답과 split 편집은 잠기며 결과 비우기·재입력·새로고침으로 풀리지 않습니다. localStorage에는 해시와 시작/노출/준비 예약 상태만 저장합니다. 사진·정답·파일명은 저장하지 않습니다. 이력 저장소를 읽거나 쓸 수 없으면 분석·편집을 잠급니다. 이 브라우저 이력은 프로젝트 전체나 다른 브라우저의 정답 검토를 보장하지 않습니다.

## 비교 절차와 한계

1. 같은 원본·순서·PC/브라우저·전원/절전·다른 작업·프로파일을 기록합니다. 한 모델씩 준비→워밍업→고정 표본 실행→내보내기→해제합니다.
2. 워밍업은 준비 사진을 사용하고 평가와 분리합니다. 반복 3회는 같은 사진 3회이며 독립 사진 수를 늘리지 않습니다. 1회차 품질을 주표로, 나머지 회차를 보조표로 봅니다.
3. 결과의 고유 사진/예정/시도/미시작 수와 실행 상태를 확인합니다. 실패·취소·보류를 성공이나 반대 근거로 합치지 않습니다. 미시작 사진이 있는 회차의 품질은 미완료입니다.
4. 경량 모델은 읽기/필기 관찰을 지원하지 않습니다. 머리 숙임 규칙은 보정 전 기하학적 proxy이며 독서실 카메라 구도로 별도 검증해야 합니다. 휴대전화 물체만 검출되어서는 상호작용 yes로 판정하지 않습니다.
5. JSON/CSV는 익명 결과·조건·준비·분모를 보존합니다. 원시 생성문은 로컬 진단용이고 사진·원래 이름과 함께 export에서 제외합니다.

현재 `web-vision-v4`는 두 VLM에 같은 영어 질문과 JSON 토큰 제약을 사용합니다. 네 축 각각 yes/no/unknown의 81가지 조합을 모두 허용하며 모델의 허용 토큰 점수를 그대로 사용합니다. 정답을 참고하거나 출력 문장을 고쳐 넣지 않습니다. JSON 형식 통과는 시각 관찰의 정확도를 보장하지 않으며 이전 무제약 실행의 형식 실패도 기록에 남깁니다.

익명 JSON 결과를 집계하려면 다음 명령을 사용합니다. 회차별 참고 품질, 정답 가용성, 실패·취소·미시작 수, 조건별 성공 지연 p50/p95와 준비 기록을 보존합니다. 준비셋·워밍업·fixture는 고정 평가 품질에서 제외됩니다.

```sh
node --experimental-transform-types scripts/vision/summarize.mjs .local/vision-experiment.json --format markdown --output .local/vision-summary.md
```

캐시가 빈 준비와 모델 캐시가 있는 준비를 구분합니다. 로컬 서버는 HTTP 응답을 no-store로 제공하므로 새 Worker의 런타임 전송이 반복될 수 있습니다. 브라우저 모델 캐시 보유가 인터넷 전송 0이나 GPU 메모리 보유를 뜻하지 않습니다. Resource Timing의 downloadBytes는 관측 가능한 응답 본문 합이며 헤더를 포함한 전체 네트워크 바이트나 추론 RAM이 아닙니다. 합산 파일 크기는 estimated, 관측 불가능한 RAM/GPU·태블릿·배터리·발열은 unavailable/미측정으로 남깁니다. 로컬 서버 준비 시간을 인터넷 다운로드 시간으로 발표하지 않습니다.

`중지`는 Worker 종료 후 재준비 경계입니다. 탭 숨김에서는 신규 사진 실행이 멈추고 복귀 후 중복 실행을 방지합니다. 브라우저/OS가 중단하는 상황이나 백그라운드 지속 실행을 보장하지 않습니다. 메모 입력 화면은 이번 PC의 입력 반응 확인용이며 실제 학생 학습 서비스와 장시간 자원 경쟁을 대체하지 않습니다.

필수 코드/문서 검사는 저장소 루트의 `pnpm check`입니다. 실제 모델/사진 추론·사람 정답·태블릿 검증은 해당 명령의 통과와 별도로 기록합니다.
