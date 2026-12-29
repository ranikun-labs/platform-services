#!/usr/bin/env python3
"""문서 허브 백업 복원 뒤 다시 지우는 도구 (RPL-633, 문서 허브 계약 §10.3 갈래 A).

복원한 새 표에서 (1) 탈퇴 계정의 허브 자료를 계정 대장 기준으로 다시 지우고 (2) 옛 표의 지움 표시(DEL)가 가리키는
문서를 새 표에서 다시 지운다. 기본은 점검만 한다(dry-run). 실행은 --execute, --account-ledger, --run-ledger,
확인 문구 "REDELETE <티켓> <계정 수> <표시 수>"가 모두 있어야 한다.

- 옛 표는 기존 삭제 도구(connect)가 신뢰 기준(SSM 또는 로컬 상수)과 대조한 표만 쓴다. CLI 이름은 믿지 않는다.
- 계정 단위 정리와 허브 읽기·지우기는 기존 삭제 도구 함수를 그대로 쓴다.
- 복원 표에 자료가 있는 계정은 대장에 없거나 진행 중이어도 상태 표를 본다. WITHDRAWN이면 허브 자료를 다시 지운다.
  상태를 확인하지 못한 계정이 하나라도 있으면 아무것도 쓰지 않고 실패로 끝낸다. 그때는 허브를 열지 않는다.
- 쓰는 표는 복원한 문서 허브 표뿐이다. 상태 표는 읽기와 거래의 조건 확인에만 쓴다.
- 계정 대장은 기존 삭제 도구와 같은 잠금으로 연다. 두 도구가 동시에 돌지 않는다. 대장 줄별 처리는 classify에 있다.
- 지원하지 않음(열지 않음): 보관본(옮겨 둔 표시) 복원, 옛 표를 읽을 수 없을 때, 상태 행이 INACTIVE로 남은 미인증 계정(사람 확인).
- 도구가 증명할 수 없는 것(트래픽 닫힘, 백업 보존 35일, 옛 표 온전성, Identity 재조정)은 사람 확인 코드로만 낸다.
  도구 확인이 통과해도 "열어도 됨"이라고 판단하지 않는다. PASSED가 뜻하는 범위는 출력의 checked와 not_checked에 적는다.
출력과 대장에는 계정 번호, 문서 번호, 제목, 본문을 쓰지 않는다. 건수, 고정 코드, 해시만 쓴다.
"""
import argparse
import hashlib
import json
import os
import re
import stat
import sys
import time
import uuid
from collections import Counter
from contextlib import ExitStack, contextmanager
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import dev_ai_account_erasure as tool  # noqa: E402  (Stop·종료 코드·종류표·허브 함수를 그대로 쓴다)
from botocore.exceptions import ClientError  # noqa: E402

DAY = 86400
MARK_DAYS = 40
ATTEMPTS = 3
UUID_TEXT = r"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"
DEL_RE = re.compile(r"DEL#(?P<doc>" + UUID_TEXT + ")")
ACCT_RE = re.compile(r"ACCT#(?P<acct>" + UUID_TEXT + ")")
RL_RE = re.compile(r"RL#(?P<acct>" + UUID_TEXT + ")#(" + "|".join(tool.HUB_REQUEST_KINDS) + ")")
KNOWN_STATES = frozenset({"ACTIVE", "INACTIVE", "SUSPENDED", "WITHDRAWN"})
ARN_RE = re.compile(r"arn:aws:dynamodb:(?P<region>[a-z0-9-]+):(?P<acct>[0-9]{12}):table/(?P<name>[A-Za-z0-9_.-]{3,255})")
RESTORED_SUFFIX = r"-restored-[a-z0-9-]{1,40}"  # 복원 표 이름 = 신뢰 대조를 거친 옛 표 이름 + 이 모양
LEDGER_TARGET, UNVERIFIED_TARGET = "withdrawn_account", "unverified_account"
# 기존 삭제 도구가 "여기서 멈춰 있어도 정상"으로 두는 (대상, 마지막 단계). 그 밖의 단계는 진행 중이다.
SETTLED = {(LEDGER_TARGET, "completed"), (LEDGER_TARGET, "signup_and_history_zero"),
           (UNVERIFIED_TARGET, "completed"), (UNVERIFIED_TARGET, "closed_unchanged")}
MAX_ITEMS = 100  # DynamoDB 거래 한도
# 도구가 증명할 수 없어 사람이 확인하는 항목. 도구 확인이 통과해도 이 항목이 확인되기 전에는 열지 않는다.
HUMAN_CHECKS = ["TRAFFIC_CLOSED", "IDENTITY_RECONCILED", "BACKUP_RETENTION_35_DAYS", "OLD_TABLE_INTACT", "DH13_CONDITIONS"]
# tool_checks가 PASSED일 때 도구가 실제로 확인한 것과 확인하지 않은 것.
DRY_RUN_CHECKED = ["RESTORED_FROM_OLD_TABLE", "OLD_TABLE_TTL_DISABLED", "RESTORED_TABLE_PITR_AND_TTL_ON",
                   "LEDGER_MATCHES_ACCOUNT_STATUS", "ACCOUNT_STATUS_OF_HUB_OWNERS_OUTSIDE_LEDGER", "OLD_MARKS_READ_TO_THE_END"]
EXECUTE_CHECKED = [*DRY_RUN_CHECKED, "LEDGER_ACCOUNTS_HAVE_NO_ROWS", "MARKED_DOCUMENTS_AND_BODIES_ABSENT", "MARKS_WRITTEN",
                   "USAGE_MATCHES_ROWS_IN_MARKED_ACCOUNTS", "UNTARGETED_DOCUMENTS_AND_BODIES_UNCHANGED"]
