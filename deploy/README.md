# HomeSense 백엔드 운영 배포 런북 (EC2 한 대)

`https://api.hmss.site` — EC2 t4g.small(arm64, Amazon Linux 2023, 서울) 한 대에 Docker Compose로
Caddy(HTTPS) + Spring Boot + MariaDB 10.11 + Redis를 띄운다. 프론트(hmss.site)는 Vercel 그대로다.
결정과 근거는 CLAUDE.md "운영 인프라(EC2 한 대)" 절.

| 파일 | 하는 일 | 어디서 |
| --- | --- | --- |
| `aws-setup.sh` | 백업 버킷·EC2 역할·IMDS hop limit·Elastic IP·보안 그룹·GitHub 배포 역할 | CloudShell |
| `put-params.sh` | 시크릿을 SSM Parameter Store `/homesense/prod/*`에 등록 | CloudShell |
| `bootstrap.sh` | swap 2GB·시간대·Docker·Compose·06:00 백업 타이머 | 서버 1회 |
| `render-env.sh` | SSM → `deploy/.env`(root만 읽기) | 서버(배포마다 자동) |
| `import-data.sh` | 로컬 DB 덤프를 빈 서버 DB에 1회 적재 | 서버 1회 |
| `deploy.sh` | 새 이미지로 교체, 상태 확인 실패 시 직전 이미지로 되돌림 | GitHub Actions → SSM |
| `backup.sh` | DB 전체 덤프 → S3 `daily/`(7일 뒤 자동 삭제) | 서버 매일 06:00 |

규칙: 시크릿 값은 직접 입력하고 채팅·커밋·스크린샷에 남기지 않는다. AWS 명령은 루트가 아니라 **hmss IAM 사용자**로.

---

## 0. 준비물

- 인스턴스 ID(`i-...`), 루트 볼륨 30GB gp3(8GB면 1단계 끝에 늘린다)
- 로컬 PC: 전체 데이터가 들어 있는 MariaDB(3307), 이 저장소
- Docker Hub 계정, GitHub 저장소 관리자 권한, 가비아 DNS 관리 권한

## 1. 저장소 반영

`feature/infra/ec2-deploy` PR을 develop에 머지한다. 서버는 develop을 clone해 스크립트를 쓰고,
배포할 때마다 main의 해당 커밋으로 맞춘다.

## 2. AWS 설정 (CloudShell, 서울 리전)

**`aws-setup.sh`가 바꾸는 것과 비용** — 실행 전에 확인한다.

| 바뀌는 것 | 비용 |
| --- | --- |
| S3 버킷 `homesense-backup-<계정ID>`(공개 차단, 7일 뒤 삭제) | 백업 약 17MB/일 × 7 — 월 몇 센트 |
| SSM 파라미터 `/homesense/prod/BACKUP_BUCKET` | 표준 파라미터 무료 |
| IAM 역할 `homesense-ec2-role`(SSM 접속·`/homesense/prod/*` 읽기·`noreply@hmss.site` 발신만·백업 버킷 읽기/쓰기) + 인스턴스에 연결 | 무료 |
| 인스턴스 메타데이터: IMDSv2 필수, hop limit 2(컨테이너에서 인스턴스 역할 사용) | 무료 |
| Elastic IP 1개를 인스턴스에 연결(자동 공인 IP를 대신함) | 공인 IPv4 시간당 과금 — 지금 인스턴스의 공인 IP와 같은 금액(약 월 $3.6) |
| 인스턴스 보안 그룹에 80·443 인바운드(0.0.0.0/0) | 무료 |
| GitHub OIDC 공급자 + 역할 `homesense-github-deploy`(main 브랜치만, 이 인스턴스에 `AWS-RunShellScript`만) | 무료 |

EC2 t4g.small·EBS 30GB는 이미 만든 리소스라 이 스크립트가 늘리지 않는다(참고: 서울 t4g.small 온디맨드 약 월 $15, gp3 30GB 약 월 $2.7 — 정확한 값은 AWS 요금 페이지).

