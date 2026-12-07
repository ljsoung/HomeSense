#!/usr/bin/env bash
# 운영 시크릿을 SSM Parameter Store에 등록한다. CloudShell(서울)에서 1회: bash put-params.sh
# 이미 있는 값은 건드리지 않는다. 입력하는 키는 화면에 보이지 않는다.
set -euo pipefail
export AWS_DEFAULT_REGION=ap-northeast-2
PREFIX=/homesense/prod

exists() { aws ssm get-parameter --name "$PREFIX/$1" >/dev/null 2>&1; }
put()    { aws ssm put-parameter --name "$PREFIX/$1" --type SecureString --value "$2" >/dev/null; echo "등록: $1"; }

exists DB_USERNAME    || put DB_USERNAME homesense
exists DB_PASSWORD    || put DB_PASSWORD "$(openssl rand -hex 24)"
exists REDIS_PASSWORD || put REDIS_PASSWORD "$(openssl rand -hex 24)"
exists JWT_SECRET     || put JWT_SECRET "$(openssl rand -hex 48)"

for key in DATA_GO_KR_SERVICE_KEY KAKAO_API_KEY; do
  if exists $key; then echo "이미 있음: $key"; continue; fi
  case $key in
    DATA_GO_KR_SERVICE_KEY) hint="data.go.kr 디코딩(Decoding) 키" ;;
    KAKAO_API_KEY)          hint="카카오 REST API 키 (JavaScript 키 아님)" ;;
  esac
  read -rsp "$key — $hint: " value; echo
  [[ -n $value ]] || { echo "빈 값입니다." >&2; exit 1; }
  put $key "$value"
done