# LEDGER_MATCHES_ACCOUNT_STATUS는 대장에 적힌 계정의 상태만 본다. 대장 밖 계정은 문서 허브 자료만 본다.
NOT_CHECKED = ["USAGE_OF_ACCOUNTS_WITHOUT_MARKS", "BODIES_WITHOUT_DOCUMENT_OR_MARK", "RESTORED_CATEGORY_NAMES_AND_OLD_CONTENT",
               "OTHER_RECORDS_OF_ACCOUNTS_OUTSIDE_LEDGER", "LEDGER_MATCHES_ACCOUNT_STATUS_SCOPE_LEDGER_ACCOUNTS_ONLY"]


def S(value):
    return {"S": value}


def N(value):
    return {"N": str(value)}


def sv(item, name):
    return item.get(name, {}).get("S")


def nv(item, name):
    value = item.get(name, {}).get("N")
    return int(value) if value is not None and re.fullmatch(r"-?[0-9]+", value) else None


def say(**fields):
    print(json.dumps(fields, sort_keys=True))


def arn_parts(arn):
    match = ARN_RE.fullmatch(arn or "")
    if not match:
        raise tool.Stop("TABLE_ARN_UNREADABLE", tool.REFUSED)
    return match.group("region"), match.group("acct"), match.group("name")


def describe(client, name):
    try:
        return client.describe_table(TableName=name)["Table"]
    except ClientError as error:
        code = error.response.get("Error", {}).get("Code")
        raise tool.Stop("TABLE_MISSING" if code == "ResourceNotFoundException" else "DESCRIBE_FAILED", tool.REFUSED) from None


def trust(client, old, new, region, now):
    """복원 표를 믿기 전 확인. 옛 표 TTL은 DISABLED일 때만 진행한다(계약 §10.3 실행 전 단계 3: 복원 중 표시가 사라지지 않게 끈다)."""
    if new == old:
        raise tool.Stop("TABLE_NOT_ALLOWED", tool.REFUSED)
    old_table = describe(client, old)
    if old_table.get("TableStatus") != "ACTIVE" or arn_parts(old_table.get("TableArn"))[0] != region:
        raise tool.Stop("OLD_TABLE_NOT_READY", tool.REFUSED)
    old_ttl = client.describe_time_to_live(TableName=old)["TimeToLiveDescription"].get("TimeToLiveStatus")
    if old_ttl != "DISABLED":
        raise tool.Stop("OLD_TTL_NOT_DISABLED", tool.REFUSED)
    new_table = describe(client, new)
    if new_table.get("TableArn") == old_table["TableArn"] or arn_parts(new_table.get("TableArn"))[2] != new:
        raise tool.Stop("TABLE_NOT_ALLOWED", tool.REFUSED)
    summary = new_table.get("RestoreSummary")
    if not summary:
        raise tool.Stop("RESTORE_SUMMARY_MISSING", tool.REFUSED)
    if summary.get("SourceTableArn") != old_table["TableArn"]:
        raise tool.Stop("RESTORE_SOURCE_MISMATCH", tool.REFUSED)
    if summary.get("RestoreInProgress") is not False or new_table.get("TableStatus") != "ACTIVE":
        raise tool.Stop("RESTORED_TABLE_NOT_READY", tool.REFUSED)
    if arn_parts(new_table["TableArn"])[:2] != arn_parts(old_table["TableArn"])[:2]:
        raise tool.Stop("TABLE_ACCOUNT_OR_REGION_DIFFERS", tool.REFUSED)
    restored_at = summary["RestoreDateTime"].timestamp()
    if now - restored_at > MARK_DAYS * DAY:
        raise tool.Stop("RESTORE_TOO_OLD_FOR_MARKS", tool.REFUSED)
    pitr = client.describe_continuous_backups(TableName=new)["ContinuousBackupsDescription"]
    pitr_on = pitr.get("PointInTimeRecoveryDescription", {}).get("PointInTimeRecoveryStatus") == "ENABLED"
    ttl_on = client.describe_time_to_live(TableName=new)["TimeToLiveDescription"].get("TimeToLiveStatus") == "ENABLED"
    return {"restored_at": int(restored_at), "pitr_on": pitr_on, "ttl_on": ttl_on}


@contextmanager
def account_ledger(args, target):
    """계정 대장(정본)을 기존 삭제 도구의 open_ledger로 연다. 권한 확인과 잠금(flock)이 같아 두 도구가 동시에 돌 수 없다. 쓰지는 않는다."""
    if not args.account_ledger:
        raise tool.Stop("LEDGER_REQUIRED", tool.USAGE)
    asked = argparse.Namespace(ledger=args.account_ledger, approval="READ-ONLY", ticket=args.ticket)
    with ExitStack() as stack:
        try:
            book = stack.enter_context(tool.open_ledger(asked, target))
        except tool.Stop as stop:
            code = "LEDGER_UNREADABLE" if stop.code == "LEDGER_NOT_WRITABLE" else stop.code
            raise tool.Stop(code, stop.exit_code) from None
        yield book.stream


