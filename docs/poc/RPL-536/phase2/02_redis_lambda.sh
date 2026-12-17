#!/usr/bin/env bash
# RPL-536: 임시 ElastiCache(t4g.micro) 시작 + Lambda 생성 (DB 없는 기본 프로필)
set -euo pipefail
S=/tmp/claude-0/s/415670732418/scratchpad
aws_() { "$S/awsiso/aws-poc" --profile rpl536-poc-apply "$@"; }
VPC=vpc-0450d6431bc98c338
SUBNETS="subnet-0eacf9f7d04fb6973 subnet-0f9b09a621f8d6f01"
SGL=$(cat "$S/poc/sg_lambda.txt"); B=$(cat "$S/poc/bucket.txt"); ROLE=$(cat "$S/poc/role_arn.txt")
TAGS='Key=rpl,Value=RPL-536 Key=purpose,Value=poc'

# Redis SG: Lambda SG 에서 6379 만 허용
SGR=$(aws_ ec2 create-security-group --group-name rpl536-poc-redis --description "RPL-536 POC Redis temporary" --vpc-id "$VPC" \
  --tag-specifications 'ResourceType=security-group,Tags=[{Key=rpl,Value=RPL-536},{Key=purpose,Value=poc}]' --query GroupId --output text)
echo "$SGR" > "$S/poc/sg_redis.txt"
aws_ ec2 authorize-security-group-ingress --group-id "$SGR" --protocol tcp --port 6379 --source-group "$SGL" >/dev/null
aws_ elasticache create-cache-subnet-group --cache-subnet-group-name rpl536-poc --cache-subnet-group-description "RPL-536 POC temporary" \
  --subnet-ids $SUBNETS --tags $TAGS >/dev/null
aws_ elasticache create-cache-cluster --cache-cluster-id rpl536-poc --engine redis --cache-node-type cache.t4g.micro --num-cache-nodes 1 \
  --cache-subnet-group-name rpl536-poc --security-group-ids "$SGR" --tags $TAGS --query CacheCluster.CacheClusterStatus --output text
echo "redis-sg $SGR"

# Lambda: IAM 전파 대기 후 생성
sleep 10
ENV=$(python3 -I - "$S/lp/nodb.env" <<'PY'
import json,sys
v=dict(l.strip().split("=",1) for l in open(sys.argv[1]) if "=" in l)
print(json.dumps({"Variables":v}))
PY
)
aws_ lambda create-function --function-name dev-platform-core-poc --runtime java21 --architectures x86_64 \
  --handler com.ranikunlabs.platform.core.lambda.PlatformCoreLambdaHandler::handleRequest \
  --role "$ROLE" --code "S3Bucket=$B,S3Key=platform-core-app-lambda.zip" --memory-size 1024 --timeout 60 \
  --vpc-config "SubnetIds=subnet-0eacf9f7d04fb6973,subnet-0f9b09a621f8d6f01,SecurityGroupIds=$SGL" \
  --environment "$ENV" --tags rpl=RPL-536,purpose=poc --query '[FunctionArn,State]' --output text
aws_ lambda wait function-active-v2 --function-name dev-platform-core-poc
aws_ lambda get-function-url-config --function-name dev-platform-core-poc 2>&1 | tail -1 | cut -c1-80
echo lambda-active