```bash
# CloudShell에 deploy/aws-setup.sh, deploy/put-params.sh를 올린 뒤(Actions → Upload file)
aws sts get-caller-identity --query Arn --output text   # ...:user/hmss 인지 확인
bash aws-setup.sh i-xxxxxxxxxxxxxxxxx
```

출력의 **Elastic IP**, **GitHub Secrets 두 값**을 메모한다(CloudShell 화면 안에서만 — 공개된 곳에 붙이지 않는다).
디스크가 20GB 미만이라고 나오면: EC2 콘솔 → 볼륨 → 수정 → 30GB·gp3 → 인스턴스 재부팅
(AL2023은 부팅 시 파일시스템을 자동으로 늘린다. `df -h /`로 확인).

```bash
bash put-params.sh
```

DB·Redis 비밀번호와 JWT 키는 자동 생성하고, data.go.kr **디코딩** 키와 카카오 **REST** 키만 묻는다(화면에 보이지 않음).
이미 있는 값은 건드리지 않는다. 다른 운영 값(예: `GEOCODING_DAILY_LIMIT`)을 바꾸려면 같은 경로에 파라미터를 추가하면
다음 배포부터 `.env`에 들어간다. **`HOMESENSE_SCHEDULING_ENABLED`는 넣지 않는다**(배치가 꺼진다).

## 3. DNS (가비아)

가비아 → My가비아 → DNS 관리 → `hmss.site` → 레코드 추가: 타입 `A`, 호스트 `api`, 값 = Elastic IP, TTL 600.
`nslookup api.hmss.site`가 그 IP를 돌려줄 때까지 기다린다. **이게 잡혀야 Caddy가 인증서를 받는다**(6단계 첫 배포 전 필수).

## 4. 서버 준비

EC2 콘솔 → 인스턴스 → 연결 → **Session Manager**(SSH 포트를 열지 않는다). 역할을 막 붙였으면 몇 분 걸릴 수 있다.

```bash
sudo dnf install -y git
sudo git clone -b develop https://github.com/ljsoung/HomeSense.git /opt/homesense   # root 소유로 둔다
sudo bash /opt/homesense/deploy/bootstrap.sh
sudo bash /opt/homesense/deploy/render-env.sh
```

`bootstrap.sh` 끝에 `docker compose version`, 메모리(swap 2GB 포함), 디스크가 나온다.

Session Manager 접속을 확인했으면 **보안 그룹의 22번(SSH) 인바운드 규칙을 삭제한다** — EC2 콘솔 → 인스턴스 → 보안 탭 → 보안 그룹 → 인바운드 규칙 편집 → 포트 22 행 삭제 → 규칙 저장. 남는 인바운드는 80/443뿐이어야 한다.

## 5. 데이터 이관 (첫 03:00 배치 전에 끝낸다)

회원 관련 테이블(user·refresh_token·favorite_*·recent_view·notification*·search_log)은 옮기지 않는다.

**5-1. (덤프 전) 빠진 달 채우기.** 로컬 데이터는 2026-09에 수집이 끝났다. 운영 정기 런은 매매 최근 6개월·전월세 최근 2개월만
받으므로, 그대로 옮기면 **전월세 9월 후반·10월이 영영 비어 있다.** 로컬에서 한 번 채운 뒤 덤프한다
(data.go.kr 호출 약 284코드 × 2개월 × 3데이터셋 ≈ 1,700회, 데이터셋별 일일 한도 10,000 안).

```powershell
cd C:\Users\super\IdeaProjects\HomeSense\backend
.\gradlew.bat bootRun --args='--spring.profiles.active=local,backfill-lawd-cd --spring.main.web-application-type=none --homesense.scheduling.enabled=false --all-codes --month=202609 --month=202610'
```

끝나면 `batch_log`에서 두 달의 실패(`success_yn=0`)가 없는지 본다.

**5-2. 덤프.** PowerShell의 `>`는 UTF-16으로 저장하므로 `--result-file`을 쓴다. 덤프 파일은 커밋하지 않는다.