def read_ledger(stream):
    """계정마다 마지막 (대상, 단계). 비었거나 형식이 다르면 멈춘다. 계정 번호는 출력하지 않는다.

    accountId가 null인 줄(만료 기록 정리, 폐기 시각 올리기)은 계정과 무관하다. 기존 도구의 last_steps처럼 건너뛴다.
    """
    last, lines = {}, 0
    try:
        stream.seek(0)
        for line in stream:
            entry = json.loads(line)
            if not isinstance(entry, dict) or "accountId" not in entry or not isinstance(entry.get("step"), str):
                raise tool.Stop("LEDGER_FORMAT", tool.REFUSED)
            lines += 1
            if entry["accountId"] is None:
                continue
            if not re.fullmatch(UUID_TEXT, str(entry["accountId"])):
                raise tool.Stop("LEDGER_FORMAT", tool.REFUSED)
            last[entry["accountId"]] = (entry.get("target"), entry["step"])
    except (OSError, ValueError, TypeError):
        raise tool.Stop("LEDGER_UNREADABLE", tool.REFUSED) from None
    if lines == 0:
        raise tool.Stop("LEDGER_EMPTY", tool.REFUSED)
    return last


def in_progress(entry):
    return entry not in SETTLED and entry[1] not in tool.Ledger.CLOSED


def hub_state(target, account):
    """상태 표를 강한 일관 읽기로 본다. 반환: WITHDRAWN, OTHER(탈퇴가 아님), MISSING(행 없음), UNREADABLE(읽지 못했거나 값이 이상함)."""
    try:
        status = tool.read_status(target, account)
        if status is None:
            return "MISSING"
        if status["state"] == tool.WITHDRAWN:
            tool.require_closed(status)
            return "WITHDRAWN"
    except Exception:  # 원문에는 행 값이 섞일 수 있어 남기지 않는다. 개수만 센다.
        return "UNREADABLE"
    return "OTHER" if status["state"] in KNOWN_STATES and status["withdrawn_at"] is None else "UNREADABLE"


def require_readable(unreadable):
    if unreadable:
        say(step="account_status", unreadable=unreadable, document_hub="KEEP_CLOSED")
        raise tool.Stop("ACCOUNT_STATUS_UNREADABLE", tool.REFUSED)


def unfinished_accounts(target, last):
    """대장에서 진행 중인 계정. 상태가 WITHDRAWN이면 허브 자료를 다시 지운다. 그 밖의 상태면 지우지 않고 멈춘다."""
    states = {account: hub_state(target, account) for account, entry in sorted(last.items()) if in_progress(entry)}
    require_readable(sum(state == "UNREADABLE" for state in states.values()))
    if any(state != "WITHDRAWN" for state in states.values()):
        raise tool.Stop("LEDGER_IN_PROGRESS", tool.REFUSED)
    return {account: "tombstone" for account in states}


def accounts_outside_ledger(target, new, last, marks):
    """대장에 없는 계정 가운데 다시 지울 계정. 허브 표에 남은 소유자를 모아 상태 표에서 하나씩 확인한다.

    복원 표의 모든 소유자, 옛 표에서 닫힌 소유자, 옛 표의 지움 표시가 있는 소유자를 본다. WITHDRAWN만 지운다.
    닫힌 계정이 WITHDRAWN이 아니면 모순이고, 상태를 확인하지 못했거나 상태 행이 없으면 불명이다. 둘 다 쓰기 전에 멈춘다.
    """
    _, old_closed = hub_owners(target.client, target.tables["hub"])
    owners, new_closed = hub_owners(target.client, new)
    closed = (old_closed | new_closed) - set(last)
    outside = (owners | closed | {account for account, _ in marks}) - set(last)
    states = {account: hub_state(target, account) for account in sorted(outside)}
    if any(states[account] in ("OTHER", "MISSING") for account in closed):
        # 닫힌 계정을 조용히 건너뛰지 않는다(§10.3 갈래 A).
        raise tool.Stop("CLOSED_ACCOUNT_NOT_IN_LEDGER", tool.REFUSED)
    require_readable(sum(state in ("UNREADABLE", "MISSING") for state in states.values()))
    return {account: "tombstone" for account, state in states.items() if state == "WITHDRAWN"}


def require_withdrawn(target, account):
    """쓰기 직전에 상태를 다시 읽는다. WITHDRAWN이 아니면 멈춘다."""
    status = tool.read_status(target, account)
    tool.require_closed(status)
    return status


def classify(target, last):
    """대장의 마지막 줄과 지금 상태 행으로 계정의 처리를 정한다(계약 §10.3 갈래 A 2번).

    | 대장 | 상태 행 | 처리 |
    | 탈퇴 계정: completed, signup_and_history_zero(91일 대기) | WITHDRAWN | tombstone: CLOSED를 쓰고 나머지를 지운다(가) |
    | 탈퇴·미인증 계정: completed | 없음 | no_status: 사용량까지 지운다(나) |
    | 미인증 계정 | INACTIVE | 사람 확인. 멈춘다 |
    | 미인증 계정: closed_unchanged(그 사이 인증해 지우지 않은 계정) | ACTIVE 등 | 지우지 않는다. 표시가 가리키는 문서만 다시 지운다 |
    | 진행 중 | WITHDRAWN | tombstone. 그 밖의 상태면 멈춘다(unfinished_accounts) |
    | 그 밖의 조합 | | 대장과 모순이다. 멈춘다 |
    반환: (지울 계정과 방법, 지우지 않는 계정 수, 사람 확인 수)
    """
    modes, kept, review = unfinished_accounts(target, last), 0, 0
    for account, (kind, step) in sorted(last.items()):
        if account in modes:
            continue
        if (kind, step) not in SETTLED:
            review += 1
            continue
        status = tool.read_status(target, account)
        state = status["state"] if status else None
        if state is None and step == "completed":
            modes[account] = "no_status"
        elif kind == LEDGER_TARGET and state == tool.WITHDRAWN:
            tool.require_closed(status)
            modes[account] = "tombstone"
        elif kind == UNVERIFIED_TARGET and state == tool.UNVERIFIED:
            review += 1
        elif step == "closed_unchanged" and state not in (None, tool.WITHDRAWN):
            kept += 1
        else:
            raise tool.Stop("LEDGER_STATUS_MISMATCH", tool.REFUSED)
    return modes, kept, review


