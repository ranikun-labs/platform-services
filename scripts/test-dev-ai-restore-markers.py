#!/usr/bin/env python3
"""dev_ai_restore_markers.py 시험(RPL-535). DynamoDB Local에만 연결한다. AWS는 호출하지 않는다.

실행: DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-restore-markers.py
"""
import argparse
import contextlib
import datetime
import io
import json
import os
import sys
import tempfile
import time
import unittest
import uuid
from pathlib import Path
from unittest import mock

from botocore.exceptions import ClientError

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import dev_ai_account_erasure as erase  # noqa: E402
import dev_ai_restore_markers as restore  # noqa: E402

ENDPOINT = os.environ.get("DYNAMODB_LOCAL_ENDPOINT", "")
NOW = int(time.time())
RESTORED = "local-restore-account-status"
RESTORED_IDENTITY = "local-restore-identity"
TICKET, APPROVAL = "DSR-20261226-0001", "RPL-535:1"
LOCAL = erase.LOCAL_TABLES
SKEW = restore.CLOCK_SKEW_SECONDS


def args(*extra, restored_at=None, table=RESTORED, execute=False, confirm=None, ledger=None):
    base = ["--region", erase.REGION, "--restored-status-table", table, "--restored-identity-table", RESTORED_IDENTITY,
            "--restored-at", restored_at if restored_at is not None else time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(NOW)),
            "--local-endpoint", ENDPOINT]
    if execute:
        base += ["--execute", "--ticket", TICKET, "--approval", APPROVAL, "--ledger", ledger]
    if confirm is not None:
        base += ["--confirm", confirm]
    return base + list(extra)


class Client:
    """실제 DynamoDB Local 클라이언트를 감싼다. 페이지 크기를 줄이거나 특정 호출에서 실패·변경을 끼워 넣는다."""

    def __init__(self, real, page=None, on_update=None):
        self.real, self.page, self.on_update, self.updates = real, page, on_update, 0
        self.exceptions = real.exceptions

    def scan(self, **kw):
        if self.page:
            kw["Limit"] = self.page
        return self.real.scan(**kw)

    def update_item(self, **kw):
        self.updates += 1
        if self.on_update:
            self.on_update(self, self.updates, kw)
        return self.real.update_item(**kw)

    def __getattr__(self, name):
        return getattr(self.real, name)


class RestoreTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.real = erase.boto3.client("dynamodb", endpoint_url=ENDPOINT, aws_access_key_id="local",
                                      aws_secret_access_key="local", region_name=erase.REGION)

    def setUp(self):
        for name in self.real.list_tables()["TableNames"]:
            if name in (RESTORED, RESTORED_IDENTITY):
                self.real.delete_table(TableName=name)
        self.real.create_table(TableName=RESTORED, BillingMode="PAY_PER_REQUEST", AttributeDefinitions=[
            {"AttributeName": "accountId", "AttributeType": "S"}], KeySchema=[{"AttributeName": "accountId", "KeyType": "HASH"}])
        self.real.create_table(TableName=RESTORED_IDENTITY, BillingMode="PAY_PER_REQUEST", AttributeDefinitions=[
            {"AttributeName": "pk", "AttributeType": "S"}, {"AttributeName": "sk", "AttributeType": "S"}],
            KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}])
        self.dir = Path(tempfile.mkdtemp())
        self.ledger = self.dir / "ledger.jsonl"
        self.ledger.touch(0o600)
        self.accounts = []

    def add(self, state="WITHDRAWN", revoked=None, mcp=None, profile=True, version=3):
        account = str(uuid.uuid4())
        self.accounts.append(account)
        row = {"accountId": {"S": account}, "accountStatus": {"S": state}, "version": {"N": str(version)}}
        if revoked is not None:
            row["revokedAfter"] = {"N": str(revoked)}
        if mcp is not None:
            row["mcpRevokedAfter"] = {"N": str(mcp)}
        self.real.put_item(TableName=RESTORED, Item=row)
        if profile:
            self.real.put_item(TableName=RESTORED_IDENTITY, Item={
                "pk": {"S": "ACCT#" + account}, "sk": {"S": "PROFILE"}, "primaryEmail": {"S": f"{account}@example.test"}})
        return account

    def row(self, account):
        return self.real.get_item(TableName=RESTORED, Key={"accountId": {"S": account}}, ConsistentRead=True).get("Item")

    def dump(self):
        return json.dumps(self.real.scan(TableName=RESTORED, ConsistentRead=True)["Items"], sort_keys=True)

    def run_tool(self, argv, client_wrapper=None):
        out = io.StringIO()
        with contextlib.ExitStack() as stack:
            if client_wrapper:
                original = restore.connect_restore

                def patched(parsed):
                    target = original(parsed)
                    target.client = client_wrapper(target.client)
                    return target
                stack.enter_context(mock.patch.object(restore, "connect_restore", patched))
            stack.enter_context(mock.patch.object(restore, "time", mock.Mock(time=lambda: NOW)))
            stack.enter_context(contextlib.redirect_stdout(out))
            code = restore.main(argv)
        lines = [json.loads(line) for line in out.getvalue().splitlines() if line.startswith("{")]
        return code, lines, out.getvalue()

    def ledger_steps(self):
        return [json.loads(line)["step"] for line in self.ledger.read_text().splitlines() if line]

    # 1. 여러 페이지를 끝까지 읽고 대상만 올린다
    def test_reads_every_page_and_raises_every_row_that_is_low(self):
        accounts = [self.add(revoked=NOW - 5, mcp=NOW - 5) for _ in range(5)]
        _, preview, _ = self.run_tool(args(), lambda c: Client(c, page=2))
        self.assertEqual((preview[0]["to_update"], preview[0]["checked"]), (5, 5), preview)
        code, lines, _ = self.run_tool(args(execute=True, confirm=preview[0]["confirm"], ledger=str(self.ledger)),
                                       lambda c: Client(c, page=2))
        self.assertEqual(code, restore.OK, lines)
        goal = NOW + 10  # 여유 10초는 숫자 10으로 확인한다
        for account in accounts:
            row = self.row(account)
            self.assertEqual((int(row["revokedAfter"]["N"]), int(row["mcpRevokedAfter"]["N"])), (goal, goal))

    # 2. 이미 높은 값은 건너뛰고 낮추지 않는다
    def test_already_higher_marker_is_kept_and_row_is_skipped(self):
        high = NOW + 500
        account = self.add(revoked=high, mcp=NOW - 9)
        _, lines, _ = self.run_tool(args())
        self.assertEqual((lines[0]["already_high"], lines[0]["to_update"]), (0, 1), lines)
        code, lines, _ = self.run_tool(args(execute=True, confirm=lines[0]["confirm"], ledger=str(self.ledger)))
        self.assertEqual(code, restore.OK, lines)
        row = self.row(account)
        self.assertEqual((int(row["revokedAfter"]["N"]), int(row["mcpRevokedAfter"]["N"])), (high, NOW + SKEW))

    # 3. 행을 새로 만들지 않는다. 다른 속성은 바꾸지 않는다
    def test_never_creates_a_row_and_leaves_other_attributes_alone(self):
        keep = self.add(revoked=0, mcp=0)
        self.real.put_item(TableName=RESTORED, Item={"accountId": {"S": "11111111-2222-4333-8444-555555555555"},
                                                     "accountStatus": {"S": "WITHDRAWN"}, "version": {"N": "1"}})
        before = self.row(keep)
        code, lines, _ = self.run_tool(args(execute=True, confirm="x", ledger=str(self.ledger)))
        self.assertEqual(code, restore.REFUSED, lines)  # 확인 문자열이 없으면 쓰지 않는다
        _, preview, _ = self.run_tool(args())
        self.run_tool(args(execute=True, confirm=preview[0]["confirm"], ledger=str(self.ledger)))
        after = self.row(keep)
        self.assertEqual({k: v for k, v in after.items() if k not in MARKERS_FOR_TEST}, {k: v for k, v in before.items() if k not in MARKERS_FOR_TEST})
        self.assertEqual(len(self.real.scan(TableName=RESTORED, ConsistentRead=True)["Items"]), 2)  # 새 행이 생기지 않았다

    # 4. 미래 T는 거부, 너무 오래된 T는 명시 확인 없이는 거부
    def test_future_and_stale_restore_times_are_refused(self):
        self.add(revoked=0, mcp=0)
        future = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(NOW + SKEW + 60))
        code, lines, _ = self.run_tool(args(restored_at=future))
        self.assertEqual((code, lines[0]["stopped"]), (restore.REFUSED, "RESTORE_TIME_IN_FUTURE"))
        old = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(NOW - restore.RESTORE_MAX_AGE_SECONDS - 60))
        self.assertEqual(self.run_tool(args(restored_at=old))[1][0]["stopped"], "RESTORE_TIME_TOO_OLD")
        self.assertEqual(self.run_tool(args("--confirm-old-restore-time", restored_at=old))[1][0]["mode"], "preview")

    def test_restored_at_must_be_strict_utc(self):
        for bad in ("2026-12-26 01:02:03", "2026-12-26T01:02:03+09:00", "2026-02-30T00:00:00Z", "", "2026-12-26T01:02Z"):
            with self.subTest(bad):
                self.assertEqual(self.run_tool(args(restored_at=bad))[1][0]["stopped"], "RESTORED_AT_FORMAT_INVALID")

    # 5. 서비스 중인 표 이름이면 거부한다
    def test_serving_table_name_is_refused(self):
        code, lines, _ = self.run_tool(args(table=LOCAL["status"]))
        self.assertEqual((code, lines[0]["stopped"]), (restore.REFUSED, "RESTORED_TABLE_IS_SERVING"))
        self.assertIn("RESTORED_TABLE_IS_SERVING", json.dumps(lines))

    # 6. 확인 문자열이 맞지 않으면 쓰지 않는다. 대상 수가 바뀌면 멈춘다
    def test_confirmation_and_target_count_must_match_the_preview(self):
        account = self.add(revoked=0, mcp=0)
        before = self.dump()
        _, preview, _ = self.run_tool(args())
        phrase = preview[0]["confirm"]
        self.assertEqual(self.dump(), before)  # 미리보기는 쓰지 않는다
        bad_table = phrase.replace(RESTORED, "other-table")
        self.assertEqual(self.run_tool(args(execute=True, confirm=bad_table, ledger=str(self.ledger)))[1][0]["stopped"],
                         "CONFIRMATION_MISMATCH")
        self.assertEqual(self.dump(), before)
        parts = phrase.split(" ")
        parts[3] = "9"  # 대상 수 자리
        wrong_count = " ".join(parts)
        self.assertEqual(self.run_tool(args(execute=True, confirm=wrong_count, ledger=str(self.ledger)))[1][0]["stopped"],
                         "TARGET_COUNT_CHANGED")
        self.add(revoked=0, mcp=0)  # 미리보기 뒤 대상이 늘었다
        self.assertEqual(self.run_tool(args(execute=True, confirm=phrase, ledger=str(self.ledger)))[1][0]["stopped"],
                         "TARGET_COUNT_CHANGED")
        self.assertEqual(self.row(account)["revokedAfter"]["N"], "0")

    # 7. 중단 뒤 같은 T로 다시 실행하면 이어서 끝난다
    def test_rerun_after_an_interruption_finishes_with_the_same_restore_time(self):
        accounts = [self.add(revoked=0, mcp=0) for _ in range(4)]
        _, preview, _ = self.run_tool(args())
        from botocore.exceptions import ClientError

        def fail_third(wrapper, count, kw):
            if count == 3:
                raise ClientError({"Error": {"Code": "ProvisionedThroughputExceededException"}}, "UpdateItem")

        code, lines, _ = self.run_tool(args(execute=True, confirm=preview[0]["confirm"], ledger=str(self.ledger)),
                                       lambda c: Client(c, on_update=fail_third))
        self.assertEqual(code, restore.FAILED, lines)
        self.assertIn("restore_markers_interrupted", self.ledger_steps())
        _, again, _ = self.run_tool(args())
        self.assertEqual(again[0]["to_update"], 2)  # 앞의 둘은 이미 올라갔다
        code, lines, out = self.run_tool(args(execute=True, confirm=again[0]["confirm"], ledger=str(self.ledger)))
        self.assertEqual(code, restore.OK, lines)
        self.assertIn("완료", out)
        for account in accounts:
            self.assertEqual(int(self.row(account)["revokedAfter"]["N"]), NOW + SKEW)

    # 8. 동시 변경: 조건이 어긋나면 그 행을 다시 읽고, 이미 높으면 건너뛴다. 계속 어긋나면 멈춘다
    def test_concurrent_change_is_reread_and_never_overwrites_a_newer_value(self):
        account = self.add(revoked=0, mcp=0)
        _, preview, _ = self.run_tool(args())
        raised_by_other = NOW + 900

        def bump_once(wrapper, count, kw):
            if count == 1:
                wrapper.real.update_item(TableName=RESTORED, Key={"accountId": {"S": account}},
                                         UpdateExpression="SET revokedAfter = :v", ExpressionAttributeValues={":v": {"N": str(raised_by_other)}})

        code, lines, _ = self.run_tool(args(execute=True, confirm=preview[0]["confirm"], ledger=str(self.ledger)),
                                       lambda c: Client(c, on_update=bump_once))
        self.assertEqual(code, restore.OK, lines)
        self.assertEqual(int(self.row(account)["revokedAfter"]["N"]), raised_by_other)  # 더 큰 값을 덮지 않았다

    def test_row_that_keeps_changing_stops_the_run(self):
        account = self.add(revoked=0, mcp=0)
        _, preview, _ = self.run_tool(args())

        def always_bump(wrapper, count, kw):
            # 쓰기 직전마다 다른 쪽이 값을 바꾼다. 바뀐 값은 목표보다 작아서 건너뛰기로 끝나지 않는다.
            wrapper.real.update_item(TableName=RESTORED, Key={"accountId": {"S": account}},
                                     UpdateExpression="SET mcpRevokedAfter = :v", ExpressionAttributeValues={":v": {"N": str(count)}})

        code, lines, _ = self.run_tool(args(execute=True, confirm=preview[0]["confirm"], ledger=str(self.ledger)),
                                       lambda c: Client(c, on_update=always_bump))
        self.assertEqual((code, lines[0]["stopped"]), (restore.CHANGED, "ROW_CHANGED_DURING_RESTORE"), lines)
        self.assertNotIn("restore_markers_verified", self.ledger_steps())

    # 9. 마지막 재확인에서 낮은 행이 남으면 실패하고 완료를 출력하지 않는다
    def test_final_recheck_that_finds_a_low_row_fails_without_done(self):
        account = self.add(revoked=0, mcp=0)
        _, preview, _ = self.run_tool(args())

        def silent(target, acc, old, goal):
            return None  # 쓰기를 하지 않은 것처럼 끝낸다

        with mock.patch.object(restore, "raise_row", silent):
            code, lines, out = self.run_tool(args(execute=True, confirm=preview[0]["confirm"], ledger=str(self.ledger)))
        self.assertEqual((code, lines[-1]["stopped"]), (restore.LEFTOVER, "RESTORE_VERIFY_FAILED"), lines)
        self.assertNotIn("완료", out)
        self.assertIn("restore_markers_verify_failed", self.ledger_steps())

    # 10. 알 수 없는 행과 상태 행이 없는 계정은 쓰기 전에 멈추고 완료로 보지 않는다
    def test_odd_rows_and_missing_status_rows_stop_before_any_write(self):
        self.add(revoked=0, mcp=0)
        self.real.put_item(TableName=RESTORED, Item={"accountId": {"S": "not-a-uuid"}, "accountStatus": {"S": "ACTIVE"},
                                                     "version": {"N": "1"}})
        before = self.dump()
        code, lines, out = self.run_tool(args(execute=True, confirm="x", ledger=str(self.ledger)))
        self.assertEqual((code, lines[0]["stopped"]), (restore.REFUSED, "UNKNOWN_ROWS_FOUND"), lines)
        self.assertEqual(self.dump(), before)
        self.assertNotIn("완료", out)

    def test_profile_without_status_row_is_counted_and_blocks(self):
        self.add(revoked=0, mcp=0)  # 정상 계정 한 개. 표가 비어 있다는 이유로 멈추지 않게 한다
        account = self.add(revoked=0, mcp=0, profile=False)
        self.real.put_item(TableName=RESTORED_IDENTITY, Item={"pk": {"S": "ACCT#" + account}, "sk": {"S": "PROFILE"}})
        self.real.delete_item(TableName=RESTORED, Key={"accountId": {"S": account}})
        self.real.put_item(TableName=RESTORED_IDENTITY, Item={"pk": {"S": "ACCT#" + str(uuid.uuid4())}, "sk": {"S": "PROFILE"}})
        code, lines, _ = self.run_tool(args())
        self.assertEqual((code, lines[0]["stopped"]), (restore.REFUSED, "STATUS_ROW_MISSING_ACCOUNTS"), lines)

    def test_row_with_only_one_marker_gets_the_other_one_and_is_counted(self):
        account = self.add(revoked=NOW + 300, mcp=None)
        _, preview, _ = self.run_tool(args())
        self.assertEqual(preview[0]["one_marker_only"], 1)
        self.assertEqual(self.run_tool(args(execute=True, confirm=preview[0]["confirm"], ledger=str(self.ledger)))[0], restore.OK)
        row = self.row(account)
        self.assertEqual((int(row["revokedAfter"]["N"]), int(row["mcpRevokedAfter"]["N"])), (NOW + 300, NOW + SKEW))

    # 11. 출력과 대장에 계정 번호, 이메일, AWS 계정 번호가 없다
    def test_output_and_ledger_have_no_account_number_or_email(self):
        accounts = [self.add(revoked=0, mcp=0) for _ in range(2)]
        _, preview, out1 = self.run_tool(args())
        _, _, out2 = self.run_tool(args(execute=True, confirm=preview[0]["confirm"], ledger=str(self.ledger)))
        text = out1 + out2 + self.ledger.read_text()
        for account in accounts:
            self.assertNotIn(account, text)
        self.assertNotIn("@example.test", text)

    # 12. 복원 흉내: 폐기 전 행으로 되돌린 뒤 실행하면 폐기 시각이 옛 토큰 발급 시각보다 뒤다
    def test_restore_simulation_puts_every_old_token_after_the_revocation_mark(self):
        withdrawn_at = NOW - 40 * 86400
        account = self.add(revoked=0, mcp=0, state="ACTIVE")
        old_token_issued = NOW - 30 * 86400  # 복원 이전에 발급된 토큰
        self.real.update_item(TableName=RESTORED, Key={"accountId": {"S": account}},
                              UpdateExpression="SET revokedAfter = :a, mcpRevokedAfter = :a",
                              ExpressionAttributeValues={":a": {"N": str(withdrawn_at)}})  # 옛 폐기 기록
        restored_at = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(NOW))
        _, preview, _ = self.run_tool(args(restored_at=restored_at))
        self.assertEqual(self.run_tool(args(execute=True, confirm=preview[0]["confirm"], ledger=str(self.ledger),
                                            restored_at=restored_at))[0], restore.OK)
        row = self.row(account)
        for name in ("revokedAfter", "mcpRevokedAfter"):
            self.assertGreater(int(row[name]["N"]), old_token_issued)


