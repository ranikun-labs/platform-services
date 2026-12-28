#!/usr/bin/env python3
"""탈퇴 계정의 문서 삭제 기한(7일) 매일 확인 도구 (RPL-633). 읽기만 한다. 사용법: docs/runbooks/dev-ai-account-erasure.md §9

탈퇴한 계정(상태 WITHDRAWN)마다 문서 허브의 남은 자료를 강한 일관 읽기로 확인하고 분류한다.
- DONE: 남은 자료 0건(사용량이 없거나 CLOSED)
- PENDING: 자료가 남았고 기한 전. 기한까지 하루 이하면 DUE_SOON 건수에도 든다.
- OVERDUE: 자료가 남았고 기한이 지났다. now >= withdrawnAt + 7일이면 넘긴 것이다.
- UNREADABLE: 확인하지 못했다. 시각이 없거나 읽을 수 없거나, 모르는 행이 있거나, 조회가 실패하거나, 시간이 부족한 경우다.
  0건으로 세지 않는다. 사용량이 OPEN이면 자료가 남은 것으로 본다.

지우거나 쓰지 않는다. 호출하는 DynamoDB API는 Scan, Query, DescribeTable뿐이다.
출력에는 건수와 상태만 남긴다. 계정 번호·문서 번호·이메일·예외 원문은 남기지 않는다.
지표는 CloudWatch EMF 형식의 로그 한 줄로 남긴다(PutMetricData 권한 불필요).

종료 코드: 0 모두 확인했고 넘긴 것 없음 / 10 넘긴 계정 있음 / 11 일부 또는 전부 확인 불가 / 2 설정 오류.
둘 다 해당하면 11을 내고 출력에 overdue 건수를 함께 남긴다.

환경 변수: DEV_AI_ACCOUNT_STATUS_TABLE(계정 상태 표), DEV_AI_DOCUMENT_HUB_TABLE(문서 허브 표).
Lambda 진입점은 handler(event, context)다. event는 읽지도 기록하지도 않는다.
"""
import argparse
import json
import os
import re
import sys
import time

import boto3
from botocore.config import Config
from botocore.exceptions import ClientError

import dev_ai_account_erasure as erase

REGION = erase.REGION
STATUS_ENV, HUB_ENV = "DEV_AI_ACCOUNT_STATUS_TABLE", "DEV_AI_DOCUMENT_HUB_TABLE"
TABLE_NAME_RE = re.compile(r"[A-Za-z0-9_.-]{3,255}")
# 문서 삭제 기한. 문서 허브 계약 §10.0·§10.2의 7일이며 법률 확인 전 잠정값이다.
DEADLINE_SECONDS = 7 * erase.DAY
SOON_SECONDS = erase.DAY
# withdrawnAt은 epoch 초다(erase.parse_status와 같다). 이보다 미래로 크게 찍힌 값은 읽을 수 없는 값으로 본다.
CLOCK_SKEW_SECONDS = 3600
# 남은 시간이 이보다 적으면 확인을 멈춘다. 결과와 지표를 내보낼 여유다.
TIME_RESERVE_MS = 20000
METRIC_NAMESPACE = "DevAI/DocumentHub"
METRIC_COMPLETED = "WithdrawalCheckCompleted"
METRIC_OVERDUE = "WithdrawalOverdueAccounts"
METRIC_DUE_SOON = "WithdrawalDueSoonAccounts"
METRIC_UNREADABLE = "WithdrawalUnreadableAccounts"
OK, OVERDUE_FOUND, INCOMPLETE, USAGE = 0, 10, 11, 2
WITHDRAWN = erase.WITHDRAWN
STATUS_PROJECTION = "#id, #st, #w"
STATUS_NAMES = {"#id": "accountId", "#st": "accountStatus", "#w": "withdrawnAt"}
DONE, PENDING, OVERDUE, UNREADABLE = "DONE", "PENDING", "OVERDUE", "UNREADABLE"
COUNT_KEY = {DONE: "done", PENDING: "pending", OVERDUE: "overdue", UNREADABLE: "unreadable"}
SUMMARY_KEYS = ("result", "exit_code", "withdrawn", "done", "pending", "due_soon", "overdue", "unreadable")
DEADLINE_EXECUTOR = "deadline-check"  # erase.Target의 실행 주체 이름. 이 도구에서는 쓰지 않는 값이다.