def read_marks(client, old):
    """옛 표를 끝까지 강한 일관 읽기로 읽는다. 표시의 TTL과 상관없이 읽는다(만료된 표시도 유효). 모르는 행이 있으면 멈춘다."""
    marks, start = [], {}
    names = {"#p": "pk", "#k": "sk", "#t": "type", "#v": "schemaVersion"}
    while True:
        page = client.scan(TableName=old, ConsistentRead=True, Select="SPECIFIC_ATTRIBUTES",
                           ProjectionExpression="#p, #k, #t, #v", ExpressionAttributeNames=names, **start)
        for item in page.get("Items", []):
            if nv(item, "schemaVersion") != tool.HUB_SCHEMA_VERSION:
                raise tool.Stop("DOCUMENT_HUB_UNKNOWN_ROWS", tool.REFUSED)
            kind = sv(item, "type")
            if kind not in tool.HUB_ROWS:
                raise tool.Stop("DOCUMENT_HUB_UNKNOWN_ROWS", tool.REFUSED)
            if kind != "DEL":
                continue
            owner, key = ACCT_RE.fullmatch(sv(item, "pk") or ""), DEL_RE.fullmatch(sv(item, "sk") or "")
            if not owner or not key:
                raise tool.Stop("DELETED_MARK_SHAPE", tool.REFUSED)
            marks.append((owner.group("acct"), key.group("doc")))
        if "LastEvaluatedKey" not in page:
            return marks
        start = {"ExclusiveStartKey": page["LastEvaluatedKey"]}


def get(client, table, acct, sk):
    """행 하나를 강한 일관 읽기로 읽는다. 없으면 None. 판단에 쓰는 속성만 요청하고 제목과 본문은 요청하지 않는다."""
    return client.get_item(TableName=table, Key=key(acct, sk), ConsistentRead=True, ProjectionExpression="#p, #s, #z, #c, #v",
                           ExpressionAttributeNames={"#p": "pk", "#s": "status", "#z": "sizeBytes", "#c": "categoryId",
                                                     "#v": "version"}).get("Item")


def mark_put(table, acct, doc):
    """지움 표시. 40일은 표시를 쓰는 시각부터 센다. 실행을 시작한 시각부터 세면 오래 걸린 실행의 표시가 짧아진다."""
    written = int(time.time())
    return {"Put": {"TableName": table, "Item": {
        "pk": S("ACCT#" + acct), "sk": S("DEL#" + doc), "type": S("DEL"), "schemaVersion": N(tool.HUB_SCHEMA_VERSION),
        "deletedAt": N(written * 1000), "ttl": N(written + MARK_DAYS * DAY)}}}


def key(acct, sk):
    return {"pk": S("ACCT#" + acct), "sk": S(sk)}


def commit(client, items):
    """거래를 보낸다. 반영됐으면 True, 그 사이 행이 바뀌었거나 충돌했으면 False. 다른 오류는 다시 시도하지 않는다."""
    try:
        client.transact_write_items(TransactItems=items)
        return True
    except client.exceptions.TransactionCanceledException as cancelled:
        codes = {reason.get("Code") for reason in cancelled.response.get("CancellationReasons", [])}
        if not codes & {"ConditionalCheckFailed", "TransactionConflict"} \
                or codes - {None, "None", "ConditionalCheckFailed", "TransactionConflict"}:
            raise tool.Stop("WRITE_REFUSED_BY_STORE", tool.FAILED) from None
        return False


def require_open(usage):
    status = sv(usage, "status")
    if status == "CLOSED":
        # 닫힌 계정은 대장에 있어야 한다. 없으면 대장과 모순이므로 멈춘다(계정을 조용히 건너뛰지 않는다).
        raise tool.Stop("CLOSED_ACCOUNT_NOT_IN_LEDGER", tool.REFUSED)
    if status != "OPEN":
        raise tool.Stop("USAGE_ROW_UNREADABLE", tool.REFUSED)


def redelete_items(table, acct, doc, document):
    """허브의 deleteDocument와 같은 거래(항목, 조건, 증감). 본문이 없는 깨진 문서도 지우도록 본문에는 조건이 없다."""
    cat = sv(document, "categoryId")
    size, version = nv(document, "sizeBytes"), nv(document, "version")
    if bad_document_fields(document) or not cat:
        raise tool.Stop("DOCUMENT_ROW_UNREADABLE", tool.REFUSED)
    return [
        {"Update": {"TableName": table, "Key": key(acct, "USAGE"),
                    "UpdateExpression": "SET usedBytes = usedBytes + :size, documentCount = documentCount + :one",
                    "ConditionExpression": "#s = :open AND usedBytes >= :min AND documentCount > :zero",
                    "ExpressionAttributeNames": {"#s": "status"},
                    "ExpressionAttributeValues": {":size": N(-size), ":one": N(-1), ":open": S("OPEN"), ":min": N(size),
                                                  ":zero": N(0)}}},
        {"Delete": {"TableName": table, "Key": key(acct, "DOC#" + doc), "ConditionExpression": "#v = :v",
                    "ExpressionAttributeNames": {"#v": "version"}, "ExpressionAttributeValues": {":v": N(version)}}},
        {"Update": {"TableName": table, "Key": key(acct, "CAT#" + cat),
                    "UpdateExpression": "SET documentCount = documentCount + :one", "ConditionExpression": "documentCount > :zero",
                    "ExpressionAttributeValues": {":one": N(-1), ":zero": N(0)}}},
        {"Delete": {"TableName": table, "Key": key(acct, "BODY#" + doc)}},
        mark_put(table, acct, doc)]


