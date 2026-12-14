# 선택 근거 사진 요청·저장 구현 결과

## 2026-11-04 보고서 내부 job의 실제 선정·요청 연결

후속 source254에서 `JobEvidenceService`와 job 전용 저장소 경계를 추가했다. 저장된 report/work/resolution/intent 전체와 현재 job·시설·운영일·정책 hash를 대조한 뒤 기존 acquisition kernel에 연결한다. 같은 intent 재시도는 한 요청을 사용하며, 기존 사진 재사용으로 최초 저장+7일을 연장하지 않는다. Job은 학생 로컬 참조나 새 파일 receipt를 만들 수 없다. 현재 세션/기기 업로드 경계는 유지한다.

main125/test83 직접 컴파일·기존 보고서/interactive 근거/새 job 조합의 순수·scripted JDBC 165검사 PASS, 독립22/22 PASS·동일 원 FAIL 해결·신규 미해결 필수0이다. 소스/근거는 `.local/report-input-2026-11-04/`, 상세 변경·실제 입력 이력의 공백은 [보고서 발행 결과](report-publication-results.md)에 기록했다. 운영 provider 등록·HTTP/학생 응답·실제 DB/브라우저 검증은 미완료이며 자동 활성화하지 않았다.

## 2026-11-04 현재 세션·MySQL 저장·binary 입장 경계 소스 연결

현재 합류 source-v2는 210파일 SHA `f8929cd72222acd627aae2fe15002f0682995d8847a843644ddc21b6ad0bf3cc`다. 이전 근거 source195 중193파일을 보존하고 kernel/시험2파일을 수정했으며 15파일을 추가했다. SPEC-008 v3 WI-01 구현 범위 안의 실제 Java 어댑터 소스이며 새 운영 정책·스펙 승인·배포는 아니다.

- `MysqlEvidenceRepository`와 V11: 각 metadata 단계가 현재 SessionBoundTransactions의 동일 쓰기 트랜잭션·DataSource/holder/connection/thread 안에서 실행된다. intake revision→evidence mutex→행 순서를 잠그고, 귀속·관계형 열/JSON·원보관시각/요청TTL·같은사진/asset의 유일성·append-only 사용참조를 검사한다. SQL에 사진 bytes/경로를 넣거나 사진7일을 metadata TTL로 적용하지 않는다.
- `SessionEvidenceService`: 실제 세션·기기증명·canonical capture reader를 연결하는 생성자를 제공한다. 파일 I/O는 트랜잭션 밖에 두고, metadata 단계마다 현재 로그인·기기·귀속·선정 및 commit 직전 검증을 수행한다. 이전에 회수된 보고서 참조가 새로 선정된 revision의 같은사진 재사용을 막지 않는다. 인증401·권한/기기403을 저장소503으로 바꾸지 않는다.
- binary 경계: 실제 SecurityContext principal·현재 HttpSession·중복을 거부하는 device cookie·레코드 식별 header를 파싱해 서버 사전검증을 한다. 명시된 동시성/시간/최대bytes와 요청의 MIME/정확bytes를 nonblocking stream에 적용하고 사전검증·본문 수집·저장 전후를 구분한다. timeout은 재시도 가능한503, 실제 요청 만료는410이다. 공개 path/base64/임의 업로드와 사진 상시 전송을 추가하지 않았다.

실제 main104/test68 전체를 cached JDK21/JAR로 직접 컴파일했다. 새로운 오프라인55개(행codec/scriptedJDBC22·권한facade17·collector10·실제요청parser/facade/kernel조합6)가 통과했다. MySQL/Testcontainers5개 시험은 작성·컴파일만 했으며 실행하지 않았다. 초기expectedHash 매핑 제품오류 및 시험fixture 오류를 고친 원실패/재검증 로그를 `.local/evidence-service-2026-11-04/`에 보존했다. 독립 부분검증에서 아래 MIME 결함을 찾아 source-v2로 수정했으며 같은 원재현 해결을 확인했다.

