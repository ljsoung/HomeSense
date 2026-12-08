#!/usr/bin/env bash
# SSM Parameter Store(/homesense/prod/*) → deploy/.env (root만 읽기)
set -euo pipefail
export PATH="$PATH:/snap/bin"
cd "$(dirname "$0")"
umask 077
tmp=$(mktemp .env.XXXXXX)
trap 'rm -f "$tmp"' EXIT

aws ssm get-parameters-by-path --region ap-northeast-2 --path /homesense/prod/ --with-decryption \
  --query 'Parameters[].[Name,Value]' --output text |
while IFS=$'\t' read -r name value; do
  [[ $value != *"'"* ]] || { echo "작은따옴표가 든 값은 지원하지 않습니다: $name" >&2; exit 1; }
  printf "%s='%s'\n" "${name##*/}" "$value"
done > "$tmp"

for key in DB_USERNAME DB_PASSWORD REDIS_PASSWORD JWT_SECRET DATA_GO_KR_SERVICE_KEY KAKAO_API_KEY BACKUP_BUCKET; do
  grep -q "^$key=" "$tmp" || { echo "SSM에 /homesense/prod/$key 가 없습니다." >&2; exit 1; }
done
if [[ -f .env ]]; then grep '^APP_IMAGE=' .env >> "$tmp" || true; fi
mv "$tmp" .env
echo "deploy/.env 생성 완료"