def mark_only_items(table, acct, doc, usage):
    """문서 정보가 없을 때. 본문만 남았을 수 있어 표시와 한 거래로 지운다. 읽은 뒤 상황이 바뀌었으면 아무것도 쓰지 않는다."""
    same_usage = {"TableName": table, "Key": key(acct, "USAGE"), "ConditionExpression": "attribute_not_exists(pk)"}
    if usage is not None:
        same_usage.update(ConditionExpression="#s = :open", ExpressionAttributeNames={"#s": "status"},
                          ExpressionAttributeValues={":open": S("OPEN")})
    return [{"ConditionCheck": same_usage},
            {"ConditionCheck": {"TableName": table, "Key": key(acct, "DOC#" + doc),
                                "ConditionExpression": "attribute_not_exists(pk)"}},
            {"Delete": {"TableName": table, "Key": key(acct, "BODY#" + doc)}},
            mark_put(table, acct, doc)]


def redelete_one(client, table, acct, doc):
    """표시 하나를 다시 지운다. 문서가 있으면 허브 삭제와 같은 거래, 없으면 본문 지우기와 표시만 한 거래로 쓴다."""
    for attempt in range(ATTEMPTS):
        usage = get(client, table, acct, "USAGE")
        if usage is None:
            recount(client, table, acct)  # 사용량만 없고 문서·본문·카테고리가 있으면 여기서 멈춘다.
        else:
            require_open(usage)
        document = get(client, table, acct, "DOC#" + doc)
        items = mark_only_items(table, acct, doc, usage) if document is None \
            else redelete_items(table, acct, doc, document)
        if commit(client, items):
            return "MARK_ONLY" if document is None else "DELETED"
        time.sleep(0.1 * 2 ** attempt)  # 그 사이 바뀌었을 수 있다. 다시 읽고 다시 판단한다.
    raise tool.Stop("REDELETE_CONFLICT", tool.LEFTOVER)


def bad_document_fields(document):
    """크기와 버전은 있어야 하고 음수면 안 된다. 사용량 계산과 삭제 조건이 이 값에 기대므로 없거나 음수면 멈춘다."""
    size, version = nv(document, "sizeBytes"), nv(document, "version")
    return size is None or size < 0 or version is None or version < 0


def recount(client, table, acct):
    """계정 파티션 전체를 실제 항목으로 다시 센다. 제목·본문 속성은 읽지 않는다(projection).

    복원 시점 뒤에 허브를 처음 쓴 계정은 새 표에 사용량이 없다. 셀 행도 없으면 실제 0건이다. 사용량을 만들지 않는다.
    허브는 사용량이 없으면 0으로 읽고, 첫 쓰기 때 "없을 때만" 조건으로 만든다(findUsage, usageForCreate).
    """
    rows, start = [], {}
    # #v(version)은 숫자 버전만 읽는다. 제목·이름·본문은 여전히 읽지 않는다.
    names = {"#p": "pk", "#k": "sk", "#t": "type", "#z": "sizeBytes", "#c": "categoryId", "#d": "documentCount",
             "#u": "usedBytes", "#g": "categoryCount", "#s": "status", "#v": "version"}
    while True:
        page = client.query(TableName=table, ConsistentRead=True, KeyConditionExpression="#p = :p",
                            Select="SPECIFIC_ATTRIBUTES", ProjectionExpression="#p, #k, #t, #z, #c, #d, #u, #g, #s, #v",
                            ExpressionAttributeNames=names,
                            ExpressionAttributeValues={":p": S("ACCT#" + acct)}, **start)
        rows.extend(page.get("Items", []))
        if "LastEvaluatedKey" not in page:
            break
        start = {"ExclusiveStartKey": page["LastEvaluatedKey"]}
    docs = [r for r in rows if sv(r, "type") == "DOC"]
    cats = [r for r in rows if sv(r, "type") == "CAT"]
    usage = next((r for r in rows if sv(r, "sk") == "USAGE"), None)
    if usage is not None:
        require_open(usage)
    elif any(sv(r, "sk").startswith(("DOC#", "BODY#", "CAT#", "CATNAME#")) for r in rows):
        raise tool.Stop("USAGE_MISSING", tool.REFUSED)
    if any(bad_document_fields(d) for d in docs):
        raise tool.Stop("DOCUMENT_ROW_UNREADABLE", tool.REFUSED)
    per_cat = Counter(sv(d, "categoryId") for d in docs)
    cat_counts = {sv(c, "sk")[4:]: per_cat.get(sv(c, "sk")[4:], 0) for c in cats}
    if set(per_cat) - set(cat_counts):
        raise tool.Stop("DOCUMENT_CATEGORY_MISSING", tool.REFUSED)
    actual = {"usedBytes": sum(nv(d, "sizeBytes") for d in docs), "documentCount": len(docs), "categoryCount": len(cats)}
    stored = {name: nv(usage, name) if usage is not None else 0 for name in actual}
    stored_cats = {sv(c, "sk")[4:]: nv(c, "documentCount") for c in cats}
    return {"actual": actual, "cats": cat_counts, "stored": stored, "stored_cats": stored_cats}