```powershell
& 'C:\Program Files\MariaDB 10.11\bin\mysqldump.exe' -h 127.0.0.1 -P 3307 -u <DB사용자> -p `
  --single-transaction --no-create-info --complete-insert --skip-triggers --default-character-set=utf8mb4 `
  --result-file=homesense-data.sql homesense legal_district_code complex trade batch_log
```

원본 건수를 적어 둔다:

```sql
SELECT (SELECT COUNT(*) FROM legal_district_code), (SELECT COUNT(*) FROM complex),
       (SELECT COUNT(*) FROM complex WHERE latitude IS NOT NULL), (SELECT COUNT(*) FROM trade), (SELECT COUNT(*) FROM batch_log);
```

**5-3. S3에 올리고 서버에서 적재.** CloudShell에 파일을 올린 뒤(90MB 정도):

```bash
aws s3 cp homesense-data.sql "s3://homesense-backup-$(aws sts get-caller-identity --query Account --output text)/import/homesense-data.sql"
rm homesense-data.sql
```

서버(Session Manager):

```bash
sudo bash /opt/homesense/deploy/import-data.sh
```

빈 DB면 `schema_all.sql`이 먼저 적용되고(볼륨이 비었을 때만), 덤프를 적재한 뒤 테이블별 건수를 출력한다 — 5-2의 원본과 같아야 한다.
이미 데이터가 있으면 아무것도 하지 않고 멈춘다. S3의 `import/` 파일은 버킷 수명주기로 7일 뒤 지워진다(바로 지우려면 `aws s3 rm`).

## 6. GitHub Secrets와 Docker Hub

- Docker Hub: Account settings → Personal access tokens → Read & Write 토큰 생성.
  첫 배포가 `homesense-backend` 저장소를 **공개**로 만든다(서버가 로그인 없이 받는다). 개인 저장소로 바꾸면 서버에 `docker login`이 필요하다.
  이미지에는 jar(설정 파일에 시크릿 없음)와 공개 법정동코드 자료만 들어 있다.
- GitHub → Settings → Secrets and variables → Actions → New repository secret:
  `DOCKERHUB_USERNAME`, `DOCKERHUB_TOKEN`, `AWS_DEPLOY_ROLE_ARN`, `EC2_INSTANCE_ID`

## 7. 첫 릴리스 (develop → main)

GitHub에서 base `main` ← compare `develop` PR → CI 통과 → **Create a merge commit**으로 머지.
`Deploy` 워크플로가 jar를 빌드·테스트하고 arm64/amd64 이미지를 Docker Hub에 올린 뒤 SSM으로 `deploy.sh`를 실행한다.
이번 첫 배포에서 Caddy·app이 처음 뜬다.

```bash
curl -sS https://api.hmss.site/api/search/popular        # 200, {"success":true,...}
curl -sS -o /dev/null -w '%{http_code}\n' -X OPTIONS https://api.hmss.site/api/search/popular \
  -H 'Origin: https://hmss.site' -H 'Access-Control-Request-Method: GET'   # 200
```

워크플로를 다시 돌리려면 Actions → Deploy → Run workflow(main에서만 동작).

## 8. Vercel

Project → Settings:
- Environment Variables: `VITE_API_BASE_URL=https://api.hmss.site` (Production, **`/api`를 붙이지 않는다** — 코드가 `/api/...` 경로를 붙인다)
- Git → Production Branch: `main`

그다음 Deployments에서 main을 다시 배포한다(환경변수는 빌드 때 들어간다). **이제 develop 머지는 운영 프론트에 반영되지 않는다** — 프론트도 main 릴리스로 나간다.

확인: hmss.site에서 검색·지도·회원가입·로그인, 비밀번호 재설정 메일 수신(SES 인스턴스 역할).

## 9. 다음 날 확인

```bash
cd /opt/homesense/deploy
db() { sudo docker compose exec -T mariadb sh -c 'MYSQL_PWD="$MARIADB_PASSWORD" exec mariadb -u"$MARIADB_USER" "$MARIADB_DATABASE" "$@"' sh "$@"; }
db -e "SELECT MIN(started_at), MAX(finished_at), SUM(success_yn=0) failed, SUM(processed_count) FROM batch_log WHERE started_at >= CURDATE()"
aws s3 ls "s3://$(sudo sed -n "s/^BACKUP_BUCKET='\(.*\)'$/\1/p" .env)/daily/"
systemctl list-timers homesense-backup.timer
```