class Budget(Exception):
    """남은 시간이 부족하다. 확인이 끝나지 않은 것이다."""


class BudgetedClient:
    """읽기 API 세 개만 넘긴다. 쓰기 API는 이 래퍼를 통해 호출할 수 없다. 호출 앞마다 남은 시간을 본다."""

    def __init__(self, client, remaining_ms):
        self._client, self._remaining_ms = client, remaining_ms

    def _check(self):
        if self._remaining_ms is not None and self._remaining_ms() < TIME_RESERVE_MS:
            raise Budget()

    def describe_table(self, **arguments):
        self._check()
        return self._client.describe_table(**arguments)

    def scan(self, **arguments):
        self._check()
        return self._client.scan(**arguments)

    def query(self, **arguments):
        self._check()
        return self._client.query(**arguments)


def withdrawn_accounts(client, table):
    """상태 표를 끝까지 읽어 WITHDRAWN 계정과 탈퇴 시각(epoch 초)을 모은다. 한 페이지라도 빠지면 예외로 끝난다."""
    arguments = {"TableName": table, "ConsistentRead": True, "ProjectionExpression": STATUS_PROJECTION,
                 "ExpressionAttributeNames": dict(STATUS_NAMES)}
    found = []
    while True:
        page = client.scan(**arguments)
        for item in page.get("Items", []):
            if erase.text(item, "accountStatus") == WITHDRAWN:
                found.append((erase.text(item, "accountId") or "", erase.epoch(item, "withdrawnAt")))
        if not page.get("LastEvaluatedKey"):
            return found
        arguments["ExclusiveStartKey"] = page["LastEvaluatedKey"]


def check_account(client, hub, account, withdrawn_at, now):
    """계정 하나를 분류한다. 반환: (상태, 기한까지 하루 이하 남았는지). 계정 번호와 행 내용은 돌려주지 않는다."""
    if withdrawn_at is None or withdrawn_at > now + CLOCK_SKEW_SECONDS or not erase.UUID_RE.fullmatch(account):
        return UNREADABLE, False
    try:
        found = erase.read_document_hub(erase.Target(client, {"hub": hub}, "", DEADLINE_EXECUTOR), account)
    except Budget:
        raise
    except Exception:  # 조회 실패의 원문은 남기지 않는다. 실패는 0건이 아니다.
        return UNREADABLE, False
    if found.unknown:
        return UNREADABLE, False
    if len(found.rows) + (found.usage_status == "OPEN") == 0:
        return DONE, False
    deadline = withdrawn_at + DEADLINE_SECONDS
    if now >= deadline:
        return OVERDUE, False
    return PENDING, deadline - now <= SOON_SECONDS


def finish(summary, result):
    summary["result"] = result
    if result != "COMPLETE":
        summary["exit_code"] = INCOMPLETE
    else:
        summary["exit_code"] = OVERDUE_FOUND if summary["overdue"] else OK
    return summary


def run_check(client, status_table, hub_table, now=None, remaining_ms=None):
    """판정 한 번. 건수와 상태만 담은 요약을 돌려준다. remaining_ms는 남은 밀리초를 돌려주는 함수다(없으면 시간 제한 없음)."""
    now = time.time() if now is None else now
    budget = BudgetedClient(client, remaining_ms)
    summary = {key: 0 for key in SUMMARY_KEYS}
    summary["scanned"] = False
    try:
        budget.describe_table(TableName=hub_table)
    except Budget:
        return finish(summary, "TIME_BUDGET_EXCEEDED")
    except ClientError as error:
        missing = error.response.get("Error", {}).get("Code") == "ResourceNotFoundException"
        return finish(summary, "HUB_TABLE_MISSING" if missing else "HUB_TABLE_UNREADABLE")
    except Exception:
        return finish(summary, "HUB_TABLE_UNREADABLE")
    try:
        accounts = withdrawn_accounts(budget, status_table)
    except Budget:
        return finish(summary, "TIME_BUDGET_EXCEEDED")
    except Exception:
        return finish(summary, "STATUS_TABLE_UNREADABLE")
    summary["scanned"], summary["withdrawn"] = True, len(accounts)
    result = "COMPLETE"
    for index, (account, withdrawn_at) in enumerate(accounts):
        try:
            state, soon = check_account(budget, hub_table, account, withdrawn_at, now)
        except Budget:
            # 확인하지 못한 계정은 모두 확인 불가로 센다. 일부만 보고 성공으로 끝내지 않는다.
            summary["unreadable"] += len(accounts) - index
            result = "TIME_BUDGET_EXCEEDED"
            break
        summary[COUNT_KEY[state]] += 1
        summary["due_soon"] += soon
    if result == "COMPLETE" and summary["unreadable"]:
        result = "UNREADABLE_ACCOUNTS"
    return finish(summary, result)


