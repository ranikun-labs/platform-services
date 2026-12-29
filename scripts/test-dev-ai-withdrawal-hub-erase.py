#!/usr/bin/env python3
"""dev_ai_withdrawal_hub_erase.py 시험 (RPL-633). AWS는 호출하지 않는다.

LocalPathTests만 DynamoDB Local에서 실제 지우기 함수를 쓰고, 나머지는 지우기 함수를 모두 가짜로 바꾼다.
실행: python3 scripts/test-dev-ai-withdrawal-hub-erase.py (DYNAMODB_LOCAL_ENDPOINT가 없으면 LocalPathTests는 건너뜀으로 표시된다)
CI에서는 DynamoDB Local이 있는 test-dev-ai-account-erasure.py 실행이 LocalPathTests를 함께 돌린다.
시험하는 것: 쓰기 스위치(없음·오타·이벤트 입력), ACTIVE 보호, 확인 뒤 상태 변경, 조회 실패, 계정 하나의 실패가
다른 계정을 막지 않음, 기한 순서, 시간 부족 중단, 120시간 초과 계정, 설정 거부, 다른 표 쓰기 없음, 로그에 계정 번호·제목·본문 없음.
"""
import contextlib
import hashlib
import io
import json
import os
import re
import sys
import time
import unittest
from pathlib import Path
from unittest import mock

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import boto3  # noqa: E402
from botocore.config import Config  # noqa: E402
from botocore.exceptions import ClientError  # noqa: E402
import dev_ai_account_erasure as erase  # noqa: E402
import dev_ai_withdrawal_deadline_check as check  # noqa: E402
import dev_ai_withdrawal_hub_erase as hub_erase  # noqa: E402

ENDPOINT = os.environ.get("DYNAMODB_LOCAL_ENDPOINT", "")
STATUS_TABLE, HUB_TABLE = erase.LOCAL_TABLES["status"], erase.LOCAL_DOCUMENT_HUB
HOUR = 3600
NOW = 1_800_000_000.0
A, B, C = "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222", "33333333-3333-4333-8333-333333333333"
TITLE = "비밀 제목 문구"
BODY = "비밀 본문 문구"


def status(account, withdrawn_at, state="WITHDRAWN"):
    return {"state": state, "version": "3", "revoked": True, "withdrawn_at": withdrawn_at,
            "markers": (-1, -1), "access_history": False}


def hub(usage="CLOSED", rows=0, unknown=0):
    found = erase.DocumentHub()
    found.usage_status = usage
    found.unknown = unknown
    found.rows = [("DOC", {"pk": "ACCT#x", "sk": "DOC#d"}) for _ in range(rows)]
    return found


def fake_client():
    """쓰기 호출을 받으면 실패하는 클라이언트. 허브 표 기술만 돌려준다."""
    client = mock.MagicMock(name="client")
    client.describe_table.return_value = {"Table": {}}
    for name in ("put_item", "update_item", "batch_write_item", "create_table", "delete_table"):
        getattr(client, name).side_effect = AssertionError("다른 쓰기 호출은 없어야 한다: " + name)
    return client


def config(**overrides):
    base = {"start": 24 * HOUR, "deadline": 120 * HOUR, "cap": 10}
    base.update(overrides)
    return base


