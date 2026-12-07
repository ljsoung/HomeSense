#!/usr/bin/env bash
# AWS 쪽 1회 설정. CloudShell(서울 리전)에서 hmss IAM 사용자로 실행한다.
#   bash aws-setup.sh i-0123456789abcdef0
# 여러 번 실행해도 안전하다.
set -euo pipefail

INSTANCE_ID="${1:?사용법: bash aws-setup.sh <EC2 인스턴스 ID>}"
REGION=ap-northeast-2
GITHUB_REPO=ljsoung/HomeSense
EC2_ROLE=homesense-ec2-role
DEPLOY_ROLE=homesense-github-deploy
export AWS_DEFAULT_REGION=$REGION

CALLER=$(aws sts get-caller-identity --query Arn --output text)
[[ $CALLER != *:root ]] || { echo "루트 계정입니다. hmss IAM 사용자로 실행하세요." >&2; exit 1; }
ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
BUCKET="homesense-backup-$ACCOUNT"

echo "== 1. 백업 버킷 $BUCKET"
aws s3api head-bucket --bucket "$BUCKET" 2>/dev/null ||
  aws s3api create-bucket --bucket "$BUCKET" --create-bucket-configuration LocationConstraint=$REGION >/dev/null
aws s3api put-public-access-block --bucket "$BUCKET" --public-access-block-configuration \
  BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
aws s3api put-bucket-lifecycle-configuration --bucket "$BUCKET" --lifecycle-configuration \
  '{"Rules":[{"ID":"expire-7d","Status":"Enabled","Filter":{"Prefix":""},"Expiration":{"Days":7}}]}'
aws ssm put-parameter --name /homesense/prod/BACKUP_BUCKET --type String --value "$BUCKET" --overwrite >/dev/null

echo "== 2. EC2 역할 (SSM 접속·시크릿 읽기·SES 발송·백업)"
aws iam get-role --role-name $EC2_ROLE >/dev/null 2>&1 ||
  aws iam create-role --role-name $EC2_ROLE --assume-role-policy-document \
  '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}' >/dev/null
