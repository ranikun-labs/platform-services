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
TICKET = "DSR-20261223-0001"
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

    def __init__(self, name, verified=True, revoked=True, tokens=1):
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
        self.status = {"accountId": self.id, "accountStatus": "ACTIVE" if verified else "INACTIVE", "version": 3,
                       "updatedAt": NOW, **({"devAiAccess": "REVOKED"} if revoked else {"devAiAccess": "GRANTED"})}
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
            # 아래 네 행에는 계정 번호가 없다. 고리(grant, chain, cid, consentRef)로만 이 계정과 이어진다.
            {"pk": "RevokeRetry#old-" + self.grant, "retryGrantId": "old-" + self.grant, "retryPending": "1", "nextAt": NOW},
            {"pk": "RevokedChain#" + chain, "model": "RevokedChain", "chain": chain, "ttl": NOW + 9},
            {"pk": "AuthTx#" + self.cid, "startedAt": NOW, "expiresAt": NOW, "ttl": NOW},
            {"pk": "AuthTx#other-flow-" + name, "startedAt": NOW, "boundRef": ref, "ttl": NOW},
        ] + [{"pk": f"AccessToken#{sha(name + str(i))}", "model": "AccessToken", **me, "grantId": self.grant,
              "payload": {**me, "pad": "x" * 2000}} for i in range(tokens)]

    def total(self):
        return len(self.identity) + len(self.oauth) + len(self.handoff)

    def secrets(self):
        return [self.id, self.login, self.email, self.email_pk[6:], self.grant, self.nonce, "$2a$fake", sha("rt" + self.login)]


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
        self.other = self.add(Person("bystander", tokens=3, revoked=False))
        # 특정 계정의 것이 아닌 공용 행. 어떤 삭제에서도 남아야 한다.
        self.put("oauth", {"pk": "ClientEpoch#claude", "epoch": 4})
        self.put("identity", {"pk": "RL#login#abc#1", "sk": "WINDOW", "ttl": NOW + 9})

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

    def execute_args(self, plan):
        return ["execute", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file), "--plan-hash", plan["plan_hash"],
                "--ledger", str(self.ledger), "--confirm", plan["confirm"], "--execute"]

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
        return {json.dumps([table, *(typed(row[n]) if n in row else None for n in ("pk", "sk", "nonceHash")), None])
                for table in ("identity", "oauth", "handoff") for row in getattr(person, table)}

    def assert_no_personal_data(self, *people):
        files = "".join(p.read_text() for p in self.dir.iterdir())
        for person in people:
            for secret in person.secrets():
                self.assertNotIn(secret, self.output)
                self.assertNotIn(secret, files)

    # ----- 전체 삭제 -----

    def test_erases_verified_account_and_nothing_else(self):
        me = self.add(Person("me", tokens=45))
        before = self.dump()
        plan = self.make_plan(me)
        self.assertEqual(plan["total"], me.total())
        self.assertEqual(self.dump(), before, "plan은 읽기만 한다")
        code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual(code, tool.OK, lines)
        self.assertEqual((lines[0]["total"], lines[1]["remaining"]), (me.total(), 0))
        self.assert_erased(me, before)
        code, lines = self.run_tool(me, "verify", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file),
                                    "--plan-hash", plan["plan_hash"], "--ledger", str(self.ledger))
        self.assertEqual((code, lines[0]["remaining"], lines[0]["status_row_kept"]), (tool.OK, 0, 1))
        self.assert_no_personal_data(me, self.other)
        entries = [json.loads(line) for line in self.ledger.read_text().splitlines()]
        self.assertEqual([e["step"] for e in entries], ["erase_started", "erase_finished", "verified_zero", "verified_zero"])
        self.assertTrue(all(set(e) == {"ticket", "at", "step", "counts"} for e in entries))
        self.assertEqual([p.stat().st_mode & 0o777 for p in (self.plan_file, self.ledger)], [0o600, 0o600])

    def test_erases_unverified_account(self):
        me = self.add(Person("me", verified=False))
        before = self.dump()
        code, lines = self.run_tool(me, *self.execute_args(self.make_plan(me)))
        self.assertEqual(code, tool.OK, lines)
        self.assertFalse(lines[1]["email_verified"])
        self.assert_erased(me, before)

    def test_inventory_is_default_and_read_only(self):
        me = self.add(Person("me"))
        before = self.dump()
        code, lines = self.run_tool(me, *BASE)
        self.assertEqual((code, lines[0]["step"], lines[0]["total"]), (tool.OK, "inventory", me.total()))
        self.assertEqual(self.dump(), before)

    def test_reads_every_page(self):
        me = self.add(Person("me", tokens=30))
        real, pages = self.db.scan, []

        def small_pages(**arguments):
            pages.append(1)
            return real(**arguments, Limit=3)
        with mock.patch.object(self.db, "scan", small_pages), mock.patch.object(tool, "connect", lambda _a: self.target):
            code, lines = self.run_tool(me, *BASE)
        self.assertGreater(len(pages), 20)
        self.assertEqual((code, lines[0]["total"]), (tool.OK, me.total()))

    # ----- 다른 사람 보호 -----

    def test_email_already_taken_over_by_new_account_is_kept(self):
        me, new = Person("me", verified=False), Person("me", verified=False)
        new.login, new.identity[3]["pk"], new.identity[5]["loginId"] = "new-login", "LOGIN#new-login", "new-login"
        self.add(me)
        self.add(new)  # 같은 이메일로 다시 가입: 잠금과 횟수 행의 주인이 새 계정이다.
        before = self.dump()
        plan = self.make_plan(me)
        self.assertEqual((plan["rows"].get("email_lock"), plan["other_accounts_with_same_email"]), (None, 1))
        code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual(code, tool.OK, lines)
        me.identity = me.identity[3:]
        self.assert_erased(me, before)

    def test_email_taken_over_after_plan_stops_before_deleting(self):
        me = self.add(Person("me", verified=False))
        plan = self.make_plan(me)
        self.put("identity", {**me.identity[0], "accountId": str(uuid.uuid4())})
        self.refuses(me, tool.CHANGED, "ROW_OWNER_CHANGED_SINCE_PLAN", self.execute_args(plan))

    def test_email_taken_over_between_read_and_delete_is_kept(self):
        me = self.add(Person("me", verified=False))
        plan, real, winner = self.make_plan(me), tool.delete_batch, str(uuid.uuid4())

        def race(*arguments):
            self.put("identity", {**me.identity[0], "accountId": winner})
            return real(*arguments)
        with mock.patch.object(tool, "delete_batch", race):
            code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual((code, lines[-1]["stopped"]), (tool.CHANGED, "ROW_CHANGED_DURING_ERASE"))
        # 다시 계획하면 새 주인의 잠금을 뺀 나머지를 끝낸다.
        self.assertEqual(self.run_tool(me, *self.execute_args(self.make_plan(me)))[0], tool.OK)
        lock = self.db.get_item(TableName=T["identity"], Key={"pk": {"S": me.email_pk}, "sk": {"S": "OWNER"}})["Item"]
        self.assertEqual(lock["accountId"]["S"], winner)

    def test_same_email_registered_after_erase_does_not_fail_verify(self):
        me = self.add(Person("me"))
        plan = self.make_plan(me)
        self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
        self.put("identity", {**me.identity[0], "accountId": str(uuid.uuid4())})
        self.assertEqual(self.run_tool(me, "verify", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file),
                                       "--plan-hash", plan["plan_hash"], "--ledger", str(self.ledger))[0], tool.OK)

    def test_mention_in_another_accounts_history_is_reported_not_deleted(self):
        me = self.add(Person("me"))
        self.put("identity", {"pk": "ACCT#" + self.other.id, "sk": "AUDIT#1#x", "takenOverBy": me.id})
        before = self.dump()
        plan = self.make_plan(me)
        self.assertEqual(plan["other_account_mentions"], 1)
        self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
        self.assert_erased(me, before)

    # ----- 바뀐 행과 중간 실패 -----

    def test_changed_or_new_row_after_plan_stops(self):
        me = self.add(Person("me"))
        plan = self.make_plan(me)
        self.put("identity", {**me.identity[6], "failCount": 2})
        self.refuses(me, tool.CHANGED, "ROWS_CHANGED_SINCE_PLAN", self.execute_args(plan))
        self.put("identity", me.identity[6])
        self.put("oauth", {"pk": "AccessToken#new", "accountId": me.id, "clientId": "claude"})
        self.refuses(me, tool.CHANGED, "ROWS_CHANGED_SINCE_PLAN", self.execute_args(plan))

    def test_failed_batch_deletes_none_of_its_rows_and_rerun_finishes(self):
        me = self.add(Person("me", tokens=45))
        before, plan, real, calls = self.dump(), self.make_plan(me), tool.delete_batch, []

        def third_batch_has_changed_row(target, account, version, batch):
            calls.append(len(batch))
            if len(calls) == 3:
                victim = next(row for row in batch if row.kind == "oauth_AccessToken")
                self.db.put_item(TableName=T["oauth"], Item={**victim.item, "touched": {"N": "1"}, "clientId": {"S": "z"}})
                try:
                    return real(target, account, version, batch)
                finally:
                    self.db.put_item(TableName=T["oauth"], Item=victim.item)
            return real(target, account, version, batch)
        with mock.patch.object(tool, "delete_batch", third_batch_has_changed_row):
            code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual((code, lines[-1]["stopped"], lines[0]["finished"]), (tool.CHANGED, "ROW_CHANGED_DURING_ERASE", False))
        self.assertEqual(lines[0]["total"], sum(calls[:2]))
        self.assertEqual(len(before) - len(self.dump()), sum(calls[:2]), "실패한 묶음의 행은 하나도 지워지지 않는다")
        code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual((code, lines[0]["total"]), (tool.OK, me.total() - sum(calls[:2])))
        self.assert_erased(me, before)

    def test_resume_after_failure_at_every_batch(self):
        for lost_response in (False, True):
            with self.subTest(lost_response=lost_response):
                self.setUp()
                me = self.add(Person("me", tokens=25))
                before, plan, real, step = self.dump(), self.make_plan(me), tool.delete_batch, [0]

                def one_then_fail(*arguments):
                    step[0] += 1
                    if step[0] % 2 == 0:
                        if lost_response:
                            real(*arguments)
                        raise ConnectionError(me.email)
                    return real(*arguments)
                runs = 0
                with mock.patch.object(tool, "delete_batch", one_then_fail):
                    while (result := self.run_tool(me, *self.execute_args(plan)))[0] != tool.OK:
                        self.assertEqual(result[1][-1], {"stopped": "UNEXPECTED_ERROR", "type": "ConnectionError"})
                        runs += 1
                        self.assertLess(runs, 20)
                self.assertGreater(runs, 1)
                self.assert_erased(me, before)
                self.assert_no_personal_data(me)

    def test_replan_after_failure_still_finds_every_row(self):
        me = self.add(Person("me", tokens=25))
        before, real, step = self.dump(), tool.delete_batch, [0]

        def one_then_fail(*arguments):
            step[0] += 1
            if step[0] % 2 == 0:
                raise ConnectionError()
            return real(*arguments)
        with mock.patch.object(tool, "delete_batch", one_then_fail):
            while self.run_tool(me, *self.execute_args(self.make_plan(me)))[0] != tool.OK:
                self.assertLess(step[0], 40)
        self.assert_erased(me, before)

    def test_access_restored_during_erase_stops(self):
        me = self.add(Person("me"))
        plan, real = self.make_plan(me), tool.delete_batch

        def race(*arguments):
            self.put("status", {**me.status, "devAiAccess": "GRANTED", "version": 4})
            return real(*arguments)
        with mock.patch.object(tool, "delete_batch", race):
            code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual((code, lines[0]["total"], lines[-1]["stopped"]), (tool.CHANGED, 0, "ACCOUNT_STATUS_CHANGED"))

    def test_verify_finds_row_whose_link_is_gone(self):
        me = self.add(Person("me"))
        plan = self.make_plan(me)
        self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
        retry = next(row for row in me.oauth if row["pk"].startswith("RevokeRetry#"))
        self.put("oauth", retry)
        code, lines = self.run_tool(me, "verify", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file),
                                    "--plan-hash", plan["plan_hash"], "--ledger", str(self.ledger))
        self.assertEqual((code, lines[0]["remaining"]), (tool.LEFTOVER, 1))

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
        with tool.open_ledger(str(self.ledger), TICKET):
            self.refuses(me, tool.REFUSED, "LEDGER_IN_USE", good)
        edited = json.loads(self.plan_file.read_text())
        edited["rows"].popitem()
        self.plan_file.write_text(json.dumps(edited))
        self.refuses(me, tool.REFUSED, "PLAN_HASH_MISMATCH", good)

    def test_account_must_be_revoked_and_fully_known(self):
        plan_args = ["plan", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file)]
        self.refuses(self.other, tool.REFUSED, "ACCOUNT_NOT_REVOKED", plan_args)
        self.refuses(Person("ghost"), tool.REFUSED, "STATUS_ROW_MISSING", plan_args)
        me = self.add(Person("me"))
        pending = {"pk": "REVOKE_PENDING#" + me.id, "sk": "REVOKE", "createdAt": NOW}
        self.put("identity", pending)
        self.refuses(me, tool.REFUSED, "REVOKE_NOT_FINISHED", plan_args)
        self.put("identity", {**pending, "resolvedAt": NOW})
        for table, row in (("identity", {"pk": "ACCT#" + me.id, "sk": "NEWKIND"}),
                           ("identity", {"pk": "NEWKIND#1", "sk": "X", "accountId": me.id}),
                           ("oauth", {"pk": "NewKind#1", "accountId": me.id})):
            self.put(table, row)
            self.refuses(me, tool.REFUSED, "UNKNOWN_ROWS_FOUND", plan_args)
            self.drop(table, row)
        self.assertFalse(self.plan_file.exists())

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
        clients["sts"].get_caller_identity.return_value = {"Account": "111122223333"}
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
            self.assertEqual(tool.connect(argparse.Namespace(**good)).tables["identity"], "id-t")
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
        run = ["cleanup", *BASE, "--ticket", TICKET, "--ledger", str(self.ledger), "--execute"]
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
            "ACCT#", "EMAIL#", "LOGIN#", "EXT#google#", "RT#", "RFAM#", "AUDIT#", "REVOKE_PENDING#", "GRANT_PENDING#",
            "CRED#",
            # 계정 번호가 없고 짧은 TTL로 사라지는 행. 이 도구는 지우지 않는다.
            "RL#", "CONSENT#", "OAUTHSTATE#", "LOGINFAIL-ANON#"})
        self.assertEqual(set(re.findall(r'_SK = "([A-Z]+)"', source)),
                         {"PROFILE", "REVOKE", "LOGINFAIL", "CODESENDS", "EMAILCODE", "CODEATTEMPTS", "TOKEN"})


if __name__ == "__main__":
    if not ENDPOINT:
        sys.exit("DYNAMODB_LOCAL_ENDPOINT가 필요하다. 시험은 DynamoDB Local에만 연결한다.")
    unittest.main()