class Base(unittest.TestCase):
    def setUp(self):
        self.patches = {
            "scan": mock.patch.object(check, "scan_status"),
            "shape": mock.patch.object(check, "hub_shape_matches", return_value=True),
            "read_status": mock.patch.object(erase, "read_status"),
            "read_hub": mock.patch.object(erase, "read_document_hub"),
            "close": mock.patch.object(erase, "close_document_hub"),
            "erase": mock.patch.object(erase, "erase_document_hub", return_value=({}, None)),
            "transact": mock.patch.object(erase, "transact"),
        }
        self.m = {name: patcher.start() for name, patcher in self.patches.items()}
        for patcher in self.patches.values():
            self.addCleanup(patcher.stop)

    def accounts(self, rows):
        self.m["scan"].return_value = (len(rows), rows, 0)

    def states(self, mapping):
        """계정별 상태를 돌려준다. 값이 None이면 상태 행이 없다."""
        def read(target, account):
            return mapping.get(account)
        self.m["read_status"].side_effect = read

    def flow(self, fails=(), calls=None):
        """문서 허브 흐름: 지우기 전에는 열린 문서가 1건, 지운 뒤에는 0건. fails에 든 계정은 지우기가 실패한다."""
        erased = set()
        fails = set(fails)

        def read(target, account):
            return hub(usage="CLOSED", rows=0) if account in erased else hub(usage="OPEN", rows=1)

        def do_erase(target, account, *args, **kwargs):
            if calls is not None:
                calls.append(account)
            if account in fails:
                return {}, RuntimeError("지우기 실패")
            erased.add(account)
            return {}, None
        self.m["read_hub"].side_effect = read
        self.m["erase"].side_effect = do_erase
        return fails

    def run_once(self, rows, execute=True, cfg=None, remaining_ms=None, client=None):
        client = client or fake_client()
        self.accounts(rows)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            result = hub_erase.run(client, "status-t", "hub-t", cfg or config(), execute, now=NOW,
                                   remaining_ms=remaining_ms)
        return result, out.getvalue()

    def run_with_clock(self, left, takes, fails=()):
        """기한까지 left초 남은 계정 하나를 takes초 걸려 처리한다. 실제 진입점을 부르고 (실패 여부, 요약, 지표)를 돌려준다."""
        clock, withdrawn_at = [NOW], int(NOW) - 120 * HOUR + left
        self.states({A: status(A, withdrawn_at)})
        self.accounts([(A, withdrawn_at)])
        self.flow(fails=fails)
        erase_rows = self.m["erase"].side_effect

        def slow(*args, **kwargs):
            clock[0] += takes
            return erase_rows(*args, **kwargs)
        self.m["erase"].side_effect = slow
        env = {hub_erase.ENABLE_ENV: "EXECUTE_V1", "DEV_AI_ACCOUNT_STATUS_TABLE": STATUS_TABLE,
               "DEV_AI_DOCUMENT_HUB_TABLE": HUB_TABLE}
        out, failed = io.StringIO(), False
        with mock.patch.dict("os.environ", env, clear=True), contextlib.redirect_stdout(out), \
                mock.patch.object(hub_erase.time, "time", side_effect=lambda: clock[0]):
            try:
                hub_erase.handler({}, None, client=fake_client(), local=True)
            except RuntimeError:
                failed = True
        self.assertNotIn(A, out.getvalue())
        summary, metrics = (json.loads(line) for line in out.getvalue().splitlines())
        return failed, summary, metrics


class SwitchTests(Base):
    def call_handler(self, value):
        """스위치 값만 바꿔 실제 진입점을 부른다. 반환: 처리기의 결과."""
        env = {"DEV_AI_ACCOUNT_STATUS_TABLE": STATUS_TABLE, "DEV_AI_DOCUMENT_HUB_TABLE": HUB_TABLE}
        if value is not None:
            env[hub_erase.ENABLE_ENV] = value
        self.states({A: status(A, NOW - 30 * HOUR)})
        self.flow()
        self.accounts([(A, NOW - 30 * HOUR)])
        with mock.patch.dict("os.environ", env, clear=True), mock.patch.object(hub_erase.time, "time", return_value=NOW), \
                contextlib.redirect_stdout(io.StringIO()):
            return hub_erase.handler({}, None, client=fake_client(), local=True)

    def test_switch_absent_typo_or_event_never_writes(self):
        for value in (None, "", "execute_v1", "EXECUTE_V1 ", "EXECUTE_V2", "true"):
            with self.subTest(value=value):
                result = self.call_handler(value)
                self.assertEqual((result["mode"], result["attempts"], result["completed"]), ("PREVIEW", 1, 0))
                for name in ("close", "erase", "transact"):
                    self.m[name].assert_not_called()

    def test_exact_switch_value_erases(self):
        result = self.call_handler("EXECUTE_V1")
        self.assertEqual((result["mode"], result["completed"]), ("EXECUTE", 1))
        self.m["close"].assert_called_once()
        self.m["erase"].assert_called_once()

    def test_handler_ignores_event_and_cannot_enable_writes(self):
        self.states({A: status(A, NOW - 30 * HOUR)})
        self.flow()
        self.accounts([(A, NOW - 30 * HOUR)])
        env = {hub_erase.ENABLE_ENV: "EXECUTE_V1", hub_erase.START_ENV: "24", hub_erase.DEADLINE_ENV: "120",
               hub_erase.CAP_ENV: "10", "DEV_AI_ACCOUNT_STATUS_TABLE": erase.LOCAL_TABLES["status"],
               "DEV_AI_DOCUMENT_HUB_TABLE": erase.LOCAL_DOCUMENT_HUB}
        event = {"execute": True, hub_erase.ENABLE_ENV: "EXECUTE_V1"}  # 이벤트 입력은 쓰기를 켜지 못한다
        with mock.patch.dict("os.environ", {k: v for k, v in env.items() if k != hub_erase.ENABLE_ENV}, clear=True), \
                mock.patch.object(hub_erase.time, "time", return_value=NOW):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                result = hub_erase.handler(event, None, client=fake_client(), local=True)
        self.assertEqual(result["mode"], "PREVIEW")
        self.m["close"].assert_not_called()
        self.m["erase"].assert_not_called()
        self.assertNotIn(A, out.getvalue())


