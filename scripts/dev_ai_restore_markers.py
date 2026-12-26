#!/usr/bin/env python3
"""DynamoDB account-status 표를 복원한 뒤 기존 계정 행의 폐기 시각을 올린다 (RPL-535).

정본: docs/runbooks/account-status-pitr-restore.md §3-1, 계약 platform-v2-auth-contract.md §3.6 PITR 절차, 부록 N.5 복원.

하는 일: 복원 완료 시각 T로 행마다 revokedAfter·mcpRevokedAfter를 max(기존, T + 여유)로 올린다.
- 행을 새로 만들지 않는다(attribute_exists 조건). 값을 낮추지 않는다. 다른 속성은 건드리지 않는다.
- 버전(version)은 올리지 않는다. 계약 §17.2.a의 "마커 단독 갱신"과 같다. 대신 읽은 마커 값을 조건으로 건다.
- 기본은 미리보기(쓰기 0). 쓰려면 --execute, --confirm, --ticket, --ledger, --approval이 모두 필요하다.
- 복원한 두 표가 실제로 복원된 표이고 기대한 원본 표에서 나왔는지 DescribeTable로 확인한다(AWS 경로만).
- 끝나면 처음부터 다시 읽어 기준보다 낮은 행, 알 수 없는 행, 상태 행이 없는 계정이 0인지 확인한다. 그때만 완료를 출력한다.
- 출력과 대장에 계정 번호, 이메일, AWS 계정 번호를 남기지 않는다. 건수, 시각, 표 이름, 종료 코드만 남긴다.
"""
import argparse
import datetime
import json
import os
import re
import sys
import time
from collections import Counter
from urllib.parse import urlsplit

import boto3
from botocore.config import Config
from botocore.exceptions import BotoCoreError, ClientError

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
# 삭제 도구의 공용 함수를 그대로 쓴다. 이름과 동작이 같은지는 시험(test-dev-ai-restore-markers.py)이 확인한다.
import dev_ai_account_erasure as erase  # noqa: E402
from dev_ai_account_erasure import (  # noqa: E402
    CHANGED, FAILED, LEFTOVER, OK, OAUTH_TABLE, REFUSED, REGION, SSM_PREFIX, USAGE, LOCAL_TABLES, Stop)

TOOL_VERSION = "2"  # 대장에 남는다. 검사나 계산을 바꾸면 올린다.
# 여유 시간의 기본값과 허용 범위. 계약 O-2의 10초이고, 서버의 폐기 마커 설정과 같아야 한다(runbook §3-1).
CLOCK_SKEW_SECONDS = 10
SKEW_MIN, SKEW_MAX = 10, 30
# 복원 완료 시각이 이보다 오래되었으면 명시 확인 없이는 거부한다(도구의 잠정 기준, 계약 값 아님).
# 근거: T가 실제 복원 완료보다 이르면 그 사이에 발급된 토큰이 살아남는다. 복원 소요 시간은 UNKNOWN이므로 24시간을 넘기면 사람이 확인하게 한다.
RESTORE_MAX_AGE_SECONDS = 24 * 3600
MARKERS = ("revokedAfter", "mcpRevokedAfter")
STATES = frozenset({"ACTIVE", "INACTIVE", "SUSPENDED", "WITHDRAWN"})  # platform-core AccountStatus와 같다
TIME_RE = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
TABLE_NAME_RE = re.compile(r"[A-Za-z0-9_.-]{3,255}")  # ARN, 슬래시, 공백, 줄바꿈은 모두 거부한다
DIGITS = re.compile(r"[0-9]+")
CONFIRM_RE = re.compile(r"RESTORE-MARKERS (\S+) (\S+) ([0-9]+) ([0-9]+)")
ATTEMPTS = 3
ACCOUNT_RE = erase.UUID_RE
# 멈출 때 건수를 함께 내기 위해 마지막 검사 결과를 담는다. 계정 번호는 담지 않는다.
LAST = {}


class Target:
    def __init__(self, client, tables, executor, created=None):
        self.client, self.tables, self.executor, self.created = client, tables, executor, created


def table_name(value):
    if not isinstance(value, str) or not TABLE_NAME_RE.fullmatch(value):
        raise Stop("TABLE_NAME_INVALID", USAGE)
    return value


