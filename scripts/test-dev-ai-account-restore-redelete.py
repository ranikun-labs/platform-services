#!/usr/bin/env python3
"""dev_ai_account_restore_redelete.py 시험. DynamoDB Local에만 연결한다. AWS는 호출하지 않는다.

복원 표의 RestoreSummary, TTL, PITR 설명은 DynamoDB Local이 흉내 내지 않으므로 시험용 래퍼가 값을 얹는다.
기존 erasure 시험 파일의 실행(CI)에서도 함께 돈다.
실행: DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-account-restore-redelete.py
"""
import argparse
import contextlib
import importlib.util
import io
import json
import os
import re
import sys
import time
import unittest
import uuid
from datetime import datetime, timezone
from pathlib import Path
from unittest import mock

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import boto3  # noqa: E402
from botocore.exceptions import ClientError  # noqa: E402
import dev_ai_account_erasure as tool  # noqa: E402
import dev_ai_account_restore_redelete as redelete  # noqa: E402

ENDPOINT = os.environ.get("DYNAMODB_LOCAL_ENDPOINT", "")
OLD, NEW = tool.LOCAL_DOCUMENT_HUB, tool.LOCAL_DOCUMENT_HUB + "-restored-20261228"
STATUS = tool.LOCAL_TABLES["status"]
TICKET = "DSR-20261228-0001"
DAY = 86400
NOW = int(time.time())


class FakeRestore:
    """RestoreSummary, TTL, PITR 설명만 시험 값으로 바꾼다. 나머지 호출은 실제 DynamoDB Local로 간다.
    ttl 값이 None이면 TTL 설명에 상태 값이 없는 경우를 흉내 낸다."""

    def __init__(self, real, summary, ttl, pitr):
        self.real, self.summary, self.ttl, self.pitr = real, summary, ttl, pitr

    def __getattr__(self, name):
        return getattr(self.real, name)

    def describe_table(self, TableName):
        table = self.real.describe_table(TableName=TableName)["Table"]
        if TableName == NEW and self.summary is not None:
            table["RestoreSummary"] = self.summary
        return {"Table": table}

    def describe_time_to_live(self, TableName):
        # 옛 표는 복원 전에 TTL이 꺼져 있어야 한다(계약 §10.3 실행 전 단계 3). 새 표는 복원 뒤 켜 둔다.
        status = self.ttl.get(TableName, "DISABLED" if TableName == OLD else "ENABLED")
        return {"TimeToLiveDescription": {} if status is None else {"TimeToLiveStatus": status}}

    def describe_continuous_backups(self, TableName):
        return {"ContinuousBackupsDescription": {"PointInTimeRecoveryDescription": {"PointInTimeRecoveryStatus": self.pitr}}}


class ThrottledTransactions:
    """처음 몇 번의 거래 쓰기만 제한 오류를 낸다. 오류가 난 요청은 반영되지 않은 것으로 본다."""

    def __init__(self, base, errors):
        self.base, self.errors = base, list(errors)

    def __getattr__(self, name):
        attribute = getattr(self.base, name)
        if name != "transact_write_items":
            return attribute

        def call(**arguments):
            if self.errors:
                raise self.errors.pop(0)
            return attribute(**arguments)
        return call


def typed(value):
    if isinstance(value, int):
        return {"N": str(value)}
    return {"S": value}


HUB_READS = []


def record_hub_read(params, **_kwargs):
    """문서 허브 표를 읽는 Scan·Query 요청을 실제 전송 전에 기록한다. 읽는 항목을 요청에 명시했는지 확인하는 데 쓴다."""
    if params.get("TableName") in (OLD, NEW):
        HUB_READS.append(dict(params))


class RedeleteTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.real = boto3.client("dynamodb", region_name="ap-northeast-2", endpoint_url=ENDPOINT,
                                aws_access_key_id="local", aws_secret_access_key="local")
        # 시험 준비만 하는 연결. 도구가 보낸 요청의 기록에 섞이지 않게 따로 둔다.
        cls.seed = boto3.client("dynamodb", region_name="ap-northeast-2", endpoint_url=ENDPOINT,
                                aws_access_key_id="local", aws_secret_access_key="local")
        for operation in ("Scan", "Query"):
            cls.real.meta.events.register(f"before-parameter-build.dynamodb.{operation}", record_hub_read)

    def setUp(self):
        HUB_READS.clear()
        for name in self.real.list_tables()["TableNames"]:
            if name in (OLD, NEW, STATUS):
                self.real.delete_table(TableName=name)
        for name in (OLD, NEW):
            self.create_hub_table(name)
        self.real.create_table(TableName=STATUS, BillingMode="PAY_PER_REQUEST",
                               AttributeDefinitions=[{"AttributeName": "accountId", "AttributeType": "S"}],
                               KeySchema=[{"AttributeName": "accountId", "KeyType": "HASH"}])
        # 시험이 끝나면 표를 지운다. 남겨 두면 기존 삭제 도구 시험의 연결 확인(문서 허브 표 이름 생략)이 실패한다.
        for name in (OLD, NEW, STATUS):
            self.addCleanup(self.drop_table, name)
        self.old_arn = self.real.describe_table(TableName=OLD)["Table"]["TableArn"]
        self.region = self.old_arn.split(":")[3]
        self.target = tool.Target(self.real, {"hub": OLD, "status": STATUS, **{k: v for k, v in tool.LOCAL_TABLES.items()
                                                                              if k != "status"}}, "local", "local")
        self.ledger = Path(self.id().replace(".", "_") + ".account.jsonl")
        self.run_ledger = Path(self.id().replace(".", "_") + ".run.jsonl")
        self.addCleanup(self.ledger.unlink, missing_ok=True)
        self.addCleanup(self.run_ledger.unlink, missing_ok=True)
        self.anchor = str(uuid.uuid4())  # 대장에 있는 탈퇴 계정. 상태 행이 없어 사용량까지 정리한다(행이 없으므로 지울 것도 없다).
        self.entries = []
        self.no_status = set()  # 상태 행이 없는 채로 둘 계정
        self.add_ledger(self.anchor)

    def create_hub_table(self, name):
        self.real.create_table(TableName=name, BillingMode="PAY_PER_REQUEST",
                               AttributeDefinitions=[{"AttributeName": n, "AttributeType": "S"} for n in ("pk", "sk")],
                               KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}])

    def drop_table(self, name):
        if name in self.real.list_tables()["TableNames"]:
            self.real.delete_table(TableName=name)

    # ----- 도움 함수 -----

    def add_ledger(self, account, step="completed", target=redelete.LEDGER_TARGET, mode=0o600):
        """기존 삭제 도구의 대장 쓰기를 그대로 써서 실제와 같은 줄을 만든다."""
        self.ledger.touch(0o600)
        os.chmod(self.ledger, 0o600)
        asked = argparse.Namespace(ledger=str(self.ledger), approval="RPL-633", ticket=TICKET)
        with tool.open_ledger(asked, self.target) as book:
            book.about(account, target).write(step, {})
        self.entries = [json.loads(line) for line in self.ledger.read_text(encoding="utf-8").splitlines()]
        os.chmod(self.ledger, mode)

    def write_ledger(self, mode=0o600):
        self.ledger.write_text("".join(json.dumps(e) + "\n" for e in self.entries), encoding="utf-8")
        os.chmod(self.ledger, mode)

    def wrap(self, summary="ok", ttl=None, pitr="ENABLED"):
        if summary == "ok":
            summary = {"SourceTableArn": self.old_arn, "RestoreInProgress": False,
                       "RestoreDateTime": datetime.fromtimestamp(NOW - DAY, tz=timezone.utc)}
        return FakeRestore(self.real, summary, ttl or {}, pitr)

    def put(self, table, *rows):
        for row in rows:
            self.real.put_item(TableName=table, Item={k: typed(v) for k, v in row.items()})

    def rows(self, table):
        out, start = {}, {}
        while True:
            page = self.real.scan(TableName=table, ConsistentRead=True, **start)
            out.update({(r["pk"]["S"], r["sk"]["S"]) if "pk" in r else (r["accountId"]["S"], ""): r for r in page["Items"]})
            if "LastEvaluatedKey" not in page:
                return out
            start = {"ExclusiveStartKey": page["LastEvaluatedKey"]}

    def argv(self, execute=False, confirm=None, ticket=TICKET, old=None, new=NEW, run_ledger=True, ledger=None, region=None):
        argv = ["--region", region or self.region, "--old-table", old or OLD, "--restored-table", new, "--ticket", ticket,
                "--identity-table", tool.LOCAL_TABLES["identity"], "--account-status-table", STATUS,
                "--handoff-table", tool.LOCAL_TABLES["handoff"], "--oauth-table", tool.LOCAL_TABLES["oauth"],
                "--account-ledger", str(ledger or self.ledger)]
        if execute:
            argv += ["--execute"]
            if run_ledger:
                argv += ["--run-ledger", str(self.run_ledger)]
        if confirm is not None:
            argv += ["--confirm", confirm]
        return argv

    def confirm(self, marks, accounts=None):
        return f"REDELETE {TICKET} {len(self.entries) if accounts is None else accounts} {marks}"

    def give_ordinary_accounts_a_status(self):
        """실제 계정에는 상태 행이 있다. 대장에 없는 허브 소유자에 상태 행이 없으면 ACTIVE를 넣는다."""
        recorded = self.ledger.read_text(encoding="utf-8") if self.ledger.exists() else ""
        for name in set(self.seed.list_tables()["TableNames"]) & {OLD, NEW}:
            for page in self.seed.get_paginator("scan").paginate(TableName=name, ConsistentRead=True):
                for account in {item["pk"]["S"].split("#")[1] for item in page["Items"]} - self.no_status:
                    if account in recorded:
                        continue
                    with contextlib.suppress(self.seed.exceptions.ConditionalCheckFailedException):
                        self.seed.put_item(TableName=STATUS, ConditionExpression="attribute_not_exists(accountId)",
                                           Item={"accountId": typed(account), "accountStatus": typed("ACTIVE"),
                                                 "version": typed(1)})

    def run_tool(self, client, argv):
        self.give_ordinary_accounts_a_status()
        out = io.StringIO()
        target = tool.Target(client, self.target.tables, "local", "local") if client is not None else None
        with contextlib.redirect_stdout(out):
            code = redelete.main(argv, target=target)
        lines = [json.loads(line) for line in out.getvalue().splitlines() if line.strip()]
        return code, lines, out.getvalue()

    def stop_code(self, client, argv):
        code, lines, _ = self.run_tool(client, argv)
        self.assertEqual(code, tool.REFUSED, lines)
        return lines[-1]["stopped"]

    def run_exec(self, marks, client=None, ledger=None):
        return self.run_tool(client or self.wrap(), self.argv(execute=True, confirm=self.confirm(marks), ledger=ledger))

    def acct_rows(self, acct, doc_a, usage=None):
        a = "ACCT#" + acct
        return [{"pk": a, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "status": "OPEN",
                 "usedBytes": 30, "documentCount": 2, "categoryCount": 1, **(usage or {})},
                {"pk": a, "sk": "CAT#c1", "type": "CAT", "schemaVersion": 1, "name": "이름", "nameHash": "h",
                 "documentCount": 2, "version": 1},
                {"pk": a, "sk": "DOC#" + doc_a, "type": "DOC", "schemaVersion": 1, "categoryId": "c1", "sizeBytes": 10, "version": 1},
                {"pk": a, "sk": "BODY#" + doc_a, "type": "BODY", "schemaVersion": 1, "content": "본문", "version": 1},
                {"pk": a, "sk": "DOC#d2", "type": "DOC", "schemaVersion": 1, "categoryId": "c1", "sizeBytes": 20, "version": 1},
                {"pk": a, "sk": "BODY#d2", "type": "BODY", "schemaVersion": 1, "content": "본문2", "version": 1}]

    def mark(self, acct, doc, **over):
        return {"pk": "ACCT#" + acct, "sk": "DEL#" + doc, "type": "DEL", "schemaVersion": 1,
                "deletedAt": NOW * 1000, "ttl": NOW + 40 * DAY, **over}

    def withdrawn_status(self, acct, state="WITHDRAWN", devAccess="REVOKED"):
        self.put(STATUS, {"accountId": acct, "accountStatus": state, "version": 1, "devAiAccess": devAccess,
                          "withdrawnAt": NOW - 100 * DAY, "revokedAfter": NOW - 100 * DAY, "mcpRevokedAfter": NOW - 100 * DAY})

    # ----- 옛 표 TTL: DISABLED일 때만 진행 -----

    def test_old_ttl_must_be_disabled_in_each_state(self):
        for state in ("ENABLED", "ENABLING", "DISABLING", None):
            with self.subTest(old_ttl=state):
                self.assertEqual(self.stop_code(self.wrap(ttl={OLD: state}), self.argv()), "OLD_TTL_NOT_DISABLED")

    def test_disabled_old_ttl_proceeds(self):
        code, lines, _ = self.run_tool(self.wrap(ttl={OLD: "DISABLED"}), self.argv())
        self.assertEqual((code, lines[-1]["mode"]), (tool.OK, "dry-run"), lines)

    def test_expired_marks_are_still_read_as_valid(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc, ttl=NOW - 10 * DAY))
        code, lines, _ = self.run_exec(1)
        self.assertEqual((code, lines[-1]["results"]), (tool.OK, {"DELETED": 1}), lines)

    # ----- 복원 표 신뢰 기준 -----

    def test_refuses_same_name_as_the_original(self):
        self.assertEqual(self.stop_code(self.wrap(), self.argv(new=OLD)), "TABLE_NOT_ALLOWED")

    def test_refuses_a_table_without_restore_summary(self):
        self.assertEqual(self.stop_code(self.wrap(summary=None), self.argv()), "RESTORE_SUMMARY_MISSING")

    def test_refuses_a_restore_from_another_source(self):
        bad = {"SourceTableArn": self.old_arn + "x", "RestoreInProgress": False,
               "RestoreDateTime": datetime.fromtimestamp(NOW, tz=timezone.utc)}
        self.assertEqual(self.stop_code(self.wrap(summary=bad), self.argv()), "RESTORE_SOURCE_MISMATCH")

    def test_refuses_while_restore_is_in_progress(self):
        bad = {"SourceTableArn": self.old_arn, "RestoreInProgress": True,
               "RestoreDateTime": datetime.fromtimestamp(NOW, tz=timezone.utc)}
        self.assertEqual(self.stop_code(self.wrap(summary=bad), self.argv()), "RESTORED_TABLE_NOT_READY")

    def test_refuses_a_restore_older_than_forty_days(self):
        old = {"SourceTableArn": self.old_arn, "RestoreInProgress": False,
               "RestoreDateTime": datetime.fromtimestamp(NOW - 41 * DAY, tz=timezone.utc)}
        self.assertEqual(self.stop_code(self.wrap(summary=old), self.argv()), "RESTORE_TOO_OLD_FOR_MARKS")

    def test_refuses_an_unknown_table_name(self):
        self.assertEqual(self.stop_code(self.wrap(), self.argv(new=OLD + "-restored-missing")), "TABLE_MISSING")

    def test_bad_ticket_format_is_usage_error(self):
        with self.assertRaises(SystemExit):
            self.run_tool(self.wrap(), self.argv(ticket="ABC"))

    def test_main_wiring_reaches_the_trust_check_without_aws(self):
        """main은 기존 삭제 도구의 연결을 쓴다. 로컬 주소에서는 가짜 자격 증명으로 신뢰 확인까지 간다."""
        if not ENDPOINT:
            self.skipTest("DynamoDB Local 주소가 없다")
        # DynamoDB Local의 ARN 리전은 요청 리전과 다를 수 있다. 그래서 신뢰 확인이 리전 불일치로 멈춘다.
        argv = self.argv(region=tool.REGION) + ["--local-endpoint", ENDPOINT]
        code, lines, _ = self.run_tool(None, argv)
        self.assertEqual((code, lines[-1]["stopped"]), (tool.REFUSED, "OLD_TABLE_NOT_READY"), lines)

    def test_main_without_local_endpoint_stops_before_any_aws_call(self):
        code, lines, _ = self.run_tool(None, self.argv(region=tool.REGION))
        self.assertEqual((code, lines[-1]["stopped"]), (tool.USAGE, "AWS_ACCOUNT_REQUIRED"), lines)

    # ----- 대장 (정본) -----

    def test_empty_ledger_stops(self):
        self.entries = []
        self.write_ledger()
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_EMPTY")

    def test_unreadable_ledger_stops(self):
        self.ledger.write_text("이것은 json이 아니다\n", encoding="utf-8")
        os.chmod(self.ledger, 0o600)
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_UNREADABLE")

    def test_missing_ledger_file_stops(self):
        self.assertEqual(self.stop_code(self.wrap(), self.argv(ledger=self.ledger.with_name("missing.jsonl"))), "LEDGER_UNREADABLE")

    def test_ledger_in_a_shared_mode_stops(self):
        self.write_ledger(mode=0o644)
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_NOT_PRIVATE")

    def test_ledger_entry_without_account_format_stops(self):
        self.ledger.write_text(json.dumps({"step": "completed", "target": "withdrawn_account"}) + "\n", encoding="utf-8")
        os.chmod(self.ledger, 0o600)
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_FORMAT")

    def test_ledger_account_in_progress_stops(self):
        self.add_ledger(str(uuid.uuid4()), step="document_hub")
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_IN_PROGRESS")

    def test_unverified_account_left_inactive_needs_a_human(self):
        """상태 행이 INACTIVE로 남은 미인증 계정은 어느 단계로 끝났든 지우지 않고 사람이 확인한다."""
        for step in ("completed", "closed_unchanged"):
            with self.subTest(step=step):
                self.ledger.unlink(missing_ok=True)
                acct = str(uuid.uuid4())
                self.add_ledger(acct, step=step, target="unverified_account")
                self.put(STATUS, {"accountId": acct, "accountStatus": "INACTIVE", "version": 1})
                self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_ENTRY_NEEDS_REVIEW")

    def test_other_ledger_target_needs_a_human(self):
        self.add_ledger(str(uuid.uuid4()), target="something_else")
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_ENTRY_NEEDS_REVIEW")

    def test_ledger_account_still_active_contradicts_and_stops(self):
        acct = str(uuid.uuid4())
        self.add_ledger(acct)
        self.withdrawn_status(acct, state="ACTIVE", devAccess="ALLOWED")
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_STATUS_MISMATCH")

    # ----- 문서 허브 읽기 요청은 읽는 항목을 명시한다 -----

    def test_every_hub_scan_and_query_names_the_attributes_it_reads(self):
        """허브 표의 모든 Scan·Query에 Select=SPECIFIC_ATTRIBUTES와 ProjectionExpression이 함께 있어야 한다.
        둘 중 하나라도 빠지면 이 시험이 실패한다. 제목·이름·본문 속성이 응답에 섞이지 않게 하는 요구다."""
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        dry_code, _, _ = self.run_tool(self.wrap(), self.argv())
        exec_code, _, _ = self.run_tool(self.wrap(), self.argv(execute=True, confirm=self.confirm(1)))
        self.assertEqual(dry_code, tool.OK)  # 도구가 중간에 멈춰도 읽기 요청 검사만 통과하는 일을 막는다
        self.assertEqual(exec_code, tool.OK)
        self.assertTrue(HUB_READS, "허브 읽기 요청이 하나도 기록되지 않았다")
        for params in HUB_READS:
            with self.subTest(table=params.get("TableName")):
                self.assertEqual(params.get("Select"), "SPECIFIC_ATTRIBUTES")
                self.assertTrue(params.get("ProjectionExpression"))

    # ----- 제한 오류는 기다렸다가 다시 한다(RPL-633) -----

    def test_throttled_transactions_are_waited_out_and_the_delete_still_completes(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        sleeps = []
        throttle = tool.ClientError({"Error": {"Code": "ThrottlingException", "Message": "시험"}}, "TransactWriteItems")
        waiting = tool.WaitingClient(ThrottledTransactions(self.wrap(), [throttle] * 5),
                                     tool.ThrottleWait(sleep=sleeps.append, random_value=lambda: 1.0))
        code, _, _ = self.run_tool(waiting, self.argv(execute=True, confirm=self.confirm(1)))
        self.assertEqual(code, tool.OK)
        self.assertEqual(len(sleeps), 5)
        self.assertIsNone(redelete.get(self.real, NEW, acct, "DOC#" + doc))

    # ----- 점검과 실행 -----

    def test_dry_run_reports_counts_and_writes_nothing(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        before = self.rows(NEW)
        code, lines, text = self.run_tool(self.wrap(), self.argv())
        self.assertEqual((code, lines[-1]["mode"], lines[-1]["accounts"], lines[-1]["marks"], lines[-1]["confirm"]),
                         (tool.OK, "dry-run", 1, 1, self.confirm(1)), lines)
        self.assertEqual(self.rows(NEW), before)
        self.assertNotIn(acct, text)
        self.assertNotIn(doc, text)
        self.assertNotIn("열어도", text)

    def test_execute_needs_the_exact_confirmation_and_a_run_ledger(self):
        self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm="REDELETE x 1 0")), "CONFIRMATION_MISMATCH")
        code, lines, _ = self.run_tool(self.wrap(), self.argv(execute=True, confirm=self.confirm(0), run_ledger=False))
        self.assertEqual((code, lines[-1]["stopped"]), (tool.USAGE, "RUN_LEDGER_REQUIRED"), lines)

    def test_deleted_document_is_removed_with_counts_and_a_fresh_mark(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        code, lines, text = self.run_exec(1)
        self.assertEqual((code, lines[-1]["results"], lines[-1]["tool_checks"]), (tool.OK, {"DELETED": 1}, "PASSED"), lines)
        rows = self.rows(NEW)
        a = "ACCT#" + acct
        self.assertNotIn((a, "DOC#" + doc), rows)
        self.assertNotIn((a, "BODY#" + doc), rows)
        self.assertIn((a, "DOC#d2"), rows, "표시 없는 문서는 그대로")
        self.assertEqual((int(rows[a, "USAGE"]["usedBytes"]["N"]), int(rows[a, "USAGE"]["documentCount"]["N"])), (20, 1))
        self.assertEqual(int(rows[a, "CAT#c1"]["documentCount"]["N"]), 1)
        self.assertTrue(NOW + 40 * DAY - 5 <= int(rows[a, "DEL#" + doc]["ttl"]["N"]) <= NOW + 40 * DAY + 60)
        self.assertNotIn(acct, text)
        self.assertNotIn(doc, text)
        self.assertEqual(len(self.run_ledger.read_text().splitlines()), 4, "시작, 계정 정리 2줄, 끝")

    def test_mark_without_document_leaves_only_a_mark(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, "d2"))
        self.put(OLD, self.mark(acct, doc))
        code, lines, _ = self.run_exec(1)
        self.assertEqual((code, lines[-1]["results"]), (tool.OK, {"MARK_ONLY": 1}), lines)
        self.assertIn(("ACCT#" + acct, "DEL#" + doc), self.rows(NEW))

    def test_same_document_number_in_another_account_is_kept(self):
        acct, other, doc = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc), *self.acct_rows(other, doc))
        self.put(OLD, self.mark(acct, doc))
        code, _, _ = self.run_exec(1)
        self.assertEqual(code, tool.OK)
        rows = self.rows(NEW)
        self.assertIn(("ACCT#" + other, "DOC#" + doc), rows)
        self.assertIn(("ACCT#" + other, "BODY#" + doc), rows)

    def test_closed_account_missing_from_the_ledger_stops_and_keeps_its_rows(self):
        """닫힌 계정인데 대장에 없으면 대장과 모순이다. 조용히 건너뛰지 않고 멈춘다."""
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc, usage={"status": "CLOSED"}))
        self.put(OLD, self.mark(acct, doc))
        before = self.rows(NEW)
        self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(1))), "CLOSED_ACCOUNT_NOT_IN_LEDGER")
        self.assertEqual(self.rows(NEW), before)

    def test_unknown_row_in_the_old_table_stops_and_writes_nothing(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc), {"pk": "ACCT#" + acct, "sk": "SHARE#1", "type": "SHARE", "schemaVersion": 1})
        before = self.rows(NEW)
        self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(1))), "DOCUMENT_HUB_UNKNOWN_ROWS")
        self.assertEqual(self.rows(NEW), before)

    def test_mark_with_wrong_shape_stops(self):
        self.put(OLD, self.mark(str(uuid.uuid4()), "doc-1"))
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "DELETED_MARK_SHAPE")

    def test_mark_with_other_schema_version_stops(self):
        self.put(OLD, self.mark(str(uuid.uuid4()), str(uuid.uuid4()), schemaVersion=2))
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "DOCUMENT_HUB_UNKNOWN_ROWS")

    def test_recount_fixes_stale_counts_and_settles(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc, usage={"usedBytes": 999, "documentCount": 7}))
        self.put(OLD, self.mark(acct, doc))
        code, lines, _ = self.run_exec(1)
        self.assertEqual(code, tool.OK, lines)
        self.assertGreaterEqual(lines[-1]["usage_fixed"], 1)
        rows = self.rows(NEW)
        a = "ACCT#" + acct
        self.assertEqual((int(rows[a, "USAGE"]["usedBytes"]["N"]), int(rows[a, "USAGE"]["documentCount"]["N"])), (20, 1))

    def test_rerun_after_a_lost_response_gives_the_same_final_state(self):
        acct, doc1, doc2 = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc1), {"pk": "ACCT#" + acct, "sk": "DOC#" + doc2, "type": "DOC", "schemaVersion": 1,
                                                    "categoryId": "c1", "sizeBytes": 5, "version": 1},
                 {"pk": "ACCT#" + acct, "sk": "BODY#" + doc2, "type": "BODY", "schemaVersion": 1, "content": "두번째", "version": 1})
        self.put(OLD, self.mark(acct, doc1), self.mark(acct, doc2))
        real, calls = self.real.transact_write_items, []

        def lost(**kw):
            calls.append(1)
            if len(calls) == 2:
                real(**kw)
                raise ConnectionError("응답 없음")
            return real(**kw)

        wrapped = self.wrap()
        with mock.patch.object(self.real, "transact_write_items", side_effect=lost):
            code, lines, _ = self.run_exec(2, client=wrapped)
        self.assertEqual((code, lines[-1]["stopped"]), (tool.FAILED, "UNEXPECTED_ERROR"), lines)
        code, lines, _ = self.run_exec(2)
        self.assertEqual(code, tool.OK, lines)
        rows = self.rows(NEW)
        a = "ACCT#" + acct
        self.assertNotIn((a, "DOC#" + doc1), rows)
        self.assertNotIn((a, "DOC#" + doc2), rows)
        self.assertEqual((int(rows[a, "USAGE"]["usedBytes"]["N"]), int(rows[a, "USAGE"]["documentCount"]["N"])), (20, 1))

    def test_large_old_table_is_read_in_pages(self):
        acct = str(uuid.uuid4())
        docs = [str(uuid.uuid4()) for _ in range(300)]
        for doc in docs:
            self.put(OLD, self.mark(acct, doc, pad="x" * 5000))
        self.put(NEW, *self.acct_rows(acct, docs[0]))
        code, lines, _ = self.run_exec(300)
        self.assertEqual((code, lines[-1]["marks"]), (tool.OK, 300), lines)
        self.assertEqual(sum(lines[-1]["results"].values()), 300)

    # ----- 탈퇴 계정 자료 (대장 기준, 갈래 A 2번) -----

    def test_tombstone_account_is_closed_then_cleaned_and_its_marks_are_left_to_the_account_step(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.add_ledger(acct)
        self.withdrawn_status(acct)
        self.put(NEW, *self.acct_rows(acct, doc), self.mark(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        code, lines, text = self.run_exec(0)
        self.assertEqual((code, lines[-1]["accounts"], lines[-1]["marks"], lines[-1]["excluded_by_ledger"]),
                         (tool.OK, 2, 0, 1), lines)
        rows = self.rows(NEW)
        a = "ACCT#" + acct
        self.assertEqual(sorted(sk for (pk, sk) in rows if pk == a), ["USAGE"], "CLOSED 사용량만 남는다")
        self.assertEqual(rows[a, "USAGE"]["status"], {"S": "CLOSED"})
        self.assertEqual(rows[a, "USAGE"]["documentCount"], {"N": "0"})
        self.assertNotIn(acct, text)

    def test_completed_account_without_status_row_loses_usage_too(self):
        acct = str(uuid.uuid4())
        self.add_ledger(acct)
        self.put(NEW, *self.acct_rows(acct, str(uuid.uuid4())))
        code, lines, _ = self.run_exec(0)
        self.assertEqual(code, tool.OK, lines)
        self.assertEqual([k for k in self.rows(NEW) if k[0] == "ACCT#" + acct], [])

    def test_untargeted_documents_and_bodies_do_not_change(self):
        """정리 대상이 아닌 계정의 문서·본문은 실행 전후 해시와 개수가 같다. 결과에는 해시와 개수만 나온다."""
        other, acct, doc = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(other, "x1"), *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        before = {k: v for k, v in self.rows(NEW).items() if k[0] == "ACCT#" + other}
        code, lines, _ = self.run_exec(1)
        self.assertEqual((code, lines[-1]["tool_checks"], lines[-1]["untargeted"]), (tool.OK, "PASSED", 6), lines)
        self.assertEqual({k: v for k, v in self.rows(NEW).items() if k[0] == "ACCT#" + other}, before)

    def test_human_checks_are_printed_and_no_open_verdict(self):
        code, lines, text = self.run_tool(self.wrap(), self.argv())
        self.assertEqual(code, tool.OK)
        self.assertEqual(lines[-1]["human_checks"], redelete.HUMAN_CHECKS)
        self.assertIn("IDENTITY_RECONCILED", redelete.HUMAN_CHECKS)
        self.assertNotIn("열어도 됨", text)

    # ----- 기존 삭제 도구의 명령이 실제로 남긴 대장 -----

    def erasure_desk(self):
        """기존 삭제 도구 시험의 계정과 명령을 빌린다. 그 도구가 쓴 대장을 이 도구가 그대로 읽는지 보기 위해서다."""
        path = Path(__file__).resolve().parent / "test-dev-ai-account-erasure.py"
        spec = importlib.util.spec_from_file_location("erasure_tests_for_ledger", path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        self.drop_table(OLD)  # 허브 표가 없는 환경의 명령을 쓴다. 표는 시험이 다시 만든다.
        desk = module.ErasureTest("run_tool")
        desk.setUpClass()
        desk.setUp()
        self.addCleanup(desk.doCleanups)
        for name in ("identity", "handoff", "oauth"):
            self.addCleanup(self.drop_table, tool.LOCAL_TABLES[name])
        self.ledger.unlink(missing_ok=True)
        self.ledger = desk.ledger
        return module, desk

    def last_line(self, desk, account):
        last = [e for e in desk.entries() if e["accountId"] == account][-1]
        return last["target"], last["step"]

    def test_real_ledger_of_a_withdrawn_account_waiting_91_days(self):
        """execute까지 끝낸 탈퇴 계정(finish 전)과 계정 번호가 없는 정리 기록이 있는 대장."""
        module, desk = self.erasure_desk()
        me = desk.add(module.Person("me"))
        self.assertEqual(desk.run_tool(me, *desk.execute_args(desk.make_plan(me)))[0], tool.OK)
        cleanup = ["cleanup", *module.BASE, "--ticket", module.TICKET, "--ledger", str(desk.ledger), "--approval", module.APPROVAL,
                   "--confirm", "CLEANUP 0", "--execute"]
        self.assertEqual(desk.run_tool(None, *cleanup)[0], tool.OK)
        self.assertEqual(self.last_line(desk, me.id), ("withdrawn_account", "signup_and_history_zero"))
        self.assertIsNone(desk.entries()[-1]["accountId"])
        self.create_hub_table(OLD)
        doc, other = str(uuid.uuid4()), desk.other.id
        # 서비스는 탈퇴할 때만 withdrawnAt을 쓴다. 이웃 ACTIVE 계정의 상태 행을 실제 모양으로 맞춘다.
        desk.put("status", {k: v for k, v in desk.other.status.items() if k != "withdrawnAt"})
        self.put(NEW, *self.acct_rows(me.id, doc), *self.acct_rows(other, doc))
        self.put(OLD, self.mark(me.id, doc))
        kept = {k: v for k, v in self.rows(NEW).items() if k[0] == "ACCT#" + other}
        code, lines, text = self.run_tool(self.wrap(), self.argv(execute=True, confirm=self.confirm(0, accounts=1)))
        self.assertEqual((code, lines[-1].get("tool_checks")), (tool.OK, "PASSED"), lines)
        rows = self.rows(NEW)
        self.assertEqual({k: v["status"]["S"] for k, v in rows.items() if k[0] == "ACCT#" + me.id},
                         {("ACCT#" + me.id, "USAGE"): "CLOSED"})
        self.assertEqual({k: v for k, v in rows.items() if k[0] == "ACCT#" + other}, kept, "남의 자료는 그대로")
        self.assertNotIn(me.id, text + self.run_ledger.read_text())

    def test_real_ledger_of_a_finished_withdrawal(self):
        _, desk = self.erasure_desk()
        me = desk.finishable()
        self.assertEqual(desk.run_tool(me, *desk.finish_args(me))[0], tool.OK)
        self.assertEqual(self.last_line(desk, me.id), ("withdrawn_account", "completed"))
        self.create_hub_table(OLD)
        self.put(NEW, *self.acct_rows(me.id, str(uuid.uuid4())))
        code, lines, _ = self.run_tool(self.wrap(), self.argv(execute=True, confirm=self.confirm(0, accounts=1)))
        self.assertEqual(code, tool.OK, lines)
        self.assertEqual(self.rows(NEW), {}, "상태 행이 없는 계정은 사용량까지 지운다")

    def test_real_ledger_of_unverified_accounts_erased_and_verified_meanwhile(self):
        """지운 미인증 계정은 0건으로 만들고, 정리하는 사이 인증한 계정(closed_unchanged)은 지우지 않고 표시만 따른다."""
        _, desk = self.erasure_desk()
        gone, alive = desk.signup("gone"), desk.signup("alive")
        confirm = desk.run_tool(None, *desk.cleanup_args())[1][0]["confirm"]
        real = tool.erase_signup

        def raced(target, account, *rest):
            if account == alive.id:
                desk.put("status", {**alive.status, "accountStatus": "ACTIVE", "version": 4, "devAiAccess": "GRANTED"})
            return real(target, account, *rest)
        with mock.patch.object(tool, "erase_signup", raced):
            self.assertEqual(desk.run_tool(None, *desk.cleanup_args(confirm))[0], tool.OK)
        self.assertEqual([self.last_line(desk, p.id) for p in (gone, alive)],
                         [("unverified_account", "completed"), ("unverified_account", "closed_unchanged")])
        self.create_hub_table(OLD)
        doc = str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(alive.id, doc), *self.acct_rows(gone.id, doc))
        self.put(OLD, self.mark(alive.id, doc))
        code, lines, _ = self.run_tool(self.wrap(), self.argv())
        self.assertEqual((code, lines[-1].get("accounts"), lines[-1].get("marks"), lines[-1].get("closed_unchanged")),
                         (tool.OK, 1, 1, {"accounts": 1, "handling": "ACCOUNT_NOT_ERASED_MARKED_DOCUMENTS_ONLY"}), lines)
        code, lines, _ = self.run_tool(self.wrap(), self.argv(execute=True, confirm=self.confirm(1, accounts=1)))
        self.assertEqual((code, lines[-1].get("results")), (tool.OK, {"DELETED": 1}), lines)
        self.assertEqual({sk for _, sk in self.rows(NEW)}, {"USAGE", "CAT#c1", "DOC#d2", "BODY#d2", "DEL#" + doc})
        self.assertEqual({pk for pk, _ in self.rows(NEW)}, {"ACCT#" + alive.id})

    def test_ledger_and_status_that_contradict_stop(self):
        for kind, step, state in (("withdrawn_account", "signup_and_history_zero", None),
                                  ("withdrawn_account", "signup_and_history_zero", "ACTIVE"),
                                  ("unverified_account", "completed", "ACTIVE"),
                                  ("unverified_account", "closed_unchanged", None),
                                  ("unverified_account", "closed_unchanged", "WITHDRAWN")):
            with self.subTest(kind=kind, step=step, state=state):
                self.ledger.unlink(missing_ok=True)
                acct = str(uuid.uuid4())
                self.add_ledger(acct, step=step, target=kind)
                if state:
                    self.withdrawn_status(acct, state=state)
                self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_STATUS_MISMATCH")

    def test_restore_marker_line_written_by_the_runbook_is_skipped(self):
        line = {"accountId": None, "step": "restore_markers_raised", "ticket": "RPL-1", "at": "x", "revokedAfter": 1, "mcpRevokedAfter": 1}
        with self.ledger.open("a", encoding="utf-8") as stream:
            stream.write(json.dumps(line) + "\n")
        code, lines, _ = self.run_tool(self.wrap(), self.argv())
        self.assertEqual((code, lines[-1].get("accounts")), (tool.OK, 1), lines)

    # ----- 표시 대상의 여러 상태 -----

    def test_mark_of_an_account_first_used_after_the_restore_point(self):
        """새 표에 이 계정 행이 없으면 표시만 남긴다. 사용량은 만들지 않아 허브의 첫 쓰기가 그대로 된다."""
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(OLD, self.mark(acct, doc))
        for _ in range(2):  # 다시 실행해도 같다.
            code, lines, _ = self.run_exec(1)
            self.assertEqual((code, lines[-1].get("results")), (tool.OK, {"MARK_ONLY": 1}), lines)
            self.assertEqual(set(self.rows(NEW)), {("ACCT#" + acct, "DEL#" + doc)})
        # DynamoDocumentHubStore.usageForCreate와 같은 조건의 첫 쓰기. 그 코드가 바뀌면 아래 단언이 알린다.
        store = (HUB_SOURCE / "adapter/dynamodb/DynamoDocumentHubStore.java").read_text(encoding="utf-8")
        reader = "\n".join(p.read_text(encoding="utf-8") for p in (HUB_SOURCE / "adapter/dynamodb").glob("*Reader.java"))
        self.assertIn('.conditionExpression("attribute_not_exists(" + DocumentHubItems.PK + ")")', store)
        self.assertIn("return findStoredUsage(accountId).orElse(StorageUsage.EMPTY);", reader)
        self.real.put_item(TableName=NEW, ConditionExpression="attribute_not_exists(pk)", Item={k: typed(v) for k, v in {
            "pk": "ACCT#" + acct, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "usedBytes": 0, "documentCount": 0,
            "categoryCount": 0, "status": "OPEN"}.items()})
        self.assertEqual(self.run_exec(1)[0], tool.OK, "첫 쓰기 뒤에도 다시 실행할 수 있다")

    def test_usage_missing_with_rows_left_stops_and_writes_nothing(self):
        for left in ("DOC#", "BODY#", "CAT#"):
            with self.subTest(left=left):
                acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
                self.put(NEW, *[r for r in self.acct_rows(acct, doc) if r["sk"].startswith(left)])
                self.put(OLD, self.mark(acct, doc))
                before = self.rows(NEW)
                self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(1))), "USAGE_MISSING")
                self.assertEqual(self.rows(NEW), before)
                self.real.delete_item(TableName=OLD, Key={"pk": typed("ACCT#" + acct), "sk": typed("DEL#" + doc)})

    def test_body_without_document_is_deleted_with_the_mark(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        rows = self.acct_rows(acct, doc, usage={"usedBytes": 20, "documentCount": 1})
        self.put(NEW, *[r for r in rows if r["sk"] != "DOC#" + doc])
        self.put(OLD, self.mark(acct, doc))
        code, lines, _ = self.run_exec(1)
        self.assertEqual((code, lines[-1].get("results")), (tool.OK, {"MARK_ONLY": 1}), lines)
        rows = self.rows(NEW)
        self.assertNotIn(("ACCT#" + acct, "BODY#" + doc), rows)
        self.assertIn(("ACCT#" + acct, "DEL#" + doc), rows)
        self.assertIn(("ACCT#" + acct, "BODY#d2"), rows)

    def test_document_or_body_present_at_the_final_check_is_not_passed(self):
        """마지막 확인은 문서와 본문을 강한 일관 읽기로 다시 본다."""
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        for kind in ("DOC#", "BODY#"):
            with self.subTest(kind=kind):
                rows = self.acct_rows(acct, doc)
                self.put(NEW, *rows)
                self.put(OLD, self.mark(acct, doc))
                real, late = redelete.redelete_one, next(r for r in rows if r["sk"] == kind + doc)

                def one(*args):
                    result = real(*args)
                    self.put(NEW, late)
                    return result
                with mock.patch.object(redelete, "redelete_one", one):
                    code, lines, _ = self.run_exec(1)
                self.assertEqual((code, lines[-1].get("stopped")), (tool.LEFTOVER, "MARKED_DOCUMENT_LEFTOVER"), lines)

    def test_document_without_body_is_deleted(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *[r for r in self.acct_rows(acct, doc) if r["sk"] != "BODY#" + doc])
        self.put(OLD, self.mark(acct, doc))
        code, lines, _ = self.run_exec(1)
        self.assertEqual((code, lines[-1].get("results")), (tool.OK, {"DELETED": 1}), lines)
        self.assertNotIn(("ACCT#" + acct, "DOC#" + doc), self.rows(NEW))

    def test_counts_lower_than_the_rows_are_fixed_before_deleting(self):
        for usage, category in (({"usedBytes": 5}, 2), ({"documentCount": 0}, 2), ({}, 0)):
            with self.subTest(usage=usage, category=category):
                acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
                rows = self.acct_rows(acct, doc, usage=usage)
                rows[1]["documentCount"] = category
                self.put(NEW, *rows)
                self.put(OLD, self.mark(acct, doc))
                code, lines, _ = self.run_exec(1)
                a, after = "ACCT#" + acct, self.rows(NEW)
                self.real.delete_item(TableName=OLD, Key={"pk": typed(a), "sk": typed("DEL#" + doc)})
                self.assertEqual((code, lines[-1].get("results")), (tool.OK, {"DELETED": 1}), lines)
                self.assertEqual([after[a, "USAGE"][n]["N"] for n in ("usedBytes", "documentCount")], ["20", "1"])
                self.assertEqual(after[a, "CAT#c1"]["documentCount"]["N"], "1")

    # ----- 실행 대장, 잠금, 오류 분류 -----

    def test_run_ledger_must_not_be_the_account_ledger(self):
        before = self.ledger.read_bytes()
        link = self.ledger.with_suffix(".link")
        os.link(self.ledger, link)
        self.addCleanup(link.unlink)
        for path in (self.ledger, link):
            self.run_ledger = path
            code, lines, _ = self.run_exec(0)
            self.assertEqual((code, lines[-1].get("stopped")), (tool.REFUSED, "RUN_LEDGER_IS_ACCOUNT_LEDGER"), lines)
        self.assertEqual(self.ledger.read_bytes(), before)

    def test_run_ledger_must_be_private(self):
        self.run_ledger.touch()
        os.chmod(self.run_ledger, 0o644)
        self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(0))), "RUN_LEDGER_NOT_PRIVATE")
        self.run_ledger.unlink()
        self.assertEqual(self.run_exec(0)[0], tool.OK)
        self.assertEqual(self.run_ledger.stat().st_mode & 0o777, 0o600, "새로 만들 때도 소유자만 읽는다")

    def test_does_not_run_while_the_erasure_tool_holds_the_ledger(self):
        asked = argparse.Namespace(ledger=str(self.ledger), approval="RPL-633", ticket=TICKET)
        with tool.open_ledger(asked, self.target):
            self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_IN_USE")
        held, real = [], redelete.digest

        def during(*args):
            with self.assertRaises(tool.Stop) as stop, tool.open_ledger(asked, self.target):
                pass
            held.append(stop.exception.code)
            return real(*args)
        with mock.patch.object(redelete, "digest", during):
            self.assertEqual(self.run_exec(0)[0], tool.OK)
        self.assertEqual(set(held), {"LEDGER_IN_USE"}, "이 도구가 도는 동안 삭제 도구도 시작하지 못한다")

    def test_other_table_names_stop_before_anything_is_read_or_written(self):
        """복원 표 이름은 옛 표 이름에서 만든 모양만 받는다. 다른 업무 표를 적으면 저장소를 한 번도 부르지 않고 멈춘다."""
        for name in (*tool.LOCAL_TABLES.values(), tool.OAUTH_TABLE, OLD, self.old_arn, OLD + "-restored-", OLD + "-restored-A",
                     OLD + "-restored-" + "a" * 41, OLD + "-restored-a\n", "x" + NEW, STATUS + "-restored-20261228"):
            with self.subTest(name=name):
                client = mock.Mock(wraps=self.real)
                argv = self.argv(execute=True, confirm=self.confirm(0), new=name)
                self.assertEqual(self.stop_code(client, argv), "TABLE_NOT_ALLOWED")
                self.assertEqual(client.mock_calls, [])
                self.assertFalse(self.run_ledger.exists())

    def test_longest_allowed_restored_table_name_reaches_the_table_check(self):
        self.assertEqual(self.stop_code(self.wrap(), self.argv(new=OLD + "-restored-" + "a" * 40)), "TABLE_MISSING")

    def test_reads_never_ask_for_titles_names_or_bodies(self):
        acct, doc, gone = (str(uuid.uuid4()) for _ in range(3))
        self.add_ledger(gone)
        self.put(NEW, *self.acct_rows(acct, doc), *self.acct_rows(gone, doc))
        self.put(OLD, self.mark(acct, doc))
        asked = []

        def spy(name):
            real = getattr(self.real, name)

            def call(**kwargs):
                if kwargs["TableName"] in (OLD, NEW):
                    names = kwargs.get("ExpressionAttributeNames", {})
                    asked.append((name, {names.get(p, p) for p in kwargs.get("ProjectionExpression", "ALL").split(", ")}))
                return real(**kwargs)
            return mock.patch.object(self.real, name, call)
        with spy("get_item"), spy("query"), spy("scan"):
            code, lines, _ = self.run_exec(1)
        self.assertEqual(code, tool.OK, lines)
        self.assertEqual({name for name, _ in asked}, {"get_item", "query", "scan"})
        for name, attributes in asked:
            self.assertFalse(attributes & {"ALL", "title", "titleNorm", "content", "name", "nameHash"}, name)

    def test_restored_table_must_differ_from_the_old_table_by_arn(self):
        client = self.wrap()
        real = client.describe_table

        def same_arn(TableName):
            answer = real(TableName=TableName)
            answer["Table"]["TableArn"] = self.old_arn
            return answer
        client.describe_table = same_arn
        self.assertEqual(self.stop_code(client, self.argv()), "TABLE_NOT_ALLOWED")

    def test_errors_that_are_not_conflicts_are_not_retried_and_the_reason_is_recorded(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        denied = ClientError({"Error": {"Code": "AccessDeniedException", "Message": acct}}, "TransactWriteItems")
        cancelled = self.real.exceptions.TransactionCanceledException(
            {"Error": {"Code": "TransactionCanceledException", "Message": acct},
             "CancellationReasons": [{"Code": "None"}, {"Code": "ValidationError"}]}, "TransactWriteItems")
        for error, stopped, recorded in ((denied, "AWS_ERROR", "AWS_ERROR:AccessDeniedException"),
                                         (cancelled, "WRITE_REFUSED_BY_STORE", "WRITE_REFUSED_BY_STORE")):
            with self.subTest(stopped=stopped), mock.patch.object(self.real, "transact_write_items", side_effect=error) as call:
                code, lines, text = self.run_exec(1)
                self.assertEqual((code, lines[-1].get("stopped"), call.call_count), (tool.FAILED, stopped, 1), lines)
                last = json.loads(self.run_ledger.read_text().splitlines()[-1])
                self.assertEqual((last["step"], last["result"]), ("stopped", recorded))
                self.assertNotIn(acct, text + self.run_ledger.read_text())

    def test_conflict_is_retried(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        conflict = self.real.exceptions.TransactionCanceledException(
            {"Error": {"Code": "TransactionCanceledException"}, "CancellationReasons": [{"Code": "TransactionConflict"}]}, "x")
        real, calls = self.real.transact_write_items, []

        def once(**kwargs):
            calls.append(1)
            if len(calls) == 1:
                raise conflict
            return real(**kwargs)
        with mock.patch.object(self.real, "transact_write_items", side_effect=once):
            code, lines, _ = self.run_exec(1)
        self.assertEqual((code, lines[-1].get("results"), len(calls)), (tool.OK, {"DELETED": 1}, 2), lines)

    def test_output_says_what_passed_means(self):
        dry, done = self.run_tool(self.wrap(), self.argv())[1][-1], self.run_exec(0)[1][-1]
        self.assertNotIn("MARKED_DOCUMENTS_AND_BODIES_ABSENT", dry["checked"], "점검만으로는 지운 결과를 확인하지 못한다")
        self.assertIn("MARKED_DOCUMENTS_AND_BODIES_ABSENT", done["checked"])
        for report in (dry, done):
            self.assertIn("USAGE_OF_ACCOUNTS_WITHOUT_MARKS", report["not_checked"])

    # ----- 허브 삭제 거래와 대조 -----

    def test_redelete_transaction_matches_the_hub_delete_transaction(self):
        """허브의 deleteDocument 코드에서 읽은 항목·키·조건·증감이 이 도구가 보내는 거래와 정확히 같아야 한다."""
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        rows = self.acct_rows(acct, doc)
        rows[2]["version"] = 7
        self.put(NEW, *rows)
        with mock.patch.object(self.real, "transact_write_items", wraps=self.real.transact_write_items) as call:
            self.assertEqual(redelete.redelete_one(self.real, NEW, acct, doc), "DELETED")
        sent = sent_transaction(call.call_args.kwargs["TransactItems"], acct, doc)
        writes, store, items = ((HUB_SOURCE / "adapter/dynamodb" / name).read_text(encoding="utf-8") for name in (
            "DocumentHubWrites.java", "DynamoDocumentHubStore.java", "DocumentHubItems.java"))
        values = {"sizeBytes": "10", "-sizeBytes": "-10", "expectedVersion": "7", "0": "0", "1": "1", "-1": "-1"}
        self.assertEqual(sent, hub_transaction(writes, store, items, values))
        # 대조가 조건까지 보는지 확인한다. 허브의 조건이나 증감이 하나라도 바뀌면 어긋나야 한다.
        for before, after in (('e.compare(USED_BYTES, ">=", sizeBytes)', 'e.compare(USED_BYTES, ">", sizeBytes)'),
                              ('"SET " + e.add(DOCUMENT_COUNT, -1), e.compare', '"SET " + e.add(DOCUMENT_COUNT, 1), e.compare')):
            self.assertIn(before, writes)
            self.assertNotEqual(sent, hub_transaction(writes.replace(before, after), store, items, values))

    def test_mark_matches_the_hub_mark(self):
        items = (HUB_SOURCE / "adapter/dynamodb/DocumentHubItems.java").read_text(encoding="utf-8")
        body = re.search(r"deletionMarker\(AccountId.*?\n    \}", items, re.S)[0]
        names = constants(items)
        expected = {"pk", "sk", "type", "schemaVersion", *(names[n] for n in re.findall(r"item\.put\((\w+),", body))}
        row = redelete.mark_put(NEW, str(uuid.uuid4()), str(uuid.uuid4()))["Put"]["Item"]
        self.assertEqual(set(row), expected)
        self.assertLessEqual(abs(int(row["deletedAt"]["N"]) // 1000 - int(time.time())), 5)  # 40일은 표시를 쓰는 시각부터 센다
        self.assertIn("Type.DEL)", body)
        self.assertIn(f"DELETION_MARKER_RETENTION = Duration.ofDays({redelete.MARK_DAYS});", items)
        self.assertEqual(int(row["ttl"]["N"]) - int(row["deletedAt"]["N"]) // 1000, redelete.MARK_DAYS * DAY)

    # ----- 230 후속: 크기, 인자 오류, 40일 경계, 대장에 없는 닫힌 계정, 실행 대장 시작 줄 -----

    def test_negative_or_missing_size_stops_and_writes_nothing(self):
        for label, size in (("negative", -5), ("missing", None)):
            with self.subTest(size=label):
                self.setUp()
                acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
                rows = self.acct_rows(acct, doc)
                doc_row = next(r for r in rows if r["sk"] == "DOC#" + doc)
                if size is None:
                    del doc_row["sizeBytes"]
                else:
                    doc_row["sizeBytes"] = size
                self.put(NEW, *rows)
                self.put(OLD, self.mark(acct, doc))
                before = self.rows(NEW)
                self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(1))),
                                 "DOCUMENT_ROW_UNREADABLE")
                self.assertEqual(self.rows(NEW), before)

    def test_argument_errors_name_the_option_only_and_echo_no_value(self):
        secret = "SECRET-VALUE-4242"
        cases = [["--region", tool.REGION, "--ticket", secret], ["--mystery=" + secret], ["--region"]]
        for argv in cases:
            with self.subTest(argv=argv[:1]):
                out, err = io.StringIO(), io.StringIO()
                with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err), \
                        self.assertRaises(SystemExit) as raised:
                    redelete.main(argv)
                text = out.getvalue() + err.getvalue()
                self.assertEqual(raised.exception.code, tool.USAGE)
                self.assertNotIn(secret, text)
                self.assertIn("ARGUMENT_ERROR", out.getvalue())

    def test_forty_day_boundary_is_exact_and_later_is_refused_without_extension(self):
        restored = NOW - 5 * DAY

        def trust_at(now, restored_at=restored):
            summary = {"SourceTableArn": self.old_arn, "RestoreInProgress": False,
                       "RestoreDateTime": datetime.fromtimestamp(restored_at, tz=timezone.utc)}
            return redelete.trust(self.wrap(summary=summary), OLD, NEW, self.region, now)

        self.assertIn("restored_at", trust_at(restored + 40 * DAY - 1))
        self.assertIn("restored_at", trust_at(restored + 40 * DAY))  # 정확히 40일은 허용
        with self.assertRaises(tool.Stop) as raised:
            trust_at(restored + 40 * DAY + 1)
        self.assertEqual(raised.exception.code, "RESTORE_TOO_OLD_FOR_MARKS")
        over = {"SourceTableArn": self.old_arn, "RestoreInProgress": False,
                "RestoreDateTime": datetime.fromtimestamp(NOW - 41 * DAY, tz=timezone.utc)}
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        before = self.rows(NEW)
        self.assertEqual(self.stop_code(self.wrap(summary=over), self.argv(execute=True, confirm=self.confirm(0))),
                         "RESTORE_TOO_OLD_FOR_MARKS")
        self.assertEqual(self.rows(NEW), before)

    def test_closed_account_missing_from_the_ledger_stops_even_without_marks(self):
        """닫힌 계정이 대장에 없으면 표시가 없어도 멈춘다. 드라이런도 쓰기 전에 멈춘다."""
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc, usage={"status": "CLOSED"}))
        before = self.rows(NEW)
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "CLOSED_ACCOUNT_NOT_IN_LEDGER")
        self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(0))),
                         "CLOSED_ACCOUNT_NOT_IN_LEDGER")
        self.assertEqual(self.rows(NEW), before)

    def test_document_category_missing_stops_before_any_delete(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        a = "ACCT#" + acct
        self.put(NEW, {"pk": a, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "status": "OPEN", "usedBytes": 10,
                       "documentCount": 1, "categoryCount": 0},
                 {"pk": a, "sk": "DOC#" + doc, "type": "DOC", "schemaVersion": 1, "categoryId": "c9", "sizeBytes": 10,
                  "version": 1},
                 {"pk": a, "sk": "BODY#" + doc, "type": "BODY", "schemaVersion": 1, "content": "본문", "version": 1})
        self.put(OLD, self.mark(acct, doc))
        before = self.rows(NEW)
        self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(1))),
                         "DOCUMENT_CATEGORY_MISSING")
        self.assertEqual(self.rows(NEW), before)

    def test_run_ledger_start_line_has_ticket_and_restored_table_and_old_lines_survive(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        old_line = json.dumps({"run": "old", "step": "start", "counts": {"accounts": 0, "marks": 0}, "result": "OK", "at": 1})
        self.run_ledger.write_text(old_line + "\n", encoding="utf-8")
        os.chmod(self.run_ledger, 0o600)
        code, lines, _ = self.run_exec(1)
        self.assertEqual(code, tool.OK, lines)
        entries = [json.loads(line) for line in self.run_ledger.read_text(encoding="utf-8").splitlines()]
        self.assertEqual(entries[0], json.loads(old_line))  # 옛 형식 줄은 그대로 남는다
        start = next(e for e in entries[1:] if e["step"] == "start")
        self.assertEqual((start["ticket"], start["restored_table"]), (TICKET, NEW))
        self.assertTrue(any(e["step"] == "done" for e in entries))
        self.assertNotIn(acct, self.run_ledger.read_text(encoding="utf-8"))

    # ----- 238 후속: 옛 표의 닫힘 확인, 표시 계정 전체 선검사, 확인 범위 -----

    def test_closed_in_old_table_but_open_in_restored_and_outside_ledger_stops_before_any_write(self):
        """옛 표에서는 닫혔고 복원 표에서는 열린 계정이 대장에 없으면, 점검과 실행 모두 쓰기 전에 멈춘다."""
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, {"pk": "ACCT#" + acct, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "status": "CLOSED",
                       "usedBytes": 0, "documentCount": 0, "categoryCount": 0}, self.mark(acct, doc))
        before = self.rows(NEW)
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "CLOSED_ACCOUNT_NOT_IN_LEDGER")
        self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(1))),
                         "CLOSED_ACCOUNT_NOT_IN_LEDGER")
        self.assertEqual(self.rows(NEW), before)

    def test_bad_row_in_a_second_marked_account_stops_before_the_first_is_touched(self):
        """표시가 있는 계정 전체를 대장 정리와 점검 기록 전에 확인한다. 둘째 계정의 문제로 첫째 계정은 바뀌지 않는다."""
        for label, change in (("negative_size", {"sizeBytes": -7}), ("missing_version", {"version": None}),
                              ("negative_version", {"version": -1})):
            with self.subTest(case=label):
                self.setUp()
                first, second = str(uuid.uuid4()), str(uuid.uuid4())
                doc1, doc2 = str(uuid.uuid4()), str(uuid.uuid4())
                self.put(NEW, *self.acct_rows(first, doc1))
                rows2 = self.acct_rows(second, doc2)
                doc_row = next(r for r in rows2 if r["sk"] == "DOC#" + doc2)
                for name, value in change.items():
                    if value is None:
                        del doc_row[name]
                    else:
                        doc_row[name] = value
                self.put(NEW, *rows2)
                self.put(OLD, self.mark(first, doc1), self.mark(second, doc2))
                before = self.rows(NEW)
                self.assertEqual(self.stop_code(self.wrap(), self.argv()), "DOCUMENT_ROW_UNREADABLE")
                self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(2))),
                                 "DOCUMENT_ROW_UNREADABLE")
                self.assertEqual(self.rows(NEW), before)

    def test_output_says_what_is_checked_for_accounts_outside_the_ledger(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        code, lines, _ = self.run_tool(self.wrap(), self.argv())
        self.assertEqual(code, tool.OK, lines)
        self.assertIn("ACCOUNT_STATUS_OF_HUB_OWNERS_OUTSIDE_LEDGER", lines[-1]["checked"])
        self.assertIn("OTHER_RECORDS_OF_ACCOUNTS_OUTSIDE_LEDGER", lines[-1]["not_checked"])

    # ----- 상태 표 기준 재삭제: 대장에 없거나 진행 중인 탈퇴 계정 -----

    def start_over(self):
        """하위 시험마다 표와 대장을 처음 상태로 만든다."""
        self.ledger.unlink(missing_ok=True)
        self.run_ledger.unlink(missing_ok=True)
        self.setUp()

    def owned(self, account, table=NEW):
        return {k: v for k, v in self.rows(table).items() if account in k[0]}

    def assert_only_closed_usage(self, account):
        rows = self.owned(account)
        self.assertEqual(set(rows), {("ACCT#" + account, "USAGE")})
        self.assertEqual(rows["ACCT#" + account, "USAGE"]["status"], {"S": "CLOSED"})

    def test_withdrawn_accounts_outside_the_ledger_or_in_progress_are_erased_again(self):
        """상태가 WITHDRAWN이면 대장에 없거나 진행 중이어도 지운다. ACTIVE 계정과 상태 표는 그대로다. 다시 실행해도 같다."""
        outside, working, active, doc = (str(uuid.uuid4()) for _ in range(4))
        self.add_ledger(working, step="document_hub")
        for account in (outside, working):
            self.withdrawn_status(account)
            self.put(NEW, *self.acct_rows(account, doc))
        self.put(NEW, {"pk": f"RL#{outside}#READ", "sk": "DAY#1", "type": "RL", "schemaVersion": 1})
        self.put(NEW, *self.acct_rows(active, doc))
        self.put(OLD, self.mark(outside, doc))
        self.give_ordinary_accounts_a_status()
        before, statuses, kept = self.rows(NEW), self.rows(STATUS), self.owned(active)
        code, lines, text = self.run_tool(self.wrap(), self.argv())
        self.assertEqual((code, lines[-1].get("accounts"), lines[-1].get("withdrawn_by_status"), lines[-1].get("marks")),
                         (tool.OK, 3, {"in_progress": 1, "outside_ledger": 1}, 0), lines)
        self.assertEqual(self.rows(NEW), before, "점검은 쓰지 않는다")
        for _ in range(2):
            code, lines, done = self.run_tool(self.wrap(), self.argv(execute=True, confirm=self.confirm(0, accounts=3)))
            self.assertEqual((code, lines[-1].get("accounts")), (tool.OK, 3), lines)
            self.assert_only_closed_usage(outside)
            self.assert_only_closed_usage(working)
            self.assertEqual(self.owned(active), kept)
            text += done
        self.assertEqual(self.rows(STATUS), statuses)
        for account in (outside, working, active):
            self.assertNotIn(account, text + self.run_ledger.read_text(encoding="utf-8"))

    def test_withdrawn_account_closed_in_either_table_is_erased_again_without_a_ledger_line(self):
        for closed_in in (OLD, NEW):
            with self.subTest(table=closed_in):
                self.start_over()
                acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
                self.withdrawn_status(acct)
                self.put(NEW, *self.acct_rows(acct, doc))
                self.put(closed_in, self.acct_rows(acct, doc, usage={"status": "CLOSED"})[0])
                code, lines, _ = self.run_tool(self.wrap(), self.argv(execute=True, confirm=self.confirm(0, accounts=2)))
                self.assertEqual(code, tool.OK, lines)
                self.assert_only_closed_usage(acct)

    def test_active_account_in_progress_is_never_erased(self):
        acct = str(uuid.uuid4())
        self.add_ledger(acct, step="document_hub")
        self.put(STATUS, {"accountId": acct, "accountStatus": "ACTIVE", "version": 1})
        self.put(NEW, *self.acct_rows(acct, str(uuid.uuid4())))
        before = self.rows(NEW)
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_IN_PROGRESS")
        self.assertEqual(self.stop_code(self.wrap(), self.argv(execute=True, confirm=self.confirm(0))), "LEDGER_IN_PROGRESS")
        self.assertEqual(self.rows(NEW), before)

    def test_unknown_account_status_fails_the_whole_run_and_writes_nothing(self):
        """상태 행이 없거나 값이 이상하거나 조회가 실패하면, 함께 있는 탈퇴 계정도 지우지 않고 실패한다. 개수만 알린다."""
        real = tool.read_status
        for case in ("missing", "odd_value", "incomplete", "active_with_withdrawal_time", "read_error"):
            for step in (None, "document_hub"):
                if (case, step) == ("missing", "document_hub"):
                    continue  # 진행 중인데 상태 행이 없는 경우는 LEDGER_IN_PROGRESS로 멈춘다(기존 시험).
                with self.subTest(case=case, ledger=step):
                    self.start_over()
                    gone, acct, doc = (str(uuid.uuid4()) for _ in range(3))
                    self.withdrawn_status(gone)
                    if step:
                        self.add_ledger(acct, step=step)
                    if case == "missing":
                        self.no_status.add(acct)
                    elif case == "odd_value":
                        self.put(STATUS, {"accountId": acct, "accountStatus": "?", "version": 1})
                    elif case == "active_with_withdrawal_time":
                        self.withdrawn_status(acct, state="ACTIVE")
                    else:
                        self.withdrawn_status(acct, devAccess="GRANTED" if case == "incomplete" else "REVOKED")
                    self.put(NEW, *self.acct_rows(gone, doc), *self.acct_rows(acct, doc))
                    before = self.rows(NEW)

                    def read(target, account, case=case, acct=acct):
                        if case == "read_error" and account == acct:
                            raise ClientError({"Error": {"Code": "InternalServerError", "Message": acct}}, "GetItem")
                        return real(target, account)
                    for argv in (self.argv(), self.argv(execute=True, confirm=self.confirm(0, accounts=3))):
                        with mock.patch.object(tool, "read_status", read):
                            code, lines, text = self.run_tool(self.wrap(), argv)
                        self.assertEqual((code, lines[-1].get("stopped")), (tool.REFUSED, "ACCOUNT_STATUS_UNREADABLE"), lines)
                        self.assertEqual((lines[-2]["unreadable"], lines[-2]["document_hub"]), (1, "KEEP_CLOSED"))
                        self.assertNotIn(acct, text)
                    self.assertEqual(self.rows(NEW), before)

    def test_status_that_changes_before_the_write_is_not_erased(self):
        """확인한 뒤 상태가 ACTIVE로 바뀌면 닫힘 표시를 쓰기 전이든 뒤든 문서를 지우지 않는다."""
        real = tool.read_status
        for change_at in (2, 3):  # 1 분류, 2 닫기 직전, 3 지우기 직전
            with self.subTest(read=change_at):
                self.start_over()
                acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
                self.withdrawn_status(acct)
                self.put(NEW, *self.acct_rows(acct, doc))
                before, reads = self.owned(acct), []

                def read(target, account, acct=acct, reads=reads, change_at=change_at):
                    if account == acct:
                        reads.append(1)
                        if len(reads) == change_at:
                            self.withdrawn_status(acct, state="ACTIVE")
                    return real(target, account)
                with mock.patch.object(tool, "read_status", read):
                    code, lines, _ = self.run_tool(self.wrap(), self.argv(execute=True, confirm=self.confirm(0, accounts=2)))
                self.assertEqual((code, lines[-1].get("stopped")), (tool.REFUSED, "ACCOUNT_NOT_WITHDRAWN"), lines)
                usage = ("ACCT#" + acct, "USAGE")
                after = self.owned(acct)
                self.assertEqual({k: v for k, v in after.items() if k != usage}, {k: v for k, v in before.items() if k != usage})
                if change_at == 2:
                    self.assertEqual(after, before)


HUB_SOURCE = Path(__file__).resolve().parent.parent / "platform-core/document-hub/src/main/java/com/ranikunlabs/platform/documenthub"


def constants(items_source):
    return dict(re.findall(r'static final String (\w+) = "([^"]*)";', items_source))


def hub_transaction(writes, store, items, values):
    """허브 자바 코드의 deleteDocument 거래를 {(동작, 정렬 키): (조건 집합, 증감 집합)}으로 읽는다. 모르는 모양이면 실패한다."""
    names = constants(items)
    keys = {"usageKey": "USAGE", "documentKey": names["DOCUMENT_PREFIX"], "categoryKey": names["CATEGORY_PREFIX"],
            "bodyKey": names["BODY_PREFIX"], "deletionMarker": names["DELETED_PREFIX"]}
    if 'return compare(STATUS, "=", s(STATUS_OPEN));' not in writes:
        raise AssertionError("isOpen의 뜻이 바뀌었다")
    sent = re.search(r"void deleteDocument\(.*?commit\(List\.of\((.*?)\)\)\) \{", store, re.S)[1]
    found = {}
    for method in re.findall(r"writes\.(\w+)\(", sent):
        body = re.search(r"TransactWriteItem " + method + r"\([^)]*\) \{(.*?)\n    \}", writes, re.S)[1]
        action = re.search(r"return (update|delete)\(|\.(delete|put)\((?:delete|put) ->", body)
        used = re.findall(r"\be\.(\w+)\(", body)
        compared = re.findall(r'e\.compare\((\w+), "([^"]+)", ([^)]+)\)', body)
        added = re.findall(r"e\.add\((\w+), ([^)]+)\)", body)
        if set(used) - {"isOpen", "compare", "add"} or " OR " in body or len(compared) + len(added) + used.count("isOpen") != len(used):
            raise AssertionError("대조가 모르는 조건이 있다: " + method)
        conditions = {(names[a], op, values[v]) for a, op, v in compared}
        if "isOpen" in used:
            conditions.add((names["STATUS"], "=", names["STATUS_OPEN"]))
        key = keys[re.search(r"DocumentHubItems\.(\w+)\(", body)[1]]
        found[(action[1] or action[2]).capitalize(), key] = (conditions, {(names[a], values[v]) for a, v in added})
    return found


def sent_transaction(items, acct, doc):
    """이 도구가 보내는 거래를 같은 모양으로 바꾼다."""
    found = {}
    for item in items:
        (action, body), = item.items()
        key = body.get("Key") or body["Item"]
        if key["pk"]["S"] != "ACCT#" + acct:
            raise AssertionError("다른 계정의 행")
        names = body.get("ExpressionAttributeNames", {})
        values = {k: next(iter(v.values())) for k, v in body.get("ExpressionAttributeValues", {}).items()}
        conditions = set()
        for part in filter(None, body.get("ConditionExpression", "").split(" AND ")):
            attribute, operator, value = part.split(" ")
            conditions.add((names.get(attribute, attribute), operator, values[value]))
        added = set()
        for part in filter(None, body.get("UpdateExpression", "").removeprefix("SET ").split(", ")):
            attribute, value = re.fullmatch(r"(\S+) = \1 \+ (\S+)", part).groups()
            added.add((names.get(attribute, attribute), values[value]))
        found[action, key["sk"]["S"].replace(doc, "").replace("c1", "")] = (conditions, added)
    return found


if __name__ == "__main__":
    if not ENDPOINT:
        sys.exit("DYNAMODB_LOCAL_ENDPOINT가 필요하다. 시험은 DynamoDB Local에만 연결한다.")
    unittest.main()