class ProtectionTests(Base):
    def test_active_account_is_never_erased(self):
        self.states({A: status(A, NOW - 30 * HOUR, state="ACTIVE")})
        result, _ = self.run_once([(A, NOW - 30 * HOUR)])
        self.assertEqual(result["completed"], 0)
        self.m["close"].assert_not_called()
        self.m["erase"].assert_not_called()

    def test_missing_status_row_is_not_erased(self):
        self.states({})
        result, _ = self.run_once([(A, NOW - 30 * HOUR)])
        self.m["erase"].assert_not_called()
        self.assertEqual(result["attempts"], 1)

    def test_state_changed_after_check_stops_before_delete(self):
        first = status(A, NOW - 30 * HOUR)
        changed = status(A, NOW - 30 * HOUR, state="ACTIVE")
        self.m["read_status"].side_effect = [first, changed]
        self.m["read_hub"].return_value = hub(usage="OPEN", rows=0)
        result, _ = self.run_once([(A, NOW - 30 * HOUR)])
        self.m["erase"].assert_not_called()
        self.assertEqual((result["failed"], result["completed"]), (1, 0))

    def test_read_failure_is_failed_not_zero(self):
        self.states({A: status(A, NOW - 30 * HOUR)})
        self.m["read_hub"].side_effect = RuntimeError("조회 실패 원문")
        result, out = self.run_once([(A, NOW - 30 * HOUR)])
        self.assertEqual(result["failed"], 1)
        self.assertEqual(result["completed"], 0)
        self.assertNotIn("조회 실패 원문", out)
        self.m["erase"].assert_not_called()

    def test_unknown_rows_are_unreadable_and_not_deleted(self):
        self.states({A: status(A, NOW - 30 * HOUR)})
        self.m["read_hub"].return_value = hub(unknown=1)
        result, _ = self.run_once([(A, NOW - 30 * HOUR)])
        self.assertEqual(result["unreadable"], 1)
        self.m["erase"].assert_not_called()


class IsolationTests(Base):
    def test_one_failing_account_does_not_block_others(self):
        rows = [(A, NOW - 60 * HOUR), (B, NOW - 50 * HOUR), (C, NOW - 40 * HOUR)]
        self.states({x: status(x, w) for x, w in rows})
        self.flow(fails={A})
        result, _ = self.run_once(rows)
        self.assertEqual(result["failed"], 1)
        self.assertEqual(result["completed"], 2)
        self.assertEqual(self.m["erase"].call_count, 3)

    def test_resume_after_mid_run_failure_uses_fresh_state(self):
        rows = [(A, NOW - 30 * HOUR)]
        self.states({A: status(A, NOW - 30 * HOUR)})
        fails = self.flow(fails={A})
        first, _ = self.run_once(rows)
        fails.clear()  # 다음 실행에서는 지우기가 성공한다
        second, _ = self.run_once(rows)
        self.assertEqual(first["failed"], 1)
        self.assertEqual(second["completed"], 1)


