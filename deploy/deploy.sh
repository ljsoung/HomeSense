#!/usr/bin/env bash
# GitHub Actions가 SSM Run Command(root)로 부른다. 수동: sudo bash deploy.sh <이미지:태그> <git ref>
# 새 이미지가 상태 확인을 통과하지 못하면 직전 이미지로 되돌리고 실패로 끝난다.
set -euo pipefail

# 아래 git checkout이 이 파일을 바꿔도 안전하도록 전체를 함수로 읽어 둔 뒤 실행한다.
main() {
  local image="${1:?이미지:태그}" ref="${2:?git ref}"
  export PATH="$PATH:/snap/bin"
  export HOME="${HOME:-/root}"   # SSM Run Command는 HOME 없이 실행된다(docker CLI 설정 경로)
  cd /opt/homesense
  git -c safe.directory=/opt/homesense fetch --quiet origin "$ref"
  git -c safe.directory=/opt/homesense checkout --quiet --force --detach FETCH_HEAD
  cd deploy

  local previous=""
  [[ -f .env ]] && previous=$(sed -n "s/^APP_IMAGE='\(.*\)'$/\1/p" .env)
  bash render-env.sh
  set_image "$image"
  docker compose pull --quiet app
  docker compose up -d --remove-orphans
  docker compose exec -T caddy caddy reload --config /etc/caddy/Caddyfile >/dev/null 2>&1 || true

  if wait_healthy; then
    echo "배포 성공: $image"
    docker image prune -af >/dev/null
    return 0
  fi

  # 공개 저장소의 Actions 로그에 앱 로그가 남지 않게 여기서는 출력하지 않는다.
  echo "배포 실패: 새 이미지가 상태 확인(/api/search/popular)을 통과하지 못했습니다."
  if [[ -n $previous && $previous != "$image" ]]; then
    set_image "$previous"
    docker compose up -d app
    if wait_healthy; then echo "직전 이미지로 되돌렸습니다: $previous"; else echo "되돌린 이미지도 상태 확인에 실패했습니다."; fi
  fi
  echo "서버에서 'cd /opt/homesense/deploy && sudo docker compose logs --tail 200 app' 으로 원인을 확인하세요."
  return 1
}

set_image() {
  sed -i '/^APP_IMAGE=/d' .env
  echo "APP_IMAGE='$1'" >> .env
}

# 기동(스키마 검증 포함)은 로컬에서 약 10초 — 최대 5분 기다린다.
wait_healthy() {
  local _
  for _ in $(seq 60); do
    curl -fsS -o /dev/null --max-time 5 http://127.0.0.1:8080/api/search/popular 2>/dev/null && return 0
    sleep 5
  done
  return 1
}

main "$@"