def hub_owners(client, table):
    """표에 행이 있는 계정과 그중 닫힌 계정. 표 전체를 강한 일관 읽기로 끝까지 읽는다(복원 전용 역할).
    소유자를 알 수 없는 행이 있으면 멈춘다. 계정 번호와 행 내용은 출력하지 않는다."""
    owners, closed, start = set(), set(), {}
    names = {"#p": "pk", "#k": "sk", "#s": "status"}
    while True:
        page = client.scan(TableName=table, ConsistentRead=True, Select="SPECIFIC_ATTRIBUTES",
                           ProjectionExpression="#p, #k, #s", ExpressionAttributeNames=names, **start)
        for item in page.get("Items", []):
            pk = sv(item, "pk") or ""
            owner = ACCT_RE.fullmatch(pk) or RL_RE.fullmatch(pk)
            if not owner:
                raise tool.Stop("DOCUMENT_HUB_UNKNOWN_ROWS", tool.REFUSED)
            owners.add(owner.group("acct"))
            if sv(item, "sk") == "USAGE" and sv(item, "status") == "CLOSED":
                closed.add(owner.group("acct"))
        if "LastEvaluatedKey" not in page:
            return owners, closed
        start = {"ExclusiveStartKey": page["LastEvaluatedKey"]}


def clean(view):
    return view["stored"] == view["actual"] and view["stored_cats"] == view["cats"]


def settle(client, table, acct):
    """실제 항목과 다르면 고치고 다시 센다. 두 번 연속 같은 깨끗한 결과여야 맞춘 것으로 본다. 고친 횟수를 반환한다."""
    fixed, last = 0, None
    for _ in range(ATTEMPTS + 1):
        view = recount(client, table, acct)
        if clean(view):
            if last == view:
                return fixed
            last = view
            continue
        items = [{"Update": {"TableName": table, "Key": key(acct, "USAGE"),
                             "UpdateExpression": "SET usedBytes = :b, documentCount = :d, categoryCount = :c",
                             "ConditionExpression": "#s = :open", "ExpressionAttributeNames": {"#s": "status"},
                             "ExpressionAttributeValues": {":b": N(view["actual"]["usedBytes"]),
                                                           ":d": N(view["actual"]["documentCount"]),
                                                           ":c": N(view["actual"]["categoryCount"]), ":open": S("OPEN")}}}]
        for cat, count in view["cats"].items():
            if view["stored_cats"][cat] != count:
                items.append({"Update": {"TableName": table, "Key": key(acct, "CAT#" + cat),
                                         "UpdateExpression": "SET documentCount = :n",
                                         "ConditionExpression": "attribute_exists(pk)",
                                         "ExpressionAttributeValues": {":n": N(count)}}})
        # 나눠 보내다 멈춰도 다음 바퀴나 재실행이 처음부터 다시 세므로 같은 값이 된다.
        fixed += all([commit(client, items[at:at + MAX_ITEMS]) for at in range(0, len(items), MAX_ITEMS)])
        last = None
    raise tool.Stop("RECOUNT_UNSTABLE", tool.LEFTOVER)


def digest(client, table, skip_accounts, skip_docs):
    """건너뛰지 않은 문서·본문 행의 개수와 해시. 전후 비교용이라 내용과 번호는 출력하지 않는다."""
    hasher, count, start = hashlib.sha256(), 0, {}
    names = {"#p": "pk", "#k": "sk", "#t": "type", "#v": "version", "#c": "contentVersion"}
    while True:
        page = client.scan(TableName=table, ConsistentRead=True, Select="SPECIFIC_ATTRIBUTES",
                           ProjectionExpression="#p, #k, #t, #v, #c", ExpressionAttributeNames=names, **start)
        for item in page.get("Items", []):
            if sv(item, "type") not in ("DOC", "BODY"):
                continue
            owner = ACCT_RE.fullmatch(sv(item, "pk") or "")
            doc = (sv(item, "sk") or "").split("#", 1)[-1]
            if owner and (owner.group("acct") in skip_accounts or (owner.group("acct"), doc) in skip_docs):
                continue
            hasher.update(json.dumps([sv(item, "pk"), sv(item, "sk"), nv(item, "version"), nv(item, "contentVersion")]).encode())
            count += 1
        if "LastEvaluatedKey" not in page:
            return {"count": count, "sha256": hasher.hexdigest()}
        start = {"ExclusiveStartKey": page["LastEvaluatedKey"]}


class RunLedger:
    """실행 대장. 실행 식별 값, 단계, 건수, 결과만 쓴다. 계정 번호와 문서 번호는 쓰지 않는다."""

    def __init__(self, stream, run_id):
        self.stream, self.run_id = stream, run_id

    def write(self, step, counts, result="OK", **extra):
        line = {"run": self.run_id, "step": step, "counts": counts, "result": result, "at": int(time.time()), **extra}
        try:
            self.stream.write(json.dumps(line, sort_keys=True) + "\n")
            self.stream.flush()
            os.fsync(self.stream.fileno())
        except OSError:
            raise tool.Stop("RUN_LEDGER_NOT_WRITABLE", tool.REFUSED) from None

    def stopped(self, error):
        """멈춘 이유를 고정 코드로 남긴다. 남기지 못해도 원래 이유를 가리지 않는다."""
        code, kind = reason_of(error)
        try:
            self.write("stopped", {}, f"{code}:{kind}" if kind else code)
        except tool.Stop:
            say(step="run_ledger", recorded=False)


def reason_of(error):
    """멈춘 이유의 (고정 코드, 오류 종류). 오류 원문에는 행 값이 섞일 수 있어 종류만 쓴다."""
    if isinstance(error, tool.Stop):
        return error.code, None
    if isinstance(error, ClientError):
        return "AWS_ERROR", str(error.response.get("Error", {}).get("Code", "UNKNOWN"))
    return "UNEXPECTED_ERROR", type(error).__name__


