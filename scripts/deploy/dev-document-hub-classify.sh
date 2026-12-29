#!/usr/bin/env bash
# DEV 문서 허브 Lambda 배포·되돌리기 결과 분류 (RPL-633). 사용법: dev-document-hub-classify.sh <작업 result> <deploy_state>
# 출력: SUCCESS | SKIPPED | BLOCKED | FAILED 중 하나.
# 규칙은 ranikun-labs/platform-infra 고정 커밋 f3c043a3의 docs/dev-lambda-release.md 12.2절(deploy_state)과 같다.
#   SUCCESS: deployed(새 버전 배포 + 공개 확인 통과), rolled_back(되돌리기 완료)
#   SKIPPED(작업 result가 success일 때만): already_deployed, already_at_target, superseded. 배포 성공으로 적지 않는다.
#   BLOCKED: blocked_db_migration(쓰기 전 멈춤), 빈 상태 + 작업 result failure(쓰기 전 거절)
#   FAILED : deployed_unverified(문서 허브는 공개 확인이 없어 여기로 끝난다), reverted, failed_manual_required,
#            빈 상태 + success/cancelled 등, 모르는 값 전부(fail closed)
# 스위치 꺼짐은 이 스크립트가 아니라 호출 워크플로의 요약 단계가 "배포 안 함"으로 따로 적는다.
set -euo pipefail
result="${1:-}"
state="${2:-}"
case "$state" in
  deployed|rolled_back)
    if [[ "$result" == "success" ]]; then echo SUCCESS; else echo FAILED; fi ;;
  already_deployed|already_at_target|superseded)
    if [[ "$result" == "success" ]]; then echo SKIPPED; else echo FAILED; fi ;;
  blocked_db_migration)
    if [[ "$result" == "failure" ]]; then echo BLOCKED; else echo FAILED; fi ;;
  deployed_unverified|reverted|failed_manual_required)
    echo FAILED ;;
  "")
    if [[ "$result" == "failure" ]]; then echo BLOCKED; else echo FAILED; fi ;;
  *)
    echo FAILED ;;
esac
