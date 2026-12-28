#!/usr/bin/env python3
"""dev_ai_account_restore_redelete.py 시험. DynamoDB Local에만 연결한다. AWS는 호출하지 않는다.

복원 표의 RestoreSummary, TTL, PITR 설명은 DynamoDB Local이 흉내 내지 않으므로 시험용 래퍼가 값을 얹는다.
기존 erasure 시험 파일의 실행(CI)에서도 함께 돈다.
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
OLD, NEW = tool.LOCAL_DOCUMENT_HUB, "restore-test-new-hub"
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
            if name in (OLD, NEW, STATUS):
                self.real.delete_table(TableName=name)
        for name in (OLD, NEW):
            self.real.create_table(TableName=name, BillingMode="PAY_PER_REQUEST",
                                   AttributeDefinitions=[{"AttributeName": n, "AttributeType": "S"} for n in ("pk", "sk")],
                                   KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}])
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
        self.add_ledger(self.anchor)

    def drop_table(self, name):
        if name in self.real.list_tables()["TableNames"]:
            self.real.delete_table(TableName=name)

    # ----- 도움 함수 -----

    def add_ledger(self, account, step="completed", target=redelete.LEDGER_TARGET, mode=0o600):
        self.entries.append({"accountId": account, "step": step, "target": target, "ticket": TICKET})
        self.write_ledger(mode)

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

    def confirm(self, marks):
        return f"REDELETE {TICKET} {len(self.entries)} {marks}"

    def run_tool(self, client, argv):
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
                          "withdrawnAt": NOW - 100 * DAY})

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
        self.assertEqual(self.stop_code(self.wrap(), self.argv(new="restore-test-missing")), "TABLE_MISSING")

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

    def test_unverified_or_other_entry_needs_a_human(self):
        self.add_ledger(str(uuid.uuid4()), target="unverified_account")
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_ENTRY_NEEDS_REVIEW")

    def test_ledger_account_still_active_contradicts_and_stops(self):
        acct = str(uuid.uuid4())
        self.add_ledger(acct)
        self.withdrawn_status(acct, state="ACTIVE", devAccess="ALLOWED")
        self.assertEqual(self.stop_code(self.wrap(), self.argv()), "LEDGER_STATUS_MISMATCH")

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

    # ----- 허브 삭제 거래와 항목 집합 대조 -----

    def test_redelete_item_set_matches_the_hub_delete_transaction(self):
        """허브 삭제 거래와 이 도구의 항목 집합이 어긋나면 실패한다."""
        base = Path(__file__).resolve().parent.parent / "platform-core/document-hub/src/main/java/com/ranikunlabs/platform/documenthub"
        writes = (base / "adapter/dynamodb/DocumentHubWrites.java").read_text(encoding="utf-8")
        for method in ("usageRemovesDocument", "categoryLosesDocument", "documentIsDeleted", "bodyIsDeleted", "deletionMarkerIsWritten"):
            self.assertIn(method, writes)
        self.assertIn("DOCUMENT_COUNT", writes)
        items = (base / "adapter/dynamodb/DocumentHubItems.java").read_text(encoding="utf-8")
        self.assertIn('DELETED_PREFIX = "DEL#"', items)
        source = Path(redelete.__file__).read_text(encoding="utf-8")
        for name in ('"DOC#"', '"BODY#"', '"USAGE"', '"CAT#"', '"DEL#"'):
            self.assertIn(name, source)


if __name__ == "__main__":
    if not ENDPOINT:
        sys.exit("DYNAMODB_LOCAL_ENDPOINT가 필요하다. 시험은 DynamoDB Local에만 연결한다.")
    unittest.main()
