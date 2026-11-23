#!/usr/bin/env bash
# 팀 공동 DB(MySQL)를 "읽기 전용"으로 살펴본다. SELECT·SHOW 만 실행하고, 세션을 READ ONLY 로 연다(쓰기·삭제 불가).
# 접속 정보: supervisor-api/.env 의 DB_HOST·DB_PORT·DB_NAME·DB_USER·DB_PASSWORD (팀 공통 이름, .env.example 참고)
# 결과: 저장소 루트의 .local/shared-db-report/ (Git 에 올라가지 않음)
#   00_server.tsv  버전·DB 이름·권한        10_tables.tsv   테이블·행 수(추정)·엔진·설명
#   20_columns.tsv 컬럼·타입·NULL·키·기본값  30_fks.tsv      외래 키
#   40_counts.tsv  테이블별 정확한 행 수     50_samples.txt  테이블별 앞 5행(비밀번호·토큰·연락처류 컬럼은 *** 로 가림)
# 필요: Docker Desktop 실행 중(MySQL 클라이언트를 컨테이너로 씀)
set -euo pipefail
cd "$(dirname "$0")/.."
[ -f .env ] || { echo ".env 가 없습니다. .env.example 을 복사해 접속 정보를 채워 주세요."; exit 1; }
set -a; . ./.env; set +a

# 팀 공통 변수(DB_HOST·DB_PORT·DB_NAME·DB_USER·DB_PASSWORD)를 우선 쓴다.
host=${DB_HOST:-}; port=${DB_PORT:-3306}; db=${DB_NAME:-}
user=${DB_USER:-${SUPERVISOR_DB_USERNAME:-}}; pass=${DB_PASSWORD:-${SUPERVISOR_DB_PASSWORD:-}}
if [ -z "$host" ]; then
  url=${SUPERVISOR_DB_URL#jdbc:mysql://}
  hostport=${url%%/*}; db=${url#*/}; db=${db%%\?*}
  host=${hostport%%:*}; port=${hostport##*:}; [ "$port" = "$hostport" ] && port=3306
fi
case "$host" in localhost|127.0.0.1) host=host.docker.internal ;; esac

out=../.local/shared-db-report
mkdir -p "$out"

run() { # $1: SQL 파일
  docker run --rm -i -e MYSQL_PWD="$pass" mysql:8.0 \
    mysql -h "$host" -P "$port" -u "$user" --batch --default-character-set=utf8mb4 "$db" < "$1"
}

tmp=$(mktemp -d)
cat > "$tmp/meta.sql" <<SQL
SET SESSION TRANSACTION READ ONLY;
SELECT VERSION() AS version, DATABASE() AS db, CURRENT_USER() AS user;
SHOW GRANTS FOR CURRENT_USER();
SQL
run "$tmp/meta.sql" > "$out/00_server.tsv"

cat > "$tmp/schema.sql" <<SQL
SET SESSION TRANSACTION READ ONLY;
SELECT TABLE_NAME, TABLE_TYPE, TABLE_ROWS, ENGINE, TABLE_COLLATION, TABLE_COMMENT
  FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME;
SQL
run "$tmp/schema.sql" > "$out/10_tables.tsv"

cat > "$tmp/cols.sql" <<SQL
SET SESSION TRANSACTION READ ONLY;
SELECT TABLE_NAME, ORDINAL_POSITION, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_KEY, COLUMN_DEFAULT, EXTRA, COLUMN_COMMENT
  FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME, ORDINAL_POSITION;
SQL
run "$tmp/cols.sql" > "$out/20_columns.tsv"

cat > "$tmp/fks.sql" <<SQL
SET SESSION TRANSACTION READ ONLY;
SELECT TABLE_NAME, COLUMN_NAME, CONSTRAINT_NAME, REFERENCED_TABLE_NAME, REFERENCED_COLUMN_NAME
  FROM information_schema.KEY_COLUMN_USAGE
 WHERE TABLE_SCHEMA = DATABASE() AND REFERENCED_TABLE_NAME IS NOT NULL ORDER BY TABLE_NAME;
SQL
run "$tmp/fks.sql" > "$out/30_fks.tsv"

# 테이블별 정확한 행 수와 앞 5행(민감해 보이는 컬럼은 *** 로 가림). 뷰는 행 수만 센다.
mask='pass|pwd|token|secret|hash|salt|phone|tel|mobile|email|mail|birth|resident|ssn|card|account|address|ip'
echo "SET SESSION TRANSACTION READ ONLY;" > "$tmp/counts.sql"
echo "SET SESSION TRANSACTION READ ONLY;" > "$tmp/samples.sql"
tail -n +2 "$out/10_tables.tsv" | while IFS=$'\t' read -r t type _rest; do
  echo "SELECT '$t' AS table_name, COUNT(*) AS row_count FROM \`$t\`;" >> "$tmp/counts.sql"
  cols=$(awk -F'\t' -v t="$t" -v m="$mask" 'NR>1 && $1==t { c=$3; if (tolower(c) ~ m) s=s sep "\x27***\x27 AS `" c "`"; else s=s sep "`" c "`"; sep=", " } END { print s }' "$out/20_columns.tsv")
  echo "SELECT '===== $t =====' AS section; SELECT $cols FROM \`$t\` LIMIT 5;" >> "$tmp/samples.sql"
done
run "$tmp/counts.sql" | awk 'NR==1 || $1!="table_name"' > "$out/40_counts.tsv"
run "$tmp/samples.sql" > "$out/50_samples.txt"
rm -rf "$tmp"

echo "완료: $(cd "$out" && pwd)"
ls -l "$out"
