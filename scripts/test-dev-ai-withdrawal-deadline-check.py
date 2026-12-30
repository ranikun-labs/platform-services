#!/usr/bin/env python3
"""dev_ai_withdrawal_deadline_check.py 시험 (RPL-633). DynamoDB Local에만 연결한다. AWS는 호출하지 않는다.

실행: DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-withdrawal-deadline-check.py
test-dev-ai-account-erasure.py를 실행하면 이 시험도 같은 실행에서 함께 돈다(CI 작업 하나).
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
from pathlib import Path
from unittest import mock

import boto3
from botocore.config import Config
from botocore.exceptions import ClientError

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import dev_ai_account_erasure as erase  # noqa: E402
import dev_ai_withdrawal_deadline_check as check  # noqa: E402

ENDPOINT = os.environ.get("DYNAMODB_LOCAL_ENDPOINT", "")
ROOT = Path(__file__).resolve().parent.parent
STATUS, HUB = erase.LOCAL_TABLES["status"], erase.LOCAL_DOCUMENT_HUB  # 로컬 이름은 클라이언트를 주입한 실행에서만 허용된다
NOW = int(time.time())  # CLI와 handler는 실제 시각을 쓰므로 시험 기준도 실제 시각이다
DAY = 86400
DEADLINE = 5 * DAY
WITHDRAWN = "WITHDRAWN"
READ_APIS = {"describe_table", "scan", "query"}
WRITE_CALL = re.compile(r"\.(put_item|delete_item|update_item|transact_write_items|batch_write_item|create_table|delete_table)\(")


def typed(value):
    if isinstance(value, int):
        return {"N": str(value)}
    return {"S": value}


def status_row(account, state=WITHDRAWN, withdrawn_at=NOW - DAY):
    """상태 표 행. withdrawn_at이 None이면 속성을 빼고, 문자열이면 그대로 넣는다."""
    row = {"accountId": account, "accountStatus": state, "version": 3, "updatedAt": NOW, "devAiAccess": "REVOKED"}
    if withdrawn_at is not None:
        row["withdrawnAt"] = withdrawn_at
    return row


def closed(account):
    return [{"pk": "ACCT#" + account, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "status": "CLOSED",
             "usedBytes": 0, "documentCount": 0, "categoryCount": 0}]


def docs(account, count=1):
    """문서 정보와 본문. 닫힌 뒤에도 남아 있는 자료다."""
    rows = []
    for i in range(count):
        rows += [{"pk": "ACCT#" + account, "sk": f"DOC#d{i}", "type": "DOC", "schemaVersion": 1, "title": "비밀 제목"},
                 {"pk": "ACCT#" + account, "sk": f"BODY#d{i}", "type": "BODY", "schemaVersion": 1, "content": "비밀 본문"}]
    return rows


def leftover(account):
    return closed(account) + docs(account)


class Probe:
    """실제 DynamoDB Local 클라이언트를 감싼다. 호출한 API 이름과 인자를 기록하고, 페이지를 작게 나누고, 지정한 조회를 실패시킨다."""

    def __init__(self, real, page=None, fail_pk=(), extra_status_items=()):
        self.real, self.page, self.fail_pk, self.calls, self.scan_arguments = real, page, set(fail_pk), [], []
        self.extra_status_items = list(extra_status_items)  # 첫 페이지에 끼워 넣는 행(키가 없는 행 재현용)

    def __getattr__(self, name):
        attr = getattr(self.real, name)

        def call(**arguments):
            self.calls.append(name)
            if name == "scan":
                self.scan_arguments.append(dict(arguments))
            if name in ("scan", "query") and self.page and "Limit" not in arguments:
                arguments["Limit"] = self.page
            if name == "query" and self.fail_pk and arguments["ExpressionAttributeValues"][":p"]["S"] in self.fail_pk:
                # 실패 원문에 계정 번호를 넣어, 출력에 새지 않는지 본다.
                raise ClientError({"Error": {"Code": "InternalServerError", "Message": "boom " + ":".join(self.fail_pk)}},
                                  "Query")
            response = attr(**arguments)
            if name == "scan" and self.extra_status_items:
                response = {**response, "Items": response.get("Items", []) + self.extra_status_items}
                self.extra_status_items = []
            return response
        return call


def budget_after(calls):
    """남은 시간 함수. 처음 calls번은 넉넉하고 그 뒤에는 0을 돌려준다."""
    counter = {"n": 0}

    def remaining():
        counter["n"] += 1
        return 10 ** 9 if counter["n"] <= calls else 0
    return remaining


class DeadlineTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # 이 시험은 로컬 주소에만 연결한다. 실제 AWS에 닿지 않도록 주소를 확인한다.
        if not re.fullmatch(r"http://(127\.0\.0\.1|localhost):[0-9]+", ENDPOINT):
            raise RuntimeError("DYNAMODB_LOCAL_ENDPOINT(127.0.0.1 또는 localhost)가 필요하다")
        cls.db = boto3.client("dynamodb", endpoint_url=ENDPOINT, region_name=erase.REGION, aws_access_key_id="local",
                              aws_secret_access_key="local", config=Config(retries={"max_attempts": 1}))

    @classmethod
    def tearDownClass(cls):
        # 같은 DynamoDB Local을 쓰는 다른 시험(erasure)이 표 상태에 기대므로, 이 시험이 만든 표를 남기지 않는다.
        for name in cls.db.list_tables()["TableNames"]:
            if name in (STATUS, HUB):
                cls.db.delete_table(TableName=name)

    def fresh(self, status=True, hub=True):
        for name in self.db.list_tables()["TableNames"]:
            if name in (STATUS, HUB):
                self.db.delete_table(TableName=name)
        if status:
            self.db.create_table(TableName=STATUS, BillingMode="PAY_PER_REQUEST",
                                 AttributeDefinitions=[{"AttributeName": "accountId", "AttributeType": "S"}],
                                 KeySchema=[{"AttributeName": "accountId", "KeyType": "HASH"}])
        if hub:
            self.db.create_table(TableName=HUB, BillingMode="PAY_PER_REQUEST",
                                 AttributeDefinitions=[{"AttributeName": "pk", "AttributeType": "S"},
                                                       {"AttributeName": "sk", "AttributeType": "S"}],
                                 KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"},
                                            {"AttributeName": "sk", "KeyType": "RANGE"}])

    def setUp(self):
        self.fresh()

    def put(self, table, row):
        self.db.put_item(TableName=table, Item={k: typed(v) for k, v in row.items()})

    def add(self, rows_for=leftover, withdrawn_at=NOW - DAY, state=WITHDRAWN, raw_withdrawn=None):
        account = str(uuid.uuid4())
        row = status_row(account, state, withdrawn_at)
        if state is None:
            del row["accountStatus"]  # 상태 속성이 없는 행
        if raw_withdrawn is not None:
            row["withdrawnAt"] = raw_withdrawn
        self.put(STATUS, row)
        for item in (rows_for(account) if rows_for else []):
            self.put(HUB, item)
        return account

    def snapshot(self):
        rows = []
        for table in (STATUS, HUB):
            rows += [json.dumps(item, sort_keys=True) for item in self.db.scan(TableName=table, ConsistentRead=True)["Items"]]
        return sorted(rows)

    def check(self, probe=None, remaining=None, now=NOW):
        return check.run_check(probe or self.db, STATUS, HUB, now=now, remaining_ms=remaining)

    def run_main(self, probe=None, env=None):
        out, err = io.StringIO(), io.StringIO()
        values = {check.STATUS_ENV: STATUS, check.HUB_ENV: HUB} if env is None else env
        with mock.patch.dict(os.environ, values, clear=True), contextlib.redirect_stdout(out), \
                contextlib.redirect_stderr(err):
            code = check.main([], client=probe or self.db)
        return code, out.getvalue() + err.getvalue()

    @staticmethod
    def summary_lines(text):
        return [json.loads(line) for line in text.splitlines() if line.startswith("{") and '"result"' in line]

    @staticmethod
    def emf_lines(text):
        found = []
        for line in text.splitlines():
            if line.startswith("{"):
                body = json.loads(line)
                if "_aws" in body:
                    found.append(body)
        return found

    # ----- 분류 규칙 -----

    def test_deadline_boundary_is_exact(self):
        """now >= withdrawnAt + 120시간이면 넘긴 것이다. 기한까지 하루 이하면 DUE_SOON이다."""
        cases = {
            "exactly_at_deadline": (NOW - DEADLINE, 1, 0, 0),           # 넘김
            "one_second_before": (NOW - DEADLINE + 1, 0, 1, 1),         # 남은 시간 1초: 남음, 하루 안
            "day_minus_one_left": (NOW - DEADLINE + DAY - 1, 0, 1, 1),  # 남은 시간 하루 - 1초: 하루 안
            "day_plus_one_left": (NOW - DEADLINE + DAY + 1, 0, 1, 0),   # 남은 시간 하루 + 1초: 하루 안이 아님
        }
        for name, (withdrawn_at, overdue, pending, due_soon) in cases.items():
            with self.subTest(name):
                self.fresh()
                self.add(withdrawn_at=withdrawn_at)
                summary = self.check()
                self.assertEqual((summary["overdue"], summary["pending"], summary["due_soon"]),
                                 (overdue, pending, due_soon), summary)

    def test_pages_are_read_to_the_end(self):
        """페이지가 여러 장이어도 끝까지 읽는다. 마지막 페이지에만 남은 자료도 잡는다."""
        for _ in range(5):
            self.add(rows_for=closed)
        last = str(uuid.uuid4())
        self.put(STATUS, status_row(last, withdrawn_at=NOW - DAY))
        self.put(HUB, {"pk": "ACCT#" + last, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "status": "CLOSED"})
        self.put(HUB, {"pk": f"RL#{last}#READ", "sk": f"MINUTE#{NOW}", "type": "RL", "schemaVersion": 1, "count": 1})
        probe = Probe(self.db, page=1)
        summary = self.check(probe)
        self.assertEqual((summary["withdrawn"], summary["done"], summary["pending"]), (6, 5, 1), summary)
        self.assertEqual(summary["result"], "COMPLETE")
        self.assertGreater(probe.calls.count("scan"), 1)

    def test_status_scan_projects_only_needed_attributes(self):
        """계정 상태 표 Scan은 필요한 속성만 읽는다(ProjectionExpression)."""
        self.add(rows_for=closed)
        probe = Probe(self.db, page=1)
        self.check(probe)
        self.assertTrue(probe.scan_arguments)
        status_scan = [arguments for arguments in probe.scan_arguments if arguments["TableName"] == STATUS]
        for arguments in status_scan:
            self.assertEqual(set(arguments["ExpressionAttributeNames"].values()), {"accountId", "accountStatus", "withdrawnAt"})
            self.assertIn("ProjectionExpression", arguments)
            self.assertEqual(arguments.get("Select"), "SPECIFIC_ATTRIBUTES")
            self.assertTrue(arguments["ConsistentRead"])
        self.assertTrue(status_scan)

    def test_one_account_read_failure_does_not_stop_the_others(self):
        ok = self.add(rows_for=closed)
        broken = self.add(rows_for=leftover)
        self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE - DAY)
        summary = self.check(Probe(self.db, fail_pk={"ACCT#" + broken}))
        self.assertEqual((summary["done"], summary["unreadable"], summary["overdue"]), (1, 1, 1), summary)
        self.assertEqual(summary["result"], "UNREADABLE_ACCOUNTS")
        self.assertEqual(summary["exit_code"], check.INCOMPLETE)
        self.assertNotIn(ok, json.dumps(summary))

    def test_missing_or_bad_withdrawn_at_is_unreadable_not_zero(self):
        self.add(rows_for=closed, withdrawn_at=None)            # 시각 없음
        self.add(rows_for=closed, raw_withdrawn="soon")          # 숫자가 아님
        self.add(rows_for=closed, withdrawn_at=NOW + 10 * DAY)   # 미래로 크게 찍힘
        summary = self.check()
        self.assertEqual((summary["done"], summary["unreadable"]), (0, 3), summary)
        self.assertEqual(summary["exit_code"], check.INCOMPLETE)

    def test_unknown_rows_are_unreadable(self):
        self.add(rows_for=lambda a: closed(a) + [
            {"pk": "ACCT#" + a, "sk": "FUTURE#1", "type": "FUTURE", "schemaVersion": 1}])
        self.add(rows_for=lambda a: closed(a) + [
            {"pk": "ACCT#" + a, "sk": "DOC#x", "type": "DOC", "title": "t"}])
        self.add(rows_for=lambda a: closed(a) + [
            {"pk": "ACCT#" + a, "sk": f"MINUTE#{NOW}", "type": "RL", "schemaVersion": 1}])
        summary = self.check()
        self.assertEqual((summary["done"], summary["unreadable"]), (0, 3), summary)

    def test_open_usage_counts_as_leftover_and_bad_usage_is_unreadable(self):
        self.add(rows_for=lambda a: [{"pk": "ACCT#" + a, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1,
                                      "status": "OPEN"}], withdrawn_at=NOW - DEADLINE)
        summary = self.check()
        self.assertEqual((summary["overdue"], summary["done"]), (1, 0), summary)
        self.fresh()
        self.add(rows_for=lambda a: [{"pk": "ACCT#" + a, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1,
                                      "status": "WEIRD"}])
        summary = self.check()
        self.assertEqual((summary["unreadable"], summary["done"]), (1, 0), summary)

    def test_only_request_count_rows_left_is_pending(self):
        self.add(rows_for=lambda a: closed(a) + [
            {"pk": f"RL#{a}#WEB_WRITE", "sk": f"DAY#{NOW}", "type": "RL", "schemaVersion": 1, "count": 2}])
        summary = self.check()
        self.assertEqual((summary["pending"], summary["done"]), (1, 0), summary)

    def test_closed_usage_alone_is_done_and_active_accounts_are_not_counted(self):
        self.add(rows_for=closed)
        self.add(rows_for=leftover, state="ACTIVE", withdrawn_at=None)
        self.add(rows_for=leftover, state="INACTIVE", withdrawn_at=None)
        summary = self.check()
        self.assertEqual((summary["withdrawn"], summary["done"], summary["pending"], summary["exit_code"]),
                         (1, 1, 0, check.OK), summary)

    # ----- 표와 결과 -----

    def test_missing_hub_table_is_not_success(self):
        self.fresh(hub=False)
        self.add(rows_for=None)
        code, text = self.run_main()
        summary = self.summary_lines(text)[0]
        self.assertEqual((summary["result"], code), ("HUB_TABLE_MISSING", check.INCOMPLETE), summary)
        self.assertEqual(self.emf_lines(text), [])

    def test_status_table_missing_is_failure_not_zero(self):
        self.fresh(status=False)
        summary = self.check()
        self.assertEqual((summary["result"], summary["exit_code"]), ("STATUS_TABLE_UNREADABLE", check.INCOMPLETE))

    def test_exit_codes_and_overdue_with_unreadable(self):
        self.add(rows_for=closed)
        self.assertEqual(self.run_main()[0], check.OK)
        self.fresh()
        self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE)
        self.assertEqual(self.run_main()[0], check.OVERDUE_FOUND)
        self.fresh()
        self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE)
        self.add(rows_for=closed, withdrawn_at=None)
        code, text = self.run_main()
        self.assertEqual(code, check.INCOMPLETE)
        self.assertEqual(self.summary_lines(text)[0]["overdue"], 1)

    def test_argument_and_environment_errors_exit_2(self):
        bad_envs = (
            {},
            {check.STATUS_ENV: "", check.HUB_ENV: HUB},
            {check.STATUS_ENV: "bad name!", check.HUB_ENV: HUB},
            {check.STATUS_ENV: HUB, check.HUB_ENV: HUB},
            {check.STATUS_ENV: STATUS, check.HUB_ENV: HUB, "AWS_ENDPOINT_URL_DYNAMODB": "http://x.example.test"},
        )
        for env in bad_envs:
            with self.subTest(env=sorted(env)):
                code, text = self.run_main(env=env)
                self.assertEqual(code, check.USAGE)
                self.assertNotIn("bad name", text)
                self.assertNotIn("x.example.test", text)
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = check.main(["--table", "x"], client=self.db)
        self.assertEqual(code, check.USAGE)
        self.assertIn("ARGUMENT_ERROR", out.getvalue())
        self.assertNotIn("--table", out.getvalue() + err.getvalue())

    def test_time_budget_stops_and_never_reports_unchecked_as_done(self):
        for _ in range(3):
            self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE - DAY)
        # 처음 호출만 시간이 남는다: 표 확인 1, 상태 읽기 1, 첫 계정의 조회(계정 항목 1 + 종류마다 1).
        # 종류가 늘면 계정당 조회도 늘어 시간 안에 끝나는 계정 수가 줄어든다. 그래서 이 숫자는 종류 수에서 계산한다.
        first_account_queries = 1 + len(erase.HUB_REQUEST_KINDS)
        summary = self.check(remaining=budget_after(2 + first_account_queries))
        self.assertEqual(summary["result"], "TIME_BUDGET_EXCEEDED")
        self.assertEqual((summary["overdue"], summary["unreadable"], summary["done"], summary["pending"]), (1, 2, 0, 0))
        self.assertEqual(summary["exit_code"], check.INCOMPLETE)

    def test_time_budget_during_status_scan_is_incomplete_without_counts(self):
        self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE - DAY)
        summary = self.check(remaining=budget_after(1))
        self.assertEqual((summary["result"], summary["scanned"], summary["exit_code"]),
                         ("TIME_BUDGET_EXCEEDED", False, check.INCOMPLETE))

    def test_time_budget_large_enough_completes(self):
        self.add(rows_for=closed)
        self.assertEqual(self.check(remaining=lambda: 10 ** 9)["result"], "COMPLETE")

    def test_completed_metric_only_after_every_check_and_only_once(self):
        """Completed는 모든 확인이 끝난 맨 마지막 줄에 한 번만 난다. 시간 초과로 멈추면 나지 않는다."""
        for _ in range(3):
            self.add(rows_for=closed)
        code, text = self.run_main()
        lines = text.splitlines()
        emf = [i for i, line in enumerate(lines) if line.startswith("{") and "_aws" in line]
        self.assertEqual(len(emf), 1)
        self.assertEqual(emf[0], len(lines) - 1)
        self.assertEqual(json.loads(lines[emf[0]])["WithdrawalCheckCompleted"], 1)
        self.assertEqual(sum(1 for line in lines if line.startswith("{") and '"WithdrawalCheckCompleted": 1' in line), 1)
        self.assertEqual(code, check.OK)
        incomplete = self.check(remaining=budget_after(6))
        self.assertNotEqual(incomplete["result"], "COMPLETE")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            check.publish(incomplete, 1)
        self.assertNotIn("WithdrawalCheckCompleted", out.getvalue())

    # ----- 출력과 지표 -----

    def test_output_has_no_identifiers_or_exception_text(self):
        done = self.add(rows_for=closed)
        broken = self.add(rows_for=leftover)
        self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE)
        code, text = self.run_main(Probe(self.db, fail_pk={"ACCT#" + broken}))
        self.assertEqual(code, check.INCOMPLETE)
        for secret in (done, broken, "비밀 제목", "비밀 본문", "boom", "ACCT#", "DOC#", "RL#", "@", "Traceback"):
            self.assertNotIn(secret, text)

    def test_only_read_calls_are_made_and_nothing_is_written(self):
        for _ in range(2):
            self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE - DAY)
        self.add(rows_for=closed)
        before = self.snapshot()
        probe = Probe(self.db, page=1, fail_pk={"RL#" + str(uuid.uuid4()) + "#READ"})
        self.check(probe)
        self.assertTrue(probe.calls)
        self.assertLessEqual(set(probe.calls), READ_APIS)
        self.assertEqual(self.snapshot(), before)
        source = (ROOT / "scripts/dev_ai_withdrawal_deadline_check.py").read_text(encoding="utf-8")
        self.assertIsNone(WRITE_CALL.search(source))

    def test_emf_metrics_names_and_completed_rule(self):
        self.add(rows_for=closed)
        self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE)
        code, text = self.run_main()
        body = self.emf_lines(text)[0]
        block = body["_aws"]["CloudWatchMetrics"][0]
        self.assertEqual(block["Namespace"], "DevAI/DocumentHub")
        self.assertEqual(block["Dimensions"], [[]])
        names = {metric["Name"] for metric in block["Metrics"]}
        self.assertEqual(names, {"WithdrawalCheckCompleted", "WithdrawalOverdueAccounts",
                                 "WithdrawalDueSoonAccounts", "WithdrawalUnreadableAccounts"})
        self.assertEqual((body["WithdrawalCheckCompleted"], body["WithdrawalOverdueAccounts"],
                          body["WithdrawalUnreadableAccounts"]), (1, 1, 0))
        self.fresh()
        self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE)
        self.add(rows_for=closed, withdrawn_at=None)
        code, text = self.run_main()
        body = self.emf_lines(text)[0]
        self.assertNotIn("WithdrawalCheckCompleted", body)
        self.assertEqual((body["WithdrawalOverdueAccounts"], body["WithdrawalUnreadableAccounts"]), (1, 1))

    def test_handler_ignores_event_and_raises_only_when_incomplete(self):
        class Explode:
            def __getitem__(self, key):
                raise AssertionError("event must not be read")

            def __iter__(self):
                raise AssertionError("event must not be read")

            def __repr__(self):
                raise AssertionError("event must not be logged")

        self.add(rows_for=leftover, withdrawn_at=NOW - DEADLINE)
        with mock.patch.dict(os.environ, {check.STATUS_ENV: STATUS, check.HUB_ENV: HUB}, clear=True):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                result = check.handler(Explode(), None, client=self.db)
            self.assertEqual(result["exit_code"], check.OVERDUE_FOUND)
            self.assertNotIn("accountId", out.getvalue())

            class Context:
                def get_remaining_time_in_millis(self):
                    return 1000

            with self.assertRaises(RuntimeError) as raised, contextlib.redirect_stdout(io.StringIO()):
                check.handler(Explode(), Context(), client=self.db)
            self.assertEqual(str(raised.exception), "WITHDRAWAL_CHECK_INCOMPLETE")
            self.assertIsNone(raised.exception.__cause__)

            self.fresh(hub=False)
            with self.assertRaises(RuntimeError) as raised, contextlib.redirect_stdout(io.StringIO()):
                check.handler(Explode(), None, client=self.db)
            self.assertEqual(str(raised.exception), "WITHDRAWAL_CHECK_INCOMPLETE")

    def test_handler_config_error_raises_fixed_message(self):
        with mock.patch.dict(os.environ, {check.STATUS_ENV: "x", check.HUB_ENV: HUB}, clear=True):
            with self.assertRaises(RuntimeError) as raised:
                check.handler({}, None, client=self.db)
        self.assertEqual(str(raised.exception), "TABLE_NAME_INVALID")

    # ----- 리뷰 지적 보완: 상태 값, 빈 표, 키 구조, 이름 규칙, 지표 형식, 시간, 닫힘 표시 -----

    def test_status_table_with_zero_rows_is_not_complete(self):
        """재현 1: 상태 표를 0행 읽으면 완료가 아니다."""
        summary = self.check()
        self.assertEqual((summary["result"], summary["status_rows"], summary["exit_code"]),
                         ("STATUS_TABLE_EMPTY", 0, check.INCOMPLETE), summary)

    def test_row_without_account_id_is_unreadable(self):
        """재현 2: accountId가 없는 행은 어느 계정인지 알 수 없어 확인 불가다. 전체 행 수에는 든다."""
        self.add(rows_for=closed)
        probe = Probe(self.db, extra_status_items=[{"accountStatus": {"S": WITHDRAWN}, "withdrawnAt": {"N": str(NOW - DAY)}}])
        summary = self.check(probe)
        self.assertEqual((summary["status_rows"], summary["unreadable"], summary["done"], summary["result"]),
                         (2, 1, 1, "UNREADABLE_ACCOUNTS"), summary)
        self.assertEqual(summary["exit_code"], check.INCOMPLETE)

    def test_hub_table_with_other_key_shape_fails(self):
        """재현 3: 허브 표의 키 구조(pk HASH, sk RANGE)가 다르면 실패한다."""
        self.fresh(hub=False)
        self.db.create_table(TableName=HUB, BillingMode="PAY_PER_REQUEST",
                             AttributeDefinitions=[{"AttributeName": "pk", "AttributeType": "S"}],
                             KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"}])
        self.add(rows_for=closed)
        summary = self.check()
        self.assertEqual((summary["result"], summary["exit_code"], summary["status_rows"]),
                         ("HUB_TABLE_SHAPE_MISMATCH", check.INCOMPLETE, 0), summary)

    def test_status_values_outside_the_four_are_unreadable(self):
        """M1: Java AccountStatus의 네 값이 아니거나 없는 상태는 읽을 수 없는 행이다. ACTIVE인데 탈퇴 시각이 있어도 그렇다."""
        self.add(rows_for=closed, state="withdrawn")  # 대소문자가 다르다
        self.add(rows_for=closed, state=None)          # 상태 속성 없음
        self.add(rows_for=closed, state="ACTIVE", withdrawn_at=NOW - DAY)
        self.add(rows_for=closed, state="ACTIVE", withdrawn_at=None)  # 정상 계정: 세지 않는다
        summary = self.check()
        self.assertEqual((summary["status_rows"], summary["unreadable"], summary["withdrawn"], summary["done"]),
                         (4, 3, 0, 0), summary)

    def test_table_name_rules(self):
        """표 이름: 운영은 기존 상수와 SSM 값이 같아야 하고, 로컬 이름은 주입 실행에서만 허용된다."""
        class FakeSsm:
            def __init__(self, value):
                self.value = value

            def get_parameter(self, **arguments):
                self.arguments = arguments
                return {"Parameter": {"Value": self.value}}

        prod = {check.STATUS_ENV: "dev-platform-account-status", check.HUB_ENV: check.PROD_HUB_TABLE}
        ssm = FakeSsm("dev-platform-account-status")
        self.assertEqual(check.resolve_tables(prod, False, ssm), ("dev-platform-account-status", check.PROD_HUB_TABLE))
        self.assertEqual(ssm.arguments["Name"], erase.SSM_PREFIX + "account-status-table")
        self.assertFalse(ssm.arguments["WithDecryption"])
        with self.assertRaises(erase.Stop) as raised:
            check.resolve_tables(prod, False, FakeSsm("other-status"))
        self.assertEqual(raised.exception.code, "TABLE_NOT_ALLOWED")
        with self.assertRaises(erase.Stop) as raised:
            check.resolve_tables({check.STATUS_ENV: "dev-platform-account-status", check.HUB_ENV: "dev-other-hub"}, False, ssm)
        self.assertEqual(raised.exception.code, "TABLE_NOT_ALLOWED")
        with self.assertRaises(erase.Stop) as raised:
            check.resolve_tables(prod, False, FakeSsm("  "))
        self.assertEqual((raised.exception.code, raised.exception.exit_code), ("TRUSTED_TARGET_BLANK", check.USAGE))
        local = {check.STATUS_ENV: STATUS, check.HUB_ENV: HUB}
        self.assertEqual(check.resolve_tables(local, True), (STATUS, HUB))
        with self.assertRaises(erase.Stop) as raised:
            check.resolve_tables(prod, True)  # 운영 이름은 주입 실행에서 쓰지 않는다
        self.assertEqual(raised.exception.code, "TABLE_NOT_ALLOWED")

    def test_emf_timestamp_is_milliseconds_and_units_are_count(self):
        self.add(rows_for=closed)
        before = int(time.time() * 1000)
        code, text = self.run_main()
        after = int(time.time() * 1000)
        body = self.emf_lines(text)[0]
        self.assertTrue(before <= body["_aws"]["Timestamp"] <= after)
        self.assertEqual(len(str(body["_aws"]["Timestamp"])), 13)
        for metric in body["_aws"]["CloudWatchMetrics"][0]["Metrics"]:
            self.assertEqual(metric["Unit"], "Count")

    def test_call_timeouts_fit_inside_the_time_reserve(self):
        """M3: 호출 한 번의 최악 시간보다 남은 시간 여유가 길다. 연결과 읽기 제한 시간도 확인한다."""
        self.assertGreater(check.TIME_RESERVE_MS, check.WORST_CALL_MS)
        config = check.dynamo_client().meta.config
        self.assertEqual((config.connect_timeout, config.read_timeout), (check.CALL_CONNECT_SECONDS, check.CALL_READ_SECONDS))
        self.assertEqual(config.retries.get("total_max_attempts"), check.CALL_RETRIES + 1)

    def test_closed_marker_rules(self):
        """M5: 닫힘 표시가 없는 탈퇴 계정은 따로 센다. 120시간이 지나면 초과다. 정리가 끝난 계정은 상태 표에 없다."""
        self.add(rows_for=lambda a: docs(a), withdrawn_at=NOW - 3 * DAY)
        self.add(rows_for=lambda a: docs(a), withdrawn_at=NOW - DEADLINE - DAY)
        summary = self.check()
        self.assertEqual((summary["pending"], summary["overdue"], summary["not_closed"], summary["done"]),
                         (1, 1, 2, 0), summary)
        self.fresh()
        self.add(rows_for=lambda a: [], withdrawn_at=NOW - DAY)
        summary = self.check()
        self.assertEqual((summary["pending"], summary["not_closed"]), (1, 1), summary)  # 닫힘 표시를 만들기 전 기한 안
        self.fresh()
        self.add(rows_for=None, state="ACTIVE", withdrawn_at=None)  # 같은 표에 활성 계정이 남아 있다(빈 표는 완료가 아니다)
        self.assertEqual(self.run_main()[0], check.OK)  # 91일 뒤 정리로 닫힘 표시와 상태 행이 함께 지워진 계정은 세지 않는다

    # ----- 설정값 읽기(SSM): 실패·시간 초과는 확인 불가이고, 완료 지표는 남지 않는다 -----

    class FailingSsm:
        def get_parameter(self, **arguments):
            raise ClientError({"Error": {"Code": "ThrottlingException", "Message": "SSM 원문 " + arguments["Name"]}},
                              "GetParameter")

    class FixedSsm:
        def __init__(self, value):
            self.value = value

        def get_parameter(self, **arguments):
            return {"Parameter": {"Value": self.value}}

    def prod_env(self):
        return {check.STATUS_ENV: "dev-platform-account-status", check.HUB_ENV: check.PROD_HUB_TABLE}

    def test_ssm_failure_is_incomplete_and_writes_no_completed_metric(self):
        self.add(rows_for=closed)
        with mock.patch.dict(os.environ, self.prod_env(), clear=True), contextlib.redirect_stdout(io.StringIO()) as out:
            code = check.main([], client=self.db, ssm=self.FailingSsm(), local=False)
        text = out.getvalue()
        self.assertEqual((code, self.summary_lines(text)[0]["result"]), (check.INCOMPLETE, "CHECK_FAILED"), text)
        self.assertEqual(self.emf_lines(text), [])
        self.assertNotIn("SSM 원문", text)
        with mock.patch.dict(os.environ, self.prod_env(), clear=True), self.assertRaises(RuntimeError) as raised, \
                contextlib.redirect_stdout(io.StringIO()):
            check.handler({}, None, client=self.db, ssm=self.FailingSsm(), local=False)
        self.assertEqual(str(raised.exception), "CHECK_FAILED")

    def test_ssm_read_is_stopped_by_the_time_budget(self):
        self.add(rows_for=closed)
        with mock.patch.dict(os.environ, self.prod_env(), clear=True):
            summary = check.run_from_environment(self.db, False, self.FixedSsm("dev-platform-account-status"),
                                                 remaining_ms=lambda: 0)
        self.assertEqual((summary["result"], summary["exit_code"], summary["scanned"]),
                         ("TIME_BUDGET_EXCEEDED", check.INCOMPLETE, False))

    def test_production_names_reach_the_hub_check_after_ssm_agrees(self):
        """운영 이름은 SSM 값과 상수가 맞을 때만 허브 확인까지 간다. 로컬에는 운영 허브 표가 없으므로 표 없음으로 멈춘다."""
        with mock.patch.dict(os.environ, self.prod_env(), clear=True), contextlib.redirect_stdout(io.StringIO()) as out:
            code = check.main([], client=self.db, ssm=self.FixedSsm("dev-platform-account-status"), local=False)
        self.assertEqual((code, self.summary_lines(out.getvalue())[0]["result"]), (check.INCOMPLETE, "HUB_TABLE_MISSING"))
        with mock.patch.dict(os.environ, self.prod_env(), clear=True), contextlib.redirect_stdout(io.StringIO()) as out:
            code = check.main([], client=self.db, ssm=self.FixedSsm("other-status"), local=False)
        self.assertEqual(code, check.USAGE)

    def test_ssm_and_dynamodb_calls_share_the_timeouts_and_retry_limit(self):
        for client in (check.ssm_client(), check.dynamo_client()):
            config = client.meta.config
            self.assertEqual((config.connect_timeout, config.read_timeout), (check.CALL_CONNECT_SECONDS, check.CALL_READ_SECONDS))
            self.assertEqual(config.retries.get("total_max_attempts"), check.CALL_RETRIES + 1)
    def test_argument_error_names_the_option_only_and_echoes_no_value(self):
        secret = "SECRET-VALUE-5151"
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = check.main([f"--mystery={secret}"], client=self.db)
        text = out.getvalue() + err.getvalue()
        self.assertEqual(code, check.USAGE)
        self.assertIn("ARGUMENT_ERROR", out.getvalue())
        self.assertNotIn(secret, text)

if __name__ == "__main__":
    if not ENDPOINT:
        sys.exit("DYNAMODB_LOCAL_ENDPOINT가 필요하다. 시험은 DynamoDB Local에만 연결한다.")
    unittest.main()