MARKERS_FOR_TEST = ("revokedAfter", "mcpRevokedAfter")
ACCOUNT = "123456789012"
SRC_STATUS, SRC_IDENTITY = "prod-account-status", "prod-identity"
SERVING = {"aws-account-id": ACCOUNT, "region": erase.REGION, "identity-table": SRC_IDENTITY,
           "account-status-table": SRC_STATUS, "handoff-table": "prod-handoff"}
ASSUMED = "arn:aws:sts::123456789012:assumed-role/OpsRole/session"


def now_text(seconds=NOW):
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(seconds))


def restored_table(source, created=NOW - 3600, status="ACTIVE", in_progress=False, summary=True):
    """DescribeTable 응답의 Table 모양. 복원 진행 여부는 RestoreSummary 안에 둔다(botocore 모델과 같다, 아래 Stubber 시험 참고)."""
    stamp = datetime.datetime.fromtimestamp(created, tz=datetime.timezone.utc)
    table = {"TableStatus": status, "CreationDateTime": stamp}
    if summary:
        table["RestoreSummary"] = {"SourceTableArn": f"arn:aws:dynamodb:{erase.REGION}:{ACCOUNT}:table/{source}",
                                   "RestoreDateTime": stamp}
        if in_progress is not None:
            table["RestoreSummary"]["RestoreInProgress"] = in_progress
    return table


