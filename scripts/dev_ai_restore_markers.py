#!/usr/bin/env python3
"""DynamoDB account-status 표를 복원한 뒤 기존 계정 행의 폐기 시각을 올린다 (RPL-535).

정본: docs/runbooks/account-status-pitr-restore.md §3, 계약 platform-v2-auth-contract.md §3.6 PITR 절차, 부록 N.5 복원.

하는 일: 복원 완료 시각 T로 행마다 revokedAfter·mcpRevokedAfter를 max(기존, T + 10초)로 올린다.
- 행을 새로 만들지 않는다(attribute_exists 조건). 값을 낮추지 않는다. 다른 속성은 건드리지 않는다.
- 버전(version)은 올리지 않는다. 계약 §17.2.a의 "마커 단독 갱신"과 같다. 대신 읽은 마커 값을 조건으로 건다.
- 기본은 미리보기(쓰기 0). 쓰려면 --execute, --confirm(표 이름·T·대상 수), --ticket, --ledger, --approval이 모두 필요하다.
- 끝나면 처음부터 다시 읽어 기준보다 낮은 행, 알 수 없는 행, 상태 행이 없는 계정이 0인지 확인한다. 그때만 완료를 출력한다.
- 출력과 대장에 계정 번호, 이메일, AWS 계정 번호를 남기지 않는다. 건수, T, 표 이름, 종료 코드만 남긴다.

사용법(요약):
  미리보기: python3 scripts/dev_ai_restore_markers.py --region ap-northeast-2 --restored-status-table <표> --restored-identity-table <표> --restored-at <UTC>
  실행: 위 명령에 --execute --confirm "RESTORE-MARKERS <표> <T> <대상 수>" --ticket DSR-... --ledger <0600 파일> --approval <키>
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
from botocore.exceptions import ClientError

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
# 삭제 도구의 공용 함수를 그대로 쓴다. 이름과 동작이 같은지는 시험(test-dev-ai-restore-markers.py)이 확인한다.
import dev_ai_account_erasure as erase  # noqa: E402
from dev_ai_account_erasure import (  # noqa: E402
    CHANGED, FAILED, LEFTOVER, OK, REFUSED, USAGE, LOCAL_TABLES, OAUTH_TABLE, REGION, SSM_PREFIX, Stop)

# 계약 O-2(시계 오차 허용값)의 기본값 10초. 인증 코드(DevAiAuthProperties.DEFAULT_TOKEN_CLOCK_SKEW_SECONDS)와 같다.
# 계약 3차 정정에서 30초 변경 여부가 Owner 결정 대기다. 그 결정이 나면 이 값과 코드 기본값을 함께 바꾼다.
CLOCK_SKEW_SECONDS = 10
# 복원 완료 시각이 이보다 오래되었으면 명시 확인 없이는 거부한다(도구의 잠정 기준, 계약 값 아님).
# 근거: T가 실제 복원 완료보다 이르면 그 사이에 발급된 토큰이 살아남는다. 복원 소요 시간은 UNKNOWN이므로 24시간을 넘기면 사람이 확인하게 한다.
RESTORE_MAX_AGE_SECONDS = 24 * 3600
MARKERS = ("revokedAfter", "mcpRevokedAfter")
STATES = frozenset({"ACTIVE", "INACTIVE", "SUSPENDED", "WITHDRAWN"})  # platform-core AccountStatus와 같다
TIME_RE = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
DIGITS = re.compile(r"[0-9]+")
CONFIRM_RE = re.compile(r"RESTORE-MARKERS (\S+) (\S+) ([0-9]+)")
ATTEMPTS = 3
ACCOUNT_RE = erase.UUID_RE


class Target:
    def __init__(self, client, tables, executor):
        self.client, self.tables, self.executor = client, tables, executor


def parse_restored_at(value):
    """UTC 형식(끝의 Z)만 받는다. 날짜가 실제로 있는지도 확인한다."""
    if not TIME_RE.fullmatch(value or ""):
        raise Stop("RESTORED_AT_FORMAT_INVALID", USAGE)
    try:
        moment = datetime.datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=datetime.timezone.utc)
    except ValueError:
        raise Stop("RESTORED_AT_FORMAT_INVALID", USAGE) from None
    return int(moment.timestamp())


def check_restored_at(restored, now, confirmed_old):
    # 미래 시각은 시계 오차 밖이면 거부한다. 경계값과 같은 값은 허용한다(계약 O-2의 경계 규칙과 맞춘다).
    if restored - now > CLOCK_SKEW_SECONDS:
        raise Stop("RESTORE_TIME_IN_FUTURE", REFUSED)
    if now - restored > RESTORE_MAX_AGE_SECONDS and not confirmed_old:
        raise Stop("RESTORE_TIME_TOO_OLD", REFUSED)


def connect_restore(args):
    """복원한 표 이름이 지금 서비스 중인 표 이름과 같으면 거부한다. 이 거부를 끄는 옵션은 만들지 않는다."""
    if args.region != REGION:
        raise Stop("REGION_NOT_ALLOWED", REFUSED)
    options = {"region_name": REGION, "config": Config(
        retries={"mode": "standard", "max_attempts": 4}, ignore_configured_endpoint_urls=True)}
    given = {"status": args.restored_status_table, "identity": args.restored_identity_table}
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

    def trusted(name):
        # 현재 서비스 중인 이름은 삭제 도구와 같은 SSM 고정 경로에서 읽는다. 값은 이 도구가 쓰지 않는다.
        value = ssm.get_parameter(Name=SSM_PREFIX + name, WithDecryption=False)["Parameter"]["Value"]
        if not value.strip():
            raise Stop("TRUSTED_TARGET_BLANK", REFUSED)
        return value

    if trusted("aws-account-id") != args.aws_account_id or trusted("region") != REGION:
        raise Stop("TRUSTED_TARGET_MISMATCH", REFUSED)
    serving = {"identity": trusted("identity-table"), "status": trusted("account-status-table"),
               "handoff": trusted("handoff-table"), "oauth": OAUTH_TABLE}
    if given["status"] in serving.values() or given["identity"] in serving.values() or given["status"] == given["identity"]:
        raise Stop("RESTORED_TABLE_IS_SERVING", REFUSED)
    role = re.search(r":assumed-role/([^/]+)/", caller["Arn"])
    if not role:
        raise Stop("CALLER_NOT_A_ROLE", REFUSED)
    client = boto3.client("dynamodb", **options)
    return Target(client, given, role[1])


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
    stats["status_row_missing"] = len(profile_accounts - status_accounts)
    return pending, stats


def counted(stats):
    """출력과 대장에 넣는 건수 모음. 계정 번호는 들어가지 않는다."""
    keys = ("checked", "to_update", "already_high", "one_marker_only", "unknown_rows", "status_row_missing")
    return {key: stats.get(key, 0) for key in keys}


def phrase(table, restored, count):
    return f"RESTORE-MARKERS {table} {restored} {count}"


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
    goal_base = parse_restored_at(args.restored_at)
    check_restored_at(goal_base, now, args.confirm_old_restore_time)
    goal = goal_base + CLOCK_SKEW_SECONDS
    target = connect_restore(args)
    pending, stats = survey(target, goal)
    if stats["unknown_rows"] or stats["status_row_missing"]:
        # 쓰기 전에 멈춘다. 알 수 없는 행이나 상태 행이 없는 계정은 사람이 원인을 본 뒤 다시 실행한다.
        raise Stop("UNKNOWN_ROWS_FOUND" if stats["unknown_rows"] else "STATUS_ROW_MISSING_ACCOUNTS", REFUSED)
    table = args.restored_status_table
    expected = phrase(table, args.restored_at, len(pending))
    if not args.execute:
        say(step="restore-markers", mode="preview", table=table, restored_at=args.restored_at, written=0,
            confirm=expected, **counted(stats))
        return OK
    if not args.ticket or not args.ledger or not args.approval:
        raise Stop("LEDGER_AND_APPROVAL_REQUIRED", USAGE)
    match = CONFIRM_RE.fullmatch(args.confirm or "")
    if not match or match[1] != table or match[2] != args.restored_at:
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    # 미리보기 뒤 대상 수가 달라졌으면 멈춘다. 중단 뒤 재실행은 미리보기를 다시 돌려 나온 수로 확인한다.
    if int(match[3]) != len(pending):
        raise Stop("TARGET_COUNT_CHANGED", REFUSED)
    if args.confirm != expected:
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    with erase.open_ledger(args, target) as book:
        ledger = book.about(None, "restore_markers", None)
        with erase.recorded(ledger, "restore_markers", {"restored_at": args.restored_at, "to_update": len(pending)}):
            written, skipped = raise_pending(target, pending, goal)
        ledger.write("restore_markers_counts", {"written": written, "skipped_already_high": skipped})
        # 끝난 뒤 처음부터 다시 읽는다. 기준보다 낮은 행이 하나라도 있으면 실패다.
        _, after = survey(target, goal)
        verified = not (after["to_update"] or after["unknown_rows"] or after["status_row_missing"])
        ledger.write("restore_markers_verified" if verified else "restore_markers_verify_failed", counted(after),
                     "OK" if verified else "ROWS_REMAIN")
    say(step="restore-markers", mode="execute", table=table, restored_at=args.restored_at, written=written,
        skipped_already_high=skipped, **counted(after))
    if not verified:
        raise Stop("RESTORE_VERIFY_FAILED", LEFTOVER)
    print("완료")
    return OK


def say(**fields):
    print(json.dumps(fields, sort_keys=True))


def parser():
    root = erase.QuietParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter, allow_abbrev=False)
    root.add_argument("--region", required=True)
    root.add_argument("--restored-status-table", required=True, help="복원한 account-status 표 이름. 기본값이 없다")
    root.add_argument("--restored-identity-table", required=True, help="복원한 identity 표 이름. 상태 행이 없는 계정을 세는 데 쓴다")
    root.add_argument("--restored-at", required=True, help="복원 완료 시각 T, UTC 형식(예: 2026-12-26T01:02:03Z)")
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
        say(stopped=stop.code)
        return stop.exit_code
    except ClientError as error:
        say(stopped="AWS_ERROR", type=str(error.response.get("Error", {}).get("Code", "UNKNOWN")))
    except Exception as error:  # 오류 원문에는 행 값이 섞일 수 있어 종류만 남긴다.
        say(stopped="UNEXPECTED_ERROR", type=type(error).__name__)
    return FAILED


if __name__ == "__main__":
    sys.exit(main())
