#!/usr/bin/env bash
# 서버 1회 설정(Amazon Linux 2023 / Ubuntu): sudo bash bootstrap.sh
set -euo pipefail
[[ $EUID -eq 0 ]] || { echo "sudo로 실행하세요." >&2; exit 1; }

echo "== swap 2GB"
if ! grep -qx /swapfile <<< "$(swapon --show=NAME --noheadings)"; then
  [[ -f /swapfile ]] || dd if=/dev/zero of=/swapfile bs=1M count=2048 status=none
  chmod 600 /swapfile
  mkswap /swapfile >/dev/null
  swapon /swapfile
  grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi
printf 'vm.swappiness=10\nvm.overcommit_memory=1\n' > /etc/sysctl.d/99-homesense.conf
sysctl -q -p /etc/sysctl.d/99-homesense.conf
timedatectl set-timezone Asia/Seoul

echo "== Docker"
# shellcheck source=/dev/null
. /etc/os-release
case $ID in
  amzn)
    dnf install -y -q docker git
    mkdir -p /usr/local/lib/docker/cli-plugins
    curl -fsSL "https://github.com/docker/compose/releases/latest/download/docker-compose-linux-$(uname -m)" \
      -o /usr/local/lib/docker/cli-plugins/docker-compose
    chmod +x /usr/local/lib/docker/cli-plugins/docker-compose
    ;;
  ubuntu)
    apt-get update -qq
    apt-get install -y -qq docker.io docker-compose-v2 git curl
    command -v aws >/dev/null || [[ -x /snap/bin/aws ]] || snap install aws-cli --classic
    ;;
  *) echo "지원하지 않는 OS: $ID" >&2; exit 1 ;;
esac
systemctl enable --now docker
# 저장소는 root 소유(/opt/homesense). SSM 세션 사용자(ssm-user)가 sudo 없이 git을 읽어도 막히지 않게 한다.
grep -qx /opt/homesense <<< "$(git config --system --get-all safe.directory || true)" ||
  git config --system --add safe.directory /opt/homesense

echo "== 매일 06:00 DB 백업 타이머"
cat > /etc/systemd/system/homesense-backup.service <<'UNIT'
[Unit]
Description=HomeSense DB backup to S3
[Service]
Type=oneshot
ExecStart=/usr/bin/bash /opt/homesense/deploy/backup.sh
UNIT
cat > /etc/systemd/system/homesense-backup.timer <<'UNIT'
[Unit]
Description=HomeSense DB backup daily
[Timer]
OnCalendar=*-*-* 06:00:00 Asia/Seoul
Persistent=true
[Install]
WantedBy=timers.target
UNIT
systemctl daemon-reload
systemctl enable --now homesense-backup.timer >/dev/null

echo
docker compose version
free -h
df -h /
size_kb=$(df --output=size / | tail -1)
(( size_kb > 18000000 )) || echo "[주의] 루트 디스크가 20GB 미만입니다. 30GB로 늘리세요."