class StoppedAccountTests(Base):
    """지우지 않고 멈춘 계정: 매일 확인하고 실패로 센다. 다른 계정은 계속 지운다."""

    def handle(self, rows):
        """실제 진입점으로 쓰기를 켜고 실행한다. 반환: (예외 이름 또는 None, 지표)."""
        self.accounts(rows)
        env = {hub_erase.ENABLE_ENV: hub_erase.ENABLE_VALUE, "DEV_AI_ACCOUNT_STATUS_TABLE": erase.LOCAL_TABLES["status"],
               "DEV_AI_DOCUMENT_HUB_TABLE": erase.LOCAL_DOCUMENT_HUB}
        out, stopped = io.StringIO(), None
        with mock.patch.dict("os.environ", env, clear=True), mock.patch.object(hub_erase.time, "time", return_value=NOW), \
                contextlib.redirect_stdout(out):
            try:
                hub_erase.handler({}, None, client=fake_client(), local=True)
            except RuntimeError as error:
                stopped = str(error)
        self.assertNotIn(A, out.getvalue())
        return stopped, json.loads(out.getvalue().splitlines()[-1])

    def test_unknown_rows_past_deadline_fail_every_day_while_others_finish(self):
        rows = [(A, NOW - 130 * HOUR), (B, NOW - 50 * HOUR), (C, NOW - 40 * HOUR)]
        self.states({x: status(x, w) for x, w in rows})
        calls = []
        self.flow(calls=calls)
        normal = self.m["read_hub"].side_effect
        self.m["read_hub"].side_effect = lambda target, account: \
            hub(usage="OPEN", rows=1, unknown=1) if account == A else normal(target, account)
        for _ in range(3):  # 실패가 이어져도 다음 실행이 같은 확인을 다시 한다
            stopped, metrics = self.handle(rows)
            self.assertEqual(stopped, "WITHDRAWAL_HUB_ERASE_NEEDS_ATTENTION")
            self.assertEqual({name: metrics["WithdrawalHubErase" + name] for name in
                              ("Failed", "DeadlineExceeded", "Completed", "Unreadable", "Backlog")},
                             {"Failed": 1, "DeadlineExceeded": 1, "Completed": 2, "Unreadable": 1, "Backlog": 1})
        self.assertEqual(calls, [B, C], "멈춘 계정은 지우지 않고, 다른 계정은 한 번에 끝난다")
        self.assertNotIn(A, [call.args[1] for call in self.m["close"].call_args_list])

    def test_status_mismatch_past_deadline_is_failed_and_exceeded(self):
        rows = [(A, NOW - 130 * HOUR), (B, NOW - 50 * HOUR)]
        self.states({A: status(A, NOW - 130 * HOUR, state="ACTIVE"), B: status(B, NOW - 50 * HOUR)})
        calls = []
        self.flow(calls=calls)
        stopped, metrics = self.handle(rows)
        self.assertIsNotNone(stopped)
        self.assertEqual((metrics["WithdrawalHubEraseFailed"], metrics["WithdrawalHubEraseDeadlineExceeded"],
                          metrics["WithdrawalHubEraseCompleted"]), (1, 1, 1))
        self.assertEqual(calls, [B])

    def test_account_without_a_readable_withdrawal_time_is_failed(self):
        self.states({B: status(B, NOW - 50 * HOUR)})
        self.flow()
        stopped, metrics = self.handle([(A, None), (B, NOW - 50 * HOUR)])
        self.assertIsNotNone(stopped)
        self.assertEqual((metrics["WithdrawalHubEraseFailed"], metrics["WithdrawalHubEraseCompleted"]), (1, 1))

    def test_finished_and_stopped_accounts_do_not_use_up_the_batch(self):
        """이미 끝난 계정, 모르는 행이 있는 계정, 지우기에 실패한 계정이 앞에 있어도 뒤의 계정을 지운다."""
        broken = "44444444-4444-4444-8444-444444444444"
        rows = [(A, NOW - 90 * HOUR), (B, NOW - 80 * HOUR), (broken, NOW - 70 * HOUR), (C, NOW - 60 * HOUR)]
        self.states({x: status(x, w) for x, w in rows})
        self.flow(fails={broken})
        normal = self.m["read_hub"].side_effect
        special = {A: hub(usage="CLOSED", rows=0), B: hub(usage="OPEN", unknown=1)}
        self.m["read_hub"].side_effect = lambda target, account: special.get(account) or normal(target, account)
        result, _ = self.run_once(rows, cfg=config(cap=1))
        self.assertEqual((result["completed"], result["failed"], result["backlog"], result["result"]), (2, 2, 2, "COMPLETE"))

    def test_command_line_exit_code_is_a_failure_too(self):
        counts = {**hub_erase.empty_counts(), "result": "COMPLETE", "failed": 1}
        with mock.patch.object(hub_erase, "dynamo_client"), mock.patch.object(hub_erase, "ssm_client"), \
                mock.patch.object(hub_erase, "run_from_environment", return_value=counts), \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(hub_erase.main([]), 11)