class FakeAws:
    """AWS 경로를 흉내 낸다. STS·SSM·DescribeTable만 가짜이고, 행 읽기와 쓰기는 DynamoDB Local로 간다."""

    def __init__(self, real, tables=None, ssm=None, caller=ACCOUNT):
        self.real, self.tables, self.caller = real, dict(tables or {}), caller
        self.ssm = dict(SERVING, **(ssm or {}))

    def client(self, service, **_options):
        if service == "sts":
            return _Sts(self)
        if service == "ssm":
            return _Ssm(self)
        return _Ddb(self)


class _Sts:
    def __init__(self, aws):
        self.aws = aws

    def get_caller_identity(self):
        return {"Account": self.aws.caller, "Arn": ASSUMED}


class _Ssm:
    def __init__(self, aws):
        self.aws = aws

    def get_parameter(self, Name, WithDecryption):
        value = self.aws.ssm[Name[len(erase.SSM_PREFIX):]]
        if isinstance(value, Exception):
            raise value
        return {"Parameter": {"Value": value}}


class _Ddb:
    def __init__(self, aws):
        self.aws, self.exceptions = aws, aws.real.exceptions

    def describe_table(self, TableName):
        value = self.aws.tables.get(TableName)
        if value is None:
            raise ClientError({"Error": {"Code": "ResourceNotFoundException"}}, "DescribeTable")
        if isinstance(value, Exception):
            raise value
        return {"Table": value}

    def __getattr__(self, name):
        return getattr(self.aws.real, name)