독립 source-v1 검사에서 V-EVIDENCE-MIME-01이 재현됐다. 사전검증과 본문 수집 후 허용 형식을 PNG에서 JPEG-only로 바꿔도 신규PNG파일이 저장됐다. source-v2는 새 blob쓰기 전에 현재 MIME허용목록을 검사한다. kernel회귀1·실제요청parser/collector/facade조합회귀1을 추가해 정책복원 후 같은요청 재시도도 확인했다. source-v1 대비 제품1/시험2파일만 변경했고 원FAIL과v1/v2사본을 보존했다. 수정 후 actualmain104/test68 새 컴파일·실제JUnit134(wire4/파일23/kernel49/파일조합2/codec15/JDBC7/facade17/collector10/요청조합7)가 통과했다. 실제DB/HTTP/학생기기 시험으로 확대하지 않는다.

실제 보고서/관리사유 선정 ledger와 공급자, 정책/저장소 운영설정, 실제 로그인·MySQL/Flyway/HTTP·학생전송은 미검증이다. `EvidenceSelectionAuthority`는 내부 port일 뿐 실제 선정기록이 아니며 permissive 기본값이 없다. 서비스·binary filter·HTTP adapter는 자동 Bean/route로 등록하지 않아 CSRF/권한 제공자가 없는 endpoint가 생기지 않는다. 향후 filter는 반드시 인증/CSRF 뒤에 명시 등록하고 실제Servlet container/보안 동작을 검증해야 한다. 이번에는 Gradle/Docker/DB/SQL/서버/socket/네트워크/브라우저/nativeML을 실행하지 않았다. 전체WI/10스펙38WI·최종review/PR은 미완료다.

2026-11-03 KST. [SPEC-008 v3 WI-01](../spec/008-observation-delivery-and-evidence/workitem/wi-01.md)의 선택 사진 요청·권한 확인·비공개 파일 저장·저장 확인 응답·열람을 로컬 구현했다. source-v1 독립 검증에서 C01 보관시각 계약 누락을 발견해 source-v2로 수정했다. 이후 R1/R2를 source-v3에서, 비동기 권한조회 중 기한 만료 R3를 source-v4에서 수정했다. v4 자체·전체 검사와 독립 검증·최종 로컬 리뷰를 통과했다. 실제 학생 기기 연결·운영 제공자 채택·서비스 전체 완료는 아니다.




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

## 2026-11-04 영속 metadata/analysis 대기열 연결

[SPEC-008 v3 WI-02](../spec/008-observation-delivery-and-evidence/workitem/wi-02.md)의 실제 IndexedDB outbox·순차 dispatcher와 학생 stream/clock coordinator를 source-v1 132파일 SHA `f2748ff599e71e78667964a6468dcdb31a7ad96ee7a0a36d5a9f2562246c8043`로 고정했다. 사진 인덱스와 별도 DB에 원 ID/본문/소유·최초 expiry를 보존하고 quota·lease CAS·전체 ACK 대조를 연결했다. ACK만 명시 기한 뒤 정리하며 미확인/실패/만료 자료를 몰래 삭제하지 않는다. [학생 결과](student-study-capture-results.md)의 현재 절과 `.local/student-delivery-2026-11-04/` 근거를 참조한다.

선택229회귀·service 타입/lint·실제 client module+합성 IDB/fake HTTP의 응답유실/재열기/중복ACK 조합2가 통과했다. 독립 source132/이전122보존·별도16경계 확인·신규필수0이며 physical IndexedDB·실제서버/권한·browser/disk는 미실행이다. 이미 시작한 원소유자 local ACK commit과 새 owner 화면/추가전송 차단은 구분한다. 운영 TTL/재시도/용량은 필수설정·미확정이며 사진7일 정책을 적용하지 않는다. policy provider·capture UI·classifier·선택사진 응답/실제Java저장·전체AC/최종review/PR은 남는다.

## 2026-11-04 학생 metadata 전송 adapter 합류

[SPEC-008 v3 WI-02](../spec/008-observation-delivery-and-evidence/workitem/wi-02.md)의 로컬 전송 adapter 구현을 착수했다. 기존 evidence 계약2파일을 원 source-v4와 동일한 SHA로 수신/학생 작업 공간에 인수했다. 새 cookie/CSRF transport는 metadata stream/clock/capture/analysis의 stage·상태·학생/기기·전체 원내용/alias ACK를 검증하고 임의 사진 업로드를 제공하지 않는다. producer source-v1 123파일과 [학생 촬영 결과](student-study-capture-results.md)의 현재 부분을 참조한다.

