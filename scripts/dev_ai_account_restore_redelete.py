#!/usr/bin/env python3
"""문서 허브 백업 복원 뒤 이용자가 지운 문서를 다시 지우는 도구 (RPL-633, 문서 허브 계약 §10.3).

사용법: 기본은 점검만 한다(dry-run). 옛 표의 지움 표시(DEL)를 읽고, 복원한 새 표에서 같은 문서를 다시 지운다.
  python3 scripts/dev_ai_account_restore_redelete.py --region R --old-table OLD --restored-table NEW --ticket DSR-YYYYMMDD-NNNN
  실행: 위 명령에 --execute --ledger <파일> --confirm "REDELETE <티켓> <표시 수>"

지원하지 않는 것(열지 않음): 보관본(옮겨 둔 표시) 복원, 옛 표를 읽을 수 없을 때, 계정 단위 정리(기존 erasure 도구가 한다).
도구가 증명하지 못하는 것(트래픽 닫힘, 백업 보존 35일, 옛 표 온전성)은 사람 확인 코드로만 출력한다.
출력과 대장에는 계정 번호, 문서 번호, 제목, 본문을 쓰지 않는다. 건수와 고정 코드만 쓴다.
"""
import argparse
import json
import re
import sys
import time
import uuid
from collections import Counter
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import dev_ai_account_erasure as tool  # noqa: E402  (Stop·종료 코드·종류표를 그대로 쓴다)
from botocore.exceptions import ClientError  # noqa: E402

DAY = 86400
MARK_DAYS = 40
ATTEMPTS = 3
TICKET_RE = tool.TICKET_RE
DEL_RE = re.compile(r"DEL#(?P<doc>[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12})")
ACCT_RE = re.compile(r"ACCT#(?P<acct>[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12})")
ARN_RE = re.compile(r"arn:aws:dynamodb:(?P<region>[a-z0-9-]+):(?P<acct>[0-9]{12}):table/(?P<name>[A-Za-z0-9_.-]{3,255})")
# 도구가 증명할 수 없어 사람이 확인하는 항목. 이 코드들이 있어야만 "열어도 됨"을 판단할 수 있다.
HUMAN_CHECKS = ["TRAFFIC_CLOSED", "BACKUP_RETENTION_35_DAYS", "OLD_TABLE_INTACT", "DH13_CONDITIONS"]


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
    """복원 표를 믿기 전 확인. 이름, 원본 ARN, 리전·계정, 상태, 복원 진행 여부, 옛 표 TTL, 새 표 PITR·TTL."""
    if new == old:
        raise tool.Stop("TABLE_NOT_ALLOWED", tool.REFUSED)
    old_table = describe(client, old)
    if old_table.get("TableStatus") != "ACTIVE" or arn_parts(old_table.get("TableArn"))[0] != region:
        raise tool.Stop("OLD_TABLE_NOT_READY", tool.REFUSED)
    if client.describe_time_to_live(TableName=old)["TimeToLiveDescription"]["TimeToLiveStatus"] == "DISABLED":
        raise tool.Stop("OLD_TTL_DISABLED", tool.REFUSED)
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
    ttl_on = client.describe_time_to_live(TableName=new)["TimeToLiveDescription"]["TimeToLiveStatus"] == "ENABLED"
    return {"restored_at": int(restored_at), "pitr_on": pitr_on, "ttl_on": ttl_on}


def read_marks(client, old):
    """옛 표를 끝까지 강한 일관 읽기로 읽는다. 알 수 없는 종류나 모양이 하나라도 있으면 멈춘다. 제목·본문은 읽지 않는다."""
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


def mark_put(table, acct, doc, now_s, now_ms):
    return {"Put": {"TableName": table, "Item": {
        "pk": S("ACCT#" + acct), "sk": S("DEL#" + doc), "type": S("DEL"), "schemaVersion": N(tool.HUB_SCHEMA_VERSION),
        "deletedAt": N(now_ms), "ttl": N(now_s + MARK_DAYS * DAY)}}}


def redelete_one(client, table, acct, doc, now_s):
    """표시 하나를 다시 지운다. 문서가 있으면 허브 삭제 거래와 같은 항목 집합을 한 거래로 쓴다. 문서가 없으면 표시만 남긴다."""
    for _ in range(ATTEMPTS):
        usage = get(client, table, acct, "USAGE")
        if usage is None:
            raise tool.Stop("USAGE_MISSING", tool.REFUSED)
        if sv(usage, "status") == "CLOSED":
            return "SKIPPED_CLOSED_ACCOUNT"  # 탈퇴 계정은 계정 단위 정리가 맡는다(계약 §10.3 갈래 A·B의 제외 규칙).
        document = get(client, table, acct, "DOC#" + doc)
        if document is None:
            items = [mark_put(table, acct, doc, now_s, now_s * 1000)]
            result, conditions = "MARK_ONLY", None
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
                mark_put(table, acct, doc, now_s, now_s * 1000),
            ]
            result = "DELETED"
        try:
            client.transact_write_items(TransactItems=items)
            return result
        except (client.exceptions.TransactionCanceledException, ClientError):
            continue  # 옆에서 바뀌었을 수 있다. 다시 읽고 다시 판단한다.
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
    actual = {"usedBytes": sum(nv(d, "sizeBytes") or 0 for d in docs), "documentCount": len(docs), "categoryCount": len(cats)}
    cat_counts = {sv(c, "sk")[4:]: per_cat.get(sv(c, "sk")[4:], 0) for c in cats}
    if set(per_cat) - set(cat_counts):
        raise tool.Stop("DOCUMENT_CATEGORY_MISSING", tool.REFUSED)
    stored = {"usedBytes": nv(usage, "usedBytes"), "documentCount": nv(usage, "documentCount"), "categoryCount": nv(usage, "categoryCount")}
    stored_cats = {sv(c, "sk")[4:]: nv(c, "documentCount") for c in cats}
    return {"actual": actual, "cats": cat_counts, "stored": stored, "stored_cats": stored_cats}


