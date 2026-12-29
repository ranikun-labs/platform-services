#!/usr/bin/env bash
# DEV 문서 허브 Lambda 배포·되돌리기 결과 분류 (RPL-633). 사용법: dev-document-hub-classify.sh <작업 result> <deploy_state>
# 출력: SUCCESS | SKIPPED | BLOCKED | FAILED 중 하나.
# 규칙은 ranikun-labs/platform-infra 고정 커밋 412c089e의 docs/dev-lambda-release.md 12.2절(deploy_state)과 같다.
#   SUCCESS: deployed(새 버전 배포 + 공개 확인 통과), already_deployed(같은 파일이 이미 배포돼 있고 별칭을 옮기지 않았다.
#            공개 확인 통과), rolled_back(되돌리기 완료). 문서 허브는 web 별칭 401 확인(12.3.1절)을 통과해야 deployed가 된다.
#            확인 권한이나 동시 실행 상한이 없으면 deployed_unverified(실패)다. 401 통과는 저장·조회와 mcp를 증명하지 않는다.
#   SKIPPED(작업 result가 success일 때만): already_at_target(되돌리기 대상이 이미 현재 버전), superseded(dev에 더 새 커밋,
#            이 실행은 별칭을 옮기지 않았다). 배포 성공으로 적지 않는다.
#   BLOCKED: blocked_db_migration(쓰기 전 멈춤), 빈 상태 + result failure는 BLOCKED가 아니다(아래).
#   FAILED : deployed_unverified(새 버전은 공개됐지만 확인 못 함), reverted, failed_manual_required,
#            빈 상태 + 실패(쓰기 여부 확인 필요: 요약 단계가 따로 적는다), 빈 상태 + success/cancelled, 모르는 값 전부(fail closed)
# 스위치 꺼짐은 이 스크립트가 아니라 호출 워크플로의 요약 단계가 따로 적는다.
set -euo pipefail
result="${1:-}"
state="${2:-}"
case "$state" in
  deployed|rolled_back|already_deployed)
    if [[ "$result" == "success" ]]; then echo SUCCESS; else echo FAILED; fi ;;
  already_at_target|superseded)
    if [[ "$result" == "success" ]]; then echo SKIPPED; else echo FAILED; fi ;;
  blocked_db_migration)
    if [[ "$result" == "failure" ]]; then echo BLOCKED; else echo FAILED; fi ;;
  deployed_unverified|reverted|failed_manual_required)
    echo FAILED ;;
  "")
    # No state: the run may have written something before it stopped. Never BLOCKED (that would mean "nothing written").
    echo FAILED ;;
  *)
    echo FAILED ;;
esac
