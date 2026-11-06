# 학생 주기 촬영·로컬 원본 구현 결과

## 2026-11-04 촬영 설정 확인을 학생 화면에 연결

`codex/observation-intake`의 미커밋 source362(`b3d0e5bd0a8622afec5d8c6f1baa45acf15310a2af2aa8659a9ab42c3d19001d`)를 `.local/policy-prepare-http-2026-11-04/source-v1.json`에 고정했다. 기존 350파일 중 346개를 보존하고 학생 workspace·테스트·환경 예제 4개를 변경했으며 서버와 프론트에 12개를 추가했다.

`POST /api/observations/capture-plan-policies`는 활성화와 처리 한도를 명시한 환경에서 현재 로그인 세션과 기기 쿠키를 사용한다. 기존 Spring Security의 CSRF 확인을 통과한 요청만 본문을 처리한다. 응답을 받지 못했을 때 동일 요청 ID와 본문을 다시 보내며, 준비 결과는 현재 학생·기기·학습 세션·촬영 연결과 유효 기한을 확인한다. `VITE_CAPTURE_PLAN_POLICY_REQUIRED=true`에서 설정 확인이 실패하면 촬영 시작을 차단하고, 준비되면 서버 영수증의 촬영 간격을 사용한다. 카메라와 응답의 이미지 형식이 다를 때도 시작을 차단한다.

기존 JDK/JAR로 Java main 140개와 test 95개를 컴파일했다. 순수 JVM·Servlet fixture·scripted JDBC 회귀 283개, 순차 Node 프론트 회귀 520개, 서비스 TypeScript 및 변경 파일 lint를 통과했다. 병렬 Node 첫 실행에서는 기존 scheduler의 20초 주기 케이스가 4장 중 3장으로 한 번 실패했다. 기대값과 해당 파일은 그대로이며 순차 전체 실행에서는 통과했다. 두 실행 로그를 근거 폴더에 보존했다. 독립 검증은 source362의 내용·파일 모드를 대조했고 프론트 41개와 Servlet/JVM 경계 14개를 재실행해 통과했다. 첫 독립 Java 실행은 fixture 경로가 빠져 한 건 실패했고 경로를 포함해 재실행했다. 필수 수정 사항은 없었다.

기존 승인 전용 폴더의 Chrome 저장·재열기 시험은 아래 이력에 있다. 현재 합류 소스의 실제 HTTP·MySQL·Chrome 통합과 운영 설정 적용은 남아 있다. 다음 구현은 START 저장 완료 후 첫 촬영을 허용하고, 중지 시 원래 학생의 STOP 기록을 저장한 뒤 저장소를 닫는 것이다. 이후 기록 전송과 응답 확인을 연결한다.

## 2026-11-04 실제 계획에 필요한 서버 정책 영수증 기반

최신 후속 소스는 `.local/study-provenance-2026-11-04/source-v1.json`, 350파일 SHA `145b283ce43064d5c1684d730d51686093924b6e0be7e2267739cf2f81cabcba`다. source337 중331파일을 보존하고 기존6파일을 변경했으며 wire/저장소/권한 서비스·검사·V14 등13파일을 추가했다. 전체 실제 Java main134/test93과 리소스가 식별 목록에 포함된다. 아래 Chrome/촬영 결과는 당시 원본의 검증이며 새 정책 준비 경로의 실제 환경 검증이 아니다.

조사에서 scheduler의 계획 시각은 일반 기기 시계이고 사진은 보정 시계라는 차이, 동기 onEvent로는 START 저장 완료를 기다리지 못하는 점, teardown이 원 소유자 STOP을 버리거나 진행 중 IndexedDB 쓰기를 취소할 수 있는 점을 확인했다. 기존 stream에는 당시 cadence snapshot도 없으므로 현재 설정이나 사진 간격으로 과거 계획을 검증할 수 없다. 조사 결과는 `client-audit/` 13개·`server-audit/` 21개 소스 해시와 함께 보존했다.

첫 선행 구현인 `CapturePlanPolicyService`는 현재 세션·기기·stream 사실을 확인한 뒤 서버 설정의 capture 정책과 버전을 원 stream에 고정한다. 한 stream의 정책 영수증은 하나이며 추가 requestId는 같은 영수증을 가리키는 불변 alias다. ACK 재시도나 설정 변경으로 cadence·발급 시각·원 만료를 바꾸지 않는다. 이미 승인된 요청의 재조회는 원 영수증과 현재 observedAt/usable을 구분하며, 만료된 stream의 새 alias는 거부한다. 신규 발급과 alias는 commit 전 현재 기기/stream과 저장 내용, 신규 발급 정책을 다시 확인한다. 발급 시각은 사실 조회 후 fresh Clock으로 정한다.