@contextmanager
def run_ledger(args, accounts):
    """실행 대장을 연다. 점검만 할 때는 None이다. 계정 대장과 같은 파일이면 정본이 망가지므로 거부한다."""
    if not args.execute:
        yield None
        return
    if not args.run_ledger:
        raise tool.Stop("RUN_LEDGER_REQUIRED", tool.USAGE)
    try:
        flags = os.O_WRONLY | os.O_APPEND | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK
        descriptor = os.open(args.run_ledger, flags, 0o600)
    except OSError:
        raise tool.Stop("RUN_LEDGER_NOT_WRITABLE", tool.REFUSED) from None
    with os.fdopen(descriptor, "a", encoding="utf-8") as stream:
        info = os.fstat(stream.fileno())
        if os.path.samestat(info, os.fstat(accounts.fileno())):  # 다른 경로로 적은 같은 파일(하드 링크)도 걸린다.
            raise tool.Stop("RUN_LEDGER_IS_ACCOUNT_LEDGER", tool.REFUSED)
        if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600 or info.st_uid != os.geteuid():
            raise tool.Stop("RUN_LEDGER_NOT_PRIVATE", tool.REFUSED)
        yield RunLedger(stream, uuid.uuid4().hex)


def run(target, args, now=None):
    # 다른 업무 표, 옛 표, ARN은 여기서 멈춘다. 이 뒤에야 대장과 표를 읽는다.
    if not re.fullmatch(re.escape(target.tables["hub"]) + RESTORED_SUFFIX, args.restored_table):
        raise tool.Stop("TABLE_NOT_ALLOWED", tool.REFUSED)
    with account_ledger(args, target) as accounts, run_ledger(args, accounts) as book:
        try:
            return redelete(target, args, accounts, book, int(time.time()) if now is None else now)
        except Exception as error:
            if book:
                book.stopped(error)
            raise


def redelete(target, args, accounts, book, now):
    client, old, status_table = target.client, target.tables["hub"], target.tables["status"]
    checks = trust(client, old, args.restored_table, args.region, now)
    last = read_ledger(accounts)
    modes, kept, review = classify(target, last)
    if review:
        say(step="review", unverified_or_other=review, human_check="UNVERIFIED_ACCOUNTS_BY_HUMAN")
        raise tool.Stop("LEDGER_ENTRY_NEEDS_REVIEW", tool.REFUSED)
    marks = read_marks(client, old)
    # 옛 표와 복원 표 모두에서 대장에 없는 계정을 찾아 상태 표로 확인한다. 드라이런도 쓰기 전에 멈춘다.
    outside = accounts_outside_ledger(target, args.restored_table, last, marks)
    by_status = {"in_progress": sum(in_progress(entry) for entry in last.values()), "outside_ledger": len(outside)}
    modes = dict(sorted({**modes, **outside}.items()))
    # 대장에 있어도 지우지 않은 계정은 살아 있을 수 있다. 일반 계정처럼 표시가 가리키는 문서만 다시 지운다.
    kept_report = {"accounts": kept, "handling": "ACCOUNT_NOT_ERASED_MARKED_DOCUMENTS_ONLY"}
    account_marks = [(a, d) for a, d in marks if a not in modes]
    excluded = len(marks) - len(account_marks)
    touched = sorted({account for account, _ in account_marks})
    for account in touched:  # 표시가 있는 계정 전체의 크기·버전·카테고리를 대장 정리와 시작 기록 전에 확인한다
        recount(client, args.restored_table, account)
    confirm = f"REDELETE {args.ticket} {len(modes)} {len(account_marks)}"
    if not args.execute:
        say(step="redelete", mode="dry-run", accounts=len(modes), withdrawn_by_status=by_status,
            marks=len(account_marks), excluded_by_ledger=excluded,
            closed_unchanged=kept_report, confirm=confirm,
            tool_checks="PASSED" if checks["pitr_on"] and checks["ttl_on"] else "NOT_PASSED", checked=DRY_RUN_CHECKED,
            not_checked=NOT_CHECKED, pitr_on=checks["pitr_on"], ttl_on=checks["ttl_on"], human_checks=HUMAN_CHECKS)
        return tool.OK
    if args.confirm != confirm:
        raise tool.Stop("CONFIRMATION_MISMATCH", tool.REFUSED)
    if not checks["pitr_on"] or not checks["ttl_on"]:
        raise tool.Stop("RESTORED_PITR_OR_TTL_OFF", tool.REFUSED)
    skip_docs = set(account_marks)
    before = digest(client, args.restored_table, set(modes), skip_docs)
    book.write("start", {"accounts": len(modes), "marks": len(account_marks), "withdrawn_by_status": by_status}, ticket=args.ticket,
               restored_table=args.restored_table)
    # 1) 대장과 상태 표 기준 탈퇴 계정 정리 (갈래 A 2번 가·나). 기존 삭제 도구 함수를 그대로 쓴다.
    target_new = tool.Target(client, {"hub": args.restored_table, "status": status_table}, target.aws_account, target.executor)
    for account, mode in modes.items():
        if mode == "tombstone":
            tool.close_document_hub(target_new, account, require_withdrawn(target_new, account))
            require_withdrawn(target_new, account)
        _, error = tool.erase_document_hub(target_new, account, book, f"account_{mode}", account_gone=mode == "no_status")
        if error:
            raise error
    # 2) 옛 표의 지움 표시가 가리키는 문서 (대장 계정의 표시는 1)에서 이미 정리했으므로 제외)
    # 저장된 사용량이 실제보다 작으면 삭제 거래의 조건이 계속 실패한다. 지우기 전에도 맞춘다.
    fixed = sum(settle(client, args.restored_table, account) for account in touched)
    results = Counter(redelete_one(client, args.restored_table, account, doc) for account, doc in account_marks)
    fixed += sum(settle(client, args.restored_table, account) for account in touched)
    # 3) 실행 뒤 확인: 표시 대상 0건(문서와 본문), 대장 계정 0건, 사용량 일치, 대상이 아닌 행 불변
    for account, doc in account_marks:
        if any(get(client, args.restored_table, account, kind + doc) is not None for kind in ("DOC#", "BODY#")):
            raise tool.Stop("MARKED_DOCUMENT_LEFTOVER", tool.LEFTOVER)
        if get(client, args.restored_table, account, "DEL#" + doc) is None:
            raise tool.Stop("MARK_MISSING_AFTER_RUN", tool.LEFTOVER)
    for account, mode in modes.items():
        found = tool.read_document_hub(target_new, account)
        clean_tombstone = mode == "tombstone" and found.usage_status == "CLOSED" and not found.rows and not found.unknown
        clean_gone = mode == "no_status" and found.usage is None and not found.rows and not found.unknown
        if not (clean_tombstone or clean_gone):
            raise tool.Stop("LEDGER_ACCOUNT_LEFTOVER", tool.LEFTOVER)
    for account in touched:
        if not clean(recount(client, args.restored_table, account)):
            raise tool.Stop("USAGE_MISMATCH_AFTER_RUN", tool.LEFTOVER)
    after = digest(client, args.restored_table, set(modes), skip_docs)
    if after != before:
        raise tool.Stop("UNTARGETED_ROWS_CHANGED", tool.CHANGED)
    book.write("done", {"accounts": len(modes), "marks": len(account_marks), "results": dict(sorted(results.items())),
                        "usage_fixed": fixed}, "OK")
    say(step="redelete", mode="execute", run=book.run_id, closed_unchanged=kept_report, accounts=len(modes),
        withdrawn_by_status=by_status, marks=len(account_marks),
        results=dict(sorted(results.items())), usage_fixed=fixed, excluded_by_ledger=excluded,
        untargeted=after["count"], tool_checks="PASSED", checked=EXECUTE_CHECKED,
        not_checked=NOT_CHECKED, human_checks=HUMAN_CHECKS)
    return tool.OK