transport fakefetch14·clock/camera/storage/host 등 선택173·계약150·TypeScript/lint·정적 Vite build가 통과했다. durable metadata/analysis outbox·protocol coordinator·선택 근거 실제기기 응답/서버 storage ACK/Java 저장 연결·전체 장애 시험은 남는다. 기존 실제 실행 확인은 대기 중이며 새 실제 HTTP/디스크/브라우저를 실행하지 않았다. 독립 부분검증은 source123 보존·순수346 assertion/카메라·scheduler50 통과·신규필수0이며 실제전달/전체WI/PR 승인은 아니다. 아래 파일/SQLite/HTTP 결과는 이전 WI-01의 당시 결과로 구분한다.

## 구현 범위

구현은 최초 checkout의 `.local/worktrees/evidence-acquisition`, `codex/evidence-acquisition` 브랜치에 있다. 선행 관찰 수신 source-v3와 identity 계약을 소비하며 기존 모델 가중치를 변경하지 않았다.

- 공통 계약: `LocalEvidenceRef`, `EvidenceFetchRequest`, `EvidenceAsset`, `LocalCleanupRecord`, 선택 요청과 저장 ACK. 촬영·학생·기기·해시·대상 보고 revision/episode를 묶고 경로·URL·인증값을 받지 않는다.
- 서비스: 현재 계정/등록기기·촬영 귀속·실제 선정 대상 확인 port를 거쳐 특정 사진만 요청한다. 학생 메타데이터 등록은 사진 업로드를 실행하지 않는다. 요청 재시도는 기한을 늘리지 않고, 교사 DTO/임의 jobId를 권한 증거로 쓰지 않는다.
- 비공개 파일 adapter: 선언/실제 크기·SHA-256·MIME 컨테이너 검증, 임시 파일 동기화·덮어쓰기 없는 설치·디렉터리 동기화 뒤 저장 성공을 반환한다. 기존 손상 파일과 symlink는 거부한다. 형식 검사는 픽셀 디코딩 검증이 아니다.
- 로컬 SQLite adapter: Node 24 내장 SQLite, 버전 관리 schema·prepared statements·직렬 transaction·FULL 동기화로 요청/자산을 영속 저장한다. DB 재개방·롤백·독립 worker 경쟁을 검사했다. 운영 DB 선정이나 실제 명부 저장소 구현으로 간주하지 않는다.
- HTTP adapter: 메타데이터 등록·교사 선정 요청·기기 poll·선택 이미지 업로드·권한 열람을 실제 localhost에서 연결했다. 명시적으로 연결하기 전에는 기존 health 서버에 활성화되지 않는다. Bearer 검증은 주입된 인증 제공자의 책임이며 공개 job 생성 경로는 없다.

저장 ACK는 파일과 자산 metadata가 모두 저장된 이후에만 반환한다. 파일 저장 뒤 metadata 저장에 실패하면 성공 ACK가 없고 재시도에서 같은 파일을 재사용한다. 업로드 중 기기 권한 해제·요청 만료는 완료 처리를 막는다. 이미 확보한 자산은 새로운 보고 revision에서 재사용하되 서버 보관 기한은 연장하지 않는다. 확보 전에 여러 revision이 같은 사진을 선정하면 poll에서 한 사진 요청만 보내고, 저장 후 다른 선정 요청은 같은 자산에 연결한다. 두 번째 요청이 이미 기기 대기열에 있어도 서버 자산이 확보됐으면 업로드 body를 다시 소비하지 않는다. 실제 기기 대기열/동시 탭 조율은 후속 WI-02와 연결한다. 교사 열람은 파일 읽기 전후 권한을 재검사하며 영구 공개 URL이나 기기/서버 경로를 응답하지 않는다.

학생 원본은 고정된 보관시작 시각+7일 정책과 일치하는 metadata만 받는다. 촬영 시각이 미검증/격리 상태면 기기 저장시각 기준과 사유를 기록하고, 시각 신뢰도는 원래 값으로 보존한다. 미래 capturedAt가 사진 귀속 오류나 서버 보관 연장으로 이어지지 않게 했다. 실제 기기 폴더의 파일 삭제는 후속 WI-02/학생 촬영 기능이며 이번에 실행하지 않았다. 서버 사진 보관 기간은 별도 필수 설정으로 받고 운영 기본값을 만들지 않았다. 파일 저장 후 권한 해제·만료로 자산 등록에 이르지 못한 파일은 요청 식별자로 추적할 수 있으나 운영 만료 정리 작업은 후속 범위다.