`SessionBoundTransactions.Context.requireJdbc`는 생성 당시 DataSource·holder·connection·thread에 귀속된 쓰기 트랜잭션을 증명한다. 새 저장소와 관련 stream/기기 observation 경계에 이를 적용했다. Device의 commit 전 확인은 새 validator를 등록하지 않는 `verifyObservation`을 사용한다. 일반 JSON/principal/job 객체는 권한이 아니다. 정책 영수증에는 로컬 폴더·사진·계정 비밀·auth session hash를 내보내지 않는다. private receipt와 V14는 metadata만 저장하고 명시적 건수 한도·불변성·rollback을 검사한다. metadata 보관 TTL이나 새 운영 수치를 정하지 않았다.

cached JDK/기존 JAR로 main134/test93 전체를 직접 컴파일했고 순수·scripted JDBC269개, 공통 계약163개, contracts tsc·frontend service tsc·변경 TS lint를 통과했다. 실제 TS/Java wire golden1,214개가 일치했고 Node6/Java5 wire 검사와 저장소15 검사도 포함/별도 근거에 보존했다. 현재 독립 조합16/16·추가 wire208 포함 TS/Java1422/1422 동등·신규 미해결 필수0이다. 실제 MySQL/Flyway·인증/HTTP/브라우저·촬영 계획 생산자와 전체 AC 검증은 미실행이다.

정책 영수증은 실행 중인 계획이나 집중도/학습 지속의 증명이 아니다. 다음 구현은 같은 보정 기준에서 START/STOP을 고정하고, START 영속 저장 후 첫 tick, 즉시 카메라 중지와 원 소유자 STOP 저장 완료 대기, 불변 메타데이터 outbox/ACK, 명시적 유지 확인·수신 cutoff projection을 연결하는 것이다. 열린/미검증 계획·누락 STOP을 정상 지속 구간으로 만들지 않는다. 세션 completeFrom과 하루 종료는 별도 증거가 필요하다. 새 Bean·HTTP route·운영 scheduler/정책을 활성화하지 않았다.

2026-11-03 KST. [SPEC-007 v3 WI-02](../spec/007-student-study-capture/workitem/wi-02.md)의 촬영 생산자·사용자 선택 폴더 저장·IndexedDB 인덱스·제한된 근거 읽기·만료 정리를 구현했다. 현재 PC Chrome의 실제 저장/재열기와 합성 영상 검증까지 확인했다. 실제 하드웨어 카메라와 Vite/실제 인증·서버 연결은 남으며, 전체 10개 스펙·38개 WI의 완료를 뜻하지 않는다.




## 2026-11-04 고정 A 모델·동일 사진 분석 전달 연결

현재 student-model-intake source-v3는182파일·content SHA `d669889c4d2fd731cb2bc4346d361f4d1f72b42c74452a711127ae986fd23ccc`다. 이전 retention154 중151파일을 보존했고 workspace controller/test/UI3개만 변경했다. 신규28은 runtime/vendor18·analysis pipeline2·asset pack2·shared type/policy2·실제 전달 module조합1·명시 env/ignore/lint3이다. server/common wire/원본 모델·연구 소스는 그대로이며 `.local/student-model-intake-2026-11-04/`에 v1~v3 source/사본·각담당/독립 결과·실패 원문을 보존했다.