def trusted_value(raw, table=False):
    """SSM 값은 끝 줄바꿈·공백이 있거나 비어 있으면 거부한다. 표 이름이면 이름 형식도 본다."""
    if not isinstance(raw, str) or not raw or raw != raw.strip():
        raise Stop("TRUSTED_TARGET_INVALID", REFUSED)
    if table and not TABLE_NAME_RE.fullmatch(raw):
        raise Stop("TRUSTED_TARGET_INVALID", REFUSED)
    return raw


def validate_skew(value):
    if not isinstance(value, int) or not SKEW_MIN <= value <= SKEW_MAX:
        raise Stop("SKEW_OUT_OF_RANGE", USAGE)
    return value


def parse_restored_at(value):
    """UTC 형식(끝의 Z)만 받는다. 날짜가 실제로 있는지도 확인한다."""
    if not TIME_RE.fullmatch(value or ""):
        raise Stop("RESTORED_AT_FORMAT_INVALID", USAGE)
    try:
        moment = datetime.datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=datetime.timezone.utc)
    except ValueError:
        raise Stop("RESTORED_AT_FORMAT_INVALID", USAGE) from None
    return int(moment.timestamp())


NOTE = "생성 시각은 복원 완료 시각이 아니다. T는 표가 ACTIVE이고 트래픽이 닫힌 것을 확인한 뒤의 시각이어야 한다"