---

## 운영

### 로그

```bash
cd /opt/homesense/deploy
sudo docker compose ps
sudo docker compose logs --tail 200 -f app      # JSON 한 줄씩. sudo dnf install -y jq 후 | jq -r .message
sudo docker compose logs --tail 100 caddy       # 인증서 발급 문제
journalctl -u homesense-backup --since today    # 백업
```

컨테이너 로그는 서비스마다 10MB × 3개로 돈다. Actions 로그에는 앱 로그를 내보내지 않는다(공개 저장소).

### 롤백

- **자동**: 새 이미지가 5분 안에 `/api/search/popular` 200을 내지 못하면 `deploy.sh`가 직전 이미지로 되돌리고 워크플로를 실패로 끝낸다.
- **수동**: 되돌릴 커밋 SHA를 골라(그 커밋의 Deploy 워크플로가 성공해 이미지가 있어야 한다)

  ```bash
  sudo bash /opt/homesense/deploy/deploy.sh <도커허브사용자>/homesense-backend:<SHA> <SHA>
  ```

  스키마를 바꾼 릴리스를 되돌릴 때는 DB를 자동으로 되돌리지 않는다(`ddl-auto=validate`라 맞지 않으면 기동 실패 → 자동 롤백 경로가 막는다). 그때는 수동 SQL이 필요하다.

### 백업 복원

```bash
cd /opt/homesense/deploy
bucket=$(sudo sed -n "s/^BACKUP_BUCKET='\(.*\)'$/\1/p" .env)
aws s3 ls "s3://$bucket/daily/"
aws s3 cp "s3://$bucket/daily/homesense-YYYY-MM-DD.sql.gz" /tmp/restore.sql.gz
sudo docker compose stop app
gunzip -c /tmp/restore.sql.gz | sudo docker compose exec -T mariadb sh -c 'MYSQL_PWD="$MARIADB_PASSWORD" exec mariadb -u"$MARIADB_USER" "$MARIADB_DATABASE"'
sudo docker compose exec -T redis sh -c 'redis-cli --no-auth-warning -a "$REDISCLI_AUTH" FLUSHALL'
sudo docker compose start app
rm /tmp/restore.sql.gz
```

덤프가 테이블을 지우고 다시 만들므로 기존 DB 위에 그대로 복원된다(로컬에서 삭제 → 복원 → 체크섬 일치 확인). 복원 뒤 할 일:
1. **모든 세션 끊기** — 백업 이후 회전·폐기된 Refresh Token이 백업 시점 상태(미폐기)로 되살아난다:
   `UPDATE refresh_token SET revoked_yn = TRUE;` (모두 다시 로그인)
2. **백업 이후의 삭제를 다시 한다** — 그사이 자동 파기된 탈퇴 계정은 다음 05:00 파기 배치가 다시 지운다. 보호책임자 요청으로 즉시 삭제한 계정은 다시 지워야 한다(처리 기록을 남겨 둔다).

### 백업 동작 확인

```bash
sudo systemctl start homesense-backup.service && journalctl -u homesense-backup -n 5
```

### 시크릿 바꾸기

SSM 값을 바꾼 뒤 서버에서 `sudo bash render-env.sh && sudo docker compose up -d`(바뀐 값을 쓰는 컨테이너만 다시 만든다).
**`DB_PASSWORD`·`DB_USERNAME`은 바꾸지 않는다** — MariaDB 계정은 볼륨을 처음 만들 때만 생긴다. 바꿔야 하면 DB에서 `ALTER USER`를 먼저 한다.

### 메모리

로컬 측정(2026-12-07, 전체 데이터, 동시 16요청 600건): app 최대 약 506MiB, MariaDB 약 313MiB, Redis 수 MiB.
컨테이너 상한 app 900m(힙 512m)·MariaDB 640m·Redis 256m·Caddy 128m, swap 2GB. 서버에서는 `sudo docker stats --no-stream`으로 본다.
