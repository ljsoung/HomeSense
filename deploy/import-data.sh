#!/usr/bin/env bash
# 로컬 DB 덤프를 서버 DB에 1회 적재한다.
#   sudo bash import-data.sh              # s3://<백업버킷>/import/homesense-data.sql 을 받아 적재
#   sudo bash import-data.sh 파일.sql     # 서버에 있는 파일을 적재
set -euo pipefail
export PATH="$PATH:/snap/bin"
file="${1:+$(realpath "$1")}"
cd "$(dirname "$0")"
[[ -f .env ]] || bash render-env.sh

if [[ -z $file ]]; then
  bucket=$(sed -n "s/^BACKUP_BUCKET='\(.*\)'$/\1/p" .env)
  file=$(mktemp /tmp/homesense-data.XXXXXX)
  trap 'rm -f "$file"' EXIT
  aws s3 cp --region ap-northeast-2 --only-show-errors "s3://$bucket/import/homesense-data.sql" "$file"
fi

docker compose up -d --wait mariadb
db() { docker compose exec -T mariadb sh -c 'MYSQL_PWD="$MARIADB_PASSWORD" exec mariadb -u"$MARIADB_USER" "$MARIADB_DATABASE" "$@"' sh "$@"; }

rows=$(db -N -e 'SELECT COUNT(*) FROM legal_district_code')
[[ $rows == 0 ]] || { echo "이미 데이터가 있습니다(legal_district_code ${rows}건). 중단합니다." >&2; exit 1; }

db < "$file"
db -e 'SELECT (SELECT COUNT(*) FROM legal_district_code) legal_district_code,
              (SELECT COUNT(*) FROM complex) complex,
              (SELECT COUNT(*) FROM complex WHERE latitude IS NOT NULL) complex_with_location,
              (SELECT COUNT(*) FROM trade) trade,
              (SELECT COUNT(*) FROM batch_log) batch_log'
