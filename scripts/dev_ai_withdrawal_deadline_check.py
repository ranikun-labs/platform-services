#!/usr/bin/env python3
"""탈퇴 계정의 문서 삭제 기한(120시간) 매일 확인 도구 (RPL-633). 읽기만 한다. 사용법: docs/runbooks/dev-ai-account-erasure.md §9

계정 상태 표를 끝까지 읽어 WITHDRAWN 계정을 찾고, 각 계정의 문서 허브 자료를 강한 일관 읽기로 확인해 분류한다.
- DONE: 닫힘 표시(사용량 CLOSED)가 있고 남은 자료 0건
- PENDING: 닫힘 표시가 없거나 자료가 남았고 기한 전. 기한까지 하루 이하면 due_soon에도 든다
- OVERDUE: 닫힘 표시가 없거나 자료가 남았고 기한이 지났다. now >= withdrawnAt + 5일(120시간)이면 넘긴 것이다
- UNREADABLE: 확인하지 못했다(시각 없음·읽을 수 없음·미래로 크게 찍힘, 모르는 행, 상태 값이 이상함, 조회 실패, 시간 부족).
  0건으로 세지 않는다.
닫힘 표시가 없는 계정은 not_closed로 따로 센다. 닫힘 표시와 상태 행은 91일 뒤 정리(W6)에서 한 거래로 함께 지워지므로,
정리가 끝난 정상 계정은 상태 표에 남지 않아 이 도구가 세지 않는다.

지우거나 쓰지 않는다. 호출하는 DynamoDB API는 Scan, Query, DescribeTable뿐이다(상태 표 이름 확인을 위해 SSM GetParameter를 한 번 쓴다).
출력에는 건수와 상태만 남긴다. 계정 번호·문서 번호·이메일·예외 원문은 남기지 않는다.
지표는 CloudWatch EMF 형식의 로그 한 줄로 남긴다(PutMetricData 권한 불필요).

종료 코드: 0 모두 확인했고 넘긴 것 없음 / 10 넘긴 계정 있음 / 11 일부 또는 전부 확인 불가 / 2 설정 오류.
둘 다 해당하면 11을 내고 출력에 overdue 건수를 함께 남긴다.

환경 변수: DEV_AI_ACCOUNT_STATUS_TABLE(계정 상태 표), DEV_AI_DOCUMENT_HUB_TABLE(문서 허브 표).
표 이름은 기존 삭제 도구의 상수와 맞아야 한다. 계정 상태 표 이름은 SSM에서 읽은 값과 맞아야 한다.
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
# 운영 이름: 허브는 기존 삭제 도구의 상수, 상태 표는 SSM의 신뢰된 값(erasure 도구와 같은 경로)이다.
PROD_HUB_TABLE = erase.DOCUMENT_HUB_TABLE
TRUSTED_STATUS_PARAMETER = erase.SSM_PREFIX + "account-status-table"
# 시험용 로컬 이름(erasure 도구의 LOCAL_* 상수). 클라이언트를 주입한 실행에서만 허용한다.
LOCAL_STATUS_TABLE, LOCAL_HUB_TABLE = erase.LOCAL_TABLES["status"], erase.LOCAL_DOCUMENT_HUB
# 문서 삭제 기한: DEV_AI_HUB_ERASE_DEADLINE_HOURS(기본 120시간, 96~120만 받는다). 문서 허브 전용이다.
# 하한 96시간: 첫 실행은 탈퇴 뒤 24~48시간 사이다. 하루 한 번 실행으로 기한 안에 세 번이 들어가야 한다(계약 §10.2).
DEADLINE_ENV = "DEV_AI_HUB_ERASE_DEADLINE_HOURS"
DEFAULT_DEADLINE_HOURS, MIN_DEADLINE_HOURS, MAX_DEADLINE_HOURS = 120, 96, 120
DEADLINE_SECONDS = DEFAULT_DEADLINE_HOURS * 3600
SOON_SECONDS = erase.DAY
# withdrawnAt은 epoch 초다(erase.parse_status와 같다). 이보다 미래로 크게 찍힌 값은 읽을 수 없는 값으로 본다.
CLOCK_SKEW_SECONDS = 3600
# 호출 한 번의 최악 시간: (연결 2초 + 읽기 5초) × 전체 시도 2회(재시도 1회) + 재시도 대기 1초 = 15초.
# botocore의 max_attempts는 재시도 횟수다(전체 시도는 그보다 하나 많다). 남은 시간이 여유보다 적으면 새 호출을 하지 않는다.
CALL_CONNECT_SECONDS, CALL_READ_SECONDS, CALL_RETRIES = 2, 5, 1
WORST_CALL_MS = ((CALL_CONNECT_SECONDS + CALL_READ_SECONDS) * (CALL_RETRIES + 1) + 1) * 1000
TIME_RESERVE_MS = 30000
METRIC_NAMESPACE = "DevAI/DocumentHub"
METRIC_COMPLETED = "WithdrawalCheckCompleted"
METRIC_OVERDUE = "WithdrawalOverdueAccounts"
METRIC_DUE_SOON = "WithdrawalDueSoonAccounts"
METRIC_UNREADABLE = "WithdrawalUnreadableAccounts"
OK, OVERDUE_FOUND, INCOMPLETE, USAGE = 0, 10, 11, 2
WITHDRAWN = erase.WITHDRAWN
# Java AccountStatus 열거형(identity/core/AccountStatus.java)의 네 값. 이 밖의 값은 읽을 수 없는 행이다.
ACCOUNT_STATUSES = frozenset({"ACTIVE", "INACTIVE", "SUSPENDED", "WITHDRAWN"})
HUB_KEY_SHAPE = {"pk": "HASH", "sk": "RANGE"}
STATUS_PROJECTION = "#id, #st, #w"
STATUS_NAMES = {"#id": "accountId", "#st": "accountStatus", "#w": "withdrawnAt"}
DONE, PENDING, OVERDUE, UNREADABLE = "DONE", "PENDING", "OVERDUE", "UNREADABLE"
SUMMARY_KEYS = ("result", "exit_code", "status_rows", "withdrawn", "done", "pending", "due_soon", "overdue",
                "not_closed", "unreadable")
EMF_UNIT = "Count"


class Budget(Exception):
    """남은 시간이 부족하다. 확인이 끝나지 않은 것이다."""


class BudgetedSsm:
    """SSM 읽기 한 번도 남은 시간 확인을 거친다. 설정값 확인도 함수 전체 시간 안에서 끝나야 한다."""

    def __init__(self, ssm, remaining_ms):
        self._ssm, self._remaining_ms = ssm, remaining_ms

    def get_parameter(self, **arguments):
        if self._remaining_ms is not None and self._remaining_ms() < TIME_RESERVE_MS:
            raise Budget()
        return self._ssm.get_parameter(**arguments)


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


def trusted_status_name(ssm):
    value = ssm.get_parameter(Name=TRUSTED_STATUS_PARAMETER, WithDecryption=False)["Parameter"]["Value"]
    if not value.strip():
        raise erase.Stop("TRUSTED_TARGET_BLANK", USAGE)
    return value


def resolve_tables(environ, local, ssm=None):
    """표 이름을 받는다. 형식이 틀리거나 비었거나 기존 도구의 이름과 다르면 멈춘다. 값은 출력하지 않는다."""
    status_name, hub_name = environ.get(STATUS_ENV, ""), environ.get(HUB_ENV, "")
    if not (TABLE_NAME_RE.fullmatch(status_name) and TABLE_NAME_RE.fullmatch(hub_name)):
        raise erase.Stop("TABLE_NAME_INVALID", USAGE)
    if local:
        expected = (LOCAL_STATUS_TABLE, LOCAL_HUB_TABLE)
    else:
        expected = (trusted_status_name(ssm), PROD_HUB_TABLE)
    if (status_name, hub_name) != expected:
        raise erase.Stop("TABLE_NOT_ALLOWED", USAGE)
    return status_name, hub_name


def reject_endpoint_override(environ):
    """실제 AWS 주소를 다른 곳으로 돌리는 환경 변수가 있으면 시작하지 않는다(erasure 도구와 같다)."""
    if any(name.startswith("AWS_ENDPOINT_URL") for name in environ):
        raise erase.Stop("ENDPOINT_OVERRIDE_NOT_ALLOWED", USAGE)


def hub_shape_matches(table):
    """허브 표의 키 구조가 pk HASH, sk RANGE이고 둘 다 문자열인지 확인한다."""
    keys = {key["AttributeName"]: key["KeyType"] for key in table.get("KeySchema", [])}
    types = {attr["AttributeName"]: attr["AttributeType"] for attr in table.get("AttributeDefinitions", [])}
    return keys == HUB_KEY_SHAPE and types.get("pk") == "S" and types.get("sk") == "S"


def scan_status(client, table):
    """상태 표를 끝까지 읽는다. 반환: (읽은 전체 행 수, WITHDRAWN 계정 목록, 읽을 수 없는 행 수).
    목록의 항목은 (계정 번호, 탈퇴 시각 epoch 초 또는 None). 계정 번호는 메모리에만 둔다."""
    arguments = {"TableName": table, "ConsistentRead": True, "Select": "SPECIFIC_ATTRIBUTES",
                 "ProjectionExpression": STATUS_PROJECTION, "ExpressionAttributeNames": dict(STATUS_NAMES)}
    rows, accounts, unreadable = 0, [], 0
    while True:
        page = client.scan(**arguments)
        for item in page.get("Items", []):
            rows += 1
            account = erase.text(item, "accountId")
            if not isinstance(account, str) or not erase.UUID_RE.fullmatch(account):
                unreadable += 1  # 키가 없거나 형식이 다른 행은 어느 계정인지 알 수 없다
                continue
            state = erase.text(item, "accountStatus")
            if state not in ACCOUNT_STATUSES:
                unreadable += 1
                continue
            if state != WITHDRAWN:
                if "withdrawnAt" in item:  # 탈퇴가 아닌데 탈퇴 시각이 있으면 이상한 행이다
                    unreadable += 1
                continue
            accounts.append((account, erase.epoch(item, "withdrawnAt")))
        if not page.get("LastEvaluatedKey"):
            return rows, accounts, unreadable
        arguments["ExclusiveStartKey"] = page["LastEvaluatedKey"]


def check_account(client, hub, account, withdrawn_at, now, deadline_seconds=DEADLINE_SECONDS):
    """계정 하나를 분류한다. 반환: (상태, 하루 안 기한인지, 닫힘 표시가 없는지). 계정 번호와 행 내용은 돌려주지 않는다."""
    if withdrawn_at is None or withdrawn_at > now + CLOCK_SKEW_SECONDS:
        return UNREADABLE, False, False
    try:
        found = erase.read_document_hub(erase.Target(client, {"hub": hub}, "", "deadline-check"), account)
    except Budget:
        raise
    except Exception:  # 조회 실패의 원문은 남기지 않는다. 실패는 0건이 아니다.
        return UNREADABLE, False, False
    if found.unknown:
        return UNREADABLE, False, False
    closed = found.usage_status == "CLOSED"
    if closed and not found.rows:
        return DONE, False, False
    deadline = withdrawn_at + deadline_seconds
    if now >= deadline:
        return OVERDUE, False, not closed
    return PENDING, deadline - now <= SOON_SECONDS, not closed


def finish(summary, result):
    summary["result"] = result
    if result != "COMPLETE":
        summary["exit_code"] = INCOMPLETE
    else:
        summary["exit_code"] = OVERDUE_FOUND if summary["overdue"] else OK
    return summary


def empty_summary():
    summary = {key: 0 for key in SUMMARY_KEYS}
    summary["scanned"] = False
    return summary


def run_check(client, status_table, hub_table, now=None, remaining_ms=None, deadline_seconds=DEADLINE_SECONDS):
    """판정 한 번. 건수와 상태만 담은 요약을 돌려준다. remaining_ms는 남은 밀리초를 돌려주는 함수다(없으면 시간 제한 없음)."""
    now = time.time() if now is None else now
    budget = BudgetedClient(client, remaining_ms)
    summary = empty_summary()
    try:
        table = budget.describe_table(TableName=hub_table)["Table"]
    except Budget:
        return finish(summary, "TIME_BUDGET_EXCEEDED")
    except ClientError as error:
        missing = error.response.get("Error", {}).get("Code") == "ResourceNotFoundException"
        return finish(summary, "HUB_TABLE_MISSING" if missing else "HUB_TABLE_UNREADABLE")
    except Exception:
        return finish(summary, "HUB_TABLE_UNREADABLE")
    if not hub_shape_matches(table):
        return finish(summary, "HUB_TABLE_SHAPE_MISMATCH")
    try:
        rows, accounts, broken = scan_status(budget, status_table)
    except Budget:
        return finish(summary, "TIME_BUDGET_EXCEEDED")
    except Exception:
        return finish(summary, "STATUS_TABLE_UNREADABLE")
    summary["scanned"] = True
    summary["status_rows"], summary["withdrawn"], summary["unreadable"] = rows, len(accounts), broken
    if rows == 0:
        return finish(summary, "STATUS_TABLE_EMPTY")  # 0행은 확인한 것이 아니다
    result = "COMPLETE"
    for index, (account, withdrawn_at) in enumerate(accounts):
        try:
            state, soon, not_closed = check_account(budget, hub_table, account, withdrawn_at, now, deadline_seconds)
        except Budget:
            # 확인하지 못한 계정은 모두 확인 불가로 센다. 일부만 보고 성공으로 끝내지 않는다.
            summary["unreadable"] += len(accounts) - index
            result = "TIME_BUDGET_EXCEEDED"
            break
        if state == UNREADABLE:
            summary["unreadable"] += 1
            continue
        summary[{DONE: "done", PENDING: "pending", OVERDUE: "overdue"}[state]] += 1
        summary["due_soon"] += soon
        summary["not_closed"] += not_closed
    if result == "COMPLETE" and summary["unreadable"]:
        result = "UNREADABLE_ACCOUNTS"
    return finish(summary, result)


def say(**fields):
    print(json.dumps(fields, sort_keys=True))


def publish(summary, timestamp_ms):
    """요약 한 줄과 EMF 지표 한 줄을 남긴다. 모든 확인이 끝난 뒤 맨 마지막에만 Completed를 낸다."""
    say(**{key: summary[key] for key in SUMMARY_KEYS})
    if not summary["scanned"]:
        return  # 상태 표를 끝까지 읽지 못했다. 건수가 없으므로 지표도 내지 않는다.
    values = {METRIC_OVERDUE: summary["overdue"], METRIC_DUE_SOON: summary["due_soon"],
              METRIC_UNREADABLE: summary["unreadable"]}
    if summary["result"] == "COMPLETE":
        values[METRIC_COMPLETED] = 1
    names = [{"Name": name, "Unit": EMF_UNIT} for name in values]  # Completed를 넣은 뒤에 만든다
    body = {"_aws": {"Timestamp": timestamp_ms, "CloudWatchMetrics": [
        {"Namespace": METRIC_NAMESPACE, "Dimensions": [[]], "Metrics": names}]}, **values}
    print(json.dumps(body, sort_keys=True))


def aws_config():
    """모든 AWS 호출의 시간 제한과 재시도 한도. 한 번의 최악 시간은 WORST_CALL_MS다."""
    return Config(retries={"mode": "standard", "max_attempts": CALL_RETRIES}, connect_timeout=CALL_CONNECT_SECONDS,
                  read_timeout=CALL_READ_SECONDS, ignore_configured_endpoint_urls=True)


def dynamo_client():
    return boto3.client("dynamodb", region_name=REGION, config=aws_config())


def ssm_client():
    return boto3.client("ssm", region_name=REGION, config=aws_config())


def remaining_of(context):
    return None if context is None else context.get_remaining_time_in_millis


def deadline_seconds_of(environ):
    """문서 허브 삭제 기한(초). 없으면 120시간. 숫자가 아니거나 96~120시간 밖이면 멈춘다."""
    raw = environ.get(DEADLINE_ENV, "")
    if raw == "":
        return DEFAULT_DEADLINE_HOURS * 3600
    if not re.fullmatch(r"[0-9]{1,4}", raw) or not MIN_DEADLINE_HOURS <= int(raw) <= MAX_DEADLINE_HOURS:
        raise erase.Stop("DEADLINE_HOURS_INVALID", USAGE)
    return int(raw) * 3600


def run_from_environment(client, local, ssm, remaining_ms=None):
    reject_endpoint_override(os.environ)
    try:
        status, hub = resolve_tables(os.environ, local, BudgetedSsm(ssm, remaining_ms) if ssm is not None else None)
    except Budget:
        return finish(empty_summary(), "TIME_BUDGET_EXCEEDED")
    return run_check(client, status, hub, remaining_ms=remaining_ms, deadline_seconds=deadline_seconds_of(os.environ))


class QuietParser(argparse.ArgumentParser):
    def error(self, _message):  # 기본 메시지는 잘못 붙여 넣은 값을 그대로 되풀이한다. 여기서는 코드만 낸다.
        raise erase.Stop("ARGUMENT_ERROR", USAGE)


def main(argv=None, client=None, ssm=None, local=None):
    """client, ssm, local은 시험용이다. 운영 실행은 셋 다 주지 않는다. local은 기본으로 client를 주입했는지 본다."""
    parser = QuietParser(description="탈퇴 계정의 문서 삭제 기한 확인(읽기만). 표 이름은 환경 변수로 받는다.")
    try:
        parser.parse_args(argv)  # 인자는 받지 않는다. 있으면 ARGUMENT_ERROR(종료 2)로 끝난다.
        local = client is not None if local is None else local
        if ssm is None and not local:
            ssm = ssm_client()
        summary = run_from_environment(client or dynamo_client(), local, ssm)
    except erase.Stop as stop:
        say(result=stop.code, exit_code=stop.exit_code)
        return stop.exit_code
    except Exception:  # 예외 종류와 원문은 남기지 않는다. SSM 실패도 여기서 확인 불가로 끝난다.
        say(result="CHECK_FAILED", exit_code=INCOMPLETE)
        return INCOMPLETE
    publish(summary, int(time.time() * 1000))
    return summary["exit_code"]


def handler(event, context, client=None, ssm=None, local=None):
    """Lambda 진입점. event 내용은 읽지도 기록하지도 않는다. 확인이 끝나지 않으면 예외로 끝나 Lambda Errors에 잡힌다."""
    del event
    try:
        local = client is not None if local is None else local
        if ssm is None and not local:
            ssm = ssm_client()
        summary = run_from_environment(client or dynamo_client(), local, ssm, remaining_ms=remaining_of(context))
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
