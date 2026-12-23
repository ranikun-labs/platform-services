#!/usr/bin/env python3
"""dev_ai_account_erasure.py 시험. DynamoDB Local에만 연결한다. AWS는 호출하지 않는다.

실행: DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-account-erasure.py
"""
import argparse
import contextlib
import hashlib
import io
import json
import os
import re
import sys
import tempfile
import time
import unittest
import uuid
from pathlib import Path
from unittest import mock

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import dev_ai_account_erasure as tool  # noqa: E402

ENDPOINT = os.environ.get("DYNAMODB_LOCAL_ENDPOINT", "")
ROOT = Path(__file__).resolve().parent.parent
TICKET, APPROVAL = "DSR-20261223-0001", "RPL-626:11111"
NOW = int(time.time())
T = tool.LOCAL_TABLES
BASE = ["--region", tool.REGION, "--identity-table", T["identity"], "--account-status-table", T["status"],
        "--handoff-table", T["handoff"], "--oauth-table", T["oauth"], "--local-endpoint", ENDPOINT]


def typed(value):
    if isinstance(value, bool):
        return {"BOOL": value}
    if isinstance(value, int):
        return {"N": str(value)}
    if isinstance(value, set):
        return {"SS": sorted(value)}
    if isinstance(value, dict):
        return {"M": {k: typed(v) for k, v in value.items()}}
    if isinstance(value, list):
        return {"L": [typed(v) for v in value]}
    return {"S": value}


def sha(value):
    return hashlib.sha256(value.encode()).hexdigest()


class Person:
    """코드가 실제로 쓰는 키와 속성 모양으로 계정 하나의 행을 만든다."""

    def __init__(self, name, verified=True, state=None, access="REVOKED", tokens=1):
        self.id, self.login, self.email = str(uuid.uuid4()), f"{name}-login", f"{name}@example.test"
        self.email_pk = "EMAIL#" + sha("key" + self.email)
        self.verified, self.grant, self.uid, self.cid = verified, f"grant-{name}", f"uid-{name}", f"cid-{name}-0001"
        self.cont, self.nonce = "cont-" + sha(self.cid), sha("nonce" + name)
        acct = "ACCT#" + self.id
        lock = {"pk": self.email_pk, "sk": "OWNER", "accountId": self.id, "pendingExpiresAt": NOW + 900, "schemaVersion": 1}
        self.identity = [
            {**lock, **({"verifiedAt": NOW} if verified else {})},
            {"pk": self.email_pk, "sk": "CODESENDS", "windowStart": NOW, "attemptCount": 1, "ttl": NOW + 999},
            {"pk": self.email_pk, "sk": "CODEATTEMPTS", "windowStart": NOW, "attemptCount": 1, "ttl": NOW + 999},
            {"pk": "LOGIN#" + self.login, "sk": "OWNER", "accountId": self.id},
            {"pk": acct, "sk": "PROFILE", "primaryEmail": self.email, "createdAt": NOW, "schemaVersion": 1},
            {"pk": acct, "sk": "CRED#PASSWORD", "loginId": self.login, "passwordHash": "$2a$fake-" + name},
            {"pk": acct, "sk": "LOGINFAIL", "failCount": 1, "lockedUntil": 0, "ttl": NOW + 999},
            {"pk": acct, "sk": "EMAILCODE", "codeHash": sha("code" + name), "expiresAt": NOW, "attempts": 0},
            {"pk": acct, "sk": f"AUDIT#{NOW}#{uuid.uuid4()}", "action": "REGISTER", "at": NOW},
            {"pk": acct, "sk": f"AUDIT#{NOW}#{uuid.uuid4()}", "action": "DEV_AI_REVOKE", "actor": "operator", "at": NOW},
        ]
        self.oauth, self.handoff = [], []
        self.status = {"accountId": self.id, "accountStatus": state or ("SUSPENDED" if verified else "INACTIVE"), "version": 3,
                       "updatedAt": NOW, **({"devAiAccess": access, "mcpRevokedAfter": NOW} if verified else {})}
        if verified:
            self.connect(name, acct, tokens)

    def connect(self, name, acct, tokens):
        ref, me = sha("ref" + name), {"accountId": self.id, "clientId": "claude"}
        chain = "RefreshToken#" + sha("rt" + name)
        self.identity += [
            {"pk": acct, "sk": "RFAM#fam-" + name, "createdAt": NOW, "schemaVersion": 1},
            {"pk": "RT#" + sha("login" + name), "sk": "TOKEN", "accountId": self.id, "familyId": "fam-" + name},
            {"pk": acct, "sk": "EXT#google#sub-" + name, "linkedAt": NOW},
            {"pk": "EXT#google#sub-" + name, "sk": "OWNER", "accountId": self.id, "createdAt": NOW},
            {"pk": "REVOKE_PENDING#" + self.id, "sk": "REVOKE", "createdAt": NOW, "resolvedAt": NOW},
            {"pk": "GRANT_PENDING#" + self.id, "sk": "GRANT", "createdAt": NOW, "resolvedAt": NOW},
        ]
        self.handoff = [{"nonceHash": self.nonce, **me, "interactionUid": self.uid, "expiresAt": NOW, "ttl": NOW}]
        self.oauth = [
            {"pk": f"Consent#{self.id}#claude", **me, "consentRef": ref, "changedBy": self.cid, "grantIds": {self.grant}},
            {"pk": f"GrantHistory#{self.id}#claude", "model": "GrantHistory", **me, "version": "v",
             "grants": {self.grant: NOW + 99, "old-" + self.grant: NOW + 9}, "ttl": NOW + 99},
            {"pk": "Grant#" + self.grant, "model": "Grant", **me, "payload": {**me, "openid": {"scope": "x"}}},
            {"pk": chain, "model": "RefreshToken", **me, "grantId": self.grant, "chain": chain, "payload": {**me}},
            {"pk": "AuthorizationCode#" + sha("ac" + name), **me, "grantId": self.grant, "payload": {**me}},
            {"pk": "Session#s-" + name, "model": "Session", **me, "uid": "s-uid", "payload": {"accountId": self.id}},
            {"pk": "Interaction#" + self.uid, "payload": {"cid": self.cid, "session": {"accountId": self.id}}},
            {"pk": "AuthTx#" + self.cont, **me, "parentCid": self.cid, "loginUid": self.uid, "ttl": NOW},
            {"pk": "LoginInteraction#" + self.uid, "accountId": self.id, "cid": self.cid, "expiresAt": NOW},
            {"pk": "DisconnectOp#" + sha("op" + name), **me, "disconnectId": "d", "d": NOW, "status": "incomplete"},
            # 아래 네 행에는 계정 번호가 없다. 앞의 둘은 연결 번호와 토큰 사슬로 이 계정과 이어진다.
            {"pk": "RevokeRetry#old-" + self.grant, "retryGrantId": "old-" + self.grant, "retryPending": "1", "nextAt": NOW},
            {"pk": "RevokedChain#" + chain, "model": "RevokedChain", "chain": chain, "ttl": NOW + 9},
            {"pk": "AuthTx#" + self.cid, "startedAt": NOW, "expiresAt": NOW, "ttl": NOW},
            {"pk": "AuthTx#other-flow-" + name, "startedAt": NOW, "boundRef": ref, "ttl": NOW},
        ] + [{"pk": f"AccessToken#{sha(name + str(i))}", "model": "AccessToken", **me, "grantId": self.grant,
              "payload": {**me, "pad": "x" * 2000}} for i in range(tokens)]

    def erasable(self):
        """부록 N.2 표의 "가입 정보". 도구의 분류표를 쓰지 않고 시험이 따로 정한 기대값이다."""
        kinds = ("OWNER", "PROFILE", "CRED#PASSWORD", "LOGINFAIL", "EMAILCODE", "EXT#google#")
        return [row for row in self.identity if row["sk"].startswith(kinds)]

    def total(self):
        return len(self.erasable())

    def secrets(self):
        return [self.login, self.email, self.email_pk[6:], self.grant, self.nonce, "$2a$fake", sha("rt" + self.login)]


class ErasureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.target = tool.connect(argparse.Namespace(
            region=tool.REGION, identity_table=T["identity"], account_status_table=T["status"], handoff_table=T["handoff"],
            oauth_table=T["oauth"], local_endpoint=ENDPOINT, aws_account_id=None))
        cls.db = cls.target.client

    def setUp(self):
        keys = {"identity": ("pk", "sk"), "status": ("accountId",), "handoff": ("nonceHash",), "oauth": ("pk",)}
        for name in self.db.list_tables()["TableNames"]:
            if name in T.values():
                self.db.delete_table(TableName=name)
        for table, names in keys.items():
            self.db.create_table(TableName=T[table], BillingMode="PAY_PER_REQUEST",
                                 AttributeDefinitions=[{"AttributeName": n, "AttributeType": "S"} for n in names],
                                 KeySchema=[{"AttributeName": n, "KeyType": t} for n, t in zip(names, ("HASH", "RANGE"))])
        self.dir = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.ledger, self.plan_file, self.output = self.dir / "ledger.jsonl", self.dir / "plan.json", ""
        self.ledger.touch(0o600)
        self.other = self.add(Person("bystander", tokens=3, state="ACTIVE", access="GRANTED"))
        # 특정 계정의 것이 아닌 공용 행. 어떤 삭제에서도 남아야 한다.
        self.put("oauth", {"pk": "ClientEpoch#claude", "epoch": 4})
        self.put("identity", {"pk": "RL#login#abc#1", "sk": "WINDOW", "ttl": NOW + 9})
        # 도구가 모르는 종류라도 이 계정 번호가 없으면 삭제를 막지 않는다.
        self.put("identity", {"pk": "FUTUREKIND#1", "sk": "X"})
        self.put("oauth", {"pk": "FutureKind#1", "accountId": self.other.id})
        self.put("oauth", {"pk": "RevokeRetry#someone-elses", "retryGrantId": "someone-elses", "nextAt": NOW})

    def put(self, table, row):
        self.db.put_item(TableName=T[table], Item={k: typed(v) for k, v in row.items()})

    def drop(self, table, row):
        self.db.delete_item(TableName=T[table], Key=tool.key_of(table, {k: typed(v) for k, v in row.items()}))

    def add(self, person):
        for table in ("identity", "oauth", "handoff"):
            for row in getattr(person, table):
                self.put(table, row)
        self.put("status", person.status)
        return person

    def dump(self):
        rows = {}
        for table in T:
            for item in tool.scan(self.target, table):
                rows[json.dumps([table, item.get("pk"), item.get("sk"), item.get("nonceHash"), item.get("accountId")
                                 if table == "status" else None])] = tool.digest_of(item)
        return rows

    def run_tool(self, person, *args):
        out, err = io.StringIO(), io.StringIO()
        with mock.patch("sys.stdin", io.StringIO((person.id if person else "") + "\n")), \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = tool.main(list(args))
        self.output += out.getvalue() + err.getvalue()
        lines = [json.loads(line) for line in out.getvalue().splitlines()]
        return code, lines

    def make_plan(self, person):
        self.plan_file.unlink(missing_ok=True)
        code, lines = self.run_tool(person, "plan", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file))
        self.assertEqual(code, tool.OK, lines)
        return lines[0]

    def plan_args(self):
        return ["plan", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file)]

    def execute_args(self, plan):
        return ["execute", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file), "--plan-hash", plan["plan_hash"],
                "--ledger", str(self.ledger), "--approval", APPROVAL, "--confirm", plan["confirm"], "--execute"]

    def verify(self, person, plan):
        return self.run_tool(person, "verify", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file),
                             "--plan-hash", plan["plan_hash"], "--ledger", str(self.ledger), "--approval", APPROVAL)

    def entries(self):
        return [json.loads(line) for line in self.ledger.read_text().splitlines()]

    def during_erase(self, person, plan, before_delete):
        """읽기를 마치고 지우기 직전에 before_delete가 끼어든 실행."""
        real = tool.erase

        def raced(*arguments):
            before_delete()
            return real(*arguments)
        with mock.patch.object(tool, "erase", raced):
            return self.run_tool(person, *self.execute_args(plan))

    def refuses(self, person, code, reason, args):
        before = self.dump()
        actual, lines = self.run_tool(person, *args)
        self.assertEqual((actual, lines[-1].get("stopped")), (code, reason), lines)
        self.assertEqual(self.dump(), before, "거부했으면 아무것도 바뀌지 않아야 한다")

    def assert_erased(self, person, before):
        after = self.dump()
        expected = {k: v for k, v in before.items() if k not in self.keys_of(person)}
        self.assertEqual(after, expected, "이 계정 행만 없어지고 나머지는 그대로여야 한다")
        self.assertIsNotNone(tool.read_status(self.target, person.id), "계정 상태 행은 남는다")

    def keys_of(self, person):
        return {json.dumps(["identity", typed(row["pk"]), typed(row["sk"]), None, None]) for row in person.erasable()}

    def assert_no_personal_data(self, *people):
        files = "".join(p.read_text() for p in self.dir.iterdir())
        for person in people:
            self.assertNotIn(person.id, self.output)
            self.assertNotIn(person.id, self.plan_file.read_text() if self.plan_file.exists() else "")
            for secret in person.secrets():
                self.assertNotIn(secret, self.output)
                self.assertNotIn(secret, files)

    # ----- 전체 삭제 -----

    def test_erases_suspended_account_and_nothing_else(self):
        me = self.add(Person("me", tokens=45))
        before = self.dump()
        plan = self.make_plan(me)
        self.assertEqual((plan["total"], self.dump()), (me.total(), before), "plan은 읽기만 한다")
        code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual((code, lines[0]["total"], lines[1]["remaining"]), (tool.OK, me.total(), 0), lines)
        self.assert_erased(me, before)
        self.assertEqual(self.verify(me, plan)[0], tool.OK)
        self.assert_no_personal_data(me, self.other)

    def test_erases_unverified_account_without_revoke(self):
        me = self.add(Person("me", verified=False))
        before = self.dump()
        code, lines = self.run_tool(me, *self.execute_args(self.make_plan(me)))
        self.assertEqual((code, lines[1]["account_status"], lines[1]["revoked"]), (tool.OK, "INACTIVE", False), lines)
        self.assert_erased(me, before)
        self.assert_no_personal_data(me)

    def test_connection_records_and_later_stage_rows_are_kept_and_counted(self):
        me = self.add(Person("me", tokens=2))
        before = self.dump()
        plan = self.make_plan(me)
        self.assertEqual(plan["retained"]["email_counter"], 2)  # 이메일 잠금이 있을 때만 이 계정과 이을 수 있다.
        code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual(code, tool.OK)

        def connections(rows):
            return {k: v for k, v in rows.items() if json.loads(k)[0] in ("oauth", "handoff")}
        self.assertEqual(connections(self.dump()), connections(before))
        report = lines[1]
        self.assertEqual((report["remaining"], report["total"]), (0, 0))
        self.assertEqual(report["retained"], {
            "handoff": 1, "login_token": 1, "oauth_AccessToken": 2, "oauth_AuthTx": 1,
            "oauth_AuthorizationCode": 1, "oauth_Consent": 1, "oauth_Grant": 1, "oauth_GrantHistory": 1,
            "oauth_Interaction": 1, "oauth_RefreshToken": 1, "oauth_RevokeRetry": 1, "oauth_RevokedChain": 1,
            "oauth_Session": 1})
        self.assertEqual(report["retained_total"], sum(report["retained"].values()))
        self.assertEqual(report["deferred"], {"access_marker": 2, "account_status": 1, "audit": 2, "login_family": 1,
                                              "oauth_DisconnectOp": 1, "oauth_LoginInteraction": 1})
        self.assertEqual(report["status_row_stage_blockers"], {
            "contract_not_in_force": 1, "open_markers": 0, "revoke_retry": 1, "live_tokens": 5})

    def test_login_start_without_account_is_not_counted_as_this_account(self):
        me = self.add(Person("me"))
        self.put("oauth", {"pk": "LoginInteraction#other", "cid": me.cid, "uid": me.uid})
        self.assertEqual(self.make_plan(me)["deferred"]["oauth_LoginInteraction"], 1)

    def test_inventory_is_default_and_read_only(self):
        me = self.add(Person("me"))
        before = self.dump()
        code, lines = self.run_tool(me, *BASE)
        self.assertEqual((code, lines[0]["step"], lines[0]["total"]), (tool.OK, "inventory", me.total()))
        self.assertEqual(self.dump(), before)

    # ----- 끝까지 읽기 -----

    def small_pages(self, fail_after=None):
        real, pages = self.db.scan, []

        def scan(**arguments):
            pages.append(1)
            if fail_after and len(pages) > fail_after:
                raise tool.ClientError({"Error": {"Code": "ProvisionedThroughputExceededException"}}, "Scan")
            return real(**arguments, Limit=3)
        return pages, mock.patch.object(tool, "connect", lambda _a: self.target), mock.patch.object(self.db, "scan", scan)

    def test_reads_every_page(self):
        me = self.add(Person("me", tokens=30))
        pages, connect, scan = self.small_pages()
        with connect, scan:
            code, lines = self.run_tool(me, *BASE)
        self.assertGreater(len(pages), 20)
        self.assertEqual((code, lines[0]["total"], lines[0]["retained"]["oauth_AccessToken"]), (tool.OK, me.total(), 30))

    def test_unfinished_read_is_never_reported_as_zero(self):
        me = self.add(Person("me", tokens=30))
        plan = self.make_plan(me)
        for args in (self.execute_args(plan), [*BASE]):
            before = self.dump()
            _, connect, scan = self.small_pages(fail_after=4)
            with connect, scan:
                code, lines = self.run_tool(me, *args)
            self.assertEqual((code, lines), (tool.FAILED, [
                {"stopped": "AWS_ERROR", "type": "ProvisionedThroughputExceededException"}]))
            self.assertEqual(self.dump(), before)
        self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
        written = len(self.entries())
        _, connect, scan = self.small_pages(fail_after=4)
        with connect, scan:
            self.assertEqual(self.verify(me, plan)[0], tool.FAILED)
        self.assertEqual(len(self.entries()), written, "읽지 못한 확인은 0건으로 적지 않는다")

    # ----- 다른 사람 보호 -----

    def test_email_already_taken_over_by_new_account_is_kept(self):
        me, new = Person("me", verified=False), Person("me", verified=False)
        new.login, new.identity[3]["pk"], new.identity[5]["loginId"] = "new-login", "LOGIN#new-login", "new-login"
        self.add(me)
        self.add(new)  # 같은 이메일로 다시 가입: 잠금의 주인이 새 계정이다.
        before = self.dump()
        plan = self.make_plan(me)
        self.assertEqual((plan["rows"].get("email_lock"), plan["other_accounts_with_same_email"]), (None, 1))
        code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual(code, tool.OK, lines)
        me.identity = me.identity[1:]
        self.assert_erased(me, before)

    def test_email_taken_over_after_plan_stops_before_deleting(self):
        me = self.add(Person("me", verified=False))
        plan = self.make_plan(me)
        self.put("identity", {**me.identity[0], "accountId": str(uuid.uuid4())})
        self.refuses(me, tool.CHANGED, "ROW_OWNER_CHANGED_SINCE_PLAN", self.execute_args(plan))

    def test_email_taken_over_between_read_and_delete_is_kept(self):
        me, winner = self.add(Person("me", verified=False)), str(uuid.uuid4())
        before = self.dump()
        code, lines = self.during_erase(me, self.make_plan(me), lambda: self.put(
            "identity", {**me.identity[0], "accountId": winner}))
        self.assertEqual((code, lines[-1].get("stopped")), (tool.CHANGED, "ROW_CHANGED_DURING_ERASE"))
        self.assertEqual(self.dump().keys(), before.keys(), "하나라도 어긋나면 아무것도 지워지지 않는다")
        # 다시 계획하면 새 주인의 잠금을 뺀 나머지를 끝낸다.
        self.assertEqual(self.run_tool(me, *self.execute_args(self.make_plan(me)))[0], tool.OK)
        lock = self.db.get_item(TableName=T["identity"], Key={"pk": {"S": me.email_pk}, "sk": {"S": "OWNER"}})["Item"]
        self.assertEqual(lock["accountId"]["S"], winner)

    def test_same_email_registered_after_erase_does_not_fail_verify(self):
        me = self.add(Person("me"))
        plan = self.make_plan(me)
        self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
        self.put("identity", {**me.identity[0], "accountId": str(uuid.uuid4())})
        self.assertEqual(self.verify(me, plan)[0], tool.OK)

    def test_mention_in_another_accounts_history_is_reported_not_deleted(self):
        me = self.add(Person("me"))
        self.put("identity", {"pk": "ACCT#" + self.other.id, "sk": "AUDIT#1#x", "takenOverBy": me.id})
        before = self.dump()
        plan = self.make_plan(me)
        self.assertEqual(plan["other_account_mentions"], 1)
        self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
        self.assert_erased(me, before)

    # ----- 바뀐 행, 바뀐 상태, 중간 실패 -----

    def test_changed_or_new_row_after_plan_stops(self):
        me = self.add(Person("me"))
        code_row = me.identity.pop(7)
        self.drop("identity", code_row)
        plan = self.make_plan(me)
        self.put("identity", {**me.identity[6], "failCount": 2})
        self.refuses(me, tool.CHANGED, "ROWS_CHANGED_SINCE_PLAN", self.execute_args(plan))
        self.put("identity", me.identity[6])
        self.put("identity", code_row)
        self.refuses(me, tool.CHANGED, "ROWS_CHANGED_SINCE_PLAN", self.execute_args(plan))

    def test_status_change_during_erase_deletes_nothing(self):
        verified, unverified = Person("me"), Person("me", verified=False)
        # version이 그대로인 경우도 막아야 한다. 그래서 속성을 하나씩만 바꾼다.
        for person, change in ((verified, {"accountStatus": "ACTIVE"}), (verified, {"devAiAccess": "GRANTED"}),
                               (verified, {"version": 4}), (unverified, {"accountStatus": "ACTIVE"}),
                               (unverified, {"version": 4}), (unverified, {"devAiAccess": "GRANTED"}),
                               (unverified, {"mcpRevokedAfter": 1}), (unverified, {"revokedAfter": 1})):
            with self.subTest(verified=person.verified, change=change):
                self.setUp()
                self.add(person)
                before = self.dump()
                code, lines = self.during_erase(person, self.make_plan(person), lambda: self.put(
                    "status", {**person.status, **change}))
                self.assertEqual((code, lines), (tool.CHANGED, [{"stopped": "ACCOUNT_STATUS_CHANGED"}]))
                self.assertEqual(self.dump().keys(), before.keys())
                self.assertEqual([(e["step"], e["result"]) for e in self.entries()],
                                 [("erase_started", "OK"), ("erase_interrupted", "ACCOUNT_STATUS_CHANGED")])

    def test_rerun_after_failure_or_lost_response_finishes(self):
        real = tool.erase
        for person in (Person("me"), Person("me", verified=False)):
            for lost_response in (False, True):
                with self.subTest(verified=person.verified, lost_response=lost_response):
                    self.setUp()
                    self.add(person)
                    before, plan = self.dump(), self.make_plan(person)

                    def fail(*arguments):
                        if lost_response:
                            real(*arguments)
                        raise ConnectionError(person.email)
                    with mock.patch.object(tool, "erase", fail):
                        code, lines = self.run_tool(person, *self.execute_args(plan))
                    self.assertEqual((code, lines), (tool.FAILED, [{"stopped": "UNEXPECTED_ERROR", "type": "ConnectionError"}]))
                    self.assertEqual(self.entries()[-1]["result"], "RESULT_UNKNOWN")
                    self.assertEqual(self.run_tool(person, *self.execute_args(plan))[0], tool.OK)
                    self.assert_erased(person, before)
                    self.assert_no_personal_data(person)

    def test_verify_finds_row_written_after_erase(self):
        me = self.add(Person("me"))
        plan = self.make_plan(me)
        self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
        self.put("identity", me.identity[6])
        code, lines = self.verify(me, plan)
        self.assertEqual((code, lines[0]["remaining"], self.entries()[-1]["result"]), (tool.LEFTOVER, 1, "ROWS_REMAIN"))

    def test_account_over_one_transaction_is_refused_not_split(self):
        me = Person("me", verified=False)
        me.identity += [{"pk": "ACCT#" + me.id, "sk": f"EXT#google#{i}"} for i in range(99 - me.total())]
        self.add(me)
        extra = {"pk": "ACCT#" + me.id, "sk": "EXT#google#one-more"}
        self.put("identity", extra)
        self.refuses(me, tool.REFUSED, "TOO_MANY_ROWS", self.plan_args())
        self.drop("identity", extra)
        code, lines = self.run_tool(me, *self.execute_args(self.make_plan(me)))  # 상태 확인 1개를 더해 정확히 100개
        self.assertEqual((code, lines[0].get("total")), (tool.OK, 99))

    # ----- 대장 -----

    def test_ledger_has_what_erasing_again_after_restore_needs(self):
        me = self.add(Person("me"))
        self.assertEqual(self.run_tool(me, *self.execute_args(self.make_plan(me)))[0], tool.OK)
        self.assertEqual([e["step"] for e in self.entries()], ["erase_started", "erase_finished", "verified_zero"])
        basis = tool.utc(json.loads(self.plan_file.read_text())["createdAt"])
        for entry in self.entries():
            self.assertEqual({k: v for k, v in entry.items() if k not in ("at", "step", "counts")}, {
                "accountId": me.id, "target": "suspended_account", "basis_at": basis, "ticket": TICKET, "result": "OK",
                "approval": APPROVAL, "executor": "local", "tool_version": tool.TOOL_VERSION})
        self.assertEqual(self.entries()[1]["counts"]["profile"], 1)
        self.assertEqual([p.stat().st_mode & 0o777 for p in (self.plan_file, self.ledger)], [0o600, 0o600])
        self.assert_no_personal_data(me)

    def test_ledger_must_exist_be_private_and_writable(self):
        me = self.add(Person("me"))
        good = self.execute_args(self.make_plan(me))
        for mode in (0o644, 0o640, 0o700):
            self.ledger.chmod(mode)
            self.refuses(me, tool.REFUSED, "LEDGER_NOT_PRIVATE", good)
        self.ledger.chmod(0o600)
        real = self.dir / "real"
        self.ledger.rename(real)
        self.refuses(me, tool.REFUSED, "LEDGER_NOT_WRITABLE", good)
        self.ledger.symlink_to(real)
        self.refuses(me, tool.REFUSED, "LEDGER_NOT_WRITABLE", good)
        self.ledger.unlink()
        real.rename(self.ledger)
        with mock.patch.object(tool.os, "fsync", side_effect=OSError):
            self.refuses(me, tool.REFUSED, "LEDGER_NOT_WRITABLE", good)
        self.ledger.write_text("broken\n")
        self.refuses(me, tool.REFUSED, "LEDGER_UNREADABLE", good)
        self.ledger.write_text("")
        for flag in ("--ledger", "--approval"):
            at = good.index(flag)
            self.refuses(me, tool.USAGE, "LEDGER_AND_APPROVAL_REQUIRED", good[:at] + good[at + 2:])
        at = good.index("--approval")
        self.refuses(me, tool.USAGE, "INVALID_ARGUMENTS", [*good[:at + 1], me.email, *good[at + 2:]])

    def test_unfinished_request_with_another_ticket_blocks(self):
        me = self.add(Person("me"))
        good = self.execute_args(self.make_plan(me))
        entry = {"accountId": me.id, "ticket": "DSR-20261222-0001", "step": "erase_interrupted"}
        self.ledger.write_text(json.dumps(entry) + "\n")
        self.refuses(me, tool.REFUSED, "OTHER_REQUEST_IN_PROGRESS", good)
        self.ledger.write_text(json.dumps({**entry, "step": "verified_zero"}) + "\n")
        self.assertEqual(self.run_tool(me, *good)[0], tool.OK)

    # ----- 거부 -----

    def test_every_confirmation_is_required(self):
        me = self.add(Person("me"))
        good = self.execute_args(self.make_plan(me))

        def without(flag, value=None):
            at = good.index(flag)
            return good[:at] + ([flag, value] if value else []) + good[at + (1 if flag == "--execute" else 2):]
        self.refuses(me, tool.REFUSED, "EXECUTE_FLAG_MISSING", without("--execute"))
        self.refuses(me, tool.REFUSED, "CONFIRMATION_MISMATCH", without("--confirm"))
        self.refuses(me, tool.REFUSED, "CONFIRMATION_MISMATCH", without("--confirm", f"ERASE {TICKET} 1"))
        self.refuses(me, tool.REFUSED, "PLAN_HASH_MISMATCH", without("--plan-hash"))
        self.refuses(me, tool.REFUSED, "PLAN_HASH_MISMATCH", without("--plan-hash", "0" * 64))
        self.refuses(me, tool.REFUSED, "PLAN_TICKET_MISMATCH", without("--ticket", "DSR-20261223-0002"))
        self.refuses(self.other, tool.REFUSED, "PLAN_ACCOUNT_MISMATCH", good)
        self.refuses(me, tool.REFUSED, "LEDGER_NOT_WRITABLE", without("--ledger", str(self.dir / "none" / "x")))
        with mock.patch.object(tool.time, "time", lambda: NOW + tool.PLAN_SECONDS + 60):
            self.refuses(me, tool.REFUSED, "PLAN_EXPIRED", good)
        with tool.open_ledger(argparse.Namespace(ledger=str(self.ledger), approval=APPROVAL, ticket=TICKET), self.target):
            self.refuses(me, tool.REFUSED, "LEDGER_IN_USE", good)
        edited = json.loads(self.plan_file.read_text())
        edited["rows"].popitem()
        self.plan_file.write_text(json.dumps(edited))
        self.refuses(me, tool.REFUSED, "PLAN_HASH_MISMATCH", good)

    def test_only_suspended_and_revoked_accounts_are_accepted(self):
        for state in ("ACTIVE", "WITHDRAWN"):
            self.refuses(self.add(Person("me", state=state)), tool.REFUSED, "ACCOUNT_NOT_SUSPENDED", self.plan_args())
        self.refuses(self.add(Person("me", access="GRANTED")), tool.REFUSED, "ACCOUNT_NOT_REVOKED", self.plan_args())
        self.refuses(Person("ghost"), tool.REFUSED, "STATUS_ROW_MISSING", self.plan_args())

    def test_open_access_markers_stop(self):
        for verified in (True, False):
            me = self.add(Person("me", verified=verified))
            for marker in ({"pk": "REVOKE_PENDING#" + me.id, "sk": "REVOKE"}, {"pk": "GRANT_PENDING#" + me.id, "sk": "GRANT"}):
                self.put("identity", {**marker, "createdAt": NOW})
                self.refuses(me, tool.REFUSED, "ACCESS_CHANGE_NOT_FINISHED", self.plan_args())
                self.put("identity", {**marker, "createdAt": NOW, "resolvedAt": NOW})
            # 종결된 표식: 정지된 계정은 상태 행 단계까지 남기고, 미인증 계정은 가입 정보와 함께 지운다.
            plan = self.make_plan(me)
            self.assertEqual((plan["deferred"].get("access_marker"), plan["rows"].get("access_marker")),
                             (2, None) if verified else (None, 2))
            self.plan_file.unlink()

    def test_unknown_row_with_this_account_stops(self):
        me = self.add(Person("me"))
        for table, row in (("identity", {"pk": "ACCT#" + me.id, "sk": "NEWKIND"}),
                           ("identity", {"pk": "NEWKIND#1", "sk": "X", "accountId": me.id}),
                           ("handoff", {"nonceHash": "x", "newField": me.id}),
                           ("oauth", {"pk": "NewKind#1", "accountId": me.id}),
                           ("oauth", {"pk": "NewKind#1", "payload": {"deep": [{"owner": me.id}]}})):
            self.put(table, row)
            self.refuses(me, tool.REFUSED, "UNKNOWN_ROWS_FOUND", self.plan_args())
            self.drop(table, row)
        self.make_plan(me)

    def product_rows(self, person):
        """서비스 코드가 쓰는 모양 그대로의 다른 제품 이용 기록. (종류, 행)"""
        session = {"accountId": person.id, "schemaVersion": 1, "ttl": NOW + 999}
        acct = {"pk": "ACCT#" + person.id, "sk": "ENT#FINANCE_HARNESS", "grantedAt": NOW, "source": "operator"}
        return [("general_session", {**session, "pk": "GSESS#" + person.id, "sk": "SESSION", "tokenHash": sha("g")}),
                ("general_session", {**session, "pk": "GSESS#" + person.id, "sk": "SESSION", "revokedAt": NOW}),
                ("general_session_token", {**session, "pk": "GSESS_TOKEN#" + sha("g" + person.id), "sk": "TOKEN"}),
                ("finance_entitlement", {**acct, "state": "GRANTED"}),
                ("finance_entitlement", {**acct, "state": "REVOKED", "revokedAt": NOW})]

    def test_product_records_stop_until_the_contract_decides(self):
        """삭제할 때의 처리가 정해지지 않은 기록이다. 지우지도, 남긴 채 진행하지도 않고 종류를 알리며 멈춘다."""
        seen = set()
        for verified in (True, False):
            me = self.add(Person("me", verified=verified))
            for kind, row in self.product_rows(me):
                with self.subTest(kind=kind, verified=verified):
                    self.put("identity", row)
                    code, lines = self.run_tool(me, *BASE)
                    self.assertEqual((code, lines[0]["undecided"], lines[0]["unknown_rows"]), (tool.OK, {kind: 1}, 0), lines)
                    self.refuses(me, tool.REFUSED, "PRODUCT_RECORDS_FOUND", self.plan_args())
                    self.drop("identity", row)
                    seen.add(kind)
            # 다른 계정의 기록은 이 계정의 삭제를 막지 않는다.
            for _, row in self.product_rows(self.other):
                self.put("identity", row)
            self.make_plan(me)
            self.plan_file.unlink()
        self.assertEqual(seen, set(tool.UNDECIDED), "멈추는 종류마다 시험이 있어야 한다")
        self.assertTrue(all(tool.UNDECIDED.values()), "멈추는 이유를 적어야 한다")
        self.assertFalse(set(tool.UNDECIDED) & (tool.ERASED | tool.DEFERRED))

    def test_product_record_written_after_plan_or_erase_is_not_missed(self):
        me = self.add(Person("me"))
        plan = self.make_plan(me)
        kind, row = self.product_rows(me)[-1]
        self.put("identity", row)
        before = self.dump()
        code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual((code, lines[-1]["stopped"], self.dump()), (tool.REFUSED, "PRODUCT_RECORDS_FOUND", before))
        self.drop("identity", row)
        self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
        self.put("identity", row)
        code, lines = self.verify(me, plan)
        self.assertEqual((code, lines[-1]["remaining"], lines[-1]["undecided"]), (tool.LEFTOVER, 1, {kind: 1}), lines)

    def test_unverified_account_with_any_access_or_connection_needs_review(self):
        me = self.add(Person("me", verified=False))
        for extra in ({"devAiAccess": "REVOKED"}, {"revokedAfter": 1}, {"mcpRevokedAfter": 1}):
            self.put("status", {**me.status, **extra})
            self.refuses(me, tool.REFUSED, "UNVERIFIED_ACCOUNT_NEEDS_REVIEW", self.plan_args())
        self.put("status", me.status)
        self.put("identity", {**me.identity[0], "verifiedAt": NOW})
        self.refuses(me, tool.REFUSED, "UNVERIFIED_ACCOUNT_NEEDS_REVIEW", self.plan_args())
        self.put("identity", me.identity[0])
        rows = [("oauth", {"pk": kind + "#x", "accountId": me.id}) for kind in (
            "Consent", "GrantHistory", "Grant", "RevokeRetry", "RevokedChain", "AccessToken", "RefreshToken",
            "AuthorizationCode", "Session", "DisconnectOp")]
        rows += [("identity", {"pk": "RT#x", "sk": "TOKEN", "accountId": me.id}),
                 ("identity", {"pk": "ACCT#" + me.id, "sk": "RFAM#x"}), ("handoff", {"nonceHash": "x", "accountId": me.id})]
        for table, row in rows:
            self.put(table, row)
            self.refuses(me, tool.REFUSED, "UNVERIFIED_HAS_CONNECTION_RECORDS", self.plan_args())
            self.drop(table, row)
        self.make_plan(me)

    def test_wrong_table_region_or_endpoint_is_refused(self):
        def changed(flag, value):
            args = list(BASE)
            args[args.index(flag) + 1] = value
            return args
        for flag in ("--identity-table", "--account-status-table", "--handoff-table", "--oauth-table"):
            self.refuses(self.other, tool.REFUSED, "TABLE_NOT_ALLOWED", changed(flag, "some-other-table"))
        self.refuses(self.other, tool.REFUSED, "REGION_NOT_ALLOWED", changed("--region", "us-east-1"))
        self.refuses(self.other, tool.REFUSED, "LOCAL_ENDPOINT_NOT_LOOPBACK",
                     changed("--local-endpoint", "http://dynamodb.example.test"))
        self.refuses(self.other, tool.USAGE, "INVALID_ARGUMENTS", [*BASE, "--email", self.other.email])
        self.assert_no_personal_data(self.other)

    def test_real_target_must_match_trusted_parameters(self):
        names = {"identity-table": "id-t", "account-status-table": "st-t", "handoff-table": "ho-t",
                 "aws-account-id": "111122223333", "region": tool.REGION}
        clients = {name: mock.Mock() for name in ("sts", "ssm", "dynamodb")}
        clients["sts"].get_caller_identity.return_value = {
            "Account": "111122223333", "Arn": "arn:aws:sts::111122223333:assumed-role/eraser/someone@example.test"}
        clients["ssm"].get_parameter.side_effect = lambda Name, WithDecryption: {
            "Parameter": {"Value": names[Name.rsplit("/", 1)[1]]}}
        good = dict(region=tool.REGION, identity_table="id-t", account_status_table="st-t", handoff_table="ho-t",
                    oauth_table=tool.OAUTH_TABLE, local_endpoint=None, aws_account_id="111122223333")

        def refused(**change):
            with self.assertRaises(tool.Stop) as stop:
                tool.connect(argparse.Namespace(**{**good, **change}))
            return stop.exception.code
        clean = {k: v for k, v in os.environ.items() if not k.startswith("AWS_ENDPOINT_URL")}
        with mock.patch.object(tool.boto3, "client", lambda name, **_k: clients[name]), \
                mock.patch.dict(os.environ, clean, clear=True):
            target = tool.connect(argparse.Namespace(**good))
            self.assertEqual((target.tables["identity"], target.executor), ("id-t", "eraser"))
            self.assertEqual(refused(identity_table="x"), "TABLE_NOT_ALLOWED")
            self.assertEqual(refused(oauth_table="x"), "TABLE_NOT_ALLOWED")
            self.assertEqual(refused(aws_account_id="999999999999"), "AWS_ACCOUNT_MISMATCH")
            self.assertEqual(refused(aws_account_id=None), "AWS_ACCOUNT_REQUIRED")
            with mock.patch.dict(os.environ, {"AWS_ENDPOINT_URL_DYNAMODB": "http://x"}):
                self.assertEqual(refused(), "ENDPOINT_OVERRIDE_NOT_ALLOWED")
            names["region"] = "us-east-1"
            self.assertEqual(refused(), "TRUSTED_TARGET_MISMATCH")

    # ----- 만료된 연결 진행 기록 정리 -----

    def test_cleanup_removes_only_expired_unlinked_login_starts(self):
        old = NOW - 2 * tool.CLEANUP_GRACE_SECONDS
        expired = [{"pk": f"LoginInteraction#old-{i}", "cid": "c", "expiresAt": old} for i in range(4)]
        kept = [{"pk": "LoginInteraction#live", "expiresAt": NOW + 600}, {"pk": "LoginInteraction#just", "expiresAt": NOW - 5},
                {"pk": "LoginInteraction#linked", "accountId": self.other.id, "expiresAt": old},
                {"pk": "LoginInteraction#noexpiry"}, {"pk": "AuthTx#old-flow-0001", "expiresAt": old}]
        baseline = self.dump()
        for row in kept:
            self.put("oauth", row)
        after_kept = self.dump()
        for row in expired:
            self.put("oauth", row)
        full = self.dump()
        code, lines = self.run_tool(None, "cleanup", *BASE)
        self.assertEqual((code, lines[0]["expired"], self.dump()), (tool.OK, 4, full))
        run = ["cleanup", *BASE, "--ticket", TICKET, "--ledger", str(self.ledger), "--approval", APPROVAL, "--execute"]
        self.refuses(None, tool.REFUSED, "CONFIRMATION_MISMATCH", run)
        self.refuses(None, tool.REFUSED, "CONFIRMATION_MISMATCH", [*run, "--confirm", "CLEANUP 5"])
        real, calls = self.db.delete_item, []

        def flaky(**arguments):  # 하나는 저장소 오류, 하나는 지우기 직전에 계정과 이어진 경우다.
            calls.append(arguments["Key"])
            if len(calls) == 1:
                raise tool.ClientError({"Error": {"Code": "InternalServerError"}}, "DeleteItem")
            if len(calls) == 2:
                self.db.put_item(TableName=T["oauth"], Item={**arguments["Key"], "expiresAt": {"N": str(old)},
                                                             "accountId": {"S": self.other.id}})
            return real(**arguments)
        with mock.patch.object(self.db, "delete_item", flaky), mock.patch.object(tool, "connect", lambda _a: self.target):
            code, lines = self.run_tool(None, *run, "--confirm", "CLEANUP 4")
        self.assertEqual((code, lines[0]), (tool.FAILED, {"step": "cleanup", "deleted": 2, "skipped": 1, "failed": 1}))
        code, lines = self.run_tool(None, *run, "--confirm", "CLEANUP 1")
        self.assertEqual((code, lines[0]["deleted"]), (tool.OK, 1))
        self.db.delete_item(TableName=T["oauth"], Key=calls[1])
        self.assertEqual(self.dump(), after_kept)
        self.assertTrue(baseline.items() <= after_kept.items())

    # ----- 서비스 코드와의 대조 -----

    def test_every_identity_key_in_service_code_is_known(self):
        """서비스가 새 종류의 행을 쓰기 시작하면 이 시험이 실패한다. 그때 삭제 도구에도 넣을지 정한다."""
        source = "\n".join(p.read_text(encoding="utf-8") for p in (
            ROOT / "platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/adapter/dynamodb").glob("*.java"))
        self.assertEqual(set(re.findall(r'"([A-Za-z_-]+#(?:google#)?)', source)), {
            "ACCT#", "EMAIL#", "LOGIN#", "EXT#google#", "RT#", "RFAM#", "AUDIT#", "REVOKE_PENDING#",
            "CRED#",
            # 삭제할 때의 처리가 정해지지 않았다. 이 도구는 종류를 알리고 멈춘다(tool.UNDECIDED).
            "GSESS#", "GSESS_TOKEN#", "ENT#",
            # 계정 번호가 없고 ttl로 만료되는 행. 이 도구는 지우지 않는다.
            "RL#", "CONSENT#", "OAUTHSTATE#", "LOGINFAIL-ANON#"})
        self.assertEqual(set(re.findall(r'_SK = "([A-Z]+)"', source)),
                         {"PROFILE", "REVOKE", "LOGINFAIL", "CODESENDS", "EMAILCODE", "CODEATTEMPTS", "TOKEN", "SESSION"})
        # 서비스는 부여 표식을 더 쓰지 않는다(RPL-561). 예전에 쓴 행이 남아 있을 수 있어 도구는 계속 처리한다.
        self.assertIn("GRANT_PENDING#", tool.MARKERS)
        # ENT# 아래에 다른 제품의 자격이 생기면 여기서 드러난다.
        self.assertEqual(set(re.findall(r'"(ENT#[A-Za-z_-]*)"', source)), {tool.FINANCE_ENTITLEMENT_SK})


if __name__ == "__main__":
    if not ENDPOINT:
        sys.exit("DYNAMODB_LOCAL_ENDPOINT가 필요하다. 시험은 DynamoDB Local에만 연결한다.")
    unittest.main()