class OrderingAndLimitTests(Base):
    def test_deadline_nearest_first(self):
        rows = [(B, NOW - 30 * HOUR), (A, NOW - 80 * HOUR), (C, NOW - 50 * HOUR)]
        self.states({x: status(x, w) for x, w in rows})
        order = []
        self.flow(calls=order)
        self.run_once(rows)
        self.assertEqual(order, [A, C, B])

    def test_cap_leaves_backlog_and_reports_it(self):
        rows = [(x, NOW - 30 * HOUR) for x in (A, B, C)]
        self.states({x: status(x, w) for x, w in rows})
        self.flow()
        result, _ = self.run_once(rows, cfg=config(cap=2))
        self.assertEqual(result["attempts"], 2)
        self.assertEqual(result["backlog"], 1)
        self.assertEqual(result["result"], "CAP_REACHED")

    def test_time_shortfall_starts_no_new_account(self):
        rows = [(A, NOW - 30 * HOUR)]
        self.states({A: status(A, NOW - 30 * HOUR)})
        result, _ = self.run_once(rows, remaining_ms=lambda: 1000)
        self.assertEqual(result["result"], "TIME_SHORT")
        self.assertEqual(result["attempts"], 0)
        self.assertEqual(result["backlog"], 1)
        self.m["erase"].assert_not_called()

    def test_no_attempt_for_lack_of_time_is_a_failure_only_when_accounts_are_due(self):
        """대상이 있는데 한 계정도 시도하지 못하면 실패다. 대상이 없거나 하나라도 끝냈으면 실패가 아니다."""
        rows = [(A, NOW - 30 * HOUR), (B, NOW - 28 * HOUR)]
        env = {hub_erase.ENABLE_ENV: "EXECUTE_V1", "DEV_AI_ACCOUNT_STATUS_TABLE": STATUS_TABLE,
               "DEV_AI_DOCUMENT_HUB_TABLE": HUB_TABLE}
        for accounts, budget, fails in ((rows, [1000], True), (rows, [10 ** 9, 1000], False),
                                        ([(C, NOW - 3 * HOUR)], [1000], False)):
            with self.subTest(accounts=len(accounts), budget=budget):
                self.states({x: status(x, w) for x, w in accounts})
                self.flow()
                self.accounts(accounts)
                context = mock.Mock(**{"get_remaining_time_in_millis.side_effect": list(budget)})
                with mock.patch.dict("os.environ", env, clear=True), contextlib.redirect_stdout(io.StringIO()), \
                        mock.patch.object(hub_erase.time, "time", return_value=NOW):
                    if fails:
                        with self.assertRaisesRegex(RuntimeError, "NEEDS_ATTENTION"):
                            hub_erase.handler({}, context, client=fake_client(), local=True)
                    else:
                        hub_erase.handler({}, context, client=fake_client(), local=True)

    def test_not_due_before_first_attempt(self):
        rows = [(A, NOW - 3 * HOUR)]
        self.states({A: status(A, NOW - 3 * HOUR)})
        result, _ = self.run_once(rows)
        self.assertEqual(result["not_due"], 1)
        self.assertEqual(result["attempts"], 0)

    def test_past_120_hours_is_still_erased_and_counted_separately(self):
        rows = [(A, NOW - 130 * HOUR)]
        self.states({A: status(A, NOW - 130 * HOUR)})
        self.flow()
        result, _ = self.run_once(rows)
        self.assertEqual(result["completed"], 1)
        self.assertEqual(result["deadline_exceeded"], 1)  # 이번에 지웠어도 기한은 넘겼다
        self.assertEqual(result["backlog"], 0)
        self.m["erase"].assert_called_once()

    def test_late_finish_is_exceeded_once_and_not_the_day_after(self):
        """119시간째 실패, 143시간째 삭제 성공, 167시간째 다시 확인. 기한 초과는 끝낸 날 한 번만 센다."""
        withdrawn_at = NOW - 119 * HOUR
        self.states({A: status(A, withdrawn_at)})
        self.accounts([(A, withdrawn_at)])
        fails = self.flow(fails={A})
        env = {hub_erase.ENABLE_ENV: "EXECUTE_V1", "DEV_AI_ACCOUNT_STATUS_TABLE": STATUS_TABLE,
               "DEV_AI_DOCUMENT_HUB_TABLE": HUB_TABLE}
        seen = []
        for day in range(3):
            if day == 1:
                fails.clear()
            out, failed = io.StringIO(), False
            with mock.patch.dict("os.environ", env, clear=True), contextlib.redirect_stdout(out), \
                    mock.patch.object(hub_erase.time, "time", return_value=NOW + day * 24 * HOUR):
                try:
                    hub_erase.handler({}, None, client=fake_client(), local=True)
                except RuntimeError:
                    failed = True
            metrics = json.loads(out.getvalue().splitlines()[-1])
            seen.append((failed, *(metrics["WithdrawalHubErase" + name] for name in
                                   ("Completed", "DeadlineNear", "DeadlineExceeded", "Backlog"))))
        self.assertEqual(seen, [(True, 0, 1, 0, 1), (True, 1, 0, 1, 0), (False, 1, 0, 0, 0)])

    def test_unfinished_past_deadline_is_exceeded(self):
        rows = [(A, NOW - 130 * HOUR)]
        self.states({A: status(A, NOW - 130 * HOUR)})
        self.flow(fails={A})
        result, _ = self.run_once(rows)
        self.assertEqual(result["deadline_exceeded"], 1)

    def test_deadline_near_counts_leftover(self):
        rows = [(A, NOW - 100 * HOUR)]
        self.states({A: status(A, NOW - 100 * HOUR)})
        result, _ = self.run_once(rows, remaining_ms=lambda: 1000)
        self.assertEqual(result["deadline_near"], 1)

    def test_deadline_crossed_during_the_run_is_exceeded(self):
        """시작할 때 1초 남았어도 0건을 확인한 때(끝내지 못했으면 실행이 끝난 때) 기한을 넘겼으면 기한 초과다."""
        for name, takes, fails, expected in (("finished_late", 2, (), (True, 1, 1, 0)),
                                             ("finished_at_the_deadline", 1, (), (True, 1, 1, 0)),
                                             ("finished_in_time", 0, (), (False, 1, 0, 0)),
                                             ("not_finished", 2, {A}, (True, 0, 1, 0))):
            with self.subTest(name):
                failed, _, metrics = self.run_with_clock(1, takes, fails)
                self.assertEqual((failed, *(metrics["WithdrawalHubErase" + key] for key in
                                            ("Completed", "DeadlineExceeded", "DeadlineNear"))), expected)

    def test_deadline_near_starts_48_hours_before_the_deadline(self):
        for left, near in ((48 * HOUR + 1, 0), (48 * HOUR, 1), (1, 1), (0, 0)):
            with self.subTest(left=left):
                withdrawn_at = NOW - 120 * HOUR + left
                self.states({A: status(A, withdrawn_at)})
                self.flow(fails={A})
                result, _ = self.run_once([(A, withdrawn_at)])
                self.assertEqual((result["deadline_near"], result["deadline_exceeded"]), (near, int(left == 0)))