## 검증 근거

| 검사 | 결과 | 범위 |
| --- | --- | --- |
| 공통 계약 | 15/15 PASS | 상태·귀속·시간·경로/권한값 거부 |
| 파일 저장소 | 26/26 PASS | 실제 디스크, 동시 중복, 손상, symlink, 부분 쓰기·fsync·설치 실패 |
| SQLite | 15/15 PASS | 실제 DB 재개방·롤백·분리·오염·schema migration·worker 3개 경쟁 |
| 서비스 | 33/33 PASS | 실제 파일/DB와 fixture 권한·선정 port, 재시도/만료/권한 변경·재시작 |
| HTTP | 3/3 PASS | 실제 localhost 요청→업로드→교사 사진 읽기, 가짜 역할/임의경로/중복scope 거부 |
| 전체 pnpm check | PASS, exit0 | 하네스31·계약99·backend99·frontend80 =309, lint/typecheck/build; 일부 캐시 사용 |
| 독립 verifier v1 | 84 PASS / 1 FAIL | C01: 저장시각 기준의 보관 fallback을 표현/소비하지 못함 |
| 독립 verifier v2 | 99/99 PASS | C01 해결 확인·source13/선행10 보존 |
| 독립 verifier v3 | 49/49 PASS | R1/R2 해결 확인·C01 회귀 없음 |
| 독립 verifier v4 | 69/69 PASS | R3 해결·C01/R1/R2 회귀·중복선정/만료·실제 HTTP, 필수 지적0 |
| 독립 reviewer v2 | 필수 수정 2건 | R1 정확한 captureId 대조 누락, R2 파일 읽기 중 삭제된 자산을 이전 상태로 ACK |
| 독립 reviewer v3 | R1/R2 해결, R3 필수 수정 | 권한조회가 만료시각을 넘을 때 네 경로가 이전 시각을 사용 |
| 독립 reviewer v4 | PASS, 필수 지적0 | 원래 R1/R2/R3 재현6개 기대값 변경 없이 직접 통과, source13/선행10 보존 |

첫 서비스 검사에서는 macOS 임시 경로의 symlink 별칭을 그대로 사용한 fixture와, 엄격한 binding 인자에 전체 로컬 DTO를 전달한 연결 오류가 드러났다. fixture 경로를 realpath로 바꾸고 서비스의 binding 전달을 수정한 후 통과했다. 소유한 파일의 권한/경로 검증을 완화하지 않았다. 중간 ESLint import 누락과 contracts build 순서 오류도 수정했다.

재현은 bundled Node v24.22.1·pnpm11.19.0을 사용한다. 기존 설치의 enableGlobalVirtualStore 설정 차이 경고는 보존했으며 의존성 설치·lockfile 변경은 없다. localhost HTTP를 위해 좁은 sandbox 확장만 사용했고 외부 학생 자료 전송·배포는 하지 않았다.

```sh
env PATH="$PWD/.local/toolchain/bin:/Users/kjyook/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/bin:$PATH" pnpm_config_verify_deps_before_run=warn pnpm check
```

## 인수인계와 미완료

근거는 `.local/evidence-acquisition-2026-11-03/`의 source-v1/v2/v3/v4 13파일 사본/해시·자체 검사·HTTP·전체 검사 로그·독립 검증에 보존한다. C01 수정은 7파일, R1/R2와 R3 수정은 서비스/테스트 2파일만 변경했다. 선행 관찰/집계의 시각 품질 기준은 변경하지 않았다. 로컬 출발 HEAD는 `5509ce8d530b4aab514476c872c44d79c54d346f`이며 원격 exact-base 검증·커밋·push·PR은 미수행이다.

로컬 WI는 reviewing으로 기록하며 PR 미게시와 실제 연결 제한을 유지한다. 실제 인증/기기 등록/촬영 귀속/선정 보고 조회 제공자는 fixture로 검증했다. 실제 학생 카메라·폴더·기기 응답, 7일 삭제, 발행 모듈과 실제 선정 저장소의 연결, 교사 화면, 운영 서버 보관/정리, 전체 서비스와 현장 품질 검증은 남는다. 이번 결과로 전체 목표10스펙/38WI를 축소하거나 완료로 표시하지 않는다.