def utc_text(seconds):
    return datetime.datetime.fromtimestamp(seconds, tz=datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def check_restored_at(restored, now, confirmed_old, skew):
    # 미래 시각은 여유 시간 밖이면 거부한다. 경계값과 같은 값은 허용한다.
    if restored - now > skew:
        raise Stop("RESTORE_TIME_IN_FUTURE", REFUSED)
    if now - restored > RESTORE_MAX_AGE_SECONDS and not confirmed_old:
        raise Stop("RESTORE_TIME_TOO_OLD", REFUSED)


def check_restored_table(client, name, source, account_id):
    """복원이 끝났고, 기대한 원본 표에서 복원된 표인지 본다. 값이 없거나 읽지 못하면 거부한다. 반환: 표 생성 시각(epoch 초)."""
    try:
        table = (client.describe_table(TableName=name) or {}).get("Table")
    except (ClientError, BotoCoreError):
        raise Stop("RESTORED_TABLE_UNKNOWN", REFUSED) from None
    if not table:
        raise Stop("RESTORED_TABLE_UNKNOWN", REFUSED)
    if table.get("TableStatus") != "ACTIVE":
        raise Stop("RESTORED_TABLE_NOT_ACTIVE", REFUSED)
    summary = table.get("RestoreSummary")
    if not summary:
        raise Stop("RESTORED_TABLE_NOT_A_RESTORE", REFUSED)
    # DescribeTable 응답에서 복원 진행 여부는 RestoreSummary 안에 있다(최상위 Table에는 없다).
    if summary.get("RestoreInProgress") is not False:
        raise Stop("RESTORE_IN_PROGRESS_OR_UNKNOWN", REFUSED)
    # 원본 표는 SSM이 지금 가리키는 서비스 표여야 한다. SSM을 새 표로 바꾼 뒤에는 이 검사가 실패하며, 그때는 이 도구를 쓰지 않는다.
    if summary.get("SourceTableArn") != f"arn:aws:dynamodb:{REGION}:{account_id}:table/{source}":
        raise Stop("RESTORE_SOURCE_MISMATCH", REFUSED)
    created = table.get("CreationDateTime")
    if created is None:
        raise Stop("RESTORED_TABLE_UNKNOWN", REFUSED)
    return int(created.timestamp())


def connect_restore(args):
    """복원한 표 이름이 지금 서비스 중인 표 이름과 같으면 거부한다. 이 거부를 끄는 옵션은 만들지 않는다."""
    status_name = table_name(args.restored_status_table)
    identity_name = table_name(args.restored_identity_table)
    if args.region != REGION:
        raise Stop("REGION_NOT_ALLOWED", REFUSED)
    options = {"region_name": REGION, "config": Config(
        retries={"mode": "standard", "max_attempts": 4}, ignore_configured_endpoint_urls=True)}
    given = {"status": status_name, "identity": identity_name}
    if args.local_endpoint:
        url = urlsplit(args.local_endpoint)
        if url.scheme != "http" or url.hostname not in ("127.0.0.1", "localhost") or url.username:
            raise Stop("LOCAL_ENDPOINT_NOT_LOOPBACK", REFUSED)
        serving = {"identity": LOCAL_TABLES["identity"], "status": LOCAL_TABLES["status"],
                   "handoff": LOCAL_TABLES["handoff"], "oauth": LOCAL_TABLES["oauth"]}
        if given["status"] in serving.values() or given["identity"] in serving.values() or given["status"] == given["identity"]:
            raise Stop("RESTORED_TABLE_IS_SERVING", REFUSED)
        client = boto3.client("dynamodb", endpoint_url=args.local_endpoint, aws_access_key_id="local",
                              aws_secret_access_key="local", **options)
        return Target(client, given, "local")
    if any(name.startswith("AWS_ENDPOINT_URL") for name in os.environ):
        raise Stop("ENDPOINT_OVERRIDE_NOT_ALLOWED", REFUSED)
    if not re.fullmatch(r"[0-9]{12}", args.aws_account_id or ""):
        raise Stop("AWS_ACCOUNT_REQUIRED", USAGE)
    caller = boto3.client("sts", **options).get_caller_identity()
    if caller["Account"] != args.aws_account_id:
        raise Stop("AWS_ACCOUNT_MISMATCH", REFUSED)
    ssm = boto3.client("ssm", **options)

    def trusted(name, table=False):
        # 현재 서비스 중인 이름은 삭제 도구와 같은 SSM 고정 경로에서 읽는다. 값은 이 도구가 쓰지 않는다.
        value = ssm.get_parameter(Name=SSM_PREFIX + name, WithDecryption=False)["Parameter"]["Value"]
        return trusted_value(value, table)

    if trusted("aws-account-id") != args.aws_account_id or trusted("region") != REGION:
        raise Stop("TRUSTED_TARGET_MISMATCH", REFUSED)
    serving = {"identity": trusted("identity-table", True), "status": trusted("account-status-table", True),
               "handoff": trusted("handoff-table", True), "oauth": OAUTH_TABLE}
    if given["status"] in serving.values() or given["identity"] in serving.values() or given["status"] == given["identity"]:
        raise Stop("RESTORED_TABLE_IS_SERVING", REFUSED)
    role = re.search(r":assumed-role/([^/]+)/", caller["Arn"])
    if not role:
        raise Stop("CALLER_NOT_A_ROLE", REFUSED)
    client = boto3.client("dynamodb", **options)
    created = {"status": check_restored_table(client, status_name, serving["status"], args.aws_account_id),
               "identity": check_restored_table(client, identity_name, serving["identity"], args.aws_account_id)}
    return Target(client, given, role[1], created)


def classify_status(item):
    """정상 행이면 (계정 번호, 상태, {마커: 값 또는 None}), 아니면 None. 계정 번호는 반환값에만 쓰고 출력하지 않는다."""
    def s(name):
        return item.get(name, {}).get("S")

    def n(name):
        value = item.get(name, {})
        if not value:
            return None
        return int(value["N"]) if set(value) == {"N"} and DIGITS.fullmatch(value["N"]) else "BAD"

    account = s("accountId")
    if not account or not ACCOUNT_RE.fullmatch(account) or s("accountStatus") not in STATES or n("version") in (None, "BAD"):
        return None
    old = {name: n(name) for name in MARKERS}
    if "BAD" in old.values():
        return None
    return account, s("accountStatus"), old


def survey(target, goal):
    """표 전체를 끝까지 읽는다. 쓰지 않는다."""
    stats = Counter()
    pending = []  # (계정 번호, 마커별 읽은 값)
    status_accounts = set()
    for item in erase.scan(target, "status"):
        parsed = classify_status(item)
        if parsed is None:
            stats["unknown_rows"] += 1
            continue
        account, _state, old = parsed
        status_accounts.add(account)
        stats["checked"] += 1
        if (old["revokedAfter"] is None) != (old["mcpRevokedAfter"] is None):
            stats["one_marker_only"] += 1
        if any(value is None or value < goal for value in old.values()):
            pending.append((account, old))
            stats["to_update"] += 1
        else:
            stats["already_high"] += 1
    profile_accounts = set()
    for item in erase.scan(target, "identity"):
        pk, sk = item.get("pk", {}).get("S", ""), item.get("sk", {}).get("S")
        if sk == "PROFILE" and pk.startswith("ACCT#") and ACCOUNT_RE.fullmatch(pk[5:]):
            profile_accounts.add(pk[5:])
    stats["profile_rows"] = len(profile_accounts)
    stats["status_row_missing"] = len(profile_accounts - status_accounts)
    LAST.update(counted(stats))
    return pending, stats


def counted(stats):
    """출력과 대장에 넣는 건수 모음. 계정 번호는 들어가지 않는다."""
    keys = ("checked", "profile_rows", "to_update", "already_high", "one_marker_only", "unknown_rows", "status_row_missing")
    return {key: stats.get(key, 0) for key in keys}


def phrase(table, restored, count, skew):
    return f"RESTORE-MARKERS {table} {restored} {count} {skew}"


def raise_row(target, account, old, goal):
    """행 하나의 두 마커를 max(기존, goal)로 올린다. 읽은 값이 그대로일 때만 쓴다(조건부). 행은 새로 만들지 않는다."""
    names, values, sets, conditions = {"#id": "accountId"}, {}, [], ["attribute_exists(#id)"]
    for index, name in enumerate(MARKERS):
        attr, goal_value, seen = f"#m{index}", f":g{index}", old[name]
        names[attr] = name
        values[goal_value] = {"N": str(max(seen or 0, goal))}
        sets.append(f"{attr} = {goal_value}")
        if seen is None:
            conditions.append(f"attribute_not_exists({attr})")
        else:
            conditions.append(f"{attr} = :o{index}")
            values[f":o{index}"] = {"N": str(seen)}
    target.client.update_item(
        TableName=target.tables["status"], Key={"accountId": {"S": account}},
        UpdateExpression="SET " + ", ".join(sets), ConditionExpression=" AND ".join(conditions),
        ExpressionAttributeNames=names, ExpressionAttributeValues=values)


def raise_pending(target, pending, goal):
    """대상 행을 하나씩 올린다. 조건이 어긋나면 그 행만 다시 읽어 판정하고, 여러 번 어긋나면 멈춘다."""
    written = skipped = 0
    for account, old in pending:
        for attempt in range(ATTEMPTS):
            try:
                raise_row(target, account, old, goal)
                written += 1
                break
            except target.client.exceptions.ConditionalCheckFailedException:
                current = target.client.get_item(TableName=target.tables["status"], Key={"accountId": {"S": account}},
                                                 ConsistentRead=True).get("Item")
                if current is None:
                    raise Stop("ROW_GONE_DURING_RESTORE", CHANGED) from None
                parsed = classify_status(current)
                if parsed is None:
                    raise Stop("UNKNOWN_ROW_DURING_RESTORE", REFUSED) from None
                old = parsed[2]
                if all(value is not None and value >= goal for value in old.values()):
                    skipped += 1
                    break
                time.sleep(0.1 * 2 ** attempt)
        else:
            raise Stop("ROW_CHANGED_DURING_RESTORE", CHANGED)
    return written, skipped


def run(args, now):
    LAST.clear()
    skew = validate_skew(args.skew_seconds)
    goal_base = parse_restored_at(args.restored_at)
    check_restored_at(goal_base, now, args.confirm_old_restore_time, skew)
    target = connect_restore(args)
    if target.created and goal_base < max(target.created.values()):
        # 복원 완료 시각은 표가 만들어진 뒤여야 한다. 이르면 잘못된 T다.
        raise Stop("RESTORED_AT_BEFORE_TABLE_CREATED", REFUSED)
    goal = goal_base + skew
    pending, stats = survey(target, goal)
    if stats["checked"] == 0 or stats["profile_rows"] == 0:
        raise Stop("RESTORED_TABLE_EMPTY", REFUSED)
    if stats["unknown_rows"] or stats["status_row_missing"]:
        # 쓰기 전에 멈춘다. 알 수 없는 행이나 상태 행이 없는 계정은 사람이 원인을 본 뒤 다시 실행한다.
        raise Stop("UNKNOWN_ROWS_FOUND" if stats["unknown_rows"] else "STATUS_ROW_MISSING_ACCOUNTS", REFUSED)
    table, identity = args.restored_status_table, args.restored_identity_table
    expected = phrase(table, args.restored_at, len(pending), skew)
    if not args.execute:
        created = ({"status_table_created_at": utc_text(target.created["status"]),
                    "identity_table_created_at": utc_text(target.created["identity"])} if target.created else {})
        say(step="restore-markers", mode="preview", table=table, identity_table=identity, restored_at=args.restored_at,
            skew_seconds=skew, written=0, confirm=expected, note=NOTE, **created, **counted(stats))
        return OK
    if not args.ticket or not args.ledger or not args.approval:
        raise Stop("LEDGER_AND_APPROVAL_REQUIRED", USAGE)
    match = CONFIRM_RE.fullmatch(args.confirm or "")
    if not match or match[1] != table or match[2] != args.restored_at or int(match[4]) != skew:
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    # 미리보기 뒤 대상 수가 달라졌으면 멈춘다. 중단 뒤 재실행은 미리보기를 다시 돌려 나온 수로 확인한다.
    if int(match[3]) != len(pending):
        raise Stop("TARGET_COUNT_CHANGED", REFUSED)
    if args.confirm != expected:
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    with erase.open_ledger(args, target) as book:
        ledger = book.about(None, "restore_markers", None)
        meta = {"restored_at": args.restored_at, "table": table, "identity_table": identity, "goal": goal,
                "skew_seconds": skew, "restore_tool_version": TOOL_VERSION, "to_update": len(pending)}
        with erase.recorded(ledger, "restore_markers", meta):
            written, skipped = raise_pending(target, pending, goal)
        ledger.write("restore_markers_counts", {"written": written, "skipped_already_high": skipped})
        # 끝난 뒤 처음부터 다시 읽는다. 기준보다 낮은 행이 하나라도 있으면 실패다.
        _, after = survey(target, goal)
        verified = not (after["to_update"] or after["unknown_rows"] or after["status_row_missing"])
        ledger.write("restore_markers_verified" if verified else "restore_markers_verify_failed", counted(after),
                     "OK" if verified else "ROWS_REMAIN")
    say(step="restore-markers", mode="execute", table=table, identity_table=identity, restored_at=args.restored_at,
        skew_seconds=skew, written=written, skipped_already_high=skipped, **counted(after))
    if not verified:
        raise Stop("RESTORE_VERIFY_FAILED", LEFTOVER)
    print("완료")
    return OK


def say(**fields):
    print(json.dumps(fields, sort_keys=True))


def parser():
    root = erase.QuietParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter, allow_abbrev=False)
    root.add_argument("--region", required=True)
    root.add_argument("--restored-status-table", required=True, help="복원한 account-status 표 이름. 기본값이 없다. ARN은 안 된다")
    root.add_argument("--restored-identity-table", required=True, help="복원한 identity 표 이름. 상태 행이 없는 계정을 세는 데 쓴다")
    root.add_argument("--restored-at", required=True, help="T(UTC, 예: 2026-12-26T01:02:03Z). 복원 완료 시각이 아니라, 표가 ACTIVE이고 트래픽이 닫힌 뒤의 시각이다. 생성 시각이 아니다")
    root.add_argument("--skew-seconds", type=int, default=CLOCK_SKEW_SECONDS,
                      help="서버 폐기 마커 설정과 같은 값. 10~30만 받는다. 기본 10")
    root.add_argument("--aws-account-id")
    root.add_argument("--local-endpoint", help="시험 전용")
    root.add_argument("--confirm-old-restore-time", action="store_true", help="T가 24시간을 넘게 지났음을 확인했을 때만 쓴다")
    root.add_argument("--execute", action="store_true")
    root.add_argument("--confirm")
    root.add_argument("--ticket", type=erase.ticket)
    root.add_argument("--ledger")
    root.add_argument("--approval", type=erase.approval)
    return root


def main(argv=None):
    try:
        args = parser().parse_args(sys.argv[1:] if argv is None else argv)
        return run(args, int(time.time()))
    except Stop as stop:
        say(stopped=stop.code, **LAST)
        return stop.exit_code
    except ClientError as error:
        say(stopped="AWS_ERROR", type=str(error.response.get("Error", {}).get("Code", "UNKNOWN")), **LAST)
    except Exception as error:  # 오류 원문에는 행 값이 섞일 수 있어 종류만 남긴다.
        say(stopped="UNEXPECTED_ERROR", type=type(error).__name__, **LAST)
    return FAILED


if __name__ == "__main__":
    sys.exit(main())