aws iam attach-role-policy --role-name $EC2_ROLE --policy-arn arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore
aws iam put-role-policy --role-name $EC2_ROLE --policy-name homesense-app --policy-document "{
  \"Version\":\"2012-10-17\",\"Statement\":[
    {\"Effect\":\"Allow\",\"Action\":\"ssm:GetParametersByPath\",\"Resource\":[
      \"arn:aws:ssm:$REGION:$ACCOUNT:parameter/homesense/prod\",\"arn:aws:ssm:$REGION:$ACCOUNT:parameter/homesense/prod/*\"]},
    {\"Effect\":\"Allow\",\"Action\":[\"ses:SendEmail\",\"ses:SendRawEmail\"],\"Resource\":\"*\",
      \"Condition\":{\"StringEquals\":{\"ses:FromAddress\":\"noreply@hmss.site\"}}},
    {\"Effect\":\"Allow\",\"Action\":[\"s3:PutObject\",\"s3:GetObject\"],\"Resource\":\"arn:aws:s3:::$BUCKET/*\"},
    {\"Effect\":\"Allow\",\"Action\":\"s3:ListBucket\",\"Resource\":\"arn:aws:s3:::$BUCKET\"}
  ]}"
if ! aws iam get-instance-profile --instance-profile-name $EC2_ROLE >/dev/null 2>&1; then
  aws iam create-instance-profile --instance-profile-name $EC2_ROLE >/dev/null
  aws iam add-role-to-instance-profile --instance-profile-name $EC2_ROLE --role-name $EC2_ROLE
  sleep 15   # IAM 전파 대기
fi
CURRENT=$(aws ec2 describe-iam-instance-profile-associations \
  --filters Name=instance-id,Values="$INSTANCE_ID" Name=state,Values=associated,associating \
  --query 'IamInstanceProfileAssociations[0].IamInstanceProfile.Arn' --output text)
if [[ $CURRENT == None ]]; then
  aws ec2 associate-iam-instance-profile --instance-id "$INSTANCE_ID" --iam-instance-profile Name=$EC2_ROLE >/dev/null
elif [[ $CURRENT != */$EC2_ROLE ]]; then
  echo "인스턴스에 이미 다른 역할이 연결돼 있습니다: $CURRENT" >&2
  echo "콘솔(EC2 → 작업 → 보안 → IAM 역할 수정)에서 $EC2_ROLE 로 바꾼 뒤 다시 실행하세요." >&2
  exit 1
fi

echo "== 3. 메타데이터 hop limit 2 (컨테이너 안에서 인스턴스 역할 사용)"
aws ec2 modify-instance-metadata-options --instance-id "$INSTANCE_ID" \
  --http-endpoint enabled --http-tokens required --http-put-response-hop-limit 2 >/dev/null

echo "== 4. 고정 IP"
EIP=$(aws ec2 describe-addresses --filters Name=instance-id,Values="$INSTANCE_ID" --query 'Addresses[0].PublicIp' --output text)
if [[ $EIP == None ]]; then
  ALLOC=$(aws ec2 allocate-address --domain vpc --query AllocationId --output text)
  aws ec2 associate-address --instance-id "$INSTANCE_ID" --allocation-id "$ALLOC" >/dev/null
  EIP=$(aws ec2 describe-addresses --allocation-ids "$ALLOC" --query 'Addresses[0].PublicIp' --output text)
fi

echo "== 5. 보안 그룹 80/443"
SG=$(aws ec2 describe-instances --instance-ids "$INSTANCE_ID" \
  --query 'Reservations[0].Instances[0].SecurityGroups[0].GroupId' --output text)
for port in 80 443; do
  out=$(aws ec2 authorize-security-group-ingress --group-id "$SG" --protocol tcp --port $port --cidr 0.0.0.0/0 2>&1) ||
    [[ $out == *InvalidPermission.Duplicate* ]] || { echo "$out" >&2; exit 1; }
done

echo "== 6. GitHub Actions 배포 역할 (main 브랜치만, 이 인스턴스만)"
OIDC_ARN="arn:aws:iam::$ACCOUNT:oidc-provider/token.actions.githubusercontent.com"
aws iam get-open-id-connect-provider --open-id-connect-provider-arn "$OIDC_ARN" >/dev/null 2>&1 ||
  aws iam create-open-id-connect-provider --url https://token.actions.githubusercontent.com --client-id-list sts.amazonaws.com \
    --thumbprint-list 6938fd4d98bab03faadb97b34396831e3780aea1 >/dev/null   # GitHub에는 쓰이지 않지만 옛 CLI가 필수로 요구한다
# 2026-07-15 이후 만든 저장소는 sub에 숫자 ID가 붙는다. 두 형식을 모두 허용한다.
read -r OWNER_ID REPO_ID < <(curl -fsS "https://api.github.com/repos/$GITHUB_REPO" |
  python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["owner"]["id"], d["id"])')
SUB_PLAIN="repo:$GITHUB_REPO:ref:refs/heads/main"
SUB_ID="repo:${GITHUB_REPO%/*}@$OWNER_ID/${GITHUB_REPO#*/}@$REPO_ID:ref:refs/heads/main"
TRUST="{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\"$OIDC_ARN\"},
  \"Action\":\"sts:AssumeRoleWithWebIdentity\",\"Condition\":{\"StringEquals\":{
  \"token.actions.githubusercontent.com:aud\":\"sts.amazonaws.com\",
  \"token.actions.githubusercontent.com:sub\":[\"$SUB_PLAIN\",\"$SUB_ID\"]}}}]}"
if aws iam get-role --role-name $DEPLOY_ROLE >/dev/null 2>&1; then
  aws iam update-assume-role-policy --role-name $DEPLOY_ROLE --policy-document "$TRUST"
else
  aws iam create-role --role-name $DEPLOY_ROLE --assume-role-policy-document "$TRUST" >/dev/null
fi
aws iam put-role-policy --role-name $DEPLOY_ROLE --policy-name homesense-deploy --policy-document "{
  \"Version\":\"2012-10-17\",\"Statement\":[
    {\"Effect\":\"Allow\",\"Action\":\"ssm:SendCommand\",\"Resource\":[
      \"arn:aws:ec2:$REGION:$ACCOUNT:instance/$INSTANCE_ID\",\"arn:aws:ssm:$REGION::document/AWS-RunShellScript\"]},
    {\"Effect\":\"Allow\",\"Action\":\"ssm:GetCommandInvocation\",\"Resource\":\"*\"}
  ]}"

DISK=$(aws ec2 describe-volumes --filters Name=attachment.instance-id,Values="$INSTANCE_ID" --query 'Volumes[0].Size' --output text)
ARCH=$(aws ec2 describe-instances --instance-ids "$INSTANCE_ID" --query 'Reservations[0].Instances[0].[InstanceType,Architecture]' --output text)

echo
echo "================ 완료 ================"
echo "인스턴스       : $INSTANCE_ID ($ARCH, 디스크 ${DISK}GB)"
echo "Elastic IP     : $EIP   → 가비아 DNS A 레코드 'api'"
echo "백업 버킷      : $BUCKET"
echo "GitHub Secrets : EC2_INSTANCE_ID     = $INSTANCE_ID"
echo "                 AWS_DEPLOY_ROLE_ARN = arn:aws:iam::$ACCOUNT:role/$DEPLOY_ROLE"
if (( DISK < 20 )); then
  echo
  echo "[주의] 디스크 ${DISK}GB는 부족합니다. EC2 콘솔 → 볼륨 → 수정에서 30GB(gp3)로 늘린 뒤 인스턴스를 재부팅하세요."
fi