class ConfigTests(unittest.TestCase):
    def test_defaults(self):
        self.assertEqual(hub_erase.parse_config({}), {"start": 24 * HOUR, "deadline": 120 * HOUR, "cap": 10})

    def test_deadline_over_120_hours_rejected(self):
        with self.assertRaises(hub_erase.ConfigRejected):
            hub_erase.parse_config({hub_erase.DEADLINE_ENV: "168"})

    def test_start_accepts_only_the_contract_value(self):
        for value in ("0", "23", "25", "72", "73"):
            with self.subTest(value=value), self.assertRaises(hub_erase.ConfigRejected):
                hub_erase.parse_config({hub_erase.START_ENV: value})
        self.assertEqual(hub_erase.parse_config({hub_erase.START_ENV: "24"})["start"], 24 * HOUR)

    def test_deadline_leaving_fewer_than_three_runs_rejected(self):
        """첫 실행이 탈퇴 뒤 48시간에 가까워도 하루 한 번 실행으로 세 번이 들어가려면 96시간이 필요하다."""
        for value in ("0", "72", "95"):
            with self.subTest(value=value), self.assertRaises(hub_erase.ConfigRejected):
                hub_erase.parse_config({hub_erase.DEADLINE_ENV: value})
        self.assertEqual(hub_erase.parse_config({hub_erase.DEADLINE_ENV: "96"})["deadline"], 96 * HOUR)

    def test_non_integer_and_cap_range_rejected(self):
        for env in ({hub_erase.START_ENV: "a"}, {hub_erase.CAP_ENV: "0"}, {hub_erase.CAP_ENV: "11"}):
            with self.assertRaises(hub_erase.ConfigRejected):
                hub_erase.parse_config(env)

    def test_handler_rejects_bad_config_and_emits_metric(self):
        out = io.StringIO()
        with mock.patch.dict("os.environ", {hub_erase.DEADLINE_ENV: "200"}, clear=True), \
                contextlib.redirect_stdout(out), self.assertRaises(RuntimeError):
            hub_erase.handler({}, None, client=fake_client(), local=True)
        self.assertIn("WithdrawalHubEraseConfigRejected", out.getvalue())


class DeadlineEnvTests(unittest.TestCase):
    def test_check_tool_reads_hub_deadline_with_120h_default(self):
        self.assertEqual(check.deadline_seconds_of({}), 120 * HOUR)
        self.assertEqual(check.deadline_seconds_of({"DEV_AI_HUB_ERASE_DEADLINE_HOURS": "96"}), 96 * HOUR)

    def test_check_tool_refuses_values_outside_96_to_120h(self):
        for value in ("121", "95", "0", "abc", "-1"):
            with self.assertRaises(erase.Stop):
                check.deadline_seconds_of({"DEV_AI_HUB_ERASE_DEADLINE_HOURS": value})


class WriteScopeTests(Base):
    def test_only_status_and_hub_tables_are_used(self):
        self.states({A: status(A, NOW - 30 * HOUR)})
        self.m["read_hub"].return_value = hub(usage="OPEN", rows=0)
        self.run_once([(A, NOW - 30 * HOUR)])
        target = self.m["close"].call_args.args[0]
        self.assertEqual(set(target.tables), {"status", "hub"})
        self.assertEqual(target.tables["status"], "status-t")
        self.assertEqual(target.tables["hub"], "hub-t")

    def test_status_check_and_close_use_one_transaction(self):
        self.states({A: status(A, NOW - 30 * HOUR)})
        self.m["read_hub"].return_value = hub(usage="OPEN", rows=0)
        self.run_once([(A, NOW - 30 * HOUR)])
        # 닫힘 표시 쓰기(close_document_hub)가 상태 조건 확인을 같은 거래에 담는다(기존 도구 계약).
        self.m["close"].assert_called_once()

    def test_closed_account_still_checks_status_in_transaction(self):
        self.states({A: status(A, NOW - 30 * HOUR)})
        self.m["read_hub"].return_value = hub(usage="CLOSED", rows=1)
        self.m["read_hub"].side_effect = None
        self.run_once([(A, NOW - 30 * HOUR)])
        self.m["transact"].assert_called_once()
        self.m["close"].assert_not_called()


