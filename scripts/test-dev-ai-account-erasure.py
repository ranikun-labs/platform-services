#!/usr/bin/env python3
"""dev_ai_account_erasure.py 시험. DynamoDB Local에만 연결한다. AWS는 호출하지 않는다.

실행: DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-account-erasure.py
(탈퇴 문서 삭제 기한 확인 도구 시험 test-dev-ai-withdrawal-deadline-check.py도 같은 실행에서 돈다, RPL-633)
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
import threading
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
DAY = 86400
OLD = NOW - 8 * DAY  # 정리 기준(7일)이 지난 가입 시각
T = tool.LOCAL_TABLES
CLIENT = "https://chatgpt.com/oauth/client.json"  # 공식 앱은 주소를 client_id로 쓴다(RPL-605). 키에 "/"와 ":"가 들어간다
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
        lock = {"pk": self.email_pk, "sk": "OWNER", "accountId": self.id, "pendingExpiresAt": OLD + DAY, "schemaVersion": 1}
        self.identity = [
            {**lock, **({"verifiedAt": NOW} if verified else {})},
            {"pk": self.email_pk, "sk": "CODESENDS", "windowStart": NOW, "attemptCount": 1, "ttl": NOW + 999},
            {"pk": self.email_pk, "sk": "CODEATTEMPTS", "windowStart": NOW, "attemptCount": 1, "ttl": NOW + 999},
            {"pk": "LOGIN#" + self.login, "sk": "OWNER", "accountId": self.id},
            {"pk": acct, "sk": "PROFILE", "primaryEmail": self.email, "createdAt": OLD, "schemaVersion": 1},
            {"pk": acct, "sk": "CRED#PASSWORD", "loginId": self.login, "passwordHash": "$2a$fake-" + name},
            {"pk": acct, "sk": "LOGINFAIL", "failCount": 1, "lockedUntil": 0, "ttl": NOW + 999},
            {"pk": acct, "sk": "EMAILCODE", "codeHash": sha("code" + name), "expiresAt": OLD + 600, "attempts": 0},
            {"pk": acct, "sk": f"AUDIT#{NOW}#{uuid.uuid4()}", "action": "REGISTER", "at": NOW},
            {"pk": acct, "sk": f"AUDIT#{NOW}#{uuid.uuid4()}", "action": "DEV_AI_REVOKE", "actor": "operator", "at": NOW},
            {"pk": acct, "sk": "CONSENT_TERMS#2026-11", "agreedAt": NOW, "ageConfirmedAt": NOW},
            {"pk": acct, "sk": "CONSENT_TERMS#2026-12", "agreedAt": NOW, "ageConfirmedAt": NOW},
        ]
        self.oauth, self.handoff = [], []
        self.status = {"accountId": self.id, "accountStatus": state or ("WITHDRAWN" if verified else "INACTIVE"), "version": 3,
                       "updatedAt": NOW}
        if verified:
            self.status.update(devAiAccess=access, mcpRevokedAfter=NOW + 10, revokedAfter=NOW + 10, withdrawnAt=NOW)
        if verified:
            self.connect(name, acct, tokens)

    def connect(self, name, acct, tokens):
        ref, me = sha("ref" + name), {"accountId": self.id, "clientId": CLIENT}
        chain = "RefreshToken#" + sha("rt" + name)
        self.identity += [
            {"pk": acct, "sk": "RFAM#fam-" + name, "createdAt": NOW, "schemaVersion": 1},
            {"pk": "RT#" + sha("login" + name), "sk": "TOKEN", "accountId": self.id, "familyId": "fam-" + name,
             "expiresAt": NOW + 999},
            {"pk": acct, "sk": "EXT#google#sub-" + name, "linkedAt": NOW},
            {"pk": "EXT#google#sub-" + name, "sk": "OWNER", "accountId": self.id, "createdAt": NOW},
            {"pk": "REVOKE_PENDING#" + self.id, "sk": "REVOKE", "createdAt": NOW, "resolvedAt": NOW},
            {"pk": "GRANT_PENDING#" + self.id, "sk": "GRANT", "createdAt": NOW, "resolvedAt": NOW},
        ]
        self.handoff = [{"nonceHash": self.nonce, **me, "interactionUid": self.uid, "expiresAt": NOW, "ttl": NOW}]
        self.oauth = [
            {"pk": f"Consent#{self.id}#{CLIENT}", **me, "consentRef": ref, "changedBy": self.cid, "grantIds": {self.grant}},
            {"pk": f"GrantHistory#{self.id}#{CLIENT}", "model": "GrantHistory", **me, "version": "v",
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

    def signed_up_with_email(self):
        """서버가 아이디를 만든 가입(RPL-673)의 행으로 바꾼다. 인증 전에는 해시와 만료 시각이 있고, 인증 뒤에는 ttl만 남는다."""
        next(row for row in self.identity if row["pk"].startswith("LOGIN#"))["serverIssued"] = True
        values = {"ttl": NOW} if self.verified else {"markerHash": sha("marker" + self.login), "expiresAt": OLD + DAY}
        self.identity.append({"pk": "ACCT#" + self.id, "sk": "SIGNUPMARKER", **values})
        return self

    def erasable(self):
        """부록 N.2에서 W4와 W5-1에 지우는 행. 도구의 분류표를 쓰지 않고 시험이 따로 정한 기대값이다."""
        return [row for row in self.identity if row["sk"] in ("OWNER", "REVOKE", "GRANT") or row["pk"].startswith("ACCT#")]

    def total(self):
        """미인증 계정은 상태 행도 함께 지운다."""
        return len(self.erasable()) + (not self.verified)

    def secrets(self):
        return [self.login, self.email, self.email_pk[6:], self.grant, self.nonce, "$2a$fake", sha("rt" + self.login)]


HUB = "local-document-hub"


def hub_partitions(account):
    return ["ACCT#" + account, *(f"RL#{account}#{kind}" for kind in ("READ", "WEB_WRITE", "AI_CREATE", "AI_UPDATE", "AI_DELETE"))]


def hub_items(account, documents=2):
    """DocumentHubItems가 쓰는 키와 속성 모양. 첫 행은 사용량이고 마지막 행은 요청 횟수다."""
    acct, one = "ACCT#" + account, {"schemaVersion": 1}
    rows = [
        {"pk": acct, "sk": "USAGE", "type": "USAGE", **one, "usedBytes": 10, "documentCount": documents, "categoryCount": 1,
         "status": "OPEN", "limitBytes": 99},
        {"pk": acct, "sk": "CAT#cat-1", "type": "CAT", **one, "name": "카테고리", "nameHash": "h", "documentCount": documents,
         "version": 1, "createdAt": NOW, "updatedAt": NOW},
        {"pk": acct, "sk": "CATNAME#h", "type": "CATNAME", **one, "categoryId": "cat-1"},
        {"pk": acct, "sk": "IDEM#document.create#k", "type": "IDEM", **one, "fingerprint": "f", "resultId": "doc-0"},
        {"pk": acct, "sk": "IDEM#category.create#k", "type": "IDEM", **one, "fingerprint": "f", "resultId": "cat-1"},
        {"pk": acct, "sk": "IDEM#mcp-fp#f", "type": "MCP_FP", **one, "resultId": "doc-0"}]
    for i in range(documents):
        rows += [{"pk": acct, "sk": f"DOC#doc-{i}", "type": "DOC", **one, "title": "제목", "titleNorm": "제목", "version": 1},
                 {"pk": acct, "sk": f"BODY#doc-{i}", "type": "BODY", **one, "content": "본문" * 2000, "version": 1}]
    return rows + [{"pk": pk, "sk": f"{period}#{NOW}", "type": "RL", **one, "count": 1, "ttl": NOW + 99}
                   for pk in hub_partitions(account)[1:] for period in ("MINUTE", "DAY")]


def hub_first_use(client, account):
    """DynamoDocumentHubStore.usageForCreate와 같은 쓰기. 사용량 항목이 없을 때만 열린 항목을 만든다."""
    try:
        client.put_item(TableName=HUB, ConditionExpression="attribute_not_exists(pk)", Item={k: typed(v) for k, v in {
            "pk": "ACCT#" + account, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "usedBytes": 0, "documentCount": 0,
            "categoryCount": 0, "status": "OPEN"}.items()})
        return True
    except client.exceptions.ConditionalCheckFailedException:
        return False


def hub_save(client, account, number):
    """DocumentHubWrites가 문서를 만들 때와 같은 거래. 사용량이 OPEN일 때만 문서와 본문이 함께 생긴다."""
    def put(kind):
        return {"Put": {"TableName": HUB, "ConditionExpression": "attribute_not_exists(pk)", "Item": {k: typed(v) for k, v in {
            "pk": "ACCT#" + account, "sk": f"{kind}#{number}", "type": kind, "schemaVersion": 1}.items()}}}
    try:
        client.transact_write_items(TransactItems=[
            {"Update": {"TableName": HUB, "Key": {"pk": typed("ACCT#" + account), "sk": typed("USAGE")},
                        "UpdateExpression": "SET usedBytes = usedBytes + :one, documentCount = documentCount + :one",
                        "ConditionExpression": "#s = :open", "ExpressionAttributeNames": {"#s": "status"},
                        "ExpressionAttributeValues": {":one": typed(1), ":open": typed("OPEN")}}}, put("DOC"), put("BODY")])
        return True
    except client.exceptions.TransactionCanceledException:
        return False


class ErasureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.target = tool.connect(argparse.Namespace(
            region=tool.REGION, identity_table=T["identity"], account_status_table=T["status"], handoff_table=T["handoff"],
            oauth_table=T["oauth"], document_hub_table=None, local_endpoint=ENDPOINT, aws_account_id=None))
        cls.db = cls.target.client

    def setUp(self):
        keys = {"identity": ("pk", "sk"), "status": ("accountId",), "handoff": ("nonceHash",), "oauth": ("pk",)}
        for name in self.db.list_tables()["TableNames"]:
            if name in (*T.values(), HUB):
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
        if person.verified:
            self.assertEqual(self.start(person)[0], tool.OK)
        code, lines = self.run_tool(person, "plan", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file))
        self.assertEqual(code, tool.OK, lines)
        return lines[0]

    def start(self, person, ticket=TICKET):
        return self.run_tool(person, "start", *BASE, "--ticket", ticket, "--ledger", str(self.ledger), "--approval", APPROVAL)

    def plan_args(self):
        return ["plan", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file)]

    def execute_args(self, plan, mail_suppression="not-listed"):
        return ["execute", *BASE, "--mail-suppression", mail_suppression, "--ticket", TICKET, "--plan", str(self.plan_file), "--plan-hash", plan["plan_hash"],
                "--ledger", str(self.ledger), "--approval", APPROVAL, "--confirm", plan["confirm"], "--execute"]

    def verify(self, person, plan):
        return self.run_tool(person, "verify", *BASE, "--ticket", TICKET, "--plan", str(self.plan_file),
                             "--plan-hash", plan["plan_hash"], "--ledger", str(self.ledger), "--approval", APPROVAL)

    def entries(self):
        return [json.loads(line) for line in self.ledger.read_text().splitlines()]

    def during_erase(self, person, plan, before_delete):
        """읽기를 마치고 지우기 직전에 before_delete가 끼어든 실행."""
        real = tool.erase_signup

        def raced(*arguments):
            before_delete()
            return real(*arguments)
        with mock.patch.object(tool, "erase_signup", raced):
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
        self.assertEqual(tool.read_status(self.target, person.id) is not None, person.verified)

    def keys_of(self, person):
        keys = {json.dumps(["identity", typed(row["pk"]), typed(row["sk"]), None, None]) for row in person.erasable()}
        return keys if person.verified else keys | {json.dumps(["status", None, None, None, typed(person.id)])}

    def left(self, report):
        return sum(report["rows"].values()) + sum(report["history_rows"].values())

    def assert_no_personal_data(self, *people):
        files = "".join(p.read_text() for p in self.dir.iterdir())
        for person in people:
            self.assertNotIn(person.id, self.output)
            self.assertNotIn(person.id, self.plan_file.read_text() if self.plan_file.exists() else "")
            for secret in person.secrets():
                self.assertNotIn(secret, self.output)
                self.assertNotIn(secret, files)

    # ----- 전체 삭제 -----

    def test_erases_withdrawn_account_and_nothing_else(self):
        me = self.add(Person("me", tokens=45))
        before = self.dump()
        plan = self.make_plan(me)
        self.assertEqual((plan["total"], self.dump()), (me.total(), before), "plan은 읽기만 한다")
        code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual((code, lines[0]["step"], lines[1]["remaining"], self.left(lines[1])), (tool.OK, "execute", 0, 0), lines)
        self.assertEqual(lines[0]["erased"]["terms_consent"], 2, "약관 동의 기록은 버전별로 모두 지운다")
        self.assert_erased(me, before)
        self.assertEqual(self.verify(me, plan)[0], tool.OK)
        self.assert_no_personal_data(me, self.other)

    def test_erases_unverified_account_without_revoke(self):
        me = self.add(Person("me", verified=False))
        before = self.dump()
        code, lines = self.run_tool(me, *self.execute_args(self.make_plan(me)))
        self.assertEqual((code, lines[0]["account_status_row"], lines[1]["account_status"]), (tool.OK, 1, None), lines)
        self.assert_erased(me, before)
        self.assert_no_personal_data(me)

    def test_erases_the_signup_marker_with_the_signup_rows(self):
        """아이디 없는 가입의 표식과 서버 생성 표시가 있는 아이디 잠금도 가입 정보와 같은 거래로 지운다(RPL-673)."""
        for verified in (True, False):
            with self.subTest(verified=verified):
                self.setUp()
                me = self.add(Person("me", verified=verified).signed_up_with_email())
                before = self.dump()
                code, lines = self.run_tool(me, *self.execute_args(self.make_plan(me)))
                self.assertEqual((code, lines[0]["erased"]["signup_marker"], self.left(lines[1])), (tool.OK, 1, 0), lines)
                self.assert_erased(me, before)
                self.assertNotIn(sha("marker" + me.login), self.output)

    def test_cleanup_erases_an_old_email_signup_and_keeps_a_verified_one(self):
        old = self.add(Person("old", verified=False).signed_up_with_email())
        self.add(Person("active", state="ACTIVE", access="GRANTED").signed_up_with_email())
        before = self.dump()
        confirm = self.run_tool(None, *self.cleanup_args())[1][0]["confirm"]
        code, lines = self.run_tool(None, *self.cleanup_args(confirm))
        self.assertEqual(code, tool.OK, lines)
        self.assert_erased(old, before)

    def test_signup_marker_changed_after_plan_stops(self):
        me = self.add(Person("me", verified=False).signed_up_with_email())
        plan = self.make_plan(me)
        self.put("identity", {**me.identity[-1], "markerHash": sha("changed")})
        self.refuses(me, tool.CHANGED, "ROWS_CHANGED_SINCE_PLAN", self.execute_args(plan))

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
        self.assertEqual((report["remaining"], self.left(report)), (0, 0))
        self.assertEqual(report["retained"], {
            "handoff": 1, "login_token": 1, "oauth_AccessToken": 2, "oauth_AuthTx": 1,
            "oauth_AuthorizationCode": 1, "oauth_Consent": 1, "oauth_Grant": 1, "oauth_GrantHistory": 1,
            "oauth_Interaction": 1, "oauth_RefreshToken": 1, "oauth_RevokeRetry": 1, "oauth_RevokedChain": 1,
            "oauth_Session": 1})
        self.assertEqual(report["finish_rows"], {"oauth_DisconnectOp": 1, "oauth_LoginInteraction": 1})
        self.assertEqual(report["finish_blockers"], {"days_until_allowed": 91, "earlier_stage_rows": 0, "open_markers": 0,
                                                     "revoke_retry": 1, "live_tokens": 6, "unknown_rows": 0})

    def test_login_start_without_account_is_not_counted_as_this_account(self):
        me = self.add(Person("me"))
        self.put("oauth", {"pk": "LoginInteraction#other", "cid": me.cid, "uid": me.uid})
        self.assertEqual(self.make_plan(me)["finish_rows"]["oauth_LoginInteraction"], 1)

    def test_inventory_is_default_and_read_only(self):
        me = self.add(Person("me"))
        before = self.dump()
        code, lines = self.run_tool(me, *BASE)
        self.assertEqual((code, lines[0]["step"], self.left(lines[0])), (tool.OK, "inventory", me.total()))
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
        self.assertEqual((code, self.left(lines[0]), lines[0]["retained"]["oauth_AccessToken"]), (tool.OK, me.total(), 30))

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
                               (verified, {"version": 4}), (verified, {"withdrawnAt": NOW + 5}),
                               (unverified, {"accountStatus": "ACTIVE"}),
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
                self.assertEqual([(e["step"], e["result"]) for e in self.entries()][-2:],
                                 [("erase_started", "OK"), ("erase_interrupted", "ACCOUNT_STATUS_CHANGED")])

    def test_rerun_after_failure_or_lost_response_finishes(self):
        real = tool.erase_signup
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
                    with mock.patch.object(tool, "erase_signup", fail):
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
        me.identity += [{"pk": "ACCT#" + me.id, "sk": f"EXT#google#{i}"} for i in range(99 - len(me.erasable()))]
        self.add(me)
        extra = {"pk": "ACCT#" + me.id, "sk": "EXT#google#one-more"}
        self.put("identity", extra)
        self.refuses(me, tool.REFUSED, "TOO_MANY_ROWS", self.plan_args())
        self.drop("identity", extra)
        code, lines = self.run_tool(me, *self.execute_args(self.make_plan(me)))  # 상태 확인 1개를 더해 정확히 100개
        self.assertEqual((code, sum(lines[0]["erased"].values())), (tool.OK, 99))

    # ----- 대장 -----

    def test_ledger_has_what_erasing_again_after_restore_needs(self):
        me = self.add(Person("me"))
        self.assertEqual(self.run_tool(me, *self.execute_args(self.make_plan(me)))[0], tool.OK)
        self.assertEqual([e["step"] for e in self.entries()], [
            "request_started", "mail_suppression", "erase_started", "erase_finished", "history_erase_started", "history_erase_finished",
            "signup_and_history_zero"])
        for entry in self.entries():
            self.assertEqual({k: v for k, v in entry.items() if k not in ("at", "step", "counts")}, {
                "accountId": me.id, "target": "withdrawn_account", "withdrawn_at": NOW, "ticket": TICKET,
                "result": "NOT_LISTED" if entry["step"] == "mail_suppression" else "OK",
                "approval": APPROVAL, "executor": "local", "tool_version": tool.TOOL_VERSION,
                "document_hub": "NOT_CHECKED"})
        self.assertEqual(self.entries()[3]["counts"]["profile"], 1)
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
        for person in (Person("me"), Person("new", verified=False)):
            self.add(person)
            self.ledger.write_text("")
            good = self.execute_args(self.make_plan(person))
            entry = {"accountId": person.id, "ticket": "DSR-20261222-0001", "step": "erase_interrupted"}
            self.ledger.write_text(json.dumps(entry) + "\n")
            self.refuses(person, tool.REFUSED, "OTHER_REQUEST_IN_PROGRESS", good)
            if person.verified:
                self.assertEqual(self.start(person)[1], [{"stopped": "OTHER_REQUEST_IN_PROGRESS"}])
            self.ledger.write_text(json.dumps({**entry, "step": "completed"}) + "\n")
            if person.verified:
                self.refuses(person, tool.REFUSED, "REQUEST_NOT_STARTED", good)
                self.assertEqual(self.start(person)[0], tool.OK)
            self.assertEqual(self.run_tool(person, *good)[0], tool.OK)

    def test_start_is_recorded_once_and_only_for_accounts_to_withdraw(self):
        me, new = self.add(Person("me", state="ACTIVE", access="GRANTED")), self.add(Person("new", verified=False))
        before = self.dump()
        self.assertEqual([self.start(me)[1][0]["already_started"] for _ in range(2)], [False, True])
        self.assertEqual([e["step"] for e in self.entries()], ["request_started"])
        self.assertEqual(self.start(new)[1], [{"stopped": "UNVERIFIED_ACCOUNT_USES_PLAN"}])
        self.assertEqual(self.start(Person("ghost"))[1], [{"stopped": "STATUS_ROW_MISSING"}])
        self.assertEqual(self.dump(), before)

    def test_start_after_withdraw_records_the_withdrawal_time_once(self):
        me = self.add(Person("me", state="ACTIVE", access="GRANTED"))
        self.put("status", {k: v for k, v in me.status.items() if k != "withdrawnAt"})
        self.start(me)
        self.assertEqual([e["withdrawn_at"] for e in self.entries()], [None])
        self.put("status", {**me.status, "accountStatus": "WITHDRAWN", "devAiAccess": "REVOKED", "withdrawnAt": NOW - 5})
        shown = [self.start(me)[1][0] for _ in range(3)]
        self.assertEqual([(e["step"], e["withdrawn_at"]) for e in self.entries()],
                         [("request_started", None), ("withdrawal_recorded", NOW - 5)])
        self.assertEqual([s["withdrawal_time_recorded"] for s in shown], [True] * 3)
        self.assertNotIn(str(NOW - 5), self.output)

    def test_erasing_stops_when_the_withdrawal_time_differs_from_the_ledger(self):
        me = self.finishable(days=95)
        first = me.status["withdrawnAt"]
        self.put("identity", {"pk": "ACCT#" + me.id, "sk": "AUDIT#new", "at": NOW})  # execute가 지울 행
        # 복원 작업 기록처럼 계정 번호가 없는 줄은 비교에 쓰지 않는다(runbook §3).
        kept = json.dumps({"accountId": None, "step": "restore_markers_raised", "ticket": "RPL-1", "at": "x",
                           "revokedAfter": NOW, "mcpRevokedAfter": NOW}) + "\n" + self.ledger.read_text()
        self.ledger.write_text(kept)
        for other in (first + 1, first - DAY):
            self.put("status", {**me.status, "withdrawnAt": other})
            self.refuses(me, tool.REFUSED, "WITHDRAWN_AT_MISMATCH", self.finish_args(me))
            self.refuses(me, tool.REFUSED, "WITHDRAWN_AT_MISMATCH", self.execute_args(self.make_plan(me)))
            self.assertEqual(self.ledger.read_text(), kept)
        self.assertNotIn(str(first), self.output)
        self.put("status", me.status)
        self.assertEqual(self.run_tool(me, *self.execute_args(self.make_plan(me)))[0], tool.OK)
        self.assertEqual(self.run_tool(me, *self.finish_args(me))[0], tool.OK)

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

    def test_mail_suppression_result_is_required_and_recorded_before_erasing(self):
        for person in (Person("me"), Person("new", verified=False)):
            with self.subTest(verified=person.verified):
                self.add(person)
                self.ledger.write_text("")
                plan = self.make_plan(person)
                without = [a for a in self.execute_args(plan) if a not in ("--mail-suppression", "not-listed")]
                self.refuses(person, tool.USAGE, "INVALID_ARGUMENTS", without)
                self.refuses(person, tool.USAGE, "INVALID_ARGUMENTS", self.execute_args(plan, person.email))
                self.refuses(person, tool.REFUSED, "MAIL_SUPPRESSION_NOT_CLEARED", self.execute_args(plan, "failed"))
                self.assertEqual((self.entries()[-1]["step"], self.entries()[-1]["result"]), ("mail_suppression", "FAILED"))
                self.assertEqual(self.run_tool(person, *self.execute_args(plan, "deleted"))[0], tool.OK)
                steps = [(e["step"], e["result"]) for e in self.entries()]
                self.assertLess(steps.index(("mail_suppression", "DELETED")), steps.index(("erase_started", "OK")))
                self.assert_no_personal_data(person)

    def test_failed_mail_suppression_is_not_an_unfinished_erase(self):
        new = self.add(Person("new", verified=False))
        plan = self.make_plan(new)
        self.refuses(new, tool.REFUSED, "MAIL_SUPPRESSION_NOT_CLEARED", self.execute_args(plan, "failed"))
        self.db.delete_item(TableName=T["status"], Key={"accountId": typed(new.id)})
        before = self.dump()
        self.assertNotEqual(self.run_tool(new, *self.execute_args(plan))[0], tool.OK)
        self.assertEqual(self.dump(), before)

    def test_only_completely_withdrawn_accounts_are_accepted(self):
        for state in ("ACTIVE", "SUSPENDED"):
            self.refuses(self.add(Person("me", state=state)), tool.REFUSED, "ACCOUNT_NOT_WITHDRAWN", self.plan_args())
        me = self.add(Person("me"))
        for change in ({"devAiAccess": "GRANTED"}, {"revokedAfter": NOW - 1}, {"mcpRevokedAfter": NOW - 1}):
            self.put("status", {**me.status, **change})
            self.refuses(me, tool.REFUSED, "WITHDRAWAL_NOT_COMPLETE", self.plan_args())
        self.put("status", {k: v for k, v in me.status.items() if k != "withdrawnAt"})
        self.refuses(me, tool.REFUSED, "WITHDRAWAL_NOT_COMPLETE", self.plan_args())
        self.refuses(Person("ghost"), tool.REFUSED, "STATUS_ROW_MISSING", self.plan_args())

    def test_open_access_markers_stop(self):
        for verified in (True, False):
            me = self.add(Person("me", verified=verified))
            for marker in ({"pk": "REVOKE_PENDING#" + me.id, "sk": "REVOKE"}, {"pk": "GRANT_PENDING#" + me.id, "sk": "GRANT"}):
                self.put("identity", {**marker, "createdAt": NOW})
                self.refuses(me, tool.REFUSED, "ACCESS_CHANGE_NOT_FINISHED", self.plan_args())
                self.put("identity", {**marker, "createdAt": NOW, "resolvedAt": NOW})
            plan = self.make_plan(me)  # 종결된 표식은 두 경우 모두 지운다. 탈퇴한 계정은 W5-1, 미인증 계정은 한 트랜잭션이다.
            self.assertEqual((plan["history_rows"].get("access_marker"), plan["rows"].get("access_marker")),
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

    def test_short_lived_rows_of_other_appendices_are_kept_and_need_a_ttl(self):
        me, new = self.add(Person("me")), self.add(Person("new", verified=False))
        acct = "ACCT#" + me.id
        rows = [{"pk": acct, "sk": "PWRESETCODE"}, {"pk": acct, "sk": "CONNECTCHECK#uid"}, {"pk": acct, "sk": "LOGINUSE#1"},
                {"pk": "GSIGNUP#x", "sk": "PENDING", "accountId": me.id}]
        for row in rows:
            self.put("identity", row)
            self.refuses(me, tool.REFUSED, "UNKNOWN_ROWS_FOUND", self.plan_args())
            self.put("identity", {**row, "ttl": NOW + 9})
            mine = {**row, **({"accountId": new.id} if "accountId" in row else {"pk": "ACCT#" + new.id}), "ttl": NOW + 9}
            self.put("identity", mine)
            self.refuses(new, tool.REFUSED, "UNVERIFIED_HAS_CONNECTION_RECORDS", self.plan_args())
            self.drop("identity", mine)
            self.put("identity", {**row, "ttl": NOW + 9})
        before = self.dump()
        self.assertEqual(self.run_tool(me, *self.execute_args(self.make_plan(me)))[0], tool.OK)
        self.assert_erased(me, before)

    def test_every_email_counter_is_counted_and_left_to_its_ttl(self):
        """가입 인증, 비밀번호 재설정, 연결 확인의 이메일별 횟수는 지우지 않고 건수로만 알린다(부록 N.2)."""
        self.assertLessEqual({"CONNECTSENDS", "CONNECTATTEMPTS"}, set(tool.EMAIL_COUNTERS))
        self.assertIn("NOTICESENDS", tool.EMAIL_COUNTERS)  # 가입 안내 횟수(RPL-621)
        me, other = self.add(Person("me")), self.add(Person("other"))
        for person in (me, other):
            for name in tool.EMAIL_COUNTERS:
                self.put("identity", {"pk": person.email_pk, "sk": name, "windowStart": NOW, "attemptCount": 1, "ttl": NOW + 999})
        before = self.dump()
        plan = self.make_plan(me)
        self.assertEqual(plan["retained"]["email_counter"], len(tool.EMAIL_COUNTERS))
        self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
        self.assert_erased(me, before)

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

        def missing(code):
            return tool.ClientError({"Error": {"Code": code}}, "DescribeTable")
        clients["dynamodb"].describe_table.side_effect = missing("ResourceNotFoundException")
        good = dict(region=tool.REGION, identity_table="id-t", account_status_table="st-t", handoff_table="ho-t",
                    oauth_table=tool.OAUTH_TABLE, document_hub_table=None, local_endpoint=None, aws_account_id="111122223333")

        def refused(**change):
            with self.assertRaises(tool.Stop) as stop:
                tool.connect(argparse.Namespace(**{**good, **change}))
            return stop.exception.code
        clean = {k: v for k, v in os.environ.items() if not k.startswith("AWS_ENDPOINT_URL")}
        with mock.patch.object(tool.boto3, "client", lambda name, **_k: clients[name]), \
                mock.patch.dict(os.environ, clean, clear=True):
            target = tool.connect(argparse.Namespace(**good))
            self.assertEqual((target.tables["identity"], target.executor), ("id-t", "eraser"))
            self.assertNotIn("hub", target.tables)
            self.assertEqual(refused(document_hub_table="x"), "TABLE_NOT_ALLOWED")
            self.assertEqual(refused(document_hub_table=tool.DOCUMENT_HUB_TABLE), "DOCUMENT_HUB_TABLE_MISSING")
            # 있는지 확인하지 못하면 없다고 보지 않는다.
            clients["dynamodb"].describe_table.side_effect = missing("AccessDeniedException")
            self.assertEqual(refused(), "DOCUMENT_HUB_STATE_UNKNOWN")
            clients["dynamodb"].describe_table.side_effect = None
            self.assertEqual(refused(), "DOCUMENT_HUB_TABLE_REQUIRED")
            connected = tool.connect(argparse.Namespace(**{**good, "document_hub_table": tool.DOCUMENT_HUB_TABLE}))
            self.assertEqual(connected.tables["hub"], tool.DOCUMENT_HUB_TABLE)
            clients["dynamodb"].describe_table.side_effect = missing("ResourceNotFoundException")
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

    # ----- 가입 정보 다음 단계 (W5-1) -----

    def test_login_families_go_first_and_audit_written_meanwhile_is_erased_too(self):
        me = Person("me")
        acct = "ACCT#" + me.id
        me.identity += [{"pk": acct, "sk": f"AUDIT#{i}#many", "action": "X", "at": NOW} for i in range(150)]
        self.add(me)
        before, plan, real, order = self.dump(), self.make_plan(me), self.db.transact_write_items, []

        def recorded(TransactItems):
            order.append({item["Delete"]["Key"]["sk"]["S"].split("#")[0] for item in TransactItems if "Delete" in item})
            self.assertLessEqual(len(TransactItems), 100)
            if "RFAM" in order[-1]:  # 묶음이 사라지기 직전에 옛 refresh 요청이 감사 행을 남긴 경우
                self.put("identity", {"pk": acct, "sk": "AUDIT#late#x", "action": "X", "at": NOW})
            return real(TransactItems=TransactItems)
        with mock.patch.object(tool, "connect", lambda _a: self.target), \
                mock.patch.object(self.db, "transact_write_items", recorded):
            code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertEqual(code, tool.OK, lines)
        self.assertEqual([("PROFILE" in o, "RFAM" in o, "AUDIT" in o) for o in order],
                         [(True, False, False), (False, True, False), (False, False, True), (False, False, True)])
        self.assert_erased(me, before)

    def test_history_stage_stops_when_the_account_or_marker_changed(self):
        for change, reason in ((lambda p: self.put("status", {**p.status, "version": 4}), "ACCOUNT_STATUS_CHANGED"),
                               (lambda p: self.put("identity", {"pk": "REVOKE_PENDING#" + p.id, "sk": "REVOKE"}),
                                "ACCESS_CHANGE_NOT_FINISHED"),
                               (lambda p: self.put("identity", p.identity[6]), "SIGNUP_ROWS_REMAIN")):
            with self.subTest(reason=reason):
                self.setUp()
                me = self.add(Person("me"))
                args, real = self.execute_args(self.make_plan(me)), tool.erase_history

                def raced(*arguments):
                    change(me)
                    return real(*arguments)
                with mock.patch.object(tool, "erase_history", raced):
                    _, lines = self.run_tool(me, *args)
                self.assertEqual(lines[-1].get("stopped"), reason)
                self.assertEqual((self.entries()[-1]["step"], self.entries()[-1]["result"]), ("history_erase_interrupted", reason))
                kinds = {item["sk"]["S"].split("#")[0] for item in tool.scan(self.target, "identity")
                         if item["pk"]["S"] == "ACCT#" + me.id}
                self.assertLessEqual({"RFAM", "AUDIT"}, kinds)

    def test_row_that_changed_hands_after_the_read_is_kept(self):
        me = self.add(Person("me"))
        status = tool.read_status(self.target, me.id)
        found = tool.take_inventory(self.target, me.id, status)
        self.put("identity", {"pk": "REVOKE_PENDING#" + me.id, "sk": "REVOKE", "createdAt": NOW})  # 표식이 다시 열렸다.
        self.put("oauth", {"pk": "LoginInteraction#" + me.uid, "accountId": self.other.id})
        before = self.dump()
        for kind in ("access_marker", "oauth_LoginInteraction"):
            rows = [row for row in found.history + found.final if row[0] == kind]
            with self.assertRaises(tool.Stop) as stop:
                tool.erase_later(self.target, me.id, status, rows)
            self.assertEqual(stop.exception.code, "ROW_CHANGED_DURING_ERASE")
        self.assertEqual(self.dump(), before)

    # ----- 마지막 단계 (W6, W7) -----

    def finishable(self, days=91):
        """가입 정보와 이력을 지우고 days일이 지난 계정. 토큰은 만료됐고 폐기 재시도는 끝났다."""
        me = self.add(Person("me"))
        self.assertEqual(self.run_tool(me, *self.execute_args(self.make_plan(me)))[0], tool.OK)
        me.status.update(withdrawnAt=NOW - days * DAY)
        self.put("status", me.status)
        self.ledger_says_withdrawn(NOW - days * DAY)
        me.oauth[10:11] = []
        self.drop("oauth", {"pk": "RevokeRetry#old-" + me.grant})
        for row in me.oauth:
            if row["pk"].split("#")[0] in tool.TOKEN_KINDS:
                row["expiresAt"] = NOW - 1
                self.put("oauth", row)
        me.login_token = {**me.identity[13], "expiresAt": NOW - 1}
        self.assertEqual(me.login_token["sk"], "TOKEN")
        self.put("identity", me.login_token)
        return me

    def ledger_says_withdrawn(self, at):
        """대장의 탈퇴 시각을 at으로 맞춘다. 상태 행만 과거로 옮긴 시험이 실제 순서와 같은 대장을 갖게 한다."""
        self.ledger.write_text("".join(json.dumps({**e, "withdrawn_at": at}) + "\n" for e in self.entries()))

    def finish_args(self, person, rows=3, execute=True):
        return ["finish", *BASE, "--ticket", TICKET, "--ledger", str(self.ledger), "--approval", APPROVAL,
                "--confirm", f"FINISH {TICKET} {rows}", *(["--execute"] if execute else [])]

    def test_finish_erases_final_rows_and_then_the_status_row_only(self):
        me = self.finishable()
        before = self.dump()
        code, lines = self.run_tool(me, *self.finish_args(me, execute=False))
        self.assertEqual((code, lines[0]["confirm"], self.dump()), (tool.OK, f"FINISH {TICKET} 3", before))
        code, lines = self.run_tool(me, *self.finish_args(me))
        self.assertEqual((code, lines[0]["deleted"], lines[1]["remaining"], lines[1]["account_status"]), (tool.OK, 3, 0, None), lines)
        gone = {json.dumps(["status", None, None, None, typed(me.id)])} | {
            json.dumps(["oauth", typed(row["pk"]), None, None, typed(me.id)]) for row in me.oauth
            if row["pk"].startswith(("DisconnectOp#", "LoginInteraction#"))}
        gone = {k for k in before if json.loads(k)[:2] in [json.loads(g)[:2] for g in gone]
                and (json.loads(k)[0] == "oauth" or json.loads(k)[4] == typed(me.id))}
        self.assertEqual(len(gone), 3)
        self.assertEqual(self.dump(), {k: v for k, v in before.items() if k not in gone})
        self.assertEqual((self.entries()[-1]["step"], self.entries()[-1]["accountId"]), ("completed", me.id))
        self.assert_no_personal_data(me)

    def test_finish_waits_for_the_floor_and_not_for_the_ceiling(self):
        me = self.finishable()
        for seconds_short, allowed in ((60, False), (0, True)):
            self.put("status", {**me.status, "withdrawnAt": NOW - 91 * DAY + seconds_short})
            code, lines = self.run_tool(me, *self.finish_args(me, execute=False))
            self.assertEqual((code == tool.OK, lines[0]["past_upper_bound"]), (allowed, False), lines)
        # 시험이 도는 동안 시간이 흐르므로 100일 직전은 10분 여유를 둔다.
        for withdrawn_at, over in ((NOW - 100 * DAY + 600, False), (NOW - 100 * DAY - 1, True)):
            self.put("status", {**me.status, "withdrawnAt": withdrawn_at})
            code, lines = self.run_tool(me, *self.finish_args(me, execute=False))
            self.assertEqual((code, lines[0]["past_upper_bound"]), (tool.OK, over), lines)
        # 상한을 넘겨도 끝나지 않은 폐기 재시도가 있으면 지우지 않고, 미리보기는 넘긴 사실을 그대로 알린다.
        self.ledger_says_withdrawn(NOW - 100 * DAY - 1)
        self.put("oauth", {"pk": "RevokeRetry#" + me.grant, "retryGrantId": me.grant})
        shown = self.run_tool(me, *self.finish_args(me, execute=False))[1][0]
        self.assertEqual((shown["past_upper_bound"], shown["finish_blockers"]["revoke_retry"]), (True, 1), shown)
        self.refuses(me, tool.REFUSED, "FINISH_BLOCKED", self.finish_args(me))

    def test_finish_runs_past_the_ceiling_when_nothing_blocks_it(self):
        me = self.finishable(days=101)
        shown = self.run_tool(me, *self.finish_args(me, execute=False))[1][0]
        self.assertEqual((shown["past_upper_bound"], set(shown["finish_blockers"].values())), (True, {0}), shown)
        code, lines = self.run_tool(me, *self.finish_args(me))
        self.assertEqual((code, lines[0]["deleted"], lines[1]["remaining"]), (tool.OK, 3, 0), lines)
        self.assertIsNone(tool.read_status(self.target, me.id))

    # ----- 백업 복원 뒤 다시 지우기 (N-T22, N-T25) -----

    def restore(self, person, status, identity):
        """백업 시점의 행을 되돌리고, 복원 절차대로 두 회수 시각을 복원 시각 + 10초 이상으로 올린다."""
        for table, rows in (("identity", identity), ("oauth", person.oauth), ("handoff", person.handoff)):
            for row in rows:
                self.put(table, row)
        raised = {name: max(status.get(name, 0), NOW + 10) for name in ("revokedAfter", "mcpRevokedAfter")}
        self.put("status", {**status, **raised})

    def test_account_restored_from_a_backup_is_erased_again_from_every_point(self):
        me = self.finishable(days=95)
        first = me.status["withdrawnAt"]
        # 이 접수를 처음 처리하던 때의 대장이다. 첫 줄은 탈퇴 처리 전이라 탈퇴 시각이 없다.
        entries = [{**e, "withdrawn_at": first} for e in self.entries()]
        entries[0]["withdrawn_at"] = None
        self.ledger.write_text("".join(json.dumps(e) + "\n" for e in entries))
        self.assertEqual(self.run_tool(me, *self.finish_args(me))[0], tool.OK)
        gone = self.dump()
        withdrawn, everything = dict(me.status), [r for r in me.identity if r["pk"] != me.login_token["pk"]] + [me.login_token]

        def finish_again():
            code, lines = self.run_tool(me, *self.finish_args(me))
            self.assertEqual((code, lines[-1]["remaining"], lines[-1]["account_status"]), (tool.OK, 0, None), lines)
            left = {k: v for k, v in self.dump().items() if k not in gone}
            self.assertEqual({k: v for k, v in left.items() if '"identity"' in k or '"status"' in k}, {})
            self.assertEqual(self.entries()[-1]["step"], "completed")

        with self.subTest("상태 행을 지우기 전 시점"):
            self.restore(me, withdrawn, [me.login_token])
            self.assertEqual(self.start(me)[0], tool.OK)
            finish_again()

        with self.subTest("가입 정보를 지우기 전 시점. 기간은 복원된 처음 withdrawnAt으로 센다"):
            self.restore(me, withdrawn, everything)
            code, lines = self.run_tool(me, *self.execute_args(self.make_plan(me)))
            self.assertEqual((code, self.left(lines[1]), lines[1]["finish_blockers"]["days_until_allowed"]), (tool.OK, 0, 0), lines)
            finish_again()

        with self.subTest("탈퇴 처리 전 시점. 탈퇴 처리를 다시 하기 전에는 지우지 않는다"):
            before = {"accountId": me.id, "accountStatus": "ACTIVE", "version": 2, "devAiAccess": "GRANTED", "updatedAt": NOW}
            self.restore(me, before, everything)
            self.assertEqual(self.start(me)[0], tool.OK)
            self.refuses(me, tool.REFUSED, "ACCOUNT_NOT_WITHDRAWN", self.plan_args())
            # 운영자 CLI의 withdraw --restored가 쓰는 값과 같다
            # (DynamoOperatorStatusLocalTest.aRestoredWithdrawalKeepsTheFirstTimeAndNeverLowersAMarker).
            from_ledger = next(e["withdrawn_at"] for e in self.entries() if e["accountId"] == me.id and e["withdrawn_at"])
            self.assertEqual(from_ledger, first)
            again = {**before, "accountStatus": "WITHDRAWN", "version": 3, "devAiAccess": "REVOKED",
                     "withdrawnAt": from_ledger, "revokedAfter": NOW + 10, "mcpRevokedAfter": NOW + 10}
            self.put("status", again)
            code, lines = self.run_tool(me, *self.execute_args(self.make_plan(me)))
            self.assertEqual((code, lines[1]["remaining"], self.left(lines[1])), (tool.OK, 0, 0), lines)
            self.assertEqual((lines[1]["finish_blockers"]["days_until_allowed"], lines[1]["past_upper_bound"]), (0, False))
            # 처음 탈퇴한 날부터 센 100일이 지나면 표시된다.
            with mock.patch.object(tool.time, "time", lambda: first + 100 * DAY + 1):
                shown = self.run_tool(me, *self.finish_args(me, execute=False))[1][0]
            self.assertEqual((shown["past_upper_bound"], shown["finish_blockers"]["days_until_allowed"]), (True, 0), shown)
            finish_again()
        self.assert_no_personal_data(me, self.other)

    def test_inventory_confirms_accounts_that_were_already_erased_when_restored(self):
        """runbook §3의 6번. 다시 지울 행이 없는 계정도 0건을 확인할 수 있고, 모르는 행이 있으면 드러난다."""
        me = self.finishable(days=95)

        def shown():
            code, lines = self.run_tool(me, "inventory", *BASE)
            self.assertEqual(code, tool.OK, lines)
            found = lines[0]
            return found["account_status"], found["rows"], found["history_rows"], found["finish_rows"], \
                found["finish_blockers"]["unknown_rows"]
        self.refuses(me, tool.NOTHING, "NOTHING_TO_ERASE", self.plan_args())
        status, rows, history, final, unknown = shown()
        self.assertEqual((status, rows, history, unknown), ("WITHDRAWN", {}, {}, 0))
        self.assertTrue(final)

        self.assertEqual(self.run_tool(me, *self.finish_args(me))[0], tool.OK)
        self.assertEqual(self.start(me)[1], [{"stopped": "STATUS_ROW_MISSING"}])
        self.assertEqual(shown(), (None, {}, {}, {}, 0))
        self.put("identity", {"pk": "ACCT#" + me.id, "sk": "NEWKIND#1"})
        self.assertEqual(shown()[-1], 1)

    def test_finish_is_blocked_by_anything_unfinished(self):
        me = self.finishable()
        acct = "ACCT#" + me.id
        for table, row in (
                ("oauth", {"pk": "RevokeRetry#" + me.grant, "retryGrantId": me.grant}),
                ("oauth", {"pk": "Grant#new", "accountId": me.id, "expiresAt": NOW + 99}),
                ("oauth", {"pk": "RefreshToken#new", "accountId": me.id}),
                ("oauth", {"pk": "NewKind#1", "accountId": me.id}),
                ("identity", {"pk": "RT#new", "sk": "TOKEN", "accountId": me.id, "expiresAt": NOW + 99}),
                ("identity", {"pk": "REVOKE_PENDING#" + me.id, "sk": "REVOKE"}),
                ("identity", {"pk": acct, "sk": "AUDIT#new", "at": NOW}),
                ("identity", {"pk": acct, "sk": "CONSENT_TERMS#2027-01"})):
            self.put(table, row)
            self.refuses(me, tool.REFUSED, "FINISH_BLOCKED", self.finish_args(me))
            self.drop(table, row)
        self.put("status", {**me.status, "withdrawnAt": NOW - 90 * DAY})
        self.ledger_says_withdrawn(NOW - 90 * DAY)
        self.refuses(me, tool.REFUSED, "FINISH_BLOCKED", self.finish_args(me))
        self.ledger_says_withdrawn(me.status["withdrawnAt"])
        self.put("status", {**me.status, "accountStatus": "SUSPENDED"})
        self.refuses(me, tool.REFUSED, "ACCOUNT_NOT_WITHDRAWN", self.finish_args(me))
        self.put("status", me.status)
        self.refuses(me, tool.REFUSED, "CONFIRMATION_MISMATCH", self.finish_args(me, rows=2))
        kept = self.ledger.read_text()
        self.ledger.write_text("")
        self.refuses(me, tool.REFUSED, "REQUEST_NOT_STARTED", self.finish_args(me))
        self.ledger.write_text(kept)
        self.assertEqual(self.run_tool(me, *self.finish_args(me))[0], tool.OK)

    def test_finish_status_row_condition_and_lost_response(self):
        for change, reason in (({"version": 4}, "ACCOUNT_STATUS_CHANGED"), ({"withdrawnAt": NOW - 5}, "ACCOUNT_STATUS_CHANGED"),
                               (None, None)):
            with self.subTest(change=change):
                self.setUp()
                me, real = self.finishable(), tool.transact

                def raced(target, guard, deletes):
                    if deletes:
                        return real(target, guard, deletes)
                    if change:
                        self.put("status", {**me.status, **change})
                        return real(target, guard, deletes)
                    real(target, guard, deletes)
                    raise ConnectionError(me.email)
                with mock.patch.object(tool, "transact", raced):
                    code, lines = self.run_tool(me, *self.finish_args(me))
                self.assertNotEqual(code, tool.OK)
                self.assertEqual(self.entries()[-1]["result"], reason or "RESULT_UNKNOWN")
                if change:
                    self.assertIsNotNone(tool.read_status(self.target, me.id))
                else:
                    self.assertEqual(self.run_tool(me, *self.finish_args(me))[0], tool.OK)
                    self.assertEqual(self.entries()[-1]["step"], "completed")

    # ----- 미인증 가입 (N.3, N.3.1) -----

    def test_unverified_signup_waits_unless_the_mailbox_owner_asked(self):
        me = self.add(Person("me", verified=False))
        profile, lock, code_row = me.identity[4], me.identity[0], me.identity[7]
        for row in ({**profile, "createdAt": NOW - 7 * DAY + 60}, {**lock, "pendingExpiresAt": NOW + 60},
                    {**code_row, "expiresAt": NOW + 60}, {k: v for k, v in lock.items() if k != "pendingExpiresAt"}):
            self.put("identity", row)
            self.refuses(me, tool.REFUSED, "SIGNUP_STILL_OPEN", self.plan_args())
            for original in (profile, lock, code_row):
                self.put("identity", original)
        self.put("identity", {k: v for k, v in profile.items() if k != "createdAt"})
        self.refuses(me, tool.REFUSED, "SIGNUP_TIME_UNKNOWN", self.plan_args())
        self.put("identity", {**profile, "createdAt": NOW - 60})
        code, lines = self.run_tool(me, *self.plan_args(), "--mailbox-owner-confirmed")
        self.assertEqual(code, tool.OK, lines)
        self.assertEqual(self.run_tool(me, *self.execute_args(lines[0]))[0], tool.OK)
        self.assertIsNone(tool.read_status(self.target, me.id))

    def cleanup_args(self, confirm=None, *extra):
        return ["cleanup-unverified", *BASE, *extra] + (
            ["--ticket", TICKET, "--ledger", str(self.ledger), "--approval", APPROVAL, "--confirm", confirm, "--execute"]
            if confirm else [])

    def signup(self, name, age_seconds=8 * DAY, **profile):
        person = Person(name, verified=False)
        person.identity[4].update(createdAt=NOW - age_seconds, **profile)
        return self.add(person)

    def test_cleanup_erases_only_old_signups_that_meet_every_condition(self):
        old, edge = self.signup("old"), self.signup("edge", 7 * DAY)
        self.signup("young", 7 * DAY - 60)
        no_time = self.signup("notime")
        self.put("identity", {k: v for k, v in no_time.identity[4].items() if k != "createdAt"})
        resent = self.signup("resent")
        self.put("identity", {**resent.identity[7], "expiresAt": NOW + 600})
        revoked = self.signup("revoked")
        self.put("status", {**revoked.status, "devAiAccess": "REVOKED"})
        pending = self.signup("pending")
        self.put("identity", {"pk": "GRANT_PENDING#" + pending.id, "sk": "GRANT"})
        connected = self.signup("connected")
        self.put("oauth", {"pk": f"Consent#{connected.id}#claude", "accountId": connected.id})
        self.add(Person("active", state="ACTIVE", access="GRANTED"))
        before = self.dump()
        code, lines = self.run_tool(None, *self.cleanup_args())
        self.assertEqual((code, lines[0]["ready"], lines[0]["over_limit"], lines[0]["min_days"]), (tool.OK, 2, 0, 7))
        self.assertEqual(lines[0]["skipped"], {
            "ACCESS_CHANGE_NOT_FINISHED": 1, "NOT_OLD_ENOUGH": 1, "SIGNUP_STILL_OPEN": 1, "SIGNUP_TIME_UNKNOWN": 1,
            "UNVERIFIED_ACCOUNT_NEEDS_REVIEW": 1, "UNVERIFIED_HAS_CONNECTION_RECORDS": 1})
        self.assertEqual(self.dump(), before, "미리보기는 아무것도 바꾸지 않는다")
        self.assertEqual(self.entries(), [])
        code, after = self.run_tool(None, *self.cleanup_args(lines[0]["confirm"]))
        self.assertEqual((code, after[-1]["deleted"], after[-1]["changed"], after[-1]["unconfirmed"]), (tool.OK, 2, 0, 0), after)
        gone = self.keys_of(old) | self.keys_of(edge)
        self.assertEqual(self.dump(), {k: v for k, v in before.items() if k not in gone})
        self.assertEqual({(e["accountId"], e["step"]) for e in self.entries() if e["step"] == "completed"},
                         {(old.id, "completed"), (edge.id, "completed")})
        self.assert_no_personal_data(old, edge, connected)

    def test_cleanup_refuses_a_changed_batch_and_a_shorter_wait(self):
        self.signup("one")
        confirm = self.run_tool(None, *self.cleanup_args())[1][0]["confirm"]
        self.assertEqual(self.run_tool(None, *self.cleanup_args(confirm, "--min-days", "6"))[1], [{"stopped": "INVALID_ARGUMENTS"}])
        self.assertEqual(self.run_tool(None, *self.cleanup_args(None, "--min-days", "9"))[1][0]["ready"], 0)
        self.refuses(None, tool.REFUSED, "CONFIRMATION_MISMATCH", self.cleanup_args(confirm, "--min-days", "8"))
        with mock.patch.object(tool.os, "fsync", side_effect=OSError):
            self.refuses(None, tool.REFUSED, "LEDGER_NOT_WRITABLE", self.cleanup_args(confirm))
        self.signup("two")
        self.refuses(None, tool.REFUSED, "CONFIRMATION_MISMATCH", self.cleanup_args(confirm))

    def test_cleanup_never_erases_an_account_verified_meanwhile(self):
        people = [self.signup(name) for name in ("one", "two")]
        confirm = self.run_tool(None, *self.cleanup_args())[1][0]["confirm"]
        real = tool.erase_signup

        def raced(target, account, *rest):
            if account == people[0].id:
                self.put("status", {**people[0].status, "accountStatus": "ACTIVE", "version": 4, "devAiAccess": "GRANTED"})
            return real(target, account, *rest)
        with mock.patch.object(tool, "erase_signup", raced):
            code, lines = self.run_tool(None, *self.cleanup_args(confirm))
        self.assertEqual((code, lines[-1]["deleted"], lines[-1]["changed"]), (tool.OK, 1, 1), lines)
        self.assertEqual(tool.read_status(self.target, people[0].id)["state"], "ACTIVE")
        self.assertEqual(len([i for i in tool.scan(self.target, "identity") if i["pk"]["S"] == "ACCT#" + people[0].id]),
                         len([r for r in people[0].identity if r["pk"].startswith("ACCT#")]))
        # 인증을 마친 사람의 다음 삭제 요청을 이 기록이 막지 않는다.
        self.assertEqual(self.start(people[0], "DSR-20261224-0001")[0], tool.OK)

    def test_cleanup_stops_at_the_limit_and_finishes_a_lost_response(self):
        people = [self.signup(f"p{i}", (9 + i) * DAY) for i in range(3)]
        with mock.patch.object(tool, "MAX_ACCOUNTS_PER_RUN", 2):
            preview = self.run_tool(None, *self.cleanup_args())[1][0]
            self.assertEqual((preview["ready"], preview["over_limit"]), (2, 1))
            real = tool.erase_signup

            def lost(target, account, *rest):
                real(target, account, *rest)
                # 삭제와 겹친 로그인 시도가 주인 없는 행을 남기고, 응답도 잃어버린 경우
                self.put("identity", {"pk": "ACCT#" + account, "sk": "LOGINFAIL", "failCount": 1})
                raise ConnectionError(account)
            with mock.patch.object(tool, "erase_signup", lost):
                self.assertEqual(self.run_tool(None, *self.cleanup_args(preview["confirm"]))[0], tool.FAILED)
            self.assertEqual(self.entries()[-1]["result"], "RESULT_UNKNOWN")
            preview = self.run_tool(None, *self.cleanup_args())[1][0]
            code, lines = self.run_tool(None, *self.cleanup_args(preview["confirm"]))
            self.assertEqual((code, lines[-1]["deleted"], lines[-1]["unconfirmed"]), (tool.OK, 2, 0), lines)
        accounts = {p.id for p in people}
        self.assertFalse([i for i in tool.scan(self.target, "identity") if i["pk"]["S"][5:] in accounts])
        self.assertEqual({e["accountId"] for e in self.entries() if e["step"] == "completed"}, accounts)

    def test_leftover_lock_taken_by_a_new_signup_is_never_erased(self):
        """상태 행까지 지운 뒤 남은 잠금을 이어서 지울 때도, 읽은 뒤 새 가입자에게 넘어간 잠금은 그대로 둔다."""
        for prefix in ("EMAIL#", "LOGIN#", "EXT#google#"):
            with self.subTest(prefix=prefix):
                self.setUp()
                me, winner = self.add(Person("me", verified=False)), str(uuid.uuid4())
                args, real_signup, real_later = self.execute_args(self.make_plan(me)), tool.erase_signup, tool.erase_later
                lock = {"pk": prefix + "left", "sk": "OWNER", "accountId": me.id}

                def lost(*arguments):
                    real_signup(*arguments)
                    self.put("identity", lock)
                    raise ConnectionError(me.id)
                with mock.patch.object(tool, "erase_signup", lost):
                    self.assertEqual(self.run_tool(me, *args)[0], tool.FAILED)

                def raced(*arguments):
                    self.put("identity", {**lock, "accountId": winner})
                    return real_later(*arguments)
                with mock.patch.object(tool, "erase_later", raced):
                    code, lines = self.run_tool(me, *args)
                left = self.db.get_item(TableName=T["identity"], Key={k: {"S": lock[k]} for k in ("pk", "sk")}).get("Item", {})
                self.assertEqual(left.get("accountId"), {"S": winner})
                self.assertEqual((code, lines[-1].get("stopped")), (tool.CHANGED, "ROW_CHANGED_DURING_ERASE"))
                self.assertNotEqual(self.entries()[-1]["step"], "completed")
                self.assertEqual(self.run_tool(me, *args)[0], tool.OK)
                self.assertEqual(self.entries()[-1]["step"], "completed")

    def test_withdrawn_account_without_a_status_row_is_never_completed(self):
        """finish를 거치지 않았는데 상태 행이 없으면 정상이 아니다. 어떤 명령도 완료로 적지 않고 멈춘다."""
        for erased, last_step in ((False, None), (True, None), (True, "verify_found_rows")):
            with self.subTest(erased=erased, last_step=last_step):
                self.setUp()
                me = self.add(Person("me"))
                plan = self.make_plan(me)
                if erased:
                    self.assertEqual(self.run_tool(me, *self.execute_args(plan))[0], tool.OK)
                if last_step:
                    self.put("identity", me.identity[6])
                    self.assertEqual(self.verify(me, plan)[0], tool.LEFTOVER)
                    self.assertEqual(self.entries()[-1]["step"], last_step)
                self.db.delete_item(TableName=T["status"], Key={"accountId": {"S": me.id}})
                self.refuses(me, tool.REFUSED, "STATUS_ROW_MISSING", self.execute_args(plan))
                self.refuses(me, tool.REFUSED, "STATUS_ROW_MISSING", self.finish_args(me))
                before = self.dump()
                self.assertEqual(self.verify(me, plan)[1], [{"stopped": "STATUS_ROW_MISSING"}])
                self.run_tool(None, *self.cleanup_args(self.run_tool(None, *self.cleanup_args())[1][0]["confirm"]))
                self.assertEqual(self.dump(), before)
                self.assertNotIn("completed", [e["step"] for e in self.entries()])

    # ----- 문서 허브 (문서 허브 계약 §10.2, 인증 계약 부록 N.10) -----

    def open_hub(self):
        """문서 허브 표가 있는 환경. 이 시험이 끝날 때까지 모든 명령에 표 이름을 넘긴다."""
        self.db.create_table(TableName=HUB, BillingMode="PAY_PER_REQUEST",
                             AttributeDefinitions=[{"AttributeName": n, "AttributeType": "S"} for n in ("pk", "sk")],
                             KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}])
        without = list(BASE)
        BASE.extend(["--document-hub-table", HUB])
        self.addCleanup(lambda: BASE.__setitem__(slice(None), without))
        self.addCleanup(lambda: self.db.delete_table(TableName=HUB))
        return without

    def hub_put(self, *rows):
        for row in rows:
            self.db.put_item(TableName=HUB, Item={k: typed(v) for k, v in row.items()})

    def hub_rows(self, account=None):
        rows, more = {}, {}
        while True:
            page = self.db.scan(TableName=HUB, ConsistentRead=True, **more)
            rows.update({(r["pk"]["S"], r["sk"]["S"]): r for r in page["Items"]})
            if "LastEvaluatedKey" not in page:
                break
            more = {"ExclusiveStartKey": page["LastEvaluatedKey"]}
        return rows if account is None else {k: v for k, v in rows.items() if k[0] in hub_partitions(account)}

    def closed_only(self, account):
        rows = self.hub_rows(account)
        self.assertEqual(list(rows), [("ACCT#" + account, "USAGE")], rows.keys())
        usage = rows["ACCT#" + account, "USAGE"]
        self.assertEqual(usage, {k: typed(v) for k, v in {
            "pk": "ACCT#" + account, "sk": "USAGE", "type": "USAGE", "schemaVersion": 1, "status": "CLOSED",
            "usedBytes": 0, "documentCount": 0, "categoryCount": 0}.items()})

    def erase(self, person):
        return self.run_tool(person, *self.execute_args(self.make_plan(person)))

    def hub_steps(self):
        return [e for e in self.entries() if "document_hub" in e["step"]]

    def test_hub_rows_are_erased_and_closed_mark_goes_last(self):
        self.open_hub()
        me = self.finishable()
        self.put("identity", {"pk": "ACCT#" + me.id, "sk": "AUDIT#new", "at": NOW})
        # 앞부분이 같은 다른 계정. 실제 번호는 길이가 같지만, 접두사로 찾는 실수를 하면 여기서 드러난다.
        neighbours = [me.id + "0", me.id[:-1] + ("0" if me.id[-1] != "0" else "1"), self.other.id]
        for account in neighbours:
            self.hub_put(*hub_items(account, documents=2))
        others = {k: v for k, v in self.hub_rows().items() if k[0] not in hub_partitions(me.id)}
        self.hub_put(*hub_items(me.id, documents=30))

        code, lines = self.erase(me)
        self.assertEqual((code, lines[-1]["remaining"]), (tool.OK, 0), lines)
        # 종류마다 분·일 두 행이므로 RL 행은 종류 수의 두 배다. 새 종류(AI_UPDATE, AI_DELETE)도 여기서 지워진다.
        self.assertEqual(lines[0]["document_hub"], {"DOC": 30, "BODY": 30, "CAT": 1, "CATNAME": 1, "IDEM": 2, "MCP_FP": 1,
                                                    "RL": 2 * len(tool.HUB_REQUEST_KINDS)})
        self.closed_only(me.id)
        late = {"pk": f"RL#{me.id}#READ", "sk": "DAY#1", "type": "RL", "schemaVersion": 1, "count": 1, "ttl": NOW}
        self.hub_put(late)
        shown = self.run_tool(me, *self.finish_args(me, execute=False))
        self.assertEqual((shown[0], shown[1][0]["document_hub"]["rows"]), (tool.OK, {"RL": 1}), shown)

        real, order = tool.transact, []

        def watched(target, guard, deletes):
            if "Delete" in guard:
                order.append(sorted(self.hub_rows(me.id)))
            real(target, guard, deletes)
        with mock.patch.object(tool, "transact", watched):
            code, lines = self.run_tool(me, *self.finish_args(me))
        self.assertEqual((code, lines[-1]["remaining"]), (tool.OK, 0), lines)
        self.assertEqual(order, [[("ACCT#" + me.id, "USAGE")]], "횟수 기록이 0건일 때만 CLOSED와 상태 행을 함께 지운다")
        self.assertEqual(self.hub_rows(), others)
        self.assertEqual(self.entries()[-1]["step"], "completed")
        self.assertEqual({e["document_hub"] for e in self.entries()}, {"CHECKED"})
        written = json.dumps(self.hub_steps()) + self.output
        for secret in ("제목", "본문", "카테고리", "doc-", "cat-", "ACCT#"):
            self.assertNotIn(secret, written)
        self.assertEqual(self.hub_steps()[-1]["counts"], {"RL": 1, "remaining": {"ACCOUNT": 0, "READ": 0, "WEB_WRITE": 0, "AI_CREATE": 0, "AI_UPDATE": 0, "AI_DELETE": 0}})
        self.assert_no_personal_data(me, self.other)

    def test_hub_never_used_is_closed_and_later_saves_are_refused(self):
        self.open_hub()
        me = self.add(Person("me"))
        self.assertEqual(self.erase(me)[0], tool.OK)
        self.closed_only(me.id)
        self.assertFalse(hub_first_use(self.db, me.id))
        self.assertFalse(hub_save(self.db, me.id, "late"))
        self.closed_only(me.id)
        # 다 끝난 뒤 다시 돌려도 같다.
        self.refuses(me, tool.NOTHING, "NOTHING_TO_ERASE", self.plan_args())

    def test_hub_closed_mark_waits_for_the_floor_whatever_is_typed(self):
        self.open_hub()
        me = self.finishable(days=90)
        self.refuses(me, tool.REFUSED, "FINISH_BLOCKED", self.finish_args(me))
        # 앞의 확인을 모두 지나쳐도 저장소의 조건이 막는다.
        with mock.patch.object(tool, "require_finishable", lambda *_a: None):
            code, lines = self.run_tool(me, *self.finish_args(me))
        self.assertEqual((code, lines[-1]["stopped"]), (tool.CHANGED, "ACCOUNT_STATUS_CHANGED"))
        self.closed_only(me.id)
        self.refuses(me, tool.USAGE, "INVALID_ARGUMENTS", [*self.finish_args(me), "--floor-days", "1"])

    def test_hub_waits_until_access_is_closed(self):
        self.open_hub()
        for person, reason in ((Person("a", state="ACTIVE"), "ACCOUNT_NOT_WITHDRAWN"),
                               (Person("b", access="GRANTED"), "WITHDRAWAL_NOT_COMPLETE")):
            self.add(person)
            self.hub_put(*hub_items(person.id))
            before = self.hub_rows()
            self.refuses(person, tool.REFUSED, reason, self.plan_args())
            self.assertEqual(self.hub_rows(), before)
        # 확인한 뒤에 상태가 바뀌어도 닫는 거래가 상태 행을 조건으로 건다.
        me = self.add(Person("me"))
        self.hub_put(*hub_items(me.id))
        before, plan, real = self.hub_rows(), self.make_plan(me), tool.close_document_hub

        def raced(*arguments):
            self.put("status", {**me.status, "version": 9})
            real(*arguments)
        with mock.patch.object(tool, "close_document_hub", raced):
            self.assertEqual(self.run_tool(me, *self.execute_args(plan))[1][-1], {"stopped": "ACCOUNT_STATUS_CHANGED"})
        self.assertEqual(self.hub_rows(), before)

    def test_hub_unknown_rows_stop_the_hub_but_not_the_signup_rows(self):
        self.open_hub()
        acct = "ACCT#"
        for row in ({"pk": acct, "sk": "SHARE#1", "type": "SHARE", "schemaVersion": 1},
                    {"pk": acct, "sk": "DOC#x", "type": "BODY", "schemaVersion": 1},
                    {"pk": acct, "sk": "DOC#x", "type": "DOC", "schemaVersion": 2},
                    {"pk": acct, "sk": "DOC#x", "schemaVersion": 1},
                    {"pk": "RL#", "sk": "HOUR#1", "type": "RL", "schemaVersion": 1}):
            with self.subTest(row=row):
                me = self.add(Person("me"))
                self.ledger.write_text("")
                pk = acct + me.id if row["pk"] == acct else f"RL#{me.id}#READ"
                self.hub_put(*hub_items(me.id), {**row, "pk": pk})
                before = set(self.hub_rows(me.id))
                code, lines = self.erase(me)
                self.assertEqual((code, lines[-1]), (tool.REFUSED, {"stopped": "DOCUMENT_HUB_UNKNOWN_ROWS"}), lines)
                self.assertEqual(set(self.hub_rows(me.id)), before, "하나도 지우지 않는다")
                self.assertEqual(self.run_tool(me, "inventory", *BASE)[1][0]["rows"], {}, "가입 정보는 기다리지 않는다")
                self.assertNotIn("signup_and_history_zero", [e["step"] for e in self.entries()])
                self.assertEqual(self.hub_steps()[-1]["result"], "DOCUMENT_HUB_UNKNOWN_ROWS")
                self.db.delete_item(TableName=HUB, Key={"pk": typed(pk), "sk": typed(row["sk"])})
                self.assertEqual(self.erase(me)[0], tool.OK)
                self.closed_only(me.id)

    def test_hub_usage_row_that_cannot_be_read_is_not_overwritten(self):
        self.open_hub()
        me = self.add(Person("me"))
        self.hub_put({"pk": "ACCT#" + me.id, "sk": "USAGE", "type": "OTHER", "status": "OPEN"})
        before = self.hub_rows()
        code, lines = self.erase(me)
        self.assertEqual((code, lines[-1]["stopped"]), (tool.CHANGED, "ROW_CHANGED_DURING_ERASE"))
        self.assertEqual(self.hub_rows(), before)

    def test_hub_read_asks_for_listed_attributes_only(self):
        """문서 허브 읽기는 도구가 쓰는 다섯 항목만 요청한다. 전체 항목을 가져오지 않는다."""
        self.open_hub()
        me = self.add(Person("me"))
        self.hub_put(*hub_items(me.id))
        target = tool.connect(argparse.Namespace(
            region=tool.REGION, identity_table=T["identity"], account_status_table=T["status"], handoff_table=T["handoff"],
            oauth_table=T["oauth"], document_hub_table=HUB, local_endpoint=ENDPOINT, aws_account_id=None))
        with mock.patch.object(target.client, "query", wraps=target.client.query) as query:
            found = tool.read_document_hub(target, me.id)
        # 계정 항목 한 번과 종류마다 한 번씩 조회한다.
        self.assertEqual(len(query.call_args_list), 1 + len(tool.HUB_REQUEST_KINDS))
        for call in query.call_args_list:
            self.assertEqual(call.kwargs["Select"], "SPECIFIC_ATTRIBUTES")
            self.assertEqual(call.kwargs["ProjectionExpression"], "#p, #k, #t, #v, #s")
        self.assertEqual(found.unfinished(), len(found.rows) + found.unknown + (found.usage_status != "CLOSED"))

    def hub_target(self):
        return tool.connect(argparse.Namespace(
            region=tool.REGION, identity_table=T["identity"], account_status_table=T["status"], handoff_table=T["handoff"],
            oauth_table=T["oauth"], document_hub_table=HUB, local_endpoint=ENDPOINT, aws_account_id=None))

    def test_hub_delete_never_asks_for_old_values(self):
        """지우기는 옛 값을 요청하지 않는다. 조건이 맞지 않아도 글 내용이 응답으로 돌아오지 않는다."""
        self.open_hub()
        me = self.add(Person("me"))
        self.hub_put(*hub_items(me.id))
        target = self.hub_target()
        rows = tool.read_document_hub(target, me.id).rows
        real = target.client.delete_item

        def refuse_old_values(**arguments):
            if "ReturnValuesOnConditionCheckFailure" in arguments:
                raise AssertionError("옛 값 인자를 보냈다")
            return real(**arguments)
        with mock.patch.object(target.client, "delete_item", side_effect=refuse_old_values) as spy:
            self.assertEqual([tool.delete_hub_row(target, kind, item) for kind, item in rows], [True] * len(rows))
        self.assertEqual(spy.call_count, len(rows))

    def test_hub_row_already_gone_before_delete_continues(self):
        self.open_hub()
        me = self.add(Person("me"))
        self.hub_put(*hub_items(me.id))
        target = self.hub_target()
        kind, item = tool.read_document_hub(target, me.id).rows[0]
        self.db.delete_item(TableName=HUB, Key={"pk": item["pk"], "sk": item["sk"]})
        self.assertFalse(tool.delete_hub_row(target, kind, item))

    def test_hub_row_changed_before_delete_stops_and_is_kept(self):
        """같은 자리에 다른 종류의 행이 생겼으면 멈추고 지우지 않는다. 다시 읽을 때는 키와 종류만 본다."""
        self.open_hub()
        me = self.add(Person("me"))
        self.hub_put(*hub_items(me.id, documents=1))
        target = self.hub_target()
        kind, item = next(row for row in tool.read_document_hub(target, me.id).rows if row[0] == "DOC")
        self.hub_put({"pk": item["pk"]["S"], "sk": item["sk"]["S"], "type": "BODY", "schemaVersion": 1, "content": "바뀐 본문"})
        with mock.patch.object(target.client, "get_item", side_effect=AssertionError("GetItem을 쓰지 않는다")), \
                mock.patch.object(target.client, "query", wraps=target.client.query) as query, \
                self.assertRaises(tool.Stop) as stopped:
            tool.delete_hub_row(target, kind, item)
        self.assertEqual((stopped.exception.code, stopped.exception.exit_code), ("ROW_CHANGED_DURING_ERASE", tool.CHANGED))
        self.assertEqual(len(query.call_args_list), 1)
        again = query.call_args_list[0].kwargs
        self.assertEqual((again["Select"], again["ProjectionExpression"]), ("SPECIFIC_ATTRIBUTES", "#p, #k, #t, #v, #s"))
        self.assertEqual(self.hub_rows(me.id)[item["pk"]["S"], item["sk"]["S"]]["type"], {"S": "BODY"})

    def test_hub_change_during_erase_leaves_no_title_or_body_in_output_or_ledger(self):
        self.open_hub()
        me = self.add(Person("me"))
        self.hub_put(*hub_items(me.id, documents=2))
        real = tool.delete_hub_row

        def changed_first(target, kind, item):
            if kind == "DOC":
                self.hub_put({"pk": item["pk"]["S"], "sk": item["sk"]["S"], "type": "BODY", "schemaVersion": 1,
                              "content": "본문" * 2000})
            return real(target, kind, item)
        with mock.patch.object(tool, "delete_hub_row", changed_first):
            code, lines = self.erase(me)
        self.assertEqual((code, lines[-1]["stopped"]), (tool.CHANGED, "ROW_CHANGED_DURING_ERASE"), lines)
        self.assertNotIn("본문" * 20, self.output)
        self.assertNotIn("본문" * 20, self.ledger.read_text())
        self.assertNotIn("제목", self.output + self.ledger.read_text())

    def test_hub_erase_resumes_from_every_point(self):
        """몇 번째 호출에서 끊겨도, 응답만 잃어도, 같은 접수로 다시 돌리면 끝난다."""
        self.open_hub()
        real = tool.delete_hub_row
        for lost_response in (False, True):
            for fail_at in range(1, 14, 3):
                with self.subTest(fail_at=fail_at, lost_response=lost_response):
                    me = self.add(Person("me"))
                    self.ledger.write_text("")
                    self.hub_put(*hub_items(me.id))
                    calls = []

                    def broken(*arguments):
                        calls.append(1)
                        if len(calls) == fail_at:
                            if lost_response:
                                real(*arguments)
                            raise ConnectionError("제목")
                        return real(*arguments)
                    with mock.patch.object(tool, "delete_hub_row", broken):
                        code, lines = self.erase(me)
                    self.assertEqual((code, lines[-1]["stopped"]), (tool.FAILED, "UNEXPECTED_ERROR"))
                    stopped = self.hub_steps()[-1]
                    self.assertEqual((stopped["step"], stopped["result"], sum(stopped["counts"].values())),
                                     ("document_hub_erase_interrupted", "RESULT_UNKNOWN", fail_at - 1))
                    self.assertEqual(self.verify(me, json.loads('{"plan_hash": "%s"}' % tool.digest_of(
                        json.loads(self.plan_file.read_text()))))[0], tool.LEFTOVER)
                    self.assertEqual(self.erase(me)[0], tool.OK)
                    self.closed_only(me.id)

    def test_hub_unfinished_read_is_never_zero(self):
        self.open_hub()
        me = self.add(Person("me"))
        self.hub_put(*hub_items(me.id, documents=10))
        plan, make = self.make_plan(me), self.make_client_fail
        with make("query", after=6, page=3):
            code, lines = self.run_tool(me, *self.execute_args(plan))
        self.assertNotEqual(code, tool.OK)
        self.assertNotIn("signup_and_history_zero", [e["step"] for e in self.entries()])
        with make("query", after=10**6, page=2) as calls:  # 한 쪽에 두 행씩이어도 끝까지 읽는다.
            self.assertEqual(self.erase(me)[0], tool.OK)
        self.assertGreater(len(calls), 10)
        self.closed_only(me.id)

    @contextlib.contextmanager
    def make_client_fail(self, operation, after, page):
        real_connect, calls = tool.connect, []

        def connect(args):
            target = real_connect(args)
            real = getattr(target.client, operation)

            def limited(**arguments):
                calls.append(1)
                if len(calls) > after:
                    raise tool.ClientError({"Error": {"Code": "ProvisionedThroughputExceededException"}}, operation)
                self.assertTrue(arguments["ConsistentRead"])
                return real(**arguments, Limit=page)
            setattr(target.client, operation, limited)
            return target
        with mock.patch.object(tool, "connect", connect):
            yield calls

    def test_hub_ledger_failure_stops_before_the_next_step(self):
        self.open_hub()
        me = self.add(Person("me"))
        self.hub_put(*hub_items(me.id))
        plan, before, real, real_write = self.make_plan(me), self.dump(), self.hub_rows(me.id), tool.Ledger.write

        def broken(ledger, step, *arguments):
            if step == "document_hub_erase_started":
                raise tool.Stop("LEDGER_NOT_WRITABLE", tool.REFUSED)
            real_write(ledger, step, *arguments)
        with mock.patch.object(tool.Ledger, "write", broken):
            self.assertEqual(self.run_tool(me, *self.execute_args(plan))[1][-1], {"stopped": "LEDGER_NOT_WRITABLE"})
        self.assertEqual((self.dump(), set(self.hub_rows(me.id))), (before, set(real)))

    def test_hub_left_out_is_said_so_and_refused_once_the_table_exists(self):
        me = self.add(Person("me"))
        code, lines = self.erase(me)
        self.assertEqual((code, lines[0]["document_hub"], lines[1]["document_hub"]), (tool.OK, "NOT_CHECKED", "NOT_CHECKED"))
        self.assertEqual({e["document_hub"] for e in self.entries()}, {"NOT_CHECKED"})
        self.assertEqual(self.hub_steps(), [])
        self.refuses(me, tool.REFUSED, "DOCUMENT_HUB_TABLE_MISSING", ["inventory", *BASE, "--document-hub-table", HUB])
        without = self.open_hub()
        self.refuses(me, tool.REFUSED, "DOCUMENT_HUB_TABLE_REQUIRED", ["inventory", *without])
        self.refuses(me, tool.REFUSED, "TABLE_NOT_ALLOWED", ["inventory", *without, "--document-hub-table", T["identity"]])
        # 표를 만들기 전에 execute까지 마친 계정은 문서 허브 단계를 마치기 전에는 끝나지 않는다.
        self.put("status", {**me.status, "withdrawnAt": NOW - 92 * DAY})
        self.ledger_says_withdrawn(NOW - 92 * DAY)
        shown = self.run_tool(me, *self.finish_args(me, execute=False))[1]
        self.assertEqual((shown[0]["finish_blockers"]["document_hub_rows"], shown[1]["stopped"]), (1, "FINISH_BLOCKED"))
        self.assertEqual(self.erase(me)[0], tool.OK)
        self.closed_only(me.id)

    def test_hub_save_racing_with_close_never_leaves_a_document(self):
        """저장 거래와 CLOSED 전환을 실제 엔진에서 겹친다. 먼저 끝난 저장은 지워지고 나머지는 거부된다."""
        self.open_hub()
        for used_before in (True, False):
            with self.subTest(used_before=used_before):
                me = self.add(Person("me"))
                self.ledger.write_text("")
                if used_before:
                    self.hub_put(*hub_items(me.id))
                plan, stop, saved, refused = self.make_plan(me), threading.Event(), [], []

                def keep_saving(worker):
                    client, number = self.target.client, 0
                    while not stop.is_set():
                        number += 1
                        hub_first_use(client, me.id)
                        (saved if hub_save(client, me.id, f"{worker}-{number}") else refused).append(number)
                workers = [threading.Thread(target=keep_saving, args=(i,)) for i in range(3)]
                for worker in workers:
                    worker.start()
                try:
                    while len(saved) < 5:
                        time.sleep(0.01)
                    code, lines = self.run_tool(me, *self.execute_args(plan))
                finally:
                    stop.set()
                    for worker in workers:
                        worker.join()
                self.assertEqual((code, lines[-1]["remaining"]), (tool.OK, 0), lines)
                self.assertTrue(refused)
                self.closed_only(me.id)

    def test_hub_request_counts_that_keep_arriving_are_not_called_zero(self):
        self.open_hub()
        me = self.add(Person("me"))
        late = {"pk": f"RL#{me.id}#WEB_WRITE", "sk": "MINUTE#60", "type": "RL", "schemaVersion": 1, "count": 1, "ttl": NOW}
        self.hub_put(late)
        real, times = tool.delete_hub_row, []

        def arrives_again(*arguments):
            done = real(*arguments)
            times.append(1)
            if len(times) <= self.arrivals:
                self.hub_put(late)
            return done
        with mock.patch.object(tool, "delete_hub_row", arrives_again):
            self.arrivals = 1
            self.assertEqual(self.erase(me)[0], tool.OK)
            self.hub_put(late)
            self.arrivals = 10**6
            code, lines = self.erase(me)
        self.assertEqual((code, lines[-1]["stopped"]), (tool.LEFTOVER, "DOCUMENT_HUB_ROWS_REMAIN"))

    def test_hub_finish_resumes_after_a_lost_response(self):
        self.open_hub()
        me, real = self.finishable(), tool.transact

        def lost(target, guard, deletes):
            real(target, guard, deletes)
            if "Delete" in guard:
                raise ConnectionError("lost")
        with mock.patch.object(tool, "transact", lost):
            self.assertEqual(self.run_tool(me, *self.finish_args(me))[0], tool.FAILED)
        self.assertEqual((self.hub_rows(me.id), tool.read_status(self.target, me.id)), ({}, None))
        self.hub_put({"pk": f"RL#{me.id}#READ", "sk": "DAY#1", "type": "RL", "schemaVersion": 1, "count": 1, "ttl": NOW})
        self.assertEqual(self.run_tool(me, *self.finish_args(me))[0], tool.OK)
        self.assertEqual((self.hub_rows(me.id), self.entries()[-1]["step"]), ({}, "completed"))

    def test_hub_restored_from_a_backup_is_erased_again(self):
        self.open_hub()
        me = self.finishable(days=95)
        self.hub_put(*hub_items(self.other.id))
        others = {k: v for k, v in self.hub_rows().items() if k[0] in hub_partitions(self.other.id)}

        with self.subTest("91일을 기다리는 계정. 허브 표만 예전으로 돌아갔다"):
            self.hub_put(*hub_items(me.id))
            self.refuses(me, tool.REFUSED, "FINISH_BLOCKED", self.finish_args(me))
            self.assertEqual(self.erase(me)[0], tool.OK)
            self.closed_only(me.id)
        self.assertEqual(self.run_tool(me, *self.finish_args(me))[0], tool.OK)

        with self.subTest("모두 끝난 계정. 허브 표만 예전으로 돌아갔다"):
            self.hub_put(*hub_items(me.id))
            rows = len(self.hub_rows(me.id))
            self.assertEqual(sum(self.run_tool(me, "inventory", *BASE)[1][0]["document_hub"]["rows"].values()), rows - 1)
            code, lines = self.run_tool(me, *self.finish_args(me, execute=False))
            self.assertEqual((code, lines[0]["confirm"]), (tool.OK, f"FINISH {TICKET} {rows}"), lines)
            self.refuses(me, tool.REFUSED, "CONFIRMATION_MISMATCH", self.finish_args(me))
            kept = self.ledger.read_text()
            self.ledger.write_text("")
            self.refuses(me, tool.REFUSED, "REQUEST_NOT_STARTED", self.finish_args(me, rows=rows))
            self.ledger.write_text(kept)
            code, lines = self.run_tool(me, *self.finish_args(me, rows=rows))
            self.assertEqual((code, lines[-1]["remaining"]), (tool.OK, 0), lines)
            self.assertEqual((self.hub_rows(), self.entries()[-1]["step"]), (others, "completed"))
            self.refuses(me, tool.REFUSED, "STATUS_ROW_MISSING", self.finish_args(me, execute=False))

    def test_hub_rows_of_an_unverified_account_need_review(self):
        self.open_hub()
        new = self.add(Person("new", verified=False))
        for row in hub_items(new.id)[0], hub_items(new.id)[-1]:
            self.hub_put(row)
            before = self.hub_rows()
            self.refuses(new, tool.REFUSED, "UNVERIFIED_HAS_CONNECTION_RECORDS", self.plan_args())
            shown = self.run_tool(None, *self.cleanup_args())[1][0]
            self.assertEqual((shown["ready"], shown["skipped"]), (0, {"UNVERIFIED_HAS_CONNECTION_RECORDS": 1}))
            self.assertEqual(self.hub_rows(), before)
            self.db.delete_item(TableName=HUB, Key={"pk": typed(row["pk"]), "sk": typed(row["sk"])})
        self.assertEqual(self.erase(new)[0], tool.OK)
        self.assertEqual(self.hub_rows(), {}, "열린 적이 없는 계정에는 표시를 만들지 않는다")

    def deleted_marks(self, account, count):
        """이용자가 지운 문서 표시(DEL#<문서 번호>). 문서 번호는 UUID다. 제목·본문 속성은 없다."""
        return [{"pk": "ACCT#" + account, "sk": f"DEL#{uuid.uuid4()}", "type": "DEL", "schemaVersion": 1,
                 "deletedAt": NOW * 1000, "ttl": NOW + 40 * DAY} for _ in range(count)]

    def test_hub_deleted_marks_are_erased_with_the_account_and_counted_by_kind(self):
        """지움 표시는 이 계정 파티션에서 함께 지운다. 다른 계정의 표시는 그대로 둔다. 보고에 문서 번호는 없다."""
        self.open_hub()
        me = self.add(Person("me"))
        marks = self.deleted_marks(me.id, 3)
        self.hub_put(*hub_items(me.id), *marks, *self.deleted_marks(self.other.id, 2))
        others = {k: v for k, v in self.hub_rows().items() if k[0] not in hub_partitions(me.id)}
        self.assertEqual(len(others), 2, "다른 계정의 표시 2개가 있어야 이 시험이 의미가 있다")

        code, lines = self.erase(me)
        self.assertEqual((code, lines[-1]["remaining"]), (tool.OK, 0), lines)
        self.assertEqual(lines[0]["document_hub"], {"DOC": 2, "BODY": 2, "CAT": 1, "CATNAME": 1, "IDEM": 2, "MCP_FP": 1,
                                                    "RL": 2 * len(tool.HUB_REQUEST_KINDS), "DEL": 3}, lines[0])
        for mark in marks:
            self.assertNotIn(mark["sk"][4:], json.dumps(lines, ensure_ascii=False))
        self.closed_only(me.id)
        self.assertEqual({k: v for k, v in self.hub_rows().items() if k[0] not in hub_partitions(me.id)}, others)

    def test_hub_deleted_mark_of_unknown_shape_stops_and_deletes_nothing(self):
        """정렬 키가 UUID가 아니거나 schemaVersion이 다르면 모르는 행이다. 아무것도 지우지 않고 멈춘다."""
        self.open_hub()
        for bad in ({"sk": "DEL#doc-1"}, {"sk": f"DEL#{uuid.uuid4()}", "schemaVersion": 2}):
            with self.subTest(bad=bad):
                me = self.add(Person("me"))
                self.ledger.write_text("")
                row = {**self.deleted_marks(me.id, 1)[0], **bad}
                self.hub_put(*hub_items(me.id), row)
                before = set(self.hub_rows(me.id))
                code, lines = self.erase(me)
                self.assertEqual((code, lines[-1]), (tool.REFUSED, {"stopped": "DOCUMENT_HUB_UNKNOWN_ROWS"}), lines)
                self.assertEqual(set(self.hub_rows(me.id)), before, "하나도 지우지 않는다")
                self.assertIn(("ACCT#" + me.id, row["sk"]), self.hub_rows(me.id))

    def test_hub_deleted_marks_rerun_after_a_lost_response_gives_the_same_result(self):
        """지우는 중 응답을 잃어도 같은 접수로 다시 돌리면 같은 결과로 끝난다. 표시가 남지 않는다."""
        self.open_hub()
        me = self.add(Person("me"))
        self.hub_put(*hub_items(me.id), *self.deleted_marks(me.id, 2))
        real, calls = tool.delete_hub_row, []

        def lost_after_delete(target, kind, item):
            calls.append(kind)
            if len(calls) == 3:
                real(target, kind, item)
                raise ConnectionError("응답 없음")
            return real(target, kind, item)

        with mock.patch.object(tool, "delete_hub_row", lost_after_delete):
            code, _ = self.erase(me)
        self.assertNotEqual(code, tool.OK)
        code, lines = self.erase(me)
        self.assertEqual((code, lines[-1]["remaining"]), (tool.OK, 0), lines)
        self.closed_only(me.id)

    def test_every_document_hub_key_in_service_code_is_known(self):
        """문서 허브가 새 종류의 행이나 파티션을 쓰기 시작하면 실패한다. 그때 삭제 도구도 함께 고친다."""
        base = ROOT / "platform-core/document-hub/src/main/java/com/ranikunlabs/platform/documenthub"
        source = (base / "adapter/dynamodb/DocumentHubItems.java").read_text(encoding="utf-8")
        types = re.search(r"enum Type \{([^}]*)\}", source)[1].replace(" ", "").split(",")
        # 허브가 쓰는 종류와 삭제 도구가 아는 종류가 정확히 같아야 한다. 허브가 새 종류를 쓰기 시작하면 이 단언이
        # 실패하고, 그때 삭제 도구도 함께 고친다. 예외 목록은 두지 않는다(계약 §10.1 배포 순서).
        self.assertEqual(set(types), set(tool.HUB_ROWS))
        self.assertEqual(set(re.findall(r'"([A-Z]+#[^"]*)"', source)),
                         {"ACCT#", "RL#", "CAT#", "CATNAME#", "DOC#", "BODY#", "DEL#", "IDEM#", "IDEM#mcp-fp#"})
        self.assertEqual(set(re.findall(r'[A-Z_]+\("([a-z]+\.[a-z]+)"\)', source)), {"category.create", "document.create"})
        self.assertIn(f"CURRENT_SCHEMA_VERSION = {tool.HUB_SCHEMA_VERSION};", source)
        kinds = re.search(r"enum RequestKind \{([^}]*)\}", (base / "domain/RequestKind.java").read_text())[1]
        self.assertEqual(tuple(k.strip() for k in kinds.split(",")), tool.HUB_REQUEST_KINDS)
        periods = re.search(r"enum Period \{(.*?);", (base / "domain/RequestLimits.java").read_text(), re.S)[1]
        self.assertEqual(set(re.findall(r"([A-Z]+)\(", periods)), {"MINUTE", "DAY"})

    # ----- 서비스 코드와의 대조 -----

    def test_every_identity_key_in_service_code_is_known(self):
        """서비스가 새 종류의 행을 쓰기 시작하면 이 시험이 실패한다. 그때 삭제 도구에도 넣을지 정한다."""
        source = "\n".join(p.read_text(encoding="utf-8") for p in (
            ROOT / "platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/adapter/dynamodb").glob("*.java"))
        self.assertLessEqual(set(re.findall(r'"([A-Za-z_-]+#(?:google#)?)', source)), {
            "ACCT#", "EMAIL#", "LOGIN#", "EXT#google#", "RT#", "RFAM#", "AUDIT#", "REVOKE_PENDING#", "GRANT_PENDING#",
            "CRED#", tool.TERMS_CONSENT_PREFIX, *tool.SHORT_LIVED_ACCOUNT_ROWS, *tool.SHORT_LIVED_PARTITIONS,
            # 계정 번호가 없고 ttl로 만료되는 행. 이 도구는 지우지 않는다.
            "RL#", "CONSENT#", "OAUTHSTATE#", "LOGINFAIL-ANON#", "MAILLIMIT#", "DAY#"})
        self.assertLessEqual(set(re.findall(r'_SK = "([A-Z]+)"', source)), {
            "PROFILE", "REVOKE", "LOGINFAIL", "EMAILCODE", "SIGNUPMARKER", "TOKEN", *tool.EMAIL_COUNTERS, *tool.SHORT_LIVED_ACCOUNT_ROWS})

    def test_cleanup_stopped_midway_is_recorded_as_interrupted_not_finished(self):
        """정리 중 멈추면 완료로 적지 않는다(M3). 제한 기다림 상한을 넘긴 것을 시뮬레이션한다."""
        old = NOW - 2 * tool.CLEANUP_GRACE_SECONDS
        for i in range(2):
            self.put("oauth", {"pk": f"LoginInteraction#stop-{i}", "cid": "c", "expiresAt": old})
        confirm = self.run_tool(None, "cleanup", *BASE)[1][0]["confirm"]
        run = ["cleanup", *BASE, "--ticket", TICKET, "--ledger", str(self.ledger), "--approval", APPROVAL,
               "--execute", "--confirm", confirm]
        real_run = tool.ThrottleWait.run

        def fail_deletes(waiter, operation, arguments, transact=False):
            if operation.__name__ == "delete_item":
                raise tool.Stop("THROTTLE_LIMIT_REACHED", tool.LEFTOVER)
            return real_run(waiter, operation, arguments, transact)
        with mock.patch.object(tool.ThrottleWait, "run", fail_deletes):
            code, _ = self.run_tool(None, *run)
        steps = [entry["step"] for entry in self.entries()]
        self.assertEqual(code, tool.LEFTOVER)
        self.assertIn("cleanup_interrupted", steps)
        self.assertNotIn("cleanup_finished", steps)

    def test_plan_expiring_during_the_check_stops_before_the_first_write(self):
        """확인하는 사이 계획이 만료되면 첫 기록 전에 멈춘다(n1)."""
        me = self.add(Person("me"))
        plan = self.make_plan(me)
        good = self.execute_args(plan)
        before = self.dump()
        now = [NOW]
        real_check = tool.require_unchanged

        def expire_after_check(plan_arg, hasher, found):
            real_check(plan_arg, hasher, found)
            now[0] = plan_arg["expiresAt"] + 1
        with mock.patch.object(tool.time, "time", lambda: now[0]), \
                mock.patch.object(tool, "require_unchanged", expire_after_check):
            code, lines = self.run_tool(me, *good)
        self.assertEqual((code, lines[-1].get("stopped")), (tool.REFUSED, "PLAN_EXPIRED"), lines)
        self.assertEqual(self.dump(), before)


class ThrottleBase:
    """실제 DynamoDB 없이 성공한 호출만 센다."""

    def __init__(self):
        self.calls = 0

    def query(self, **_arguments):
        self.calls += 1
        return {"Items": []}

    def transact_write_items(self, **_arguments):
        self.calls += 1
        return {}

    def delete_item(self, **_arguments):
        self.calls += 1
        return {}


class FlakyClient:
    """지정한 작업의 앞부분만 오류를 낸 뒤 기본 클라이언트로 넘긴다. 오류가 난 호출은 반영되지 않은 것으로 본다."""

    def __init__(self, base, operation, errors):
        self.base, self.operation, self.errors = base, operation, list(errors)

    def __getattr__(self, name):
        attribute = getattr(self.base, name)
        if name != self.operation:
            return attribute

        def call(**arguments):
            if self.errors:
                raise self.errors.pop(0)
            return attribute(**arguments)
        return call


def client_error(code, operation, reasons=None):
    response = {"Error": {"Code": code, "Message": "시험"}}
    if reasons is not None:
        response["CancellationReasons"] = reasons
    return tool.ClientError(response, operation)


THROTTLE = "ThrottlingException"


class IdempotentTransactions:
    """거래 번호를 받으면 같은 번호의 거래는 한 번만 반영한다. 번호 없이 보내면 매번 새로 적용을 시도한다.
    계정 행이 없으면 조건 실패로 답한다."""

    def __init__(self):
        self.rows, self.applied, self.sends = {"row"}, set(), []

    def transact_write_items(self, **arguments):
        token = arguments.get("ClientRequestToken")
        self.sends.append(token)
        if token is not None and token in self.applied:
            return {}
        if "row" not in self.rows:
            raise client_error("TransactionCanceledException", "TransactWriteItems", [{"Code": "ConditionalCheckFailed"}])
        self.rows.discard("row")
        if token is not None:
            self.applied.add(token)
        return {}


class ApplyThenThrottle(IdempotentTransactions):
    """첫 전송은 반영된 뒤 제한 오류로 답한다. 응답을 잃고 마지막 재시도도 제한에 걸린 상황이다."""

    def transact_write_items(self, **arguments):
        first = not self.sends
        result = super().transact_write_items(**arguments)
        if first:
            raise client_error(THROTTLE, "TransactWriteItems")
        return result


class ThrottleTest(unittest.TestCase):
    """제한 오류만 기다려 다시 한다. 실제로 기다리지 않도록 sleep을 주입한다(RPL-633)."""

    def wait_client(self, operation, errors, max_seconds=900, random_value=lambda: 1.0):
        sleeps, base = [], ThrottleBase()
        waiter = tool.ThrottleWait(max_seconds=max_seconds, sleep=sleeps.append, random_value=random_value)
        return tool.WaitingClient(FlakyClient(base, operation, errors), waiter), sleeps, base

    def test_five_throttles_then_the_request_succeeds_once(self):
        client, sleeps, base = self.wait_client("query", [client_error(THROTTLE, "Query")] * 5)
        self.assertEqual(client.query(TableName="t"), {"Items": []})
        self.assertEqual(len(sleeps), 5)
        self.assertEqual(base.calls, 1)

    def test_waits_grow_and_stay_under_the_cap(self):
        client, sleeps, _ = self.wait_client("query", [client_error(THROTTLE, "Query")] * 8)
        client.query(TableName="t")
        self.assertEqual(sleeps, sorted(sleeps))
        self.assertLessEqual(max(sleeps), tool.THROTTLE_CAP_SECONDS)

    def test_total_wait_limit_stops_with_a_rerun_code(self):
        client, sleeps, _ = self.wait_client("query", [client_error(THROTTLE, "Query")] * 1000, max_seconds=1.0)
        with self.assertRaises(tool.Stop) as raised:
            client.query(TableName="t")
        self.assertEqual((raised.exception.code, raised.exception.exit_code), ("THROTTLE_LIMIT_REACHED", tool.LEFTOVER))
        self.assertLessEqual(sum(sleeps), 1.0)

    def test_transaction_with_mixed_reasons_is_not_retried(self):
        reasons = [{"Code": "ThrottlingError"}, {"Code": "ConditionalCheckFailed"}]
        client, sleeps, _ = self.wait_client("transact_write_items",
                                             [client_error("TransactionCanceledException", "TransactWriteItems", reasons)])
        with self.assertRaises(tool.ClientError):
            client.transact_write_items(TransactItems=[])
        self.assertEqual(sleeps, [])

    def test_transaction_with_only_throttling_reasons_is_retried(self):
        reasons = [{"Code": "ThrottlingError"}, {"Code": "ThrottlingError"}]
        client, sleeps, base = self.wait_client(
            "transact_write_items", [client_error("TransactionCanceledException", "TransactWriteItems", reasons)] * 2)
        client.transact_write_items(TransactItems=[])
        self.assertEqual((len(sleeps), base.calls), (2, 1))

    def test_results_unknown_or_conditional_errors_are_not_retried(self):
        for code in ("InternalServerError", "ServiceUnavailable", "RequestTimeout", "ConditionalCheckFailedException"):
            with self.subTest(code=code):
                client, sleeps, _ = self.wait_client("delete_item", [client_error(code, "DeleteItem")])
                with self.assertRaises(tool.ClientError):
                    client.delete_item(TableName="t", Key={})
                self.assertEqual(sleeps, [])

    def test_unset_reasons_are_ignored_when_deciding_to_wait(self):
        """제한에 걸리지 않은 항목의 사유(None)는 빼고 본다(M2)."""
        for reasons in ([{"Code": None}, {"Code": "ThrottlingError"}],
                        [{"Code": "ProvisionedThroughputExceeded"}, {"Code": None}]):
            with self.subTest(reasons=reasons):
                errors = [client_error("TransactionCanceledException", "TransactWriteItems", reasons)] * 2
                client, sleeps, _ = self.wait_client("transact_write_items", errors)
                client.transact_write_items(TransactItems=[])
                self.assertEqual(len(sleeps), 2)

    def test_conflicts_mixed_with_throttling_are_not_waited_out(self):
        reasons = [{"Code": None}, {"Code": "ThrottlingError"}, {"Code": "TransactionConflict"}]
        client, sleeps, _ = self.wait_client(
            "transact_write_items", [client_error("TransactionCanceledException", "TransactWriteItems", reasons)])
        with self.assertRaises(tool.ClientError):
            client.transact_write_items(TransactItems=[])
        self.assertEqual(sleeps, [])

    def test_the_first_applied_transaction_is_not_applied_again_after_a_throttled_resend(self):
        """첫 전송이 반영된 뒤 마지막 응답이 제한 오류여도 재전송은 같은 번호를 써서 조건 실패가 되지 않는다(M1)."""
        base = ApplyThenThrottle()
        sleeps = []
        client = tool.WaitingClient(base, tool.ThrottleWait(sleep=sleeps.append, random_value=lambda: 1.0))
        client.transact_write_items(TransactItems=[])
        self.assertEqual(len(base.sends), 2)
        self.assertIsNotNone(base.sends[0])
        self.assertEqual(base.sends[0], base.sends[1])
        self.assertEqual((base.rows, len(sleeps)), (set(), 1))

    def test_resends_stop_before_the_token_expires_and_say_the_result_is_unknown(self):
        """번호는 10분만 유효하다. 첫 전송 뒤 8분을 넘기기 전에 끊고 결과를 모른다고 적는다(M1)."""
        clock, sleeps = [0.0], []

        def sleep(delay):
            clock[0] += delay
            sleeps.append(delay)
        waiter = tool.ThrottleWait(sleep=sleep, random_value=lambda: 1.0, clock=lambda: clock[0])
        client = tool.WaitingClient(FlakyClient(ThrottleBase(), "transact_write_items",
                                                [client_error(THROTTLE, "TransactWriteItems")] * 100000), waiter)
        with self.assertRaises(tool.Stop) as raised:
            client.transact_write_items(TransactItems=[])
        self.assertEqual((raised.exception.code, raised.exception.exit_code), ("WRITE_RESULT_UNKNOWN", tool.LEFTOVER))
        self.assertLessEqual(clock[0], tool.TOKEN_SAFE_SECONDS)

    def test_a_send_started_at_the_limit_ends_inside_the_token_lifetime(self):
        """마지막 전송을 8분에 시작해도 botocore 내부 재시도까지 10분 안에 끝나야 한다(n4).
        실제 연결 도구가 만드는 설정값으로 계산한다. 시도 횟수나 제한 시간을 늘리면 이 시험이 실패한다."""
        captured, real_config = {}, tool.Config

        def capture(**kwargs):
            captured["config"] = real_config(**kwargs)
            return captured["config"]

        class NoHub:
            def describe_table(self, **_arguments):
                raise tool.ClientError({"Error": {"Code": "ResourceNotFoundException", "Message": "시험"}}, "DescribeTable")
        with mock.patch.object(tool, "Config", capture), mock.patch.object(tool.boto3, "client", lambda *_a, **_k: NoHub()):
            tool.connect(argparse.Namespace(
                region=tool.REGION, identity_table=tool.LOCAL_TABLES["identity"],
                account_status_table=tool.LOCAL_TABLES["status"], handoff_table=tool.LOCAL_TABLES["handoff"],
                oauth_table=tool.LOCAL_TABLES["oauth"], document_hub_table=None,
                local_endpoint="http://127.0.0.1:8000", aws_account_id=None))
        config = captured["config"]
        self.assertEqual((config.connect_timeout, config.read_timeout), (5, 10))
        worst = tool.worst_send_seconds(config.retries["max_attempts"], config.connect_timeout, config.read_timeout)
        self.assertEqual(worst, 90)  # 5회 × (연결 5 + 읽기 10) + 재시도 대기 최대 15
        self.assertLessEqual(tool.TOKEN_SAFE_SECONDS + worst, tool.TRANSACTION_TOKEN_SECONDS, worst)


if __name__ == "__main__":
    if not ENDPOINT:
        sys.exit("DYNAMODB_LOCAL_ENDPOINT가 필요하다. 시험은 DynamoDB Local에만 연결한다.")
    # DynamoDB Local이 필요한 복원 뒤 재삭제 도구의 시험, 탈퇴 문서 삭제 기한 확인 도구의 시험, 자동 삭제 처리기의
    # 실제 경로 시험도 같은 실행에 넣어, 그 시험이 실패하면 전체가 실패하게 한다(RPL-633).
    import importlib.util

    def load(name, file):
        spec = importlib.util.spec_from_file_location(name, ROOT / "scripts" / file)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        return module

    restore_tests = load("test_dev_ai_account_restore_redelete", "test-dev-ai-account-restore-redelete.py")
    deadline_tests = load("test_dev_ai_withdrawal_deadline_check", "test-dev-ai-withdrawal-deadline-check.py")
    hub_erase_tests = load("test_dev_ai_withdrawal_hub_erase", "test-dev-ai-withdrawal-hub-erase.py")
    suite = unittest.TestSuite([unittest.defaultTestLoader.loadTestsFromTestCase(ErasureTest),
                                unittest.defaultTestLoader.loadTestsFromTestCase(ThrottleTest),
                                unittest.defaultTestLoader.loadTestsFromTestCase(restore_tests.RedeleteTest),
                                unittest.defaultTestLoader.loadTestsFromTestCase(deadline_tests.DeadlineTest),
                                unittest.defaultTestLoader.loadTestsFromTestCase(hub_erase_tests.LocalPathTests)])
    sys.exit(0 if unittest.TextTestRunner(verbosity=1).run(suite).wasSuccessful() else 1)
