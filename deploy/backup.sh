#!/usr/bin/env bash
# DB 전체 덤프를 S3에 올린다(버킷 수명주기로 7일 뒤 삭제). systemd 타이머가 매일 06:00에 실행.
set -euo pipefail
export PATH="$PATH:/snap/bin"
cd "$(dirname "$0")"
bucket=$(sed -n "s/^BACKUP_BUCKET='\(.*\)'$/\1/p" .env)
[[ -n $bucket ]] || { echo ".env에 BACKUP_BUCKET이 없습니다." >&2; exit 1; }
umask 077
file=$(mktemp /tmp/homesense-backup.XXXXXX)
trap 'rm -f "$file"' EXIT
export HOME="${HOME:-/root}"
docker compose exec -T mariadb sh -c \
  'MYSQL_PWD="$MARIADB_PASSWORD" exec mariadb-dump -u"$MARIADB_USER" --single-transaction --default-character-set=utf8mb4 "$MARIADB_DATABASE"' | gzip > "$file"
gzip -t "$file"
aws s3 cp --region ap-northeast-2 --only-show-errors "$file" "s3://$bucket/daily/homesense-$(date +%F).sql.gz"
echo "백업 완료"
