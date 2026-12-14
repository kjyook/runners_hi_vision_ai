# 4,200건 삭제 배치의 계획 전환과 시작 대기 실험

합성 MySQL에서 기존 `FacilityRetentionBenchmark`의 시드, 24개 실제 보고 발행, 단일 보관 워커, 완료 감시, 무결성 검사를 그대로 실행한다. 병합 후 제품 소스와 하네스는 `9aa0f3f5a4a3736e883f5a6d20a95db306803b2c`로 고정한다. 원본 정리 클래스는 `07310d73e9f602bbbc17b36e41ae52e658dec2d0`에서 가져온다. 묶음 크기는 64건, 만료 보고는 4,200건, 유효 보고 및 확인은 각 32건이다.

## 실행

Java 21, Python 3.12 이상, 로컬 Docker, 프로젝트의 Gradle 오프라인 의존성 캐시가 필요하다. 저장소 루트에서 아래 명령을 실행한다. 각 회차는 같은 이미지의 전용 MySQL에서 Flyway로 스키마를 다시 만들고 동일한 분포를 적재한다. 한 번의 실행에 나열된 회차는 순서대로 동작한다. 결과 경로가 이미 있으면 기존 결과를 보호하기 위해 중단한다.

```sh
trace=experiments/facility-retention/plan-switch/trace
work=$(mktemp -d)
python3 "$trace/run.py" prepare --repo "$PWD" --work "$work"
python3 "$trace/run.py" run --work "$work" \
  control:0:1 full:0:1 control:15:1 control:60:1 \
  control:0:2 full:0:2 control:60:2 control:15:2 \
  full:0:3 control:0:3 control:15:3 control:60:3 \
  control:60:4 full:0:4 control:0:4 control:15:4 \
  control:15:5 control:60:5 control:0:5 full:0:5 > "$work/series.log" 2>&1
python3 "$trace/run.py" run --work "$work" \
  sparse:0:1 sparse:0:2 sparse:0:3 sparse:0:4 sparse:0:5 > "$work/sparse.log" 2>&1
python3 "$trace/collect.py" --raw "$work/raw" --out "$work/export" "$work/series.log" "$work/sparse.log"
python3 "$trace/audit.py" "$work/export"
```

`sparse:0:1`부터 `sparse:0:5`까지는 계측 빈도를 낮춘 별도 비교에 쓴다. 첫 호출·39~52번째 워커 호출 및 16의 배수 호출에서만 진단을 채집한다. 이때 측정하지 않은 두 호출 사이의 정확한 전환 시점은 알 수 없다.

## 수집 방법

- `control`과 `full`은 같은 제품 워커를 사용한다. 모든 회차에서 한 물리 연결을 워커에 고정해 실제 확인 SELECT의 실행 번호, 클라이언트 시간과 반환 건수를 메모리에 기록한다. 정리 종료 후에만 Performance Schema 이력을 읽어 해당 스레드·회차의 서버 시간과 검사 행을 연결한다. 실제 SQL의 학습관 인자·반환 건수와 일치해야 회차를 수용한다.
- `control`에서는 묶음 사이에 추가 SQL을 보내지 않는다. 대기 0초 대조군은 실험 1의 가벼운 시간 측정과 실험 2의 0초 조건을 겸한다. 즉시 실행에는 시드 검증, 최초 통계 읽기, 워커 준비 시간이 포함된다. 마지막 시드 작업부터 첫 확인 SELECT까지의 실측 간격도 기록한다.
- `full`은 각 확인 SELECT 직전 관찰 전용 연결에서 두 물리 테이블의 전체 영구 통계, 각 학습관의 남은 보고·만료 보고, 전체 확인 수, 같은 인자의 `EXPLAIN FORMAT=JSON`을 읽는다. 제품 워커 연결에서는 해당 SELECT에만 `optimizer_trace`를 켜고 바로 원문을 저장한다. 잘린 원문·권한 누락·다른 SQL의 원문을 검출하면 중단한다.
- `chosenFirst`는 실제 제품 SELECT의 trace에 나온 `refine_plan`의 첫 테이블이다. `explainFirst`는 별도 연결에서 바로 앞에 실행한 동형 SQL 계획의 첫 테이블이다. 비용은 같은 SELECT의 `considered_execution_plans`에서 읽는다. 두 테이블을 포함한 비용(`two-table`)과 전체 비용이 나오기 전 잘린 부분 계획(`prefix-pruned`)을 구분한다. 비용은 옵티마이저의 비교 단위다.
- 영구 통계는 `mysql.innodb_table_stats`와 `mysql.innodb_index_stats`의 값을 모두 저장한다. `last_update`는 UTC 초 단위다. `statsFingerprint`는 두 테이블의 통계 행 전체에 대한 SHA-256이며, 인메모리 행 수나 인덱스 다이브 추정은 포함하지 않는다.
- 시작 대기는 마지막 시드 작업 이후의 단조 시계로 잰다. 15·60초 조건은 시드 직후와 대기 직후 통계를 별도로 기록한다. 수동으로 통계를 갱신하지 않는다.
- `plan-switch-chunks.tsv.gz`는 워커 호출별 자료다. `productiveOrdinal`은 실제 행을 바꾼 호출만 센다. `plan-switch-trace-transitions.tsv`는 인접 호출 및 동일 학습관의 직전 관측과 달라진 계획을 나누어 담는다. `plan-switch-wait.tsv`의 `first100kPollProductiveFacility`는 실제 검사 행이 처음 100,000 이상인 조회를 찾는 표식이다. 실행 계획을 관찰하지 않은 회차에서 이 표식을 조인 순서의 증거로 사용하지 않는다.
- `plan-switch-stats.jsonl.gz`, `plan-switch-trace-optimizer.jsonl.gz`, `plan-switch-trace-explain.jsonl.gz`는 run과 poll로 연결한다. 정리 작업의 무결성·발행·교착·재시도 확인을 통과한 정식 회차만 출력에 포함한다.
