#!/usr/bin/env python3
"""dev_ai_account_restore_redelete.py 시험. DynamoDB Local에만 연결한다. AWS는 호출하지 않는다.

복원 표의 RestoreSummary, TTL, PITR 설명은 DynamoDB Local이 흉내 내지 않으므로 시험용 래퍼가 값을 얹는다.
실행: DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-account-restore-redelete.py
"""
import contextlib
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
import dev_ai_account_erasure as tool  # noqa: E402
import dev_ai_account_restore_redelete as redelete  # noqa: E402

ENDPOINT = os.environ.get("DYNAMODB_LOCAL_ENDPOINT", "")
OLD, NEW = "restore-test-old-hub", "restore-test-new-hub"
TICKET = "DSR-20261228-0001"
DAY = 86400
NOW = int(time.time())
UUID = re.compile(r"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")


class FakeRestore:
    """RestoreSummary, TTL, PITR 설명만 시험 값으로 바꾼다. 나머지 호출은 실제 DynamoDB Local로 간다."""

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
        return {"TimeToLiveDescription": {"TimeToLiveStatus": self.ttl.get(TableName, "ENABLED")}}

    def describe_continuous_backups(self, TableName):
        return {"ContinuousBackupsDescription": {"PointInTimeRecoveryDescription": {"PointInTimeRecoveryStatus": self.pitr}}}


def typed(value):
    if isinstance(value, int):
        return {"N": str(value)}
    return {"S": value}


class RedeleteTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.real = boto3.client("dynamodb", region_name="ap-northeast-2", endpoint_url=ENDPOINT,
                                aws_access_key_id="local", aws_secret_access_key="local")

    def setUp(self):
        for name in self.real.list_tables()["TableNames"]:
            if name in (OLD, NEW):
                self.real.delete_table(TableName=name)
        for name in (OLD, NEW):
            self.real.create_table(TableName=name, BillingMode="PAY_PER_REQUEST",
                                   AttributeDefinitions=[{"AttributeName": n, "AttributeType": "S"} for n in ("pk", "sk")],
                                   KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}])
        self.region = self.real.describe_table(TableName=OLD)["Table"]["TableArn"].split(":")[3]
        self.old_arn = self.real.describe_table(TableName=OLD)["Table"]["TableArn"]
        self.ledger = Path(self.id().replace(".", "_") + ".jsonl")
        self.ledger.unlink(missing_ok=True)
        self.addCleanup(self.ledger.unlink, missing_ok=True)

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
            out.update({(r["pk"]["S"], r["sk"]["S"]): r for r in page["Items"]})
            if "LastEvaluatedKey" not in page:
                return out
            start = {"ExclusiveStartKey": page["LastEvaluatedKey"]}

    def args(self, execute=False, confirm=None, ticket=TICKET, ledger=None, old=OLD, new=NEW):
        argv = ["--region", self.region, "--old-table", old, "--restored-table", new, "--ticket", ticket]
        if execute:
            argv += ["--execute", "--ledger", str(ledger or self.ledger)]
        if confirm is not None:
            argv += ["--confirm", confirm]
        return argv

    def run_tool(self, client, argv):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = redelete.main(argv, client=client)
        lines = [json.loads(line) for line in out.getvalue().splitlines() if line.strip()]
        return code, lines, out.getvalue()

    def acct_rows(self, acct, doc_a=None, extra_usage=None):
        a = "ACCT#" + acct
        usage = {"pk": a, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "status": "OPEN",
                 "usedBytes": 30, "documentCount": 2, "categoryCount": 1, **(extra_usage or {})}
        cat = {"pk": a, "sk": "CAT#c1", "type": "CAT", "schemaVersion": 1, "name": "이름", "nameHash": "h",
               "documentCount": 2, "version": 1}
        return [usage, cat,
                {"pk": a, "sk": "DOC#" + doc_a, "type": "DOC", "schemaVersion": 1, "categoryId": "c1", "sizeBytes": 10, "version": 1},
                {"pk": a, "sk": "BODY#" + doc_a, "type": "BODY", "schemaVersion": 1, "content": "본문", "version": 1},
                {"pk": a, "sk": "DOC#d2", "type": "DOC", "schemaVersion": 1, "categoryId": "c1", "sizeBytes": 20, "version": 1},
                {"pk": a, "sk": "BODY#d2", "type": "BODY", "schemaVersion": 1, "content": "본문2", "version": 1}]

    def mark(self, acct, doc, **over):
        return {"pk": "ACCT#" + acct, "sk": "DEL#" + doc, "type": "DEL", "schemaVersion": 1,
                "deletedAt": NOW * 1000, "ttl": NOW + 40 * DAY, **over}

    def stop_code(self, client, argv):
        code, lines, _ = self.run_tool(client, argv)
        self.assertEqual(code, tool.REFUSED, lines)
        return lines[-1]["stopped"]

    # ----- 복원 표 신뢰 기준 -----

    def test_refuses_same_name_as_the_original(self):
        self.assertEqual(self.stop_code(self.wrap(), self.args(new=OLD)), "TABLE_NOT_ALLOWED")

    def test_refuses_a_table_without_restore_summary(self):
        self.assertEqual(self.stop_code(self.wrap(summary=None), self.args()), "RESTORE_SUMMARY_MISSING")

    def test_refuses_a_restore_from_another_source(self):
        bad = {"SourceTableArn": self.old_arn + "x", "RestoreInProgress": False,
               "RestoreDateTime": datetime.fromtimestamp(NOW, tz=timezone.utc)}
        self.assertEqual(self.stop_code(self.wrap(summary=bad), self.args()), "RESTORE_SOURCE_MISMATCH")

    def test_refuses_while_restore_is_in_progress(self):
        bad = {"SourceTableArn": self.old_arn, "RestoreInProgress": True,
               "RestoreDateTime": datetime.fromtimestamp(NOW, tz=timezone.utc)}
        self.assertEqual(self.stop_code(self.wrap(summary=bad), self.args()), "RESTORED_TABLE_NOT_READY")

    def test_refuses_a_restore_older_than_forty_days(self):
        old = {"SourceTableArn": self.old_arn, "RestoreInProgress": False,
               "RestoreDateTime": datetime.fromtimestamp(NOW - 41 * DAY, tz=timezone.utc)}
        self.assertEqual(self.stop_code(self.wrap(summary=old), self.args()), "RESTORE_TOO_OLD_FOR_MARKS")

    def test_refuses_when_the_old_table_ttl_is_disabled(self):
        self.assertEqual(self.stop_code(self.wrap(ttl={OLD: "DISABLED"}), self.args()), "OLD_TTL_DISABLED")

    def test_refuses_an_unknown_table_name(self):
        self.assertEqual(self.stop_code(self.wrap(), self.args(new="restore-test-missing")), "TABLE_MISSING")

    def test_bad_ticket_format_is_usage_error(self):
        with self.assertRaises(SystemExit):
            self.run_tool(self.wrap(), self.args(ticket="ABC"))

    # ----- 점검과 실행 -----

    def test_dry_run_reports_counts_and_writes_nothing(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        before = self.rows(NEW)
        code, lines, text = self.run_tool(self.wrap(), self.args())
        self.assertEqual((code, lines[-1]["mode"], lines[-1]["marks"], lines[-1]["confirm"]), (tool.OK, "dry-run", 1, f"REDELETE {TICKET} 1"))
        self.assertEqual(self.rows(NEW), before)
        self.assertNotIn(acct, text)
        self.assertNotIn(doc, text)

    def test_execute_needs_the_exact_confirmation(self):
        self.put(OLD, self.mark(str(uuid.uuid4()), str(uuid.uuid4())))
        self.assertEqual(self.stop_code(self.wrap(), self.args(execute=True, confirm="REDELETE x 1")), "CONFIRMATION_MISMATCH")

    def test_execute_needs_a_ledger(self):
        self.put(OLD, self.mark(str(uuid.uuid4()), str(uuid.uuid4())))
        argv = ["--region", self.region, "--old-table", OLD, "--restored-table", NEW, "--ticket", TICKET,
                "--execute", "--confirm", f"REDELETE {TICKET} 1"]
        code, lines, _ = self.run_tool(self.wrap(), argv)
        self.assertEqual((code, lines[-1]["stopped"]), (tool.USAGE, "LEDGER_REQUIRED"), lines)

    def test_deleted_document_is_removed_with_counts_and_a_fresh_mark(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc))
        code, lines, text = self.run_tool(self.wrap(), self.args(execute=True, confirm=f"REDELETE {TICKET} 1", ledger=self.ledger))
        self.assertEqual((code, lines[-1]["results"]), (tool.OK, {"DELETED": 1}), lines)
        rows = self.rows(NEW)
        a = "ACCT#" + acct
        self.assertNotIn((a, "DOC#" + doc), rows)
        self.assertNotIn((a, "BODY#" + doc), rows)
        self.assertIn((a, "DOC#d2"), rows, "표시 없는 문서는 그대로")
        self.assertEqual((int(rows[a, "USAGE"]["usedBytes"]["N"]), int(rows[a, "USAGE"]["documentCount"]["N"])), (20, 1))
        self.assertEqual(int(rows[a, "CAT#c1"]["documentCount"]["N"]), 1)
        mark = rows[a, "DEL#" + doc]
        self.assertTrue(NOW + 40 * DAY - 5 <= int(mark["ttl"]["N"]) <= NOW + 40 * DAY + 60)
        self.assertNotIn(acct, text)
        self.assertNotIn(doc, text)

    def test_mark_without_document_leaves_only_a_mark(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, "d2"))
        self.put(OLD, self.mark(acct, doc))
        code, lines, _ = self.run_tool(self.wrap(), self.args(execute=True, confirm=f"REDELETE {TICKET} 1", ledger=self.ledger))
        self.assertEqual((code, lines[-1]["results"]), (tool.OK, {"MARK_ONLY": 1}))
        self.assertIn(("ACCT#" + acct, "DEL#" + doc), self.rows(NEW))

    def test_same_document_number_in_another_account_is_kept(self):
        acct, other, doc = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc), *self.acct_rows(other, doc))
        self.put(OLD, self.mark(acct, doc))
        code, _, _ = self.run_tool(self.wrap(), self.args(execute=True, confirm=f"REDELETE {TICKET} 1", ledger=self.ledger))
        self.assertEqual(code, tool.OK)
        rows = self.rows(NEW)
        self.assertIn(("ACCT#" + other, "DOC#" + doc), rows)
        self.assertIn(("ACCT#" + other, "BODY#" + doc), rows)

    def test_closed_account_is_skipped_for_the_account_level_step(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc, extra_usage={"status": "CLOSED"}))
        self.put(OLD, self.mark(acct, doc))
        code, lines, _ = self.run_tool(self.wrap(), self.args(execute=True, confirm=f"REDELETE {TICKET} 1", ledger=self.ledger))
        self.assertEqual((code, lines[-1]["results"]), (tool.OK, {"SKIPPED_CLOSED_ACCOUNT": 1}))
        self.assertIn(("ACCT#" + acct, "DOC#" + doc), self.rows(NEW))

    def test_unknown_row_in_the_old_table_stops_and_writes_nothing(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc))
        self.put(OLD, self.mark(acct, doc), {"pk": "ACCT#" + acct, "sk": "SHARE#1", "type": "SHARE", "schemaVersion": 1})
        before = self.rows(NEW)
        self.assertEqual(self.stop_code(self.wrap(), self.args(execute=True, confirm=f"REDELETE {TICKET} 1", ledger=self.ledger)),
                         "DOCUMENT_HUB_UNKNOWN_ROWS")
        self.assertEqual(self.rows(NEW), before)

    def test_mark_with_wrong_shape_stops(self):
        self.put(OLD, self.mark(str(uuid.uuid4()), "doc-1"))
        self.assertEqual(self.stop_code(self.wrap(), self.args()), "DELETED_MARK_SHAPE")

    def test_mark_with_other_schema_version_stops(self):
        self.put(OLD, self.mark(str(uuid.uuid4()), str(uuid.uuid4()), schemaVersion=2))
        self.assertEqual(self.stop_code(self.wrap(), self.args()), "DOCUMENT_HUB_UNKNOWN_ROWS")

    def test_recount_fixes_stale_counts_and_settles(self):
        acct, doc = str(uuid.uuid4()), str(uuid.uuid4())
        self.put(NEW, *self.acct_rows(acct, doc, extra_usage={"usedBytes": 999, "documentCount": 7}))
        self.put(OLD, self.mark(acct, doc))
        code, lines, _ = self.run_tool(self.wrap(), self.args(execute=True, confirm=f"REDELETE {TICKET} 1", ledger=self.ledger))
        self.assertEqual(code, tool.OK, lines)
        self.assertGreaterEqual(lines[-1]["usage_fixed"], 1)
        rows = self.rows(NEW)
        a = "ACCT#" + acct
        self.assertEqual((int(rows[a, "USAGE"]["usedBytes"]["N"]), int(rows[a, "USAGE"]["documentCount"]["N"])), (20, 1))
        self.assertEqual(len(self.ledger.read_text().splitlines()), 1)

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
        with mock.patch.object(wrapped.real, "transact_write_items", side_effect=lost):
            with self.assertRaises(ConnectionError):
                redelete.run(wrapped, redelete.parser().parse_args(self.args(execute=True, confirm=f"REDELETE {TICKET} 2", ledger=self.ledger)))
        code, lines, _ = self.run_tool(self.wrap(), self.args(execute=True, confirm=f"REDELETE {TICKET} 2", ledger=self.ledger))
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
        code, lines, _ = self.run_tool(self.wrap(), self.args(execute=True, confirm=f"REDELETE {TICKET} 300", ledger=self.ledger))
        self.assertEqual((code, lines[-1]["marks"]), (tool.OK, 300), lines)
        self.assertEqual(sum(lines[-1]["results"].values()), 300)

    def test_redelete_item_set_matches_the_hub_delete_transaction(self):
        """허브 삭제 거래(문서·본문 삭제, 사용량·카테고리 감산, 표시 쓰기)와 이 도구의 항목 집합이 어긋나면 실패한다."""
        base = Path(__file__).resolve().parent.parent / "platform-core/document-hub/src/main/java/com/ranikunlabs/platform/documenthub"
        writes = (base / "adapter/dynamodb/DocumentHubWrites.java").read_text(encoding="utf-8")
        for method in ("usageRemovesDocument", "documentIsDeleted", "bodyIsDeleted", "deletionMarkerIsWritten"):
            self.assertIn(method, writes)
        self.assertIn("usageRemovesDocument", writes)
        self.assertIn("categoryLosesDocument", writes)
        self.assertIn("DOCUMENT_COUNT", writes)
        items = (base / "adapter/dynamodb/DocumentHubItems.java").read_text(encoding="utf-8")
        self.assertIn('DELETED_PREFIX = "DEL#"', items)
        source = Path(redelete.__file__).read_text(encoding="utf-8")
        for name in ('"DOC#"', '"BODY#"', '"USAGE"', '"CAT#"', '"DEL#"'):
            self.assertIn(name, source)

    def test_the_erasure_tool_keeps_its_fixed_table_contract(self):
        """이 도구는 기존 삭제 도구를 바꾸지 않는다. 고정 표 종류표는 그대로다."""
        self.assertEqual(set(tool.HUB_ROWS), {"USAGE", "CAT", "CATNAME", "DOC", "BODY", "IDEM", "MCP_FP", "RL", "DEL"})


if __name__ == "__main__":
    unittest.main()