def good_tables(**changes):
    tables = {RESTORED: restored_table(SRC_STATUS), RESTORED_IDENTITY: restored_table(SRC_IDENTITY)}
    tables.update(changes)
    return tables


class AwsPathTest(unittest.TestCase):
    setUpClass = classmethod(RestoreTest.setUpClass.__func__)
    setUp = RestoreTest.setUp
    add = RestoreTest.add
    row = RestoreTest.row
    dump = RestoreTest.dump
    ledger_steps = RestoreTest.ledger_steps

    def aws_args(self, *extra, restored_at=None, table=RESTORED, identity=RESTORED_IDENTITY, execute=False,
                 confirm=None, skew=None):
        base = ["--region", erase.REGION, "--restored-status-table", table, "--restored-identity-table", identity,
                "--restored-at", restored_at if restored_at is not None else now_text(), "--aws-account-id", ACCOUNT]
        if skew is not None:
            base += ["--skew-seconds", str(skew)]
        if execute:
            base += ["--execute", "--ticket", TICKET, "--approval", APPROVAL, "--ledger", str(self.ledger)]
        if confirm is not None:
            base += ["--confirm", confirm]
        return base + list(extra)

    def run_aws(self, argv, aws):
        out = io.StringIO()
        with mock.patch.object(erase.boto3, "client", aws.client), \
                mock.patch.object(restore, "time", mock.Mock(time=lambda: NOW)), contextlib.redirect_stdout(out):
            code = restore.main(argv)
        return code, [json.loads(line) for line in out.getvalue().splitlines() if line.startswith("{")], out.getvalue()

    def refused(self, aws, code_name, argv=None):
        code, lines, _ = self.run_aws(argv or self.aws_args(), aws)
        expected = {"AWS_ERROR": restore.FAILED, "TABLE_NAME_INVALID": restore.USAGE, "SKEW_OUT_OF_RANGE": restore.USAGE}.get(code_name, restore.REFUSED)
        self.assertEqual((code, lines[0].get("stopped")), (expected, code_name), lines)
        return lines

    def test_good_aws_run_writes_and_ledger_has_table_and_goal_but_no_account_numbers(self):
        account = self.add(revoked=0, mcp=0)
        aws = FakeAws(self.real, good_tables())
        _, preview, _ = self.run_aws(self.aws_args(), aws)
        self.assertIn("복원 완료 시각이 아니다", preview[0]["note"])  # 미리보기에 생성 시각과 안내가 나온다
        self.assertEqual(preview[0]["status_table_created_at"], now_text(NOW - 3600))
        code, lines, out = self.run_aws(self.aws_args(execute=True, confirm=preview[0]["confirm"]), aws)
        self.assertEqual(code, restore.OK, lines)
        self.assertIn("완료", out)
        self.assertEqual(int(self.row(account)["revokedAfter"]["N"]), NOW + 10)
        meta = [json.loads(l) for l in self.ledger.read_text().splitlines() if '"restore_markers_started"' in l][0]
        self.assertEqual((meta["counts"]["table"], meta["counts"]["goal"], meta["counts"]["restore_tool_version"]),
                         (RESTORED, NOW + 10, restore.TOOL_VERSION))
        self.assertNotIn(account, out + self.ledger.read_text())

    def test_arn_or_bad_name_is_refused(self):
        self.refused(FakeAws(self.real, good_tables()), "TABLE_NAME_INVALID",
                     self.aws_args(table="arn:aws:dynamodb:ap-northeast-2:123456789012:table/x"))
        self.refused(FakeAws(self.real, good_tables()), "TABLE_NAME_INVALID", self.aws_args(table="bad name"))

    def test_other_account_is_refused(self):
        self.refused(FakeAws(self.real, good_tables(), caller="999999999999"), "AWS_ACCOUNT_MISMATCH")

    def test_ssm_failure_is_reported_without_a_write(self):
        before = self.dump()
        aws = FakeAws(self.real, good_tables(), ssm={"identity-table": ClientError({"Error": {"Code": "AccessDenied"}}, "GetParameter")})
        code, lines, _ = self.run_aws(self.aws_args(), aws)
        self.assertEqual((code, lines[0]["stopped"]), (restore.FAILED, "AWS_ERROR"), lines)
        self.assertEqual(self.dump(), before)

    def test_blank_or_newline_ssm_value_is_refused(self):
        for value in ("", "prod-account-status\n", " prod-account-status"):
            with self.subTest(value=value):
                self.refused(FakeAws(self.real, good_tables(), ssm={"account-status-table": value}), "TRUSTED_TARGET_INVALID")

    def test_missing_restore_information_is_refused(self):
        self.refused(FakeAws(self.real, {RESTORED_IDENTITY: restored_table(SRC_IDENTITY)}), "RESTORED_TABLE_UNKNOWN")
        cases = (("not active", {"status": "UPDATING"}, "RESTORED_TABLE_NOT_ACTIVE"),
                 ("restore in progress", {"in_progress": True}, "RESTORE_IN_PROGRESS_OR_UNKNOWN"),
                 ("progress value missing", {"in_progress": None}, "RESTORE_IN_PROGRESS_OR_UNKNOWN"),
                 ("not a restore", {"summary": False}, "RESTORED_TABLE_NOT_A_RESTORE"))
        for name, changes, code in cases:
            with self.subTest(name):
                tables = good_tables(**{RESTORED: restored_table(SRC_STATUS, **changes)})
                self.refused(FakeAws(self.real, tables), code)

    def test_restore_in_progress_at_the_top_level_is_not_read(self):
        """옛 위치(최상위 Table)에만 있는 값은 복원 진행 여부로 쓰지 않는다. 실제 응답에는 그 위치에 값이 없다."""
        table = restored_table(SRC_STATUS)
        table.pop("RestoreSummary")
        table["RestoreInProgress"] = False
        table["RestoreSummary"] = {"SourceTableArn": f"arn:aws:dynamodb:{erase.REGION}:{ACCOUNT}:table/{SRC_STATUS}"}
        self.refused(FakeAws(self.real, good_tables(**{RESTORED: table})), "RESTORE_IN_PROGRESS_OR_UNKNOWN")

    def test_source_table_must_be_the_one_ssm_points_to(self):
        other = good_tables(**{RESTORED: restored_table("prod-some-other")})
        self.refused(FakeAws(self.real, other), "RESTORE_SOURCE_MISMATCH")

    def test_after_ssm_is_switched_to_the_new_table_the_tool_refuses(self):
        switched = FakeAws(self.real, good_tables(), ssm={"account-status-table": RESTORED})
        self.refused(switched, "RESTORED_TABLE_IS_SERVING")
        moved = FakeAws(self.real, good_tables(), ssm={"account-status-table": "prod-account-status-new"})
        self.refused(moved, "RESTORE_SOURCE_MISMATCH")

    def test_restored_at_before_the_table_existed_is_refused(self):
        self.refused(FakeAws(self.real, good_tables()), "RESTORED_AT_BEFORE_TABLE_CREATED",
                     self.aws_args(restored_at=now_text(NOW - 7200)))

    def test_empty_restored_table_is_refused(self):
        aws = FakeAws(self.real, good_tables())
        self.refused(aws, "RESTORED_TABLE_EMPTY")  # 행이 없는 표

    def test_skew_must_be_between_ten_and_thirty(self):
        for bad in (9, 31):
            with self.subTest(bad):
                self.refused(FakeAws(self.real, good_tables()), "SKEW_OUT_OF_RANGE", self.aws_args(skew=bad))
        self.assertEqual(restore.CLOCK_SKEW_SECONDS, 10)


