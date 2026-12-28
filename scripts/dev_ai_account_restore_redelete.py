#!/usr/bin/env python3
"""문서 허브 백업 복원 뒤 다시 지우는 도구 (RPL-633, 문서 허브 계약 §10.3 갈래 A).

복원한 새 표에서 (1) 탈퇴 계정의 허브 자료를 계정 대장 기준으로 다시 지우고 (2) 옛 표의 지움 표시(DEL)가 가리키는
문서를 새 표에서 다시 지운다. 기본은 점검만 한다(dry-run). 실행은 --execute, --account-ledger, --run-ledger,
확인 문구 "REDELETE <티켓> <계정 수> <표시 수>"가 모두 있어야 한다.

- 옛 표는 기존 삭제 도구(connect)가 신뢰 기준(SSM 또는 로컬 상수)과 대조한 표만 쓴다. CLI 이름은 믿지 않는다.
- 계정 단위 정리와 허브 읽기·지우기는 기존 삭제 도구 함수를 그대로 쓴다.
- 지원하지 않음(열지 않음): 보관본(옮겨 둔 표시) 복원, 옛 표를 읽을 수 없을 때, 미인증 계정 정리(사람 확인).
- 도구가 증명할 수 없는 것(트래픽 닫힘, 백업 보존 35일, 옛 표 온전성, Identity 재조정)은 사람 확인 코드로만 낸다.
  도구 확인이 통과해도 "열어도 됨"이라고 판단하지 않는다.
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
ARN_RE = re.compile(r"arn:aws:dynamodb:(?P<region>[a-z0-9-]+):(?P<acct>[0-9]{12}):table/(?P<name>[A-Za-z0-9_.-]{3,255})")
LEDGER_TARGET = "withdrawn_account"
# 도구가 증명할 수 없어 사람이 확인하는 항목. 도구 확인이 통과해도 이 항목이 확인되기 전에는 열지 않는다.
HUMAN_CHECKS = ["TRAFFIC_CLOSED", "IDENTITY_RECONCILED", "BACKUP_RETENTION_35_DAYS", "OLD_TABLE_INTACT", "DH13_CONDITIONS"]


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


def read_ledger(path):
    """계정 대장(정본)을 읽는다. 비었거나, 읽을 수 없거나, 형식이 다르면 멈춘다. 계정 번호는 출력하지 않는다.

    반환: (탈퇴 계정 집합, 사람 확인이 필요한 항목 수). 마지막 줄의 단계가 completed이고 대상이 탈퇴 계정인 것만 탈퇴 계정이다.
    """
    if not path:
        raise tool.Stop("LEDGER_REQUIRED", tool.USAGE)
    try:
        descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    except OSError:
        raise tool.Stop("LEDGER_UNREADABLE", tool.REFUSED) from None
    with os.fdopen(descriptor, "r", encoding="utf-8") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600 or info.st_uid != os.geteuid():
            raise tool.Stop("LEDGER_NOT_PRIVATE", tool.REFUSED)
        last, lines = {}, 0
        try:
            for line in stream:
                entry = json.loads(line)
                if not isinstance(entry, dict) or not re.fullmatch(UUID_TEXT, str(entry.get("accountId", ""))) \
                        or not isinstance(entry.get("step"), str):
                    raise tool.Stop("LEDGER_FORMAT", tool.REFUSED)
                last[entry["accountId"]] = (entry["step"], entry.get("target"))
                lines += 1
        except (OSError, ValueError, TypeError):
            raise tool.Stop("LEDGER_UNREADABLE", tool.REFUSED) from None
    if lines == 0:
        raise tool.Stop("LEDGER_EMPTY", tool.REFUSED)
    withdrawn = set()
    review = 0
    for account, (step, target) in last.items():
        if step != "completed":
            raise tool.Stop("LEDGER_IN_PROGRESS", tool.REFUSED)
        if target == LEDGER_TARGET:
            withdrawn.add(account)
        else:
            review += 1
    return withdrawn, review


def read_marks(client, old):
    """옛 표를 끝까지 강한 일관 읽기로 읽는다. 표시의 TTL과 상관없이 읽는다(만료된 표시도 유효). 모르는 행이 있으면 멈춘다."""
    marks, start = [], {}
    names = {"#p": "pk", "#k": "sk", "#t": "type", "#v": "schemaVersion"}
    while True:
        page = client.scan(TableName=old, ConsistentRead=True, ProjectionExpression="#p, #k, #t, #v",
                           ExpressionAttributeNames=names, **start)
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
    return client.get_item(TableName=table, Key={"pk": S("ACCT#" + acct), "sk": S(sk)}, ConsistentRead=True).get("Item")


def mark_put(table, acct, doc, now_s):
    return {"Put": {"TableName": table, "Item": {
        "pk": S("ACCT#" + acct), "sk": S("DEL#" + doc), "type": S("DEL"), "schemaVersion": N(tool.HUB_SCHEMA_VERSION),
        "deletedAt": N(now_s * 1000), "ttl": N(now_s + MARK_DAYS * DAY)}}}


def redelete_one(client, table, acct, doc, now_s):
    """표시 하나를 다시 지운다. 문서가 있으면 허브 삭제 거래와 같은 항목 집합을 한 거래로 쓴다. 없으면 표시만 남긴다."""
    for _ in range(ATTEMPTS):
        usage = get(client, table, acct, "USAGE")
        if usage is None:
            raise tool.Stop("USAGE_MISSING", tool.REFUSED)
        if sv(usage, "status") == "CLOSED":
            # 닫힌 계정은 대장에 있어야 한다. 없으면 대장과 모순이므로 멈춘다(계정을 조용히 건너뛰지 않는다).
            raise tool.Stop("CLOSED_ACCOUNT_NOT_IN_LEDGER", tool.REFUSED)
        document = get(client, table, acct, "DOC#" + doc)
        if document is None:
            items, result = [mark_put(table, acct, doc, now_s)], "MARK_ONLY"
        else:
            size, cat, version = nv(document, "sizeBytes"), sv(document, "categoryId"), nv(document, "version")
            category = get(client, table, acct, "CAT#" + cat) if cat else None
            if size is None or version is None or category is None:
                raise tool.Stop("DOCUMENT_ROW_UNREADABLE", tool.REFUSED)
            items = [
                {"Delete": {"TableName": table, "Key": {"pk": S("ACCT#" + acct), "sk": S("DOC#" + doc)},
                            "ConditionExpression": "#v = :v", "ExpressionAttributeNames": {"#v": "version"},
                            "ExpressionAttributeValues": {":v": N(version)}}},
                {"Delete": {"TableName": table, "Key": {"pk": S("ACCT#" + acct), "sk": S("BODY#" + doc)},
                            "ConditionExpression": "attribute_exists(pk)"}},
                {"Update": {"TableName": table, "Key": {"pk": S("ACCT#" + acct), "sk": S("USAGE")},
                            "UpdateExpression": "ADD usedBytes :neg, documentCount :minus1",
                            "ConditionExpression": "#s = :open AND usedBytes >= :size AND documentCount >= :one",
                            "ExpressionAttributeNames": {"#s": "status"},
                            "ExpressionAttributeValues": {":neg": N(-size), ":minus1": N(-1), ":open": S("OPEN"),
                                                          ":size": N(size), ":one": N(1)}}},
                {"Update": {"TableName": table, "Key": {"pk": S("ACCT#" + acct), "sk": S("CAT#" + cat)},
                            "UpdateExpression": "ADD documentCount :minus1",
                            "ConditionExpression": "documentCount >= :one",
                            "ExpressionAttributeValues": {":minus1": N(-1), ":one": N(1)}}},
                mark_put(table, acct, doc, now_s),
            ]
            result = "DELETED"
        try:
            client.transact_write_items(TransactItems=items)
            return result
        except (client.exceptions.TransactionCanceledException, ClientError):
            continue  # 그 사이 바뀌었을 수 있다. 다시 읽고 다시 판단한다.
    raise tool.Stop("REDELETE_CONFLICT", tool.LEFTOVER)


def recount(client, table, acct):
    """계정 파티션 전체를 실제 항목으로 다시 센다. 제목·본문 속성은 읽지 않는다(projection)."""
    rows, start = [], {}
    names = {"#p": "pk", "#k": "sk", "#t": "type", "#z": "sizeBytes", "#c": "categoryId", "#d": "documentCount",
             "#u": "usedBytes", "#g": "categoryCount"}
    while True:
        page = client.query(TableName=table, ConsistentRead=True, KeyConditionExpression="#p = :p",
                            ProjectionExpression="#p, #k, #t, #z, #c, #d, #u, #g", ExpressionAttributeNames=names,
                            ExpressionAttributeValues={":p": S("ACCT#" + acct)}, **start)
        rows.extend(page.get("Items", []))
        if "LastEvaluatedKey" not in page:
            break
        start = {"ExclusiveStartKey": page["LastEvaluatedKey"]}
    docs = [r for r in rows if sv(r, "type") == "DOC"]
    cats = [r for r in rows if sv(r, "type") == "CAT"]
    usage = next((r for r in rows if sv(r, "type") == "USAGE"), None)
    if usage is None:
        raise tool.Stop("USAGE_MISSING", tool.REFUSED)
    per_cat = Counter(sv(d, "categoryId") for d in docs)
    cat_counts = {sv(c, "sk")[4:]: per_cat.get(sv(c, "sk")[4:], 0) for c in cats}
    if set(per_cat) - set(cat_counts):
        raise tool.Stop("DOCUMENT_CATEGORY_MISSING", tool.REFUSED)
    actual = {"usedBytes": sum(nv(d, "sizeBytes") or 0 for d in docs), "documentCount": len(docs), "categoryCount": len(cats)}
    stored = {"usedBytes": nv(usage, "usedBytes"), "documentCount": nv(usage, "documentCount"),
              "categoryCount": nv(usage, "categoryCount")}
    stored_cats = {sv(c, "sk")[4:]: nv(c, "documentCount") for c in cats}
    return {"actual": actual, "cats": cat_counts, "stored": stored, "stored_cats": stored_cats}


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
        items = [{"Update": {"TableName": table, "Key": {"pk": S("ACCT#" + acct), "sk": S("USAGE")},
                             "UpdateExpression": "SET usedBytes = :b, documentCount = :d, categoryCount = :c",
                             "ConditionExpression": "attribute_exists(pk)",
                             "ExpressionAttributeValues": {":b": N(view["actual"]["usedBytes"]),
                                                           ":d": N(view["actual"]["documentCount"]),
                                                           ":c": N(view["actual"]["categoryCount"])}}}]
        for cat, count in view["cats"].items():
            items.append({"Update": {"TableName": table, "Key": {"pk": S("ACCT#" + acct), "sk": S("CAT#" + cat)},
                                     "UpdateExpression": "SET documentCount = :n", "ConditionExpression": "attribute_exists(pk)",
                                     "ExpressionAttributeValues": {":n": N(count)}}})
        client.transact_write_items(TransactItems=items)
        fixed += 1
        last = None
    raise tool.Stop("RECOUNT_UNSTABLE", tool.LEFTOVER)


def digest(client, table, skip_accounts, skip_docs):
    """건너뛰지 않은 문서·본문 행의 개수와 해시. 전후 비교용이라 내용과 번호는 출력하지 않는다."""
    hasher, count, start = hashlib.sha256(), 0, {}
    names = {"#p": "pk", "#k": "sk", "#t": "type", "#v": "version", "#c": "contentVersion"}
    while True:
        page = client.scan(TableName=table, ConsistentRead=True, ProjectionExpression="#p, #k, #t, #v, #c",
                           ExpressionAttributeNames=names, **start)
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

    def __init__(self, path, run_id):
        self.path, self.run_id = path, run_id

    def write(self, step, counts, result="OK"):
        line = {"run": self.run_id, "step": step, "counts": counts, "result": result, "at": int(time.time())}
        with open(self.path, "a", encoding="utf-8") as stream:
            stream.write(json.dumps(line, sort_keys=True) + "\n")
            stream.flush()
            os.fsync(stream.fileno())


def run(target, args, now=None):
    now = int(time.time()) if now is None else now
    client, old, status_table = target.client, target.tables["hub"], target.tables["status"]
    if args.restored_table == old:
        raise tool.Stop("TABLE_NOT_ALLOWED", tool.REFUSED)
    checks = trust(client, old, args.restored_table, args.region, now)
    withdrawn, review = read_ledger(args.account_ledger)
    if review:
        say(step="review", unverified_or_other=review, human_check="UNVERIFIED_ACCOUNTS_BY_HUMAN")
        raise tool.Stop("LEDGER_ENTRY_NEEDS_REVIEW", tool.REFUSED)
    modes = {}
    for account in sorted(withdrawn):
        status = tool.read_status(target, account)
        if status is None:
            modes[account] = "no_status"  # completed 계정: 사용량까지 정리한다.
        elif status["state"] != tool.WITHDRAWN:
            raise tool.Stop("LEDGER_STATUS_MISMATCH", tool.REFUSED)  # 대장은 탈퇴인데 계정이 활성이면 멈춘다.
        else:
            modes[account] = "tombstone"  # 상태 행이 남은 탈퇴 계정: CLOSED를 먼저 쓴 뒤 나머지를 정리한다.
    marks = read_marks(client, old)
    account_marks = [(a, d) for a, d in marks if a not in modes]
    excluded = len(marks) - len(account_marks)
    confirm = f"REDELETE {args.ticket} {len(modes)} {len(account_marks)}"
    if not args.execute:
        say(step="redelete", mode="dry-run", accounts=len(modes), marks=len(account_marks), excluded_by_ledger=excluded,
            confirm=confirm, tool_checks="PASSED" if checks["pitr_on"] and checks["ttl_on"] else "NOT_PASSED",
            pitr_on=checks["pitr_on"], ttl_on=checks["ttl_on"], human_checks=HUMAN_CHECKS)
        return tool.OK
    if args.confirm != confirm:
        raise tool.Stop("CONFIRMATION_MISMATCH", tool.REFUSED)
    if not checks["pitr_on"] or not checks["ttl_on"]:
        raise tool.Stop("RESTORED_PITR_OR_TTL_OFF", tool.REFUSED)
    if not args.run_ledger:
        raise tool.Stop("RUN_LEDGER_REQUIRED", tool.USAGE)
    run_id = uuid.uuid4().hex
    book = RunLedger(args.run_ledger, run_id)
    skip_docs = set(account_marks)
    before = digest(client, args.restored_table, set(modes), skip_docs)
    book.write("start", {"accounts": len(modes), "marks": len(account_marks)})
    # 1) 대장 기준 탈퇴 계정 정리 (갈래 A 2번 가·나). 기존 삭제 도구 함수를 그대로 쓴다.
    target_new = tool.Target(client, {"hub": args.restored_table, "status": status_table}, target.aws_account, target.executor)
    for account, mode in modes.items():
        if mode == "tombstone":
            tool.close_document_hub(target_new, account, tool.read_status(target_new, account))
        _, error = tool.erase_document_hub(target_new, account, book, f"account_{mode}", account_gone=mode == "no_status")
        if error:
            raise error
    # 2) 옛 표의 지움 표시가 가리키는 문서 (대장 계정의 표시는 1)에서 이미 정리했으므로 제외)
    results, touched = Counter(), set()
    for account, doc in account_marks:
        results[redelete_one(client, args.restored_table, account, doc, now)] += 1
        touched.add(account)
    fixed = sum(settle(client, args.restored_table, account) for account in sorted(touched))
    # 3) 실행 뒤 확인: 표시 대상 0건, 대장 계정 0건, 사용량 일치, 대상이 아닌 행 불변
    missing = sum(1 for account, doc in account_marks if get(client, args.restored_table, account, "DEL#" + doc) is None)
    if missing:
        raise tool.Stop("MARK_MISSING_AFTER_RUN", tool.LEFTOVER)
    for account, mode in modes.items():
        found = tool.read_document_hub(target_new, account)
        clean_tombstone = mode == "tombstone" and found.usage_status == "CLOSED" and not found.rows and not found.unknown
        clean_gone = mode == "no_status" and found.usage is None and not found.rows and not found.unknown
        if not (clean_tombstone or clean_gone):
            raise tool.Stop("LEDGER_ACCOUNT_LEFTOVER", tool.LEFTOVER)
    for account in sorted(touched):
        if not clean(recount(client, args.restored_table, account)):
            raise tool.Stop("USAGE_MISMATCH_AFTER_RUN", tool.LEFTOVER)
    after = digest(client, args.restored_table, set(modes), skip_docs)
    if after != before:
        raise tool.Stop("UNTARGETED_ROWS_CHANGED", tool.CHANGED)
    book.write("done", {"accounts": len(modes), "marks": len(account_marks), "results": dict(sorted(results.items())),
                        "usage_fixed": fixed}, "OK")
    say(step="redelete", mode="execute", run=run_id, accounts=len(modes), marks=len(account_marks),
        results=dict(sorted(results.items())), usage_fixed=fixed, excluded_by_ledger=excluded,
        untargeted=after["count"], tool_checks="PASSED", human_checks=HUMAN_CHECKS)
    return tool.OK


def parser():
    root = argparse.ArgumentParser(description="복원 문서 허브에서 탈퇴 계정 자료와 지운 문서를 다시 지운다(RPL-633). 기본은 점검만 한다.")
    root.add_argument("--region", required=True)
    root.add_argument("--old-table", required=True, help="신뢰된 허브 표 이름. 기존 삭제 도구가 기준과 대조한다.")
    root.add_argument("--restored-table", required=True)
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
                local_endpoint=args.local_endpoint, aws_account_id=args.aws_account_id))
        return run(target, args)
    except tool.Stop as stop:
        say(stopped=stop.code, human_checks=HUMAN_CHECKS)
        return stop.exit_code
    except ClientError as error:
        say(stopped="AWS_ERROR", type=str(error.response.get("Error", {}).get("Code", "UNKNOWN")))
    except Exception as error:  # 오류 원문에는 행 값이 섞일 수 있어 종류만 남긴다.
        say(stopped="UNEXPECTED_ERROR", type=type(error).__name__)
    return tool.FAILED


if __name__ == "__main__":
    sys.exit(main())