검증 v4의 기존 metadata 손상 두 사례는 여전히 성공 ACK를 차단한다. 자산 결박을 더 일찍 검사하면서 오류가 일반 저장소 실패에서 `conflict/asset_metadata_conflict`로 구체화됐다. 독립 검증자는 원래 실패 로그를 보존하고 성공 차단·파일 쓰기 횟수·경로 비노출 기대값은 유지했으며, reviewer가 이 분류 변경을 확인했다.

## 2026-11-04 Java 근거 계약·요청·비공개 파일 기반

[SPEC-008 v3 WI-01](../spec/008-observation-delivery-and-evidence/workitem/wi-01.md)의 기존 계약을 Java로 이전했다. 현재 합류 checkout은 `.local/worktrees/observation-intake`, source-v1은 195파일·SHA `6dba5a768f50332c1cea269950dd599f5553ae1c4d83c509464b2aff6c3a6a22`다. 이전 모델 source182 중180파일은 불변이며 기존 evidence 계약/시험2파일에 누락된 selection/ACK 검증기를 추가하고 Java/시험/golden13파일을 추가했다. 기존8개 wire 검증기와 기존 TS 서버13파일은 보존했다.

새 파일 저장소는 원본 전체 업로드 없이 선정된 사진을 위한 비공개 저장 기반이다. 서버 보관은 요청 시각이 아닌 **처음 영속 저장한 receipt 시각 +7일**이다. 메타데이터 기록 실패 후 재시도·정책 변경에도 최초 시각/정책/만료일을 재사용하며, 삭제 tombstone은 같은 촬영 재전송에 의한 보관 연장을 막는다. 로컬 보관 시각·삭제 상태와 서버 자산 상태는 분리한다. 학생 기기의 보수적인 unverified 시각과 서버 검증 시각은 공존할 수 있으나 기기가 검증 상태를 위조하는 것은 거부한다.

실제 TS 검증기 golden2211개와 Java 결과가 일치했다. cached JDK21/실제 third-party JAR로 전체 main96/test62소스를 직접 컴파일했고, 실제 JUnit 메서드77개(wire4·파일23·kernel48·실제파일/kernel조합2)가 통과했다. 조합 시험은 합성 PNG의 최초 파일저장 후 메타데이터 실패/재시도·로컬삭제 후 조회·서버7일 경계 삭제·실제파일읽기 중 권한 회수/lease 해제를 확인했다. 계약157개와 contracts TypeScript도 통과했다. `.local/evidence-java-2026-11-04/`에 원로그·소스 사본/해시를 보존했다.

파일 시험은 표준 Java NIO와 전용 합성자료이며 권한·메타데이터는 명시적 시험 제공자다. 새로운 Spring 인증/기기증명·MySQL 근거 저장소·실제 보고/관리사유 선정 ledger·HTTP·학생 사진응답은 아직 연결하지 않았다. 파일 형식 검사는 container 구조이며 픽셀 디코딩/현장 사진 품질 증명이 아니다. 저장 root의 부모는 운영자가 관리해야 하고 같은 OS 계정의 적대적 경로교체까지 portable NIO가 보장하지 않는다. Gradle/Docker/DB/서버/네트워크/브라우저/모델 native 추론을 이번에 실행하지 않았다. 실제 환경 확인 대기와 wholeAC/최종리뷰/PR 미완료를 유지한다.

독립 evidence_java_verifier는 동일 source195를 확인하고 actual main96 새 컴파일·별도9경계를 직접 실행해 모두 통과했다. 최초receipt 복원/동일사진의 다른요청/정책변경/게시직후noACK·lease만료/선정회수/메타데이터삭제/시각신뢰변경·보수로컬trust·공개capability주입을 확인했고 신규필수지적은0이다. 근거는 `.local/evidence-java-2026-11-04/verification/result.json`이다. 위 실제연결/전체WI/최종review 제한은 유지한다.

독립 evidence_java_verifier는 source-v2 main104를 새로 컴파일하고 source210 내용/모드/SHA·v1대비207보존/3수정을 확인했다. 원MIME재현이 rejected/invalid_image·puts0/assets0으로 바뀌었고, 기존9+동일재현1+정책추가2 총12경계가 통과했다. 신규 미해결필수0이며 `.local/evidence-service-2026-11-04/verification/result-v2.json`에 원v1FAIL/fixture실패/해결 근거를 보존했다. 실제선정provider/DB/HTTP/CSRF/학생채널·전체AC/최종review의 미완료는 유지한다.