class ShapeTest(unittest.TestCase):
    """DescribeTable 가짜 응답이 botocore 서비스 모델에 맞는지 Stubber로 검사한다. 모양을 추측하지 않는다."""

    def setUp(self):
        from botocore.stub import Stubber
        self.client = erase.boto3.client("dynamodb", region_name=erase.REGION, aws_access_key_id="x",
                                         aws_secret_access_key="x")
        self.stub = Stubber(self.client)
        self.stub.activate()
        self.addCleanup(self.stub.deactivate)

    def response(self, **summary_changes):
        stamp = datetime.datetime.fromtimestamp(NOW - 3600, tz=datetime.timezone.utc)
        summary = {"SourceTableArn": f"arn:aws:dynamodb:{erase.REGION}:{ACCOUNT}:table/{SRC_STATUS}",
                   "RestoreDateTime": stamp, "RestoreInProgress": False}
        summary.update(summary_changes)
        table = {"TableName": RESTORED, "TableStatus": "ACTIVE", "CreationDateTime": stamp, "RestoreSummary": summary}
        return {"Table": table}

    def test_correct_shape_is_accepted_by_the_model_and_read(self):
        self.stub.add_response("describe_table", self.response(), {"TableName": RESTORED})
        created = restore.check_restored_table(self.client, RESTORED, SRC_STATUS, ACCOUNT)
        self.assertEqual(created, NOW - 3600)
        self.stub.assert_no_pending_responses()

    def test_restore_in_progress_inside_summary_is_read_from_the_right_place(self):
        self.stub.add_response("describe_table", self.response(RestoreInProgress=True), {"TableName": RESTORED})
        with self.assertRaises(erase.Stop) as caught:
            restore.check_restored_table(self.client, RESTORED, SRC_STATUS, ACCOUNT)
        self.assertEqual(caught.exception.code, "RESTORE_IN_PROGRESS_OR_UNKNOWN")

    def test_old_top_level_position_does_not_fit_the_model(self):
        """옛 위치(최상위 Table.RestoreInProgress)는 botocore 모델에 없는 필드라 검사가 실패한다."""
        response = self.response()
        response["Table"].pop("RestoreSummary")
        response["Table"]["RestoreInProgress"] = False
        response["Table"]["RestoreSummary"] = {"SourceTableArn": "x", "RestoreDateTime": NOW}
        with self.assertRaisesRegex(Exception, "RestoreInProgress"):
            self.stub.add_response("describe_table", response, {"TableName": RESTORED})


if __name__ == "__main__":
    if not ENDPOINT:
        sys.exit("DYNAMODB_LOCAL_ENDPOINT가 필요하다. 시험은 DynamoDB Local에만 연결한다.")
    unittest.main()