class QuietParser(argparse.ArgumentParser):
    """인자 오류는 고정 코드와 옵션 이름만 낸다. argparse 원문에는 입력값이 그대로 들어가므로 쓰지 않는다."""

    def error(self, message):
        option = re.match(r"argument (--[a-z-]+):", message)
        if message.startswith("the following arguments are required:"):
            say(stopped="ARGUMENT_ERROR", reason="REQUIRED", options=sorted(re.findall(r"--[a-z-]+", message)))
        elif option:
            say(stopped="ARGUMENT_ERROR", reason="VALUE", options=[option.group(1)])
        else:
            say(stopped="ARGUMENT_ERROR", reason="UNRECOGNIZED")
        sys.exit(tool.USAGE)


def parser():
    root = QuietParser(description="복원 문서 허브에서 탈퇴 계정 자료와 지운 문서를 다시 지운다(RPL-633). 기본은 점검만 한다.")
    root.add_argument("--region", required=True)
    root.add_argument("--old-table", required=True, help="신뢰된 허브 표 이름. 기존 삭제 도구가 기준과 대조한다.")
    root.add_argument("--restored-table", required=True, help="옛 표 이름 + '-restored-' + 구분자(소문자·숫자·하이픈 1~40자)")
    root.add_argument("--ticket", required=True, type=lambda v: v if tool.TICKET_RE.fullmatch(v) else _bad())
    root.add_argument("--identity-table", required=True)
    root.add_argument("--account-status-table", required=True)
    root.add_argument("--handoff-table", required=True)
    root.add_argument("--oauth-table", required=True)
    root.add_argument("--aws-account-id")
    root.add_argument("--account-ledger", required=True)
    root.add_argument("--run-ledger")
    root.add_argument("--execute", action="store_true")
    root.add_argument("--confirm")
    root.add_argument("--local-endpoint", help="시험용 DynamoDB Local 주소(루프백만). 실제 AWS에는 쓰지 않는다.")
    root.add_argument("--throttle-max-minutes", type=tool.throttle_minutes, default=tool.THROTTLE_DEFAULT_MINUTES,
                      help="제한 오류를 기다리는 전체 상한(분, 1~60). 넘으면 멈춘다. 다시 실행하면 이어진다")
    return root


def _bad():
    raise argparse.ArgumentTypeError("TICKET_FORMAT")


def main(argv=None, target=None):
    args = parser().parse_args(list(sys.argv[1:] if argv is None else argv))
    try:
        if target is None:
            # 기존 삭제 도구와 같은 연결 경로. 옛 표 이름은 여기서 신뢰 기준과 대조된다.
            target = tool.connect(argparse.Namespace(
                region=args.region, identity_table=args.identity_table, account_status_table=args.account_status_table,
                handoff_table=args.handoff_table, oauth_table=args.oauth_table, document_hub_table=args.old_table,
                local_endpoint=args.local_endpoint, aws_account_id=args.aws_account_id,
                throttle_max_minutes=args.throttle_max_minutes))
        return run(target, args)
    except tool.Stop as stop:
        say(stopped=stop.code, human_checks=HUMAN_CHECKS)
        return stop.exit_code
    except Exception as error:
        code, kind = reason_of(error)
        say(stopped=code, type=kind)
    return tool.FAILED


if __name__ == "__main__":
    sys.exit(main())