class EvidenceTests(Base):
    """실행 결과 한 줄로 기한을 지켰는지 보일 수 있어야 한다. 계정을 가리키는 값은 없다."""

    def test_summary_shows_how_long_the_slowest_account_took(self):
        rows = [(A, NOW - 70 * HOUR - 1800), (B, NOW - 30 * HOUR), (C, NOW - 200 * HOUR)]
        self.states({x: status(x, w) for x, w in rows})
        self.flow()
        normal = self.m["read_hub"].side_effect
        self.m["read_hub"].side_effect = lambda target, account: \
            hub(usage="CLOSED", rows=0) if account == C else normal(target, account)  # C는 이전 실행에서 끝났다
        result, _ = self.run_once(rows)
        self.assertEqual((result["erased"], result["completed"], result["max_elapsed_hours"]), (2, 3, 70))
        self.assertEqual((result["deadline_hours"], result["started_at"]), (120, int(NOW)))

    def test_elapsed_hours_reach_the_deadline_exactly_when_it_is_exceeded(self):
        """시간 단위로 내린 값이라, 기한 값보다 작으면 기한 안이고 같거나 크면 기한 초과다."""
        for takes, hours, exceeded in ((0, 119, 0), (1, 120, 1), (HOUR + 1, 121, 1)):
            with self.subTest(takes=takes):
                _, summary, _ = self.run_with_clock(1, takes)
                self.assertEqual((summary["max_elapsed_hours"], summary["deadline_exceeded"]), (hours, exceeded))

    def test_nothing_erased_claims_no_elapsed_time(self):
        for execute, fails in ((False, ()), (True, {A})):
            with self.subTest(execute=execute):
                self.states({A: status(A, NOW - 30 * HOUR)})
                self.flow(fails=fails)
                result, _ = self.run_once([(A, NOW - 30 * HOUR)], execute=execute)
                self.assertEqual((result["erased"], result["max_elapsed_hours"]), (0, None))

    def test_summary_holds_only_the_listed_fields_and_the_source_hashes(self):
        _, summary, _ = self.run_with_clock(HOUR, 0)
        self.assertEqual(set(summary), {*hub_erase.COUNT_KEYS, "result", "mode", "started_at", "deadline_hours",
                                        "max_elapsed_hours", "code_sha256"})
        folder = Path(__file__).resolve().parent
        self.assertEqual(summary["code_sha256"], {
            name: hashlib.sha256((folder / name).read_bytes()).hexdigest() for name in
            ("dev_ai_account_erasure.py", "dev_ai_withdrawal_deadline_check.py", "dev_ai_withdrawal_hub_erase.py")})


class LogTests(Base):
    def test_logs_and_metrics_have_no_account_or_text(self):
        rows = [(A, NOW - 30 * HOUR)]
        self.states({A: status(A, NOW - 30 * HOUR)})
        self.flow()
        result, _ = self.run_once(rows)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            hub_erase.publish(result, 0, True)  # 요약과 지표 줄을 실제로 찍는 함수
        out = out.getvalue()
        for forbidden in (A, TITLE, BODY):
            self.assertNotIn(forbidden, out)
        json.loads(out.splitlines()[0])  # 요약은 JSON 한 줄이다


class Before:
    """실제 클라이언트를 감싸고, 지정한 호출 직전에 함수를 실행한다. 함수가 예외를 내면 그 호출은 보내지 않는다."""

    def __init__(self, real, **hooks):
        self.real, self.hooks = real, hooks

    def __getattr__(self, name):
        attribute = getattr(self.real, name)
        if name not in self.hooks:
            return attribute

        def call(**arguments):
            self.hooks[name]()
            return attribute(**arguments)
        return call


