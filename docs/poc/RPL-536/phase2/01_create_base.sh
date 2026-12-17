#!/usr/bin/env bash
# RPL-536: IAM Role, S3 버킷+zip, Lambda SG 생성 (승인 범위). 모든 리소스 태그 rpl=RPL-536,purpose=poc
set -euo pipefail
S=/tmp/claude-0/s/415670732418/scratchpad
aws_() { "$S/awsiso/aws-poc" --profile rpl536-poc-apply "$@"; }
VPC=vpc-0450d6431bc98c338

printf '%s' '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}' > "$S/poc/trust.json"
aws_ iam create-role --role-name dev-platform-core-poc-role \
  --assume-role-policy-document "file://$S/poc/trust.json" \
  --tags Key=rpl,Value=RPL-536 Key=purpose,Value=poc --query Role.Arn --output text | tee "$S/poc/role_arn.txt"
aws_ iam attach-role-policy --role-name dev-platform-core-poc-role \
  --policy-arn arn:aws:iam::aws:policy/service-role/AWSLambdaVPCAccessExecutionRole
echo role-ok

B="rpl536-poc-$(date +%s)"; echo "$B" > "$S/poc/bucket.txt"
aws_ s3api create-bucket --bucket "$B" --create-bucket-configuration LocationConstraint=ap-northeast-2 --output text >/dev/null
aws_ s3api put-public-access-block --bucket "$B" --public-access-block-configuration BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
aws_ s3api put-bucket-tagging --bucket "$B" --tagging 'TagSet=[{Key=rpl,Value=RPL-536},{Key=purpose,Value=poc}]'
aws_ s3 cp /home/user/pc-lambda-poc/platform-core/app/build/lambda/platform-core-app-lambda.zip "s3://$B/platform-core-app-lambda.zip" --only-show-errors
echo "upload-ok $B"

aws_ ec2 create-security-group --group-name rpl536-poc-lambda --description "RPL-536 POC Lambda temporary" --vpc-id "$VPC" \
  --tag-specifications 'ResourceType=security-group,Tags=[{Key=rpl,Value=RPL-536},{Key=purpose,Value=poc}]' \
  --query GroupId --output text | tee "$S/poc/sg_lambda.txt"