def settle(client, table, acct):
    """실제 항목과 다르면 고치고 다시 센다. 두 번 연속 같은 결과여야 맞춘 것으로 본다. 고친 건수는 반환한다."""
    fixed, last = 0, None
    for _ in range(ATTEMPTS + 1):
        view = recount(client, table, acct)
        if view["stored"] == view["actual"] and view["stored_cats"] == view["cats"]:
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
                                     "UpdateExpression": "SET documentCount = :n",
                                     "ConditionExpression": "attribute_exists(pk)",
                                     "ExpressionAttributeValues": {":n": N(count)}}})
        client.transact_write_items(TransactItems=items)
        fixed += 1
        last = None
    raise tool.Stop("RECOUNT_UNSTABLE", tool.LEFTOVER)


def run(client, args, now=None):
    now = int(time.time()) if now is None else now
    checks = trust(client, args.old_table, args.restored_table, args.region, now)
    marks = read_marks(client, args.old_table)
    confirm = f"REDELETE {args.ticket} {len(marks)}"
    if not args.execute:
        say(step="redelete", mode="dry-run", marks=len(marks), confirm=confirm, tool_checks="PASSED" if checks["pitr_on"]
            and checks["ttl_on"] else "NOT_PASSED", pitr_on=checks["pitr_on"], ttl_on=checks["ttl_on"], human_checks=HUMAN_CHECKS)
        return tool.OK
    if args.confirm != confirm:
        raise tool.Stop("CONFIRMATION_MISMATCH", tool.REFUSED)
    if not checks["pitr_on"] or not checks["ttl_on"]:
        raise tool.Stop("RESTORED_PITR_OR_TTL_OFF", tool.REFUSED)
    if not args.ledger:
        raise tool.Stop("LEDGER_REQUIRED", tool.USAGE)
    run_id = uuid.uuid4().hex
    results, touched = Counter(), set()
    for acct, doc in marks:
        result = redelete_one(client, args.restored_table, acct, doc, now)
        results[result] += 1
        touched.add(acct)
    fixed = 0
    for acct in sorted(touched):
        fixed += settle(client, args.restored_table, acct)
    line = {"run": run_id, "marks": len(marks), "results": dict(sorted(results.items())), "usage_fixed": fixed,
            "restored_at": checks["restored_at"]}
    with open(args.ledger, "a", encoding="utf-8") as ledger:
        ledger.write(json.dumps(line, sort_keys=True) + "\n")
    say(step="redelete", mode="execute", run=run_id, marks=len(marks), results=dict(sorted(results.items())),
        accounts=len(touched), usage_fixed=fixed, tool_checks="PASSED", human_checks=HUMAN_CHECKS)
    return tool.OK


def parser():
    root = argparse.ArgumentParser(description="복원 표에서 지운 문서를 다시 지운다(RPL-633). 기본은 점검만 한다.")
    root.add_argument("--region", required=True)
    root.add_argument("--old-table", required=True)
    root.add_argument("--restored-table", required=True)
    root.add_argument("--ticket", required=True, type=lambda v: v if TICKET_RE.fullmatch(v) else _bad())
    root.add_argument("--execute", action="store_true")
    root.add_argument("--confirm")
    root.add_argument("--ledger")
    root.add_argument("--local-endpoint", help="시험용 DynamoDB Local 주소. 실제 AWS에는 쓰지 않는다.")
    return root


def _bad():
    raise argparse.ArgumentTypeError("TICKET_FORMAT")


def main(argv=None, client=None):
    args = parser().parse_args(list(sys.argv[1:] if argv is None else argv))
    try:
        if client is None:
            raise tool.Stop("CLIENT_REQUIRED", tool.USAGE)  # 실제 실행 연결은 운영 절차가 정한다. 이 도구는 연결을 만들지 않는다.
        return run(client, args)
    except tool.Stop as stop:
        say(stopped=stop.code, human_checks=HUMAN_CHECKS if stop.code else [])
        return stop.exit_code
    except ClientError as error:
        say(stopped="AWS_ERROR", type=str(error.response.get("Error", {}).get("Code", "UNKNOWN")))
    except Exception as error:  # 오류 원문에는 행 값이 섞일 수 있어 종류만 남긴다.
        say(stopped="UNEXPECTED_ERROR", type=type(error).__name__)
    return tool.FAILED


if __name__ == "__main__":
    sys.exit(main())