def say(**fields):
    print(json.dumps(fields, sort_keys=True))


def publish(summary, timestamp_ms):
    """요약 한 줄과 EMF 지표 한 줄을 남긴다. 판정이 끝나지 않았으면 Completed를 내지 않는다."""
    say(**{key: summary[key] for key in SUMMARY_KEYS})
    if not summary["scanned"]:
        return  # 상태 표를 끝까지 읽지 못했다. 건수가 없으므로 지표도 내지 않는다.
    values = {METRIC_OVERDUE: summary["overdue"], METRIC_DUE_SOON: summary["due_soon"],
              METRIC_UNREADABLE: summary["unreadable"]}
    if summary["result"] == "COMPLETE":
        values[METRIC_COMPLETED] = 1
    names = [{"Name": name, "Unit": "Count"} for name in values]  # Completed를 넣은 뒤에 만든다
    body = {"_aws": {"Timestamp": timestamp_ms, "CloudWatchMetrics": [
        {"Namespace": METRIC_NAMESPACE, "Dimensions": [[]], "Metrics": names}]}, **values}
    print(json.dumps(body, sort_keys=True))


def table_names(environ):
    status, hub = environ.get(STATUS_ENV, ""), environ.get(HUB_ENV, "")
    if not (TABLE_NAME_RE.fullmatch(status) and TABLE_NAME_RE.fullmatch(hub)):
        raise erase.Stop("TABLE_NAME_INVALID", USAGE)  # 값은 출력하지 않는다
    if status == hub:
        raise erase.Stop("TABLE_NAMES_SAME", USAGE)
    return status, hub


def reject_endpoint_override(environ):
    """실제 AWS 주소를 다른 곳으로 돌리는 환경 변수가 있으면 시작하지 않는다(erasure 도구와 같다)."""
    if any(name.startswith("AWS_ENDPOINT_URL") for name in environ):
        raise erase.Stop("ENDPOINT_OVERRIDE_NOT_ALLOWED", USAGE)


def dynamo_client():
    return boto3.client("dynamodb", region_name=REGION, config=Config(
        retries={"mode": "standard", "max_attempts": 3}, connect_timeout=5, read_timeout=10,
        ignore_configured_endpoint_urls=True))


def remaining_of(context):
    return None if context is None else context.get_remaining_time_in_millis


def main(argv=None, client=None):
    parser = argparse.ArgumentParser(description="탈퇴 계정의 문서 삭제 기한 확인(읽기만). 표 이름은 환경 변수로 받는다.")
    parser.parse_args(argv)  # 인자는 받지 않는다. 있으면 2로 끝난다.
    try:
        status, hub = table_names(os.environ)
        reject_endpoint_override(os.environ)
        summary = run_check(client or dynamo_client(), status, hub)
    except erase.Stop as stop:
        say(result=stop.code, exit_code=stop.exit_code)
        return stop.exit_code
    except Exception:  # 예외 종류와 원문은 남기지 않는다
        say(result="CHECK_FAILED", exit_code=INCOMPLETE)
        return INCOMPLETE
    publish(summary, int(time.time() * 1000))
    return summary["exit_code"]


def handler(event, context, client=None):
    """Lambda 진입점. event 내용은 읽지도 기록하지도 않는다. 확인이 끝나지 않으면 예외로 끝나 Lambda Errors에 잡힌다."""
    del event
    try:
        status, hub = table_names(os.environ)
        reject_endpoint_override(os.environ)
        summary = run_check(client or dynamo_client(), status, hub, remaining_ms=remaining_of(context))
    except erase.Stop as stop:
        raise RuntimeError(stop.code) from None
    except Exception:
        raise RuntimeError("CHECK_FAILED") from None
    publish(summary, int(time.time() * 1000))
    if summary["exit_code"] == INCOMPLETE:
        raise RuntimeError("WITHDRAWAL_CHECK_INCOMPLETE")
    return {key: summary[key] for key in SUMMARY_KEYS}


if __name__ == "__main__":
    sys.exit(main())