@unittest.skipUnless(ENDPOINT, "DYNAMODB_LOCAL_ENDPOINT가 없어 DynamoDB Local 실제 경로 시험을 건너뛴다")
class LocalPathTests(unittest.TestCase):
    """지우기 함수를 바꾸지 않고 DynamoDB Local에서 진입점부터 끝까지 실행한다."""

    @classmethod
    def setUpClass(cls):
        if not re.fullmatch(r"http://(127\.0\.0\.1|localhost):[0-9]+", ENDPOINT):
            raise RuntimeError("DYNAMODB_LOCAL_ENDPOINT는 127.0.0.1 또는 localhost여야 한다")
        cls.db = boto3.client("dynamodb", endpoint_url=ENDPOINT, region_name=erase.REGION, aws_access_key_id="local",
                              aws_secret_access_key="local", config=Config(retries={"max_attempts": 1}))

    def setUp(self):
        self.drop()
        self.addCleanup(self.drop)  # 같은 DynamoDB Local을 쓰는 다른 시험이 표 상태에 기댄다
        for table, keys in ((STATUS_TABLE, {"accountId": "HASH"}), (HUB_TABLE, {"pk": "HASH", "sk": "RANGE"})):
            self.db.create_table(TableName=table, BillingMode="PAY_PER_REQUEST",
                                 AttributeDefinitions=[{"AttributeName": k, "AttributeType": "S"} for k in keys],
                                 KeySchema=[{"AttributeName": k, "KeyType": v} for k, v in keys.items()])
        now = int(time.time())
        self.put_status(A, "WITHDRAWN", now - 30 * HOUR)
        self.put_status(B, "ACTIVE")
        self.put_status(C, "WITHDRAWN", now - 23 * HOUR)  # 첫 시도 시각 전
        for account in (A, B, C):
            pk = "ACCT#" + account
            self.put(HUB_TABLE, {"pk": pk, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "status": "OPEN",
                                 "usedBytes": 5, "documentCount": 1, "categoryCount": 1})
            self.put(HUB_TABLE, {"pk": pk, "sk": "CAT#c1", "type": "CAT", "schemaVersion": 1, "name": TITLE})
            self.put(HUB_TABLE, {"pk": pk, "sk": "DOC#d1", "type": "DOC", "schemaVersion": 1, "title": TITLE})
            self.put(HUB_TABLE, {"pk": pk, "sk": "BODY#d1", "type": "BODY", "schemaVersion": 1, "content": BODY})
            self.put(HUB_TABLE, {"pk": f"RL#{account}#READ", "sk": "DAY#1", "type": "RL", "schemaVersion": 1})

    def drop(self):
        for name in set(self.db.list_tables()["TableNames"]) & {STATUS_TABLE, HUB_TABLE}:
            self.db.delete_table(TableName=name)

    def put(self, table, row):
        self.db.put_item(TableName=table, Item={k: {"N": str(v)} if isinstance(v, int) else {"S": v} for k, v in row.items()})

    def put_status(self, account, state, withdrawn_at=None, version=3):
        row = {"accountId": account, "accountStatus": state, "version": version}
        if withdrawn_at is not None:
            row.update(withdrawnAt=withdrawn_at, devAiAccess="REVOKED", revokedAfter=withdrawn_at, mcpRevokedAfter=withdrawn_at)
        self.put(STATUS_TABLE, row)

    def rows(self, table, account=""):
        found = [r for r in self.db.scan(TableName=table, ConsistentRead=True)["Items"] if account in str(r)]
        return sorted(found, key=str)

    def handle(self, client=None, switch="EXECUTE_V1"):
        """반환: (실패로 끝났는지, 요약)."""
        env = {hub_erase.ENABLE_ENV: switch, "DEV_AI_ACCOUNT_STATUS_TABLE": STATUS_TABLE, "DEV_AI_DOCUMENT_HUB_TABLE": HUB_TABLE}
        out, failed = io.StringIO(), False
        with mock.patch.dict("os.environ", env, clear=True), contextlib.redirect_stdout(out):
            try:
                hub_erase.handler({}, None, client=client or self.db, local=True)
            except RuntimeError:
                failed = True
        for forbidden in (A, B, C, TITLE, BODY):
            self.assertNotIn(forbidden, out.getvalue())
        return failed, json.loads(out.getvalue().splitlines()[0])

    def assert_erased(self, account):
        row, = self.rows(HUB_TABLE, account)
        self.assertEqual((row["sk"]["S"], row["status"]["S"], row["documentCount"]["N"]), ("USAGE", "CLOSED", "0"))

    def test_closes_and_erases_only_the_due_account(self):
        statuses, hub_rows = self.rows(STATUS_TABLE), self.rows(HUB_TABLE)
        kept = [self.rows(HUB_TABLE, account) for account in (B, C)]
        failed, summary = self.handle(switch="")
        self.assertEqual((failed, summary["mode"], summary["backlog"]), (False, "PREVIEW", 1))
        self.assertEqual(self.rows(HUB_TABLE), hub_rows, "점검은 쓰지 않는다")
        for _ in range(2):  # 다시 실행해도 같다
            failed, summary = self.handle()
            self.assertEqual((failed, summary["completed"], summary["not_due"], summary["failed"]), (False, 1, 1, 0))
            self.assert_erased(A)
            self.assertEqual([self.rows(HUB_TABLE, account) for account in (B, C)], kept, "ACTIVE와 24시간 전 계정은 그대로")
            self.assertEqual(self.rows(STATUS_TABLE), statuses)

    def test_interrupted_erase_is_finished_by_the_next_run(self):
        calls = []

        def fail_on_second():
            calls.append(1)
            if len(calls) == 2:
                raise ClientError({"Error": {"Code": "InternalServerError", "Message": A}}, "DeleteItem")
        failed, summary = self.handle(Before(self.db, delete_item=fail_on_second))
        self.assertEqual((failed, summary["failed"], summary["completed"]), (True, 1, 0))
        left = self.rows(HUB_TABLE, A)
        self.assertEqual(len(left), 4, "한 행만 지워지고 멈췄다")
        self.assertIn("CLOSED", [row.get("status", {}).get("S") for row in left])
        failed, summary = self.handle()
        self.assertEqual((failed, summary["completed"]), (False, 1))
        self.assert_erased(A)

    def test_status_changed_just_before_closing_is_refused_by_the_store(self):
        before = self.rows(HUB_TABLE)
        client = Before(self.db, transact_write_items=lambda: self.put_status(A, "ACTIVE", version=4))
        failed, summary = self.handle(client)
        self.assertEqual((failed, summary["failed"], summary["completed"]), (True, 1, 0))
        self.assertEqual(self.rows(HUB_TABLE), before, "닫기도 지우기도 반영되지 않는다")


if __name__ == "__main__":
    unittest.main(verbosity=2)