- 실제 기존 A는 `v15-spatial-repair` ONNX36,205,408B·SHA `f324569ed7981995c6bb3b937f8dd23223af949de2f04a690c2cd64d6d276b3c`다. MediaPipe4/옛4축 경로로 대체하지 않았다. full과 전체 높이 중앙70%너비의 두 영역을 원래 bilinear letterbox224·ImageNet 정규화로 처리하고, v11~v15 판정 체인과 nested policy를 그대로 사용한다. 원본 MJS7개는 byte-identical이며 다섯 축은 서비스에 이름으로 매핑한다.
- 서비스 provenance는 `preprocessVersion=v15-rgba-dual224-v1`, decisionPolicyHash `51fa89b10b719d5aa2286d1349ecb176004d5f8ca173d2986a2556b426528829`로 명시했다. 후자는 raw UTF8 정책 JSON의 정확한 config·전처리/crop/판정 원본7개 SHA를 포함한 hash이며 기존 서버 승인을 소급 주장하지 않는다. 서버 registry의 기본 unverified는 유지했다.
- manifest는 기존 A·runtime3의 digest/정확 크기·같은 origin 공개자산 경로·명시한 이미지/시간 한도를 검증한다. 원래 runtime의 asyncify MJS/WASM을 사용하며 plain WASM으로 대체하지 않는다. 실제 worker는 검증한 bytes의 Blob URL·WASM1thread/proxyfalse를 사용하고 같은 사진을 한 번 decode해 두 영역을 만든다. 헤더의 pixel/byte 한도·원68출력 shape/finite·자원 해제·기한/취소를 처리한다. 기본 설정이 없으면 model_unconfigured이며 native 성공을 꾸미지 않는다.
- CLI로 실제 모델/runtime4개 합63,238,171B와 manifest를 해시 기반 이름으로 로컬 public 자산에 패키징하고 재읽기/hash·Git 제외를 확인했다. manifest SHA `48c61f501e4f4e6fb4994b3f94984244bac620ea66523a997aa8fc9e7224091e`다. 값은 개발 예제로 명시했고 환경 변수·서버·브라우저·추론을 활성화하지 않았다. [개발 연결 안내](../setup/service-auth.md#학생-촬영고정-a-모델의-개발-연결).
- actual 학생 workspace의 producer를 `StudentAnalysisPipeline`에 연결했다. 원 촬영 payload를 durable queue에 먼저 기록하고 같은 Blob/hash/계정·학생·기기·세션·stream epoch를 고정해 A 결과와 독립 B 상태를 만든 뒤 analysis queue에 넣는다. 재전송/재열기 때 기존 revision1의 payload/ID/시각/TTL을 재사용하며 새 추론·중복 사진 카운트를 만들지 않는다. queue 오류는 새 촬영을 멈추고, 폴더/용량 오류는 원본 실패를 표시하면서 가능한 라벨 산출/전송을 계속한다. 이전 local-save-failed 전체정지 처리는 기존 요구와 대조해 바로잡았다.
- 최신 B1692 연구는 selectedVariant:null/noeligiblecandidate다. 이전1200 export의 숫자 parity를 최신 채택으로 바꾸지 않는다. 현재 B=null은 focus not_run/model_unavailable와 null prediction으로 전달하며 머리/시선/가시성·점수를 만들지 않는다. 향후 B 오류/불일치/내부 기한은 이미 성공한 A를 지우지 않으며 외부 processing cutoff/로그아웃/권한 전환은 새 queue를 차단한다. 단계별 기한과 전체 촬영 budget은 별도로 검증해야 한다.

현재 선택 frontend341검사·전체 서비스 TypeScript/capture-App lint·worker 포함 Vite 정적build가 통과했다. 자산 CLI15검사·실제 패키징, 과거776 raw 출력의 원판정 pure oracle·전처리5쌍 floatSHA 일치, 실제 pinned bytes+FAKE Ort4 lifecycle 시나리오를 확인했다. actual pipeline/outbox/dispatcher/cookie/common 모듈과 합성IDB/fakeHTTP를 조합한 lost analysis ACK 시험은 원payload 재사용/모델 재실행0/B 미준비·저장실패 독립을 확인했다. 이를 새 모델 추론/실사진 품질·physical DB/browser 성공으로 표시하지 않는다. 변경하지 않은 Java/common 계약 검사는 반복하지 않았다.

독립 source-v2 검사에서 V-MODEL-STOP-01(P2), stop 알림 subscriber 재진입101회가 발견됐다. runtime2파일만 고쳐 stop 재진입/반복 및 stop/destroy 중 새 prepare/analyze를 막았고 원재현이1회가 됐다. 원FAIL·diff·회귀3개와 v3를 구분해 보존했으며 독립 verifier가 source-v3 182파일/모드와 변경2파일 범위를 확인하고 같은 원재현1회·추가stop/destroy3시나리오·기존별도8경계/소스연결8항목(합20)을 통과했다. 신규 필수 지적0이며 `verification/result-v3.json`에 원FAIL과 해결 근거를 함께 보존했다. 초기 parent fake stored ref가 null인3사례도 strict 입력 검증에서 실패해 실제 wire 형태로 보완했고 제품 검증기를 완화하지 않았다. 옛 raw capacity 메시지 기대는 새 finite pipeline 오류 delivery_queue_failed로 갱신했다.

실제 브라우저의 Blob/CSP·native ORT 수치/판정·메모리/시간·기기 지속 실행, 모델 교체/복구 운영 검증·새 B 채택/방향모델 export, 인증된 근거 요청/Java저장·서버/전체 AC/최종review/PR·전체10스펙38WI는 미완료다. 원래 실제 실행 확인 대기는 유지하며 아래는 이전 source의 당시 결과다.

## 2026-11-04 촬영 준비 전 원본 자동 정리·현재 소유 경계 보완

현재 photo-retention-startup source-v2는154파일·content SHA `b94d6cd40268714fb8c0f34a150a6f2b6d32462a11c2eec5f939781c7f32e80c`다. 이전 capture-workspace151 중146파일을 보존했다. 기존 photo-store/test·workspace-controller/test·workspace UI 등5파일을 변경하고 retention-controller/test·실제모듈 조합시험3파일을 추가했다. `.local/photo-retention-startup-2026-11-04/`에 v1/v2·원문사본·실패/최종로그·부모/담당 결과를 보존한다. 서버/공통wire/모델 원본은 변경하지 않았다.

- `PhotoRetentionController`를 실제 학생 화면 effect에 연결했다. 현재 로그인·선택 학생·기기가 확인되면 촬영 준비 전에도 기존 사진 DB만 열어 최초 만료시각으로 정리한다. 화면 복귀·명시 재확인은 같은 경로를 사용한다. 촬영 설정/stream/서버 요청·카메라·폴더 선택·권한 팝업을 실행하지 않으며 정리 한 번마다 자기 index connection을 닫는다.
- 현재 권한과 async generation을 직접 다시 읽어 계정/로그인/학생/기기 변경·만료·늦은 hash/open/cleanup 결과를 차단한다. 단일 실행을 먼저 등록해 구독 재진입으로 중복 실행되지 않게 했으며 destroy가 구독/자원/늦은 응답을 정리한다. 선택된 기기 식별이 없거나 로그인 전/로그아웃/앱 종료 중이면 삭제를 보류한다. 온라인 학습/active session은 자기 원본 정리의 필수조건이 아니지만 현재 계정·기기를 확인할 수 있어야 한다.
- 연결 과정에서 기존 `cleanup`이 currentOwner를 검사하지 않는 문제를 확인해 원소유자를 고정하고 각 비동기 경계·폴더/내용읽기·index mutation·native 삭제 직전에 재확인하도록 보완했다. 외부 학생 row·권한 변경·취소에는 오류 metadata도 덧쓰지 않는다. 이미 시작한 native remove/index commit의 원소유 작업은 즉시 취소할 수 없으므로 잠금을 끝까지 유지하고 새 성공확인 없이 deleting intent로 후속 복구한다.
- 기존 화면이 exact3-field CaptureOwner에 accountId까지 넘겨 실제 저장 모듈에서 unauthorized가 되는 호환 오류도 수정했다. 현재 로그인 만료·로그인 identity·현재 기기를 event 없이 직접 재확인한다. 기존 fake store 검사에서 이 조합 오류를 발견하지 못했으므로 실제 LocalPhotoStore를 사용한 workspace 저장 회귀와 startup 정리 조합을 추가했다. 원본 expiry/hash/관리 파일만 삭제·권한 조회만 사용·근거 읽기 false 원칙은 유지한다.

core48·controller17·workspace23·실제core/retention조합2를 포함해 선택 frontend288검사, 서비스 TypeScript·capture/App lint·mounted Vite 정적build가 통과했다. 조합시험은 합성 PNG와 fake native folder/index/host를 사용해 actual 저장모듈의 원래7일 기한/만료·미만료 분리·권한 거부·변경된 파일 거부·로그인 만료 차단을 확인했다. 실제 물리폴더/브라우저/IndexedDB/카메라/HTTP는 실행하지 않았고 변경하지 않은 Java/계약 검사를 기계적으로 반복하지 않았다. 독립 verifier가 source154 내용/모드·이전146보존/예정5변경·신규3을 확인했다. 별도 실제모듈/합성환경7시나리오와 소스연결8항목(합15)이 통과했고 신규 필수 코드 지적0이다. `verification/result.json`에 원출력을 보존했으며 실제 물리삭제/전체AC/PR PASS로 확대하지 않는다.

초기 새시험의 에러필드 가정(code 대신 message), 실행종료 뒤 currentOwner 유지 가정, 7일을 진행해 로그인까지 만료시킨 뒤 삭제를 기대한 가정은 실패 원문을 남기고 실제 계약에 맞춰 수정했다. 만료사진의 정상 정리는 별도 fresh-login 실제core pipeline에서 계속 검증한다. source-v1 실패 snapshot과 source-v2의 test1차이를 구분하며 제품 실패를 숨긴 통과로 처리하지 않는다.

이 단계로 이전151의 촬영준비 전 자동정리 공백을 소스 수준에서 연결했다. 기한이 지난 원본의 실제 파일 삭제·실제기기·인증/서버 통합, classifier/analysis metadata·선택 근거 요청/응답/Java저장·전체10스펙38WI/최종review/PR은 계속 미완료다. 아래는 이전 source의 당시 기록이며 그 한계를 새 결과로 소급 변경하지 않는다.

## 2026-11-04 명시 설정 공급·실제 학생 촬영 화면 합류

현재 capture-workspace source-v1은151파일·content SHA `035bf8a81c0bffdc5cb4cd92cc42eef3be36b9e02cbf0fd6205709e5a0ba8d6e`다. 이전 delivery132 중124를 보존하고 공통export·설정3·기존metadata filter/advice와 해당시험2 등8파일을 변경했다. 신규19는 settings wire6·실제server5·UI6·App mount1·offline boundary test1이다. `.local/capture-workspace-2026-11-04/`에 원문사본·파일/모드/해시·각담당 결과·integration 원로그를 보존했다.

- 실제 `POST /api/observations/capture-settings`는 로그인 세션·현재 학생/기기 권한을 같은 transaction에서 확인한다. Registry는 명시한 학습관 설정만 반환하고 미설정은 unavailable이다. 시계 한도는 실제 서버 clock/intake 정책에서 산출하며 registry에서 덮어쓰지 않는다. 기존 metadata body 한도·deadline·공유 executor·오류 advice를 사용한다.
- 운영 설정은 `RHV_CAPTURE_SETTINGS_REGISTRY_JSON` 필수이며 숨은 fallback이 없다. local/test의 합성 `facility` 한 곳에만 촬영간격·해상도·원본7일·용량·metadata TTL/retry/lease 등을 명시했다. 해당 수치는 연구/시험 예제이고 다른 학습관·운영으로 자동 채택하지 않는다.
- Vite App에 `StudentCaptureWorkspace`를 실제 mount했다. 현재 auth/study host와 실제 설정 transport·stream/clock coordinator·camera/producer·선택폴더/사진index·metadata outbox/dispatcher를 조합한다. 폴더/카메라 권한·촬영은 명시 버튼에서만 요청한다. 계정/기기/세션 전환·오프라인/숨김·늦은 setup/permission/응답을 fence하고 부분 초기화 실패도 반환된 자원별로 정리한다.
- owner tuple의 SHA로 사진/전송 DB를 분리하며 사진 경로/handle/bytes는 자동 전송하지 않는다. 현재 capture metadata만 전송하며 classifier 연결은 준비 중으로 표시한다. 근거사진 읽기는 인증 요청 채널이 연결되기 전까지 거부한다. 선택폴더 실제 free space는 알 수 없으므로 null이며 예제 minFree0은 reserve 검사를 명시적으로 끈 값이다.
- **자동 정리의 남은 제한:** 현재 화면 생성만으로 IDB를 열거나 정리하지 않는다. 사용자가 촬영 준비를 한 뒤 초기 정리·준비된 화면 복귀/실행 중 정리를 수행한다. 재접속 후 촬영 준비를 누르지 않아도 실행될 안전한 자동 정리는 후속이다. 앱이 닫힌 동안 삭제한다고 주장하지 않는다.

실제 TS golden1,671건을 두 번 동일 생성하고 Java 전건 일치·계약155·Java main89/test58 직접컴파일·offline26메서드·frontend선택255·service type/lint·새화면을 포함한 Vite 정적build가 통과했다. settings/UI 신규26검사는 fake runtime/DOM/permission을 사용하며 기존 module들도 실제 네트워크·디스크 성공으로 간주하지 않는다. 권한 조회의 rejected Promise·부분 factory/subscription 실패를 합류 검토에서 보완했다. 실제 Security/MySQL/HTTP7시나리오는 작성/컴파일만 했고 새브라우저/카메라/폴더/physicalIDB는 실행하지 않았다. 독립 verifier가 source151/모드·이전124보존·예정8변경·신규19를 확인했다. 별도 UI10시나리오와 통합소스8확인(합18)이 통과했고 신규 필수 코드 지적0이다. `verification/result.json`에 명령/원출력을 보존했으며 actual환경/전체AC/PR PASS와 구분한다.

다음은 자동 시작 정리·A/B classifier와 분석metadata 연결·선택 근거사진 요청/응답/실제Java저장·실제환경 검증이다. 원래 실행 확인 대기는 유지하며 전체10스펙38WI/전체AC/최종review/PR·배포 완료로 표시하지 않는다. 아래는 각각 당시 source의 이전 근거다.

## 2026-11-04 시계 준비 조율·영속 metadata 대기열

현재 delivery source-v1은132파일·content SHA `f2748ff599e71e78667964a6468dcdb31a7ad96ee7a0a36d5a9f2562246c8043`다. 이전 producer123 중122파일을 보존했고 transport1파일에서 기존 JSON snapshot·ACK 내용 대조를 순수 공용 함수로 추출했다. 신규9파일은 공유 DTO·protocol2·store/검사fixture3·dispatcher2·조합시험1이다. `.local/student-delivery-2026-11-04/`의 source-v1/사본/범위 감사/결과와 원로그에 보존한다.

- `CaptureProtocolController`는 현재 계정/학생·기기·writer·권한 epoch를 고정해 실제 stream→probe→commit transport를 조율한다. 응답이 불명확하면 원 ID/본문/c0·m0/c1·m1/nonce를 보존해 같은 요청을 재확인한다. terminal·usable=false 응답은 그 시도의 ACK로 끝내고 새 준비와 구분한다. 로컬 wall 시각을 서버 UTC로 간주하지 않고 최초 전송 mono와 서버 validUntil/observedAt의 차이로 보수적 만료를 계산한다. 공개 snapshot에는 nonce/원 request를 내보내지 않는다.
- 별도 IndexedDB `DeliveryStore`가 사진/폴더 handle 없이 metadata와 분석 라벨을 저장한다. 원 owner/본문·최초 created/expiry·UTF8 payload byte 수는 불변이며 같은 key/내용 재등록은 원 항목을 반환한다. 한 readwrite transaction에서 전체 quota·enqueue·lease/revision CAS를 처리한다. 만료는 전송 확인 창이 끝났다는 뜻이며 서버 미저장/rollback을 증명하지 않는다.
- `DeliveryDispatcher`는 한 소유자의 자료만 하나씩 전송한다. lease가 유효한 항목을 훔치지 않고 unknown 응답은 원 본문으로 재시도한다. 전체 원내용/HTTP/alias ACK를 다시 검사해 기록하며, auth/기기/CSRF 실패는 같은 epoch에서 멈추고 새 권한 확인을 요구한다. 영구 충돌은 새 ID로 회피하지 않는다. 오래된 acknowledged만 설정 기한 뒤 정리하며 queued/failed/expired를 사진 정리와 함께 지우지 않는다.
- metadata TTL·재시도·용량·lease·ACK 보관 값은 모두 필수 설정이다. 원본7일 정책에서 추론하거나 운영 기본값으로 채택하지 않았다. maxPayloadBytes는 원본 JSON payload의 UTF8 예산이며 네이티브 IndexedDB 전체 디스크 사용량 수치가 아니다. 상태 카운트 queued는 대기+진행 중인 미확인 자료를 뜻한다.
- 계정/epoch 전환 뒤 새 전송·새 settle 호출과 새 사용자 화면의 ACK 반영을 막는다. 이미 정당하게 시작한 local settle transaction은 원 owner/key/revision에만 authentic receipt를 commit할 수 있다. auth UI 전환과 이미 commit 중인 IndexedDB를 원자적으로 취소한다고 주장하지 않는다.

protocol17·store 합성IDB17·dispatcher20·조합pipeline2를 포함한 선택 frontend229검사, 실제 service TypeScript/lint가 통과했다. 조합은 실제 client modules에 합성IDB와 fake HTTP를 사용해 lost commit의 원요청 재확인, metadata 저장 뒤 응답 유실→대기열 재열기→같은 본문의 duplicate ACK를 확인했다. prototype subscriber 재진입 결함은 자체 재현 후 owner를 publish 전에 바꾸도록 고치고 원실패 로그를 보존했다. 별도 실제 IDB/서버/브라우저/카메라/디스크/네트워크는 실행하지 않았다.

독립 verifier가 source132/모드·이전122보존·transport helper추출만 변경을 확인했다. 별도12 delivery 시나리오와4 commit-event 경계(합16)가 통과했고 신규 필수 지적0이다. 원commit/nonce/m1 재확인·최초send TTL·두 IDB handle lease/CAS·전체 ACK/만료후 ACK·ACK만 정리·권한전환/닫기/oncomplete/rollback을 합성환경에서 확인했다. 실제 browser/영속/권한/네트워크·전체WI/PR PASS는 아니다. 근거는 verification/result.json이다. 다음은 명시 설정을 공급할 실제 policy provider와 Vite 학생 capture UI mount, A/B classifier 합류·실제 환경 검증이다. 이 단계에서도 raw photo store/인덱스/7일 정리·camera/clock 원문은 그대로이며 이전 정적 Vite build를 새 화면 실행의 증거로 재사용하지 않는다. 전체10스펙38WI/최종review/PR 미완료·원래 실제 실행 확인 대기를 유지한다.

## 2026-11-04 서비스 작업 공간 인수·촬영 순간 시계 연결

현재 구현은 `.local/worktrees/observation-intake`에 합류한 producer source-v1 123파일·content SHA `36788900fb8508b820f8f24eb6482fc9a18a873a6dd742ae9b4e527c65cde793`다. server intake source-v9 100 중99파일은 그대로이며 index에 기존 evidence 계약 export만 추가했다. 원 capture source-v3 22파일도 별도 작업 공간에서 모두 보존했다. 기존 core14/evidence계약2를 확인해 가져왔고 그16개 중 store/index/정리/정책 등을 포함한11개는 원문 그대로다. types와 camera/scheduler·시험5개만 인수 후 변경했다. 사본/해시/명령은 `.local/student-producer-2026-11-04/`에 있다.

- `CaptureTimeSource`는 서버의 원 profile과 probe 수신 monotonic 값·generation·stream을 대조한다. UTC 추정과 원 오차+drift+명시 frame budget/반올림·보수적 부동소수점 예산을 계산한다. profile이 없거나 만료/오차 상한 초과이면 raw wall 시각과 null sync/U를 반환하고 신뢰를 꾸미지 않는다. 시계 단절은 generation을 새로 만들고 원 profile/과거 reading은 바꾸지 않는다. 다른 stream/이전m1/같은m1의 다른profile로 덮어쓰지 않는다.
- 카메라는 draw 직전 reading을 한 번 고정한다. 동기 draw가 예산을 넘거나 monotonic이 역행하면 원 capturedAt/generation을 유지하고 sync/U만 null로 낮춘다. 인코딩·해시·저장 도중 설치한 새 profile이나 reset으로 사진을 다시 각인하지 않는다. scheduler는 frame/Blob/reading을 hash 전에 고정하고 capture.clockSyncId/U를 그 표본에서만 가져온다.
- 로컬 photoStore에는 여전히 timeTrust=unverified로 저장한다. 클라이언트 추정·서버 assessment·물리 카메라 위치의 의미를 구분하며 원본7일 보관·최초 저장시각/내용해시·삭제/전송 경쟁 코드는 변경하지 않았다. 같은 원본이 후속 두 모델에 전달되는 경로와 실제 classifier adapter 연결은 별도 필수다.
- 실제 CookieJsonClient/common wire를 사용한 transport는 stream/probe/commit/capture/analysis 경로의 cookie/CSRF·원 ID/내용/학생·기기/상태를 대조한다. analysis duplicate만 원 canonical ID의 alias ACK를 허용한다. clock invalid_measurement400 같은 nonce 소비 terminal 결과도 정확히 처리한다. 타임아웃은 성공/rollback으로 꾸미지 않고 사진 bytes·로컬 경로를 전송하지 않는다.

새 clock16검사에는 별도 BigInt decimal 최소오차45사례 대조를 포함한다. camera/scheduler50·transport14·실제 모듈 조합 pipeline2가 통과했다. parent가 선택한 capture/transport/shared/study 전체173검사·계약150검사·Vite service typecheck/영역lint·정적 build를 확인했다. pipeline은 실제 모듈과 fake video/canvas/store/fetch를 조합한 검사다. 처음의 처리 finally 이전 timer 해제 기대와 잘못된 Vite bin 경로는 실패 로그를 보존하고 수정했다.

**Vite 정적 build는 기존 App을 빌드한 결과이며 새 capture UI가 mount됐다는 뜻은 아니다.** 서비스 typecheck에 새 core를 명시해 검사했지만 실제 카메라/폴더/서버 시계 동기화·cookie/HTTP·로그인 연결은 실행하지 않았다. 독립 verifier도 source123/모드·server99/index1·원 capture22/복사11보존을 확인했다. 별도 순수346 assertion(정확 decimal 시계168조합·전체 ACK 내용 변형8·취소 후 응답 포함)과 camera/scheduler50회귀가 통과했고 신규 필수 지적0이다. 이는 actual camera/network/disk·전체WI/PR PASS가 아닌 오프라인 부분 확인이다. 근거는 verification/result.json이다. 새 origin/폴더 권한을 요청하거나 기존 실행 확인 대기를 우회하지 않았다. 아래 Chrome/폴더 결과는 예전 source-v3의 당시 결과다.

남은 연결은 authority-bound stream/probe/commit coordinator·사진 인덱스와 분리한 durable metadata/analysis outbox·Vite capture UI·A/B 모델 pipeline이다. 사진 인덱스나7일 보관을 전송 대기열로 대신 쓰지 않으며 운영 retry/TTL 값을 임의 확정하지 않는다. 실제 환경/전체 WI·최종review/PR·전체10스펙38WI는 미완료다.

## 구현한 동작

- 서버가 확인한 active 학습 세션에서만 촬영을 시작하고 학생·기기·세션·revision을 사진에 고정한다. 동일 학생의 중복 탭 촬영은 Web Locks로 막는다.
- 명시한 간격 정책을 적용한다. 과부하·잠금·늦은 실행은 건너뜀으로 기록하고 밀린 사진을 한꺼번에 생성하지 않는다. 실제로 촬영한 원본 Blob 하나를 저장하고, 후속 두 모델이 사용할 공통 입력으로 전달한다. 두 모델의 실제 연결은 WI-03에 남는다.
- 선택한 폴더에 파일 쓰기/닫기/내용 해시/인덱스 저장을 확인한 뒤 stored로 표시한다. 파일명·폴더 handle은 기기에만 두고 서버용 참조에는 식별자/해시/상태를 담는다.
- 촬영시각이 검증되지 않았으면 기기의 최초 저장 기준 시각으로 7일을 계산한다. 재시도·권한 복구·서버의 시각 신뢰 재평가로 기존 만료 시각을 연장하지 않는다.
- 만료 파일은 앱 시작/복귀·주기 정리에서 처리한다. 앱이 등록한 파일만 검사하고, 내용이 바뀐 파일은 충돌로 보존한다. 기기 원본 삭제가 라벨·서버 근거를 연쇄 삭제하지 않는다.
- 근거 읽기는 현재 학생/기기와 서버 요청의 정확한 capture/evidence/hash/형식/크기·기한을 대조한다. 읽는 동안 잠금과 제한된 전송 유예를 적용한다. 실제 인증된 요청 전달은 후속 WI에서 연결한다.
- 저장 공간·권한 실패는 분석 실패나 빈자리로 바꾸지 않는다. 선택 폴더의 실제 디스크 여유를 알 수 없는 경우에도 확인 성공으로 표시하지 않는다.

## 검증과 수정

| 검증 | 관찰 결과 | 한계 |
| --- | --- | --- |
| source-v3 자체 검사 | 107개 PASS | scheduler19·camera23·locks7·index15·store36·maintenance3·panel4 |
| source-v3 전체 workspace | 416개 PASS, exit0 | harness31·contracts106·backend58·frontend221; 프론트 lint/typecheck/build 새 실행, 변경 없는 영역 캐시 사용. 기존 실행 골격 검사 |
| Chrome 실제 폴더/IndexedDB | 합성 JPEG 저장·정확한 근거 읽기·잘못된 해시 거부·인덱스 재열기·페이지 새로고침 후 handle 복구 PASS | 사용자가 승인한 전용 테스트 폴더만 사용 |
| Chrome 두 탭 | 첫 탭 잠금 동안 두 번째 탭 실패, 해제 후 획득 PASS | 실제 Web Locks |
| Chrome 합성 MediaStream | 실제 video/canvas JPEG 인코딩·트랙 해제 PASS | 실제 하드웨어 카메라 허용/거부 검증은 아님 |
| source-v3 독립 검증 | 자체 범위107개·추가13개 모두 PASS | V01·V08·V12 기대값 유지·해결 확인, scoped lint/프론트 tsc PASS |
| source-v3 독립 리뷰 | PASS_LOCAL_SCOPE·필수 코드 지적0 | 추가 경계2개 PASS, 모델 연결 범위를 명확하게 표현하도록 문서 수정 확인 |
| V01 자체 수정 검사 | store36개 PASS | deleting 상태에서도 파일 충돌 실패를 영속하고, 재실행/원래 바이트 복원 후 자동 삭제를 계속 차단 |

source-v1은 자체98/전체407 PASS였지만 독립13개 중3개가 실패했다. V08 카메라 트랙 종료 후 촬영 중/준비됨 표시가 남는 오류는 카메라 상태 구독과 영구 중단 사유 분리로 수정했다. V12 설정 변경 후 준비 상태가 남는 오류는 실행 객체 교체 시 초기화하고 같은 값의 설정/콜백 교체 때 불필요하게 재생성하지 않도록 수정했다. 실제 카메라 상태 조회 없이 준비됨으로 처리하던 임시 호환 fallback은 v3에서 제거했다. verifier는 원래 기대값을 유지하고 필수 공개 API만 검사용 stub에 추가해 재검증했다. 초기 실패와 stub 변경 전 원문은 별도로 보존한다.

첫 전체 검사는 sandbox의 HTTP listen EPERM으로 중단됐다. scoped escalation으로 재실행한 `workspace-check-v1-escalated.log`가 exit0/407 PASS이며 첫 실패 로그도 보존한다. V01의 첫 직접 실행은 TypeScript strip-only 옵션 오류로 테스트를 시작하지 못했다. 프로젝트와 같은 `--experimental-transform-types`로 실행해 36개 PASS를 확인했다.

## 근거와 인수인계

- 코드: `.local/worktrees/student-study-capture/`, branch `codex/student-study-capture`. 기존 로컬 HEAD `5509ce8d530b4aab514476c872c44d79c54d346f` 위 미커밋 산출물이며 원격 base fetch/PR/게시는 수행하지 않았다.
- 근거: `.local/student-study-capture-2026-11-03/`. 선행 WI-01 source-v2 22파일과 근거 계약 2파일의 해시, baseline, source-v1/v2/v3 사본/해시, 실패/성공 로그를 보존한다. source/문서 범위 밖 기존520파일이 그대로임을 확인했다.
- 최종 source-v3 manifest 22파일 SHA-256: `624038addb94ac9daa9161c0a4eb385bb0592da502c9628ae73c61739c749c64`. source-v1/v2 원문도 보존한다. v3 전체 검사 로그는 `workspace-check-v3.log`다.
- Chrome: `browser/result.json`, `verified.jpg`, native/reload/cross-tab 결과. 합성 JPEG 3,733 bytes의 SHA-256은 `032674e5fee2962465be4823c432f92c98bcca59065b20b540919af68aca38b3`. verifier도 독립 재계산했다.
- 사용자 승인 폴더는 `.local/student-study-capture-2026-11-03/browser/test-folder` 하나다. 임시 테스트 route는 근거 폴더에 보존 후 제거했고 소유 브라우저 탭/서버는 종료했다.
- 독립 검증 초기 결과는 `verification/source-v1-report.md`, 최종 v3 판정은 `verification/report.md`와 `summary.json`에 기록한다. 독립 reviewer의 최종 로컬 리뷰는 `review/report-v3.md`와 `summary-v3.json`에 PASS_LOCAL_SCOPE로 기록했다. 필수 코드 지적0이며 실제 환경/PR 조건은 유지한다.

## 확정한 후속 개발 기준

사용자 답변에 따라 [ADR-0007](../adr/0007-service-stack-and-account-auth.md)에 React·TypeScript·Vite / Java·Spring Boot·Gradle / MySQL / Docker·Flyway·Testcontainers·Playwright·GitHub Actions를 기록했다. 별도 계정의 최초 로그인은 학습관 발급 아이디·비밀번호이며, 인증 구현은 Spring Security와 Spring Session JDBC로 선정했다. 서버 근거 사진은 첫 저장부터 7일 보관 후 삭제하고 참조 추가/재전송으로 연장하지 않는다.

프로젝트 내부 Temurin 21.0.13+9와 Gradle 9.8.2 공식 배포본의 SHA-256을 대조하고 각각 버전 명령을 실행했다. Docker 엔진은 29.7.2로 응답했다. 이 환경 준비는 Spring Boot·MySQL 제품 구현/테스트 완료가 아니다.

## 남은 범위

실제 하드웨어 카메라 허용/거부·장치 변경, 실제 폴더의 만료 삭제/수동 삭제·이동/권한 회수/용량 부족 검증, Vite 화면·실제 인증/세션/관찰 전송·두 모델 연결은 남는다. File System Access는 외부 편집기와의 원자적 조건부 삭제를 제공하지 않으므로 동일 출처 탭 잠금만으로 외부 파일 변경까지 완전히 잠갔다고 주장하지 않는다. 운영 촬영 간격·용량·전송 유예값·대상 학생 기기·현장 검증도 후속 범위다.
