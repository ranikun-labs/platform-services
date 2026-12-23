#!/usr/bin/env python3
"""Dev AI 계정 삭제 운영자 도구 (RPL-626). 사용법: docs/runbooks/dev-ai-account-erasure.md

inventory(기본, 읽기만) -> plan -> execute -> verify, 그리고 별도 명령 cleanup.
execute와 cleanup은 --execute와 확인 문자열이 모두 맞을 때만 지운다.

- account-status 행은 지우지 않는다. 현재 인증 계약이 금지한다. 이 도구에는 켜는 스위치가 없다.
- 계정 번호는 표준 입력으로만 받는다. 출력·대장에는 종류별 건수만 남기고 식별자·해시·AWS 오류 원문은 남기지 않는다.
- 계정 번호로 바로 찾을 색인이 없어 테이블을 강한 일관성 Scan으로 끝까지 읽는다.
  한계: 한 테이블을 메모리에 올린다. 수십만 행이 되면 accountId 색인을 추가한다.
"""
import argparse
import fcntl
import getpass
import hashlib
import hmac
import json
import os
import re
import secrets
import sys
import time
from collections import Counter
from contextlib import contextmanager
from urllib.parse import urlsplit

import boto3
from botocore.config import Config
from botocore.exceptions import BotoCoreError, ClientError

REGION = "ap-northeast-2"
# 기존 부여·회수 CLI(TrustedDevTarget)와 같은 고정 경로다. 값은 Terraform이 소유하고 이 도구는 읽기만 한다.
SSM_PREFIX = "/dev/platform/devai-grant/"
OAUTH_TABLE = "dev-platform-oauth-state"
# --local-endpoint(시험)에서만 허용하는 이름. 실제 이름과 겹치지 않는다.
LOCAL_TABLES = {"identity": "local-identity", "status": "local-account-status",
                "handoff": "local-identity-handoff", "oauth": "local-oauth-state"}
PLAN_SECONDS = 30 * 60
TX_ROWS = 20
TX_BYTES = 1_000_000  # DynamoDB 트랜잭션 한도 4MB보다 충분히 작게 둔다(조건에 행 값을 다시 싣기 때문이다).
CONFLICT_ATTEMPTS = 3
CLEANUP_GRACE_SECONDS = 3600

UUID_RE = re.compile(r"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
TICKET_RE = re.compile(r"DSR-[0-9]{8}-[0-9]{4}")

OK, FAILED, USAGE, REFUSED, NOTHING, CHANGED, LEFTOVER = 0, 1, 2, 3, 4, 7, 8

# 삭제 순서. 연결 고리로만 찾는 행을 먼저 지운다. 고리가 되는 행이 먼저 사라지면 중간 실패 뒤 다시 찾을 수 없다.
STAGE_LINKED, STAGE_CONNECTION, STAGE_SESSION, STAGE_LOCK, STAGE_ACCOUNT, STAGE_PROFILE = range(6)

ACCOUNT_ROWS = {"PROFILE": "profile", "CRED#PASSWORD": "password", "LOGINFAIL": "login_failures", "EMAILCODE": "email_code"}
ACCOUNT_ROW_PREFIXES = {"AUDIT#": "audit", "RFAM#": "login_family", "EXT#google#": "google_link"}
OAUTH_KINDS = frozenset({
    "Consent", "GrantHistory", "Grant", "AccessToken", "RefreshToken", "AuthorizationCode", "Session", "Interaction",
    "LoginInteraction", "AuthTx", "RevokeRetry", "RevokedChain", "DisconnectOp", "DisconnectInteraction", "LoginOnce"})


class Stop(Exception):
    """고정 코드와 종료 코드만 담는다. 식별자나 오류 원문을 넣지 않는다."""

    def __init__(self, code, exit_code):
        super().__init__(code)
        self.code, self.exit_code = code, exit_code


# ---------- 대상 확인 ----------

class Target:
    def __init__(self, client, tables, aws_account):
        self.client, self.tables, self.aws_account = client, tables, aws_account

    def fingerprint(self):
        return digest_of([REGION, self.aws_account, self.tables])


def connect(args):
    given = {"identity": args.identity_table, "status": args.account_status_table,
             "handoff": args.handoff_table, "oauth": args.oauth_table}
    if args.region != REGION:
        raise Stop("REGION_NOT_ALLOWED", REFUSED)
    options = {"region_name": REGION, "config": Config(
        retries={"mode": "standard", "max_attempts": 4}, ignore_configured_endpoint_urls=True)}
    if args.local_endpoint:
        url = urlsplit(args.local_endpoint)
        if url.scheme != "http" or url.hostname not in ("127.0.0.1", "localhost") or url.username:
            raise Stop("LOCAL_ENDPOINT_NOT_LOOPBACK", REFUSED)
        if given != LOCAL_TABLES:
            raise Stop("TABLE_NOT_ALLOWED", REFUSED)
        # 고정된 가짜 자격 증명만 쓴다. 이 경로로는 실제 AWS에 닿을 수 없다.
        client = boto3.client("dynamodb", endpoint_url=args.local_endpoint, aws_access_key_id="local",
                              aws_secret_access_key="local", **options)
        return Target(client, given, "local")
    if any(name.startswith("AWS_ENDPOINT_URL") for name in os.environ):
        raise Stop("ENDPOINT_OVERRIDE_NOT_ALLOWED", REFUSED)
    if not re.fullmatch(r"[0-9]{12}", args.aws_account_id or ""):
        raise Stop("AWS_ACCOUNT_REQUIRED", USAGE)
    if boto3.client("sts", **options).get_caller_identity()["Account"] != args.aws_account_id:
        raise Stop("AWS_ACCOUNT_MISMATCH", REFUSED)
    ssm = boto3.client("ssm", **options)

    def trusted(name):
        value = ssm.get_parameter(Name=SSM_PREFIX + name, WithDecryption=False)["Parameter"]["Value"]
        if not value.strip():
            raise Stop("TRUSTED_TARGET_BLANK", REFUSED)
        return value

    if trusted("aws-account-id") != args.aws_account_id or trusted("region") != REGION:
        raise Stop("TRUSTED_TARGET_MISMATCH", REFUSED)
    allowed = {"identity": trusted("identity-table"), "status": trusted("account-status-table"),
               "handoff": trusted("handoff-table"), "oauth": OAUTH_TABLE}
    if given != allowed:
        raise Stop("TABLE_NOT_ALLOWED", REFUSED)
    return Target(boto3.client("dynamodb", **options), given, args.aws_account_id)


# ---------- 행 읽기와 분류 ----------

def text(row, name):
    return row.get(name, {}).get("S")


def strings(value):
    """DynamoDB 형식 값 안의 모든 문자열(Map 키 포함)."""
    if isinstance(value, str):
        yield value
    elif isinstance(value, dict):
        for key, inner in value.items():
            yield key
            yield from strings(inner)
    elif isinstance(value, (list, tuple)):
        for inner in value:
            yield from strings(inner)


def named(value, names):
    """이름이 names에 있는 문자열 속성의 값을 깊이와 관계없이 모은다."""
    if isinstance(value, dict):
        for key, inner in value.items():
            if key in names and isinstance(inner, dict) and isinstance(inner.get("S"), str):
                yield inner["S"]
            yield from named(inner, names)
    elif isinstance(value, list):
        for inner in value:
            yield from named(inner, names)


def mentions(row, account):
    return any(account in value.lower() for value in strings(row))


def scan(target, table):
    arguments = {"TableName": target.tables[table], "ConsistentRead": True}
    while True:
        page = target.client.scan(**arguments)
        yield from page.get("Items", [])
        if not page.get("LastEvaluatedKey"):
            return
        arguments["ExclusiveStartKey"] = page["LastEvaluatedKey"]


class Row:
    def __init__(self, table, item, kind, stage):
        self.table, self.item, self.kind, self.stage = table, item, kind, stage

    @property
    def key(self):
        return key_of(self.table, self.item)


def key_of(table, item):
    names = {"identity": ("pk", "sk"), "oauth": ("pk",), "handoff": ("nonceHash",)}[table]
    return {name: item[name] for name in names}


class Inventory:
    def __init__(self):
        self.rows, self.seen = [], []
        self.foreign = self.unclassified = self.same_email = 0
        self.revoke_open = False

    def counts(self):
        return dict(sorted(Counter(row.kind for row in self.rows).items()))


def read_identity(target, account, found):
    items = list(scan(target, "identity"))
    owned_email_keys, my_email = set(), None
    for item in items:
        pk, sk, owner = text(item, "pk"), text(item, "sk"), text(item, "accountId")
        kind = stage = None
        if pk == "ACCT#" + account:
            kind = ACCOUNT_ROWS.get(sk) or next((k for p, k in ACCOUNT_ROW_PREFIXES.items() if sk.startswith(p)), None)
            stage = {"profile": STAGE_PROFILE, "login_family": STAGE_SESSION}.get(kind, STAGE_ACCOUNT)
            if kind == "profile":
                my_email = text(item, "primaryEmail")
        elif (pk, sk) in (("REVOKE_PENDING#" + account, "REVOKE"), ("GRANT_PENDING#" + account, "GRANT")):
            kind, stage = "access_marker", STAGE_ACCOUNT
            if pk.startswith("REVOKE_PENDING#") and "resolvedAt" not in item:
                found.revoke_open = True
        elif owner == account and pk.startswith("RT#") and sk == "TOKEN":
            kind, stage = "login_token", STAGE_SESSION
        elif owner == account and sk == "OWNER":
            kind = next((k for p, k in (("LOGIN#", "login_id_lock"), ("EMAIL#", "email_lock"),
                                        ("EXT#google#", "google_lock")) if pk.startswith(p)), None)
            stage = STAGE_LOCK
            if kind == "email_lock":
                owned_email_keys.add(pk)
        if kind:
            found.rows.append(Row("identity", item, kind, stage))
        elif mentions(item, account):
            # 다른 계정의 이력에 이 계정 번호가 적힌 경우(이메일 잠금 인수 기록). 남의 행이라 지우지 않고 건수만 알린다.
            if pk.startswith("ACCT#") and pk != "ACCT#" + account and sk.startswith("AUDIT#"):
                found.foreign += 1
            else:
                found.unclassified += 1
    for item in items:
        pk, sk = text(item, "pk"), text(item, "sk")
        # 이메일별 횟수 행에는 계정 번호가 없다. 잠금의 주인이 이 계정일 때만 이 계정의 것으로 본다.
        if pk in owned_email_keys and sk in ("CODESENDS", "CODEATTEMPTS"):
            found.rows.append(Row("identity", item, "email_counter", STAGE_LOCK))
        if my_email and sk == "PROFILE" and pk != "ACCT#" + account and text(item, "primaryEmail") == my_email:
            found.same_email += 1
    found.seen += [("identity", item) for item in items]


class Links:
    """계정 번호가 없는 OAuth 행을 이 계정과 잇는 값."""

    def __init__(self):
        self.grants, self.refs, self.flows, self.uids, self.chains = set(), set(), set(), set(), set()

    def learn(self, item):
        kind, _, key = (text(item, "pk") or "").partition("#")
        self.grants.update(named(item, {"grantId", "retryGrantId"}))
        self.refs.update(named(item, {"consentRef", "boundRef"}))
        self.flows.update(named(item, {"changedBy", "parentCid", "cid"}))
        self.uids.update(named(item, {"loginUid", "interactionUid"}))
        self.grants.update(item.get("grantIds", {}).get("SS", []))
        self.grants.update(item.get("grants", {}).get("M", {}))
        if kind == "Grant":
            self.grants.add(key)
        elif kind == "AuthTx":
            self.flows.add(key)
        elif kind in ("Interaction", "LoginInteraction"):
            self.uids.add(key)
        elif kind == "RefreshToken":
            self.chains.update({text(item, "pk"), text(item, "chain") or text(item, "pk")})

    def match(self, item):
        kind, _, key = text(item, "pk").partition("#")
        if kind in ("Grant", "RevokeRetry"):
            return key in self.grants
        if kind in ("AccessToken", "RefreshToken", "AuthorizationCode"):
            return text(item, "grantId") in self.grants
        if kind == "RevokedChain":
            return text(item, "chain") in self.chains
        if kind == "AuthTx":
            return key in self.flows or text(item, "parentCid") in self.flows or text(item, "boundRef") in self.refs
        if kind == "LoginInteraction":
            return key in self.uids or text(item, "cid") in self.flows
        return False


def read_connections(target, account, found):
    links = Links()
    for item in scan(target, "handoff"):
        found.seen.append(("handoff", item))
        if text(item, "accountId") == account:
            found.rows.append(Row("handoff", item, "handoff", STAGE_CONNECTION))
            links.learn(item)
        elif mentions(item, account):
            found.unclassified += 1
    others = []
    for item in scan(target, "oauth"):
        found.seen.append(("oauth", item))
        pk, owner = text(item, "pk"), text(item, "accountId")
        kind = pk.partition("#")[0]
        if owner not in (None, account):
            found.foreign += mentions(item, account)
        elif owner == account or mentions(item, account):
            if kind not in OAUTH_KINDS:
                found.unclassified += 1
                continue
            found.rows.append(Row("oauth", item, "oauth_" + kind, STAGE_CONNECTION))
            links.learn(item)
        else:
            others.append(item)
    while True:  # 새로 찾은 행이 다른 행의 고리가 될 수 있어 더 나오지 않을 때까지 반복한다.
        matched = [item for item in others if links.match(item)]
        if not matched:
            return
        others = [item for item in others if not links.match(item)]
        for item in matched:
            found.rows.append(Row("oauth", item, "oauth_" + text(item, "pk").partition("#")[0], STAGE_LINKED))
            links.learn(item)


def take_inventory(target, account):
    found = Inventory()
    read_connections(target, account, found)
    read_identity(target, account, found)
    # 같은 pk(이메일 잠금과 횟수 행)는 이어지게 두어 한 트랜잭션으로 묶는다.
    found.rows.sort(key=lambda row: (row.stage, row.table, json.dumps(row.key, sort_keys=True)))
    return found


def read_status(target, account):
    item = target.client.get_item(TableName=target.tables["status"], Key={"accountId": {"S": account}},
                                  ConsistentRead=True).get("Item")
    if not item:
        return None
    return {"revoked": text(item, "devAiAccess") == "REVOKED", "version": item["version"]["N"],
            "verified": text(item, "accountStatus") != "INACTIVE"}


def require_stopped(status, found):
    if status is None:
        raise Stop("STATUS_ROW_MISSING", REFUSED)
    # 미인증 계정도 회수 기록을 요구한다. 삭제 도중 인증이 끝나도 이용 자격이 생기지 않게 하기 위해서다.
    if not status["revoked"]:
        raise Stop("ACCOUNT_NOT_REVOKED", REFUSED)
    if found.revoke_open:
        raise Stop("REVOKE_NOT_FINISHED", REFUSED)
    if found.unclassified:
        raise Stop("UNKNOWN_ROWS_FOUND", REFUSED)


# ---------- 계획 ----------

def canonical(value):
    if isinstance(value, dict):
        return {k: sorted(v) if k in ("SS", "NS") else canonical(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [canonical(v) for v in value]
    return value.hex() if isinstance(value, bytes) else value


def digest_of(value):
    body = json.dumps(canonical(value), sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(body.encode()).hexdigest()


class Hasher:
    """계정 번호를 키로 쓴다. 계획 파일만 얻은 사람은 로그인 아이디 같은 추측하기 쉬운 값을 대입해 볼 수 없다."""

    def __init__(self, account, salt):
        self.secret = (account + ":" + salt).encode()

    def of(self, value):
        return hmac.new(self.secret, digest_of(value).encode(), hashlib.sha256).hexdigest()

    def key(self, table, item):
        return self.of([table, key_of(table, item)])


def build_plan(target, account, ticket, now):
    status, found = read_status(target, account), take_inventory(target, account)
    require_stopped(status, found)
    if not found.rows:
        raise Stop("NOTHING_TO_ERASE", NOTHING)
    salt = secrets.token_hex(16)
    hasher = Hasher(account, salt)
    plan = {"format": 1, "ticket": ticket, "salt": salt, "account": hasher.of("account"),
            "target": target.fingerprint(), "statusVersion": status["version"],
            "createdAt": now, "expiresAt": now + PLAN_SECONDS, "counts": found.counts(),
            "rows": {hasher.key(row.table, row.item): hasher.of(row.item) for row in found.rows}}
    return plan, found


def load_plan(path, plan_hash, ticket, target, account):
    try:
        with open(path, encoding="utf-8") as source:
            plan = json.load(source)
        hasher = Hasher(account, plan["salt"])
        matches = {"PLAN_HASH_MISMATCH": hmac.compare_digest(digest_of(plan), plan_hash or ""),
                   "PLAN_ACCOUNT_MISMATCH": hmac.compare_digest(plan["account"], hasher.of("account")),
                   "PLAN_TARGET_MISMATCH": plan["target"] == target.fingerprint(),
                   "PLAN_TICKET_MISMATCH": plan["ticket"] == ticket and plan["format"] == 1}
    except (OSError, ValueError, KeyError, TypeError):
        raise Stop("PLAN_UNREADABLE", REFUSED) from None
    for code, matched in matches.items():
        if not matched:
            raise Stop(code, REFUSED)
    return plan, hasher


def require_unchanged(plan, hasher, found):
    """남은 행이 계획의 부분집합이고 내용이 같아야 한다. 이미 지워진 행은 정상이다(재실행)."""
    current = {hasher.key(row.table, row.item): hasher.of(row.item) for row in found.rows}
    if any(plan["rows"].get(key) != value for key, value in current.items()):
        raise Stop("ROWS_CHANGED_SINCE_PLAN", CHANGED)
    seen = {hasher.key(table, item) for table, item in found.seen}
    if (seen & plan["rows"].keys()) - current.keys():
        raise Stop("ROW_OWNER_CHANGED_SINCE_PLAN", CHANGED)


# ---------- 삭제 ----------

def unchanged_delete(target, row):
    """읽은 속성이 모두 그대로일 때만 지우는 Delete. 이메일·아이디 잠금의 주인(accountId)도 여기서 함께 확인된다."""
    names = sorted(row.item)
    return {"Delete": {
        "TableName": target.tables[row.table], "Key": row.key,
        "ConditionExpression": " AND ".join(f"#n{i} = :v{i}" for i in range(len(names))),
        "ExpressionAttributeNames": {f"#n{i}": name for i, name in enumerate(names)},
        "ExpressionAttributeValues": {f":v{i}": row.item[name] for i, name in enumerate(names)}}}


def batches(rows):
    batch, size = [], 0
    for index, row in enumerate(rows):
        same_key = index > 0 and row.table == "identity" and row.item["pk"] == rows[index - 1].item["pk"]
        weight = len(json.dumps(canonical(row.item)))
        full = len(batch) >= TX_ROWS or size + weight > TX_BYTES or (batch and batch[-1].stage != row.stage)
        # 잠금 행과 그 횟수 행은 나누지 않는다. 잠금만 먼저 지워지면 횟수 행의 주인을 알 수 없다.
        if batch and full and not (same_key and row.stage == STAGE_LOCK):
            yield batch
            batch, size = [], 0
        batch.append(row)
        size += weight
    if batch:
        yield batch


def delete_batch(target, account, status_version, batch):
    guard = {"ConditionCheck": {
        "TableName": target.tables["status"], "Key": {"accountId": {"S": account}},
        "ConditionExpression": "#d = :revoked AND #v = :version",
        "ExpressionAttributeNames": {"#d": "devAiAccess", "#v": "version"},
        "ExpressionAttributeValues": {":revoked": {"S": "REVOKED"}, ":version": {"N": status_version}}}}
    items = [guard] + [unchanged_delete(target, row) for row in batch]
    for attempt in range(CONFLICT_ATTEMPTS):
        try:
            target.client.transact_write_items(TransactItems=items)
            return
        except target.client.exceptions.TransactionCanceledException as cancelled:
            codes = [reason.get("Code") for reason in cancelled.response.get("CancellationReasons", [])]
            if codes[:1] == ["ConditionalCheckFailed"]:
                raise Stop("ACCOUNT_STATUS_CHANGED", CHANGED) from None
            if "ConditionalCheckFailed" in codes:
                raise Stop("ROW_CHANGED_DURING_ERASE", CHANGED) from None
            if "TransactionConflict" not in codes:
                raise Stop("DELETE_REFUSED_BY_STORE", FAILED) from None
        time.sleep(0.1 * 2 ** attempt)
    raise Stop("DELETE_KEPT_CONFLICTING", CHANGED)


# ---------- 대장 ----------

class Ledger:
    """접수 번호, 시각, 단계, 건수만 적는 JSON Lines 파일. 잠금으로 같은 대장을 쓰는 실행을 하나로 제한한다."""

    def __init__(self, stream, ticket):
        self.stream, self.ticket = stream, ticket

    def write(self, step, counts):
        line = {"ticket": self.ticket, "at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "step": step, "counts": counts}
        self.stream.write(json.dumps(line, sort_keys=True) + "\n")
        self.stream.flush()
        os.fsync(self.stream.fileno())


@contextmanager
def open_ledger(path, ticket):
    try:
        stream = os.fdopen(os.open(path, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600), "a", encoding="utf-8")
    except OSError:
        raise Stop("LEDGER_NOT_WRITABLE", REFUSED) from None
    with stream:
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            raise Stop("LEDGER_IN_USE", REFUSED) from None
        yield Ledger(stream, ticket)


# ---------- 명령 ----------

def say(**fields):
    print(json.dumps(fields, sort_keys=True))


def summary(found, status):
    return {"rows": found.counts(), "total": len(found.rows), "revoked": bool(status and status["revoked"]),
            "email_verified": bool(status and status["verified"]), "revoke_unfinished": found.revoke_open,
            "unknown_rows": found.unclassified, "other_account_mentions": found.foreign,
            "other_accounts_with_same_email": found.same_email, "status_row_kept": int(status is not None)}


def run_inventory(args, target, account):
    say(step="inventory", **summary(take_inventory(target, account), read_status(target, account)))
    return OK


def run_plan(args, target, account):
    plan, found = build_plan(target, account, args.ticket, int(time.time()))
    try:
        with os.fdopen(os.open(args.plan, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as out:
            json.dump(plan, out)
    except OSError:
        raise Stop("PLAN_NOT_WRITABLE", REFUSED) from None
    say(step="plan", plan_hash=digest_of(plan), confirm=erase_phrase(plan), expires_in_seconds=PLAN_SECONDS,
        **summary(found, read_status(target, account)))
    return OK


def erase_phrase(plan):
    return f"ERASE {plan['ticket']} {len(plan['rows'])}"


def leftovers(target, account, plan, hasher):
    """남은 행 수. 계획에 있던 행은 이 계정과 이을 고리가 사라졌어도 키로 다시 확인한다."""
    found = take_inventory(target, account)
    mine = {hasher.key(row.table, row.item) for row in found.rows}
    orphaned = 0
    for table, item in found.seen:
        key = hasher.key(table, item)
        if key in plan["rows"] and key not in mine:
            pk = text(item, "pk") or ""
            # 이메일·아이디·Google 잠금은 삭제 뒤 새 가입자가 다시 만들 수 있다. 그 행은 새 가입자의 것이다.
            orphaned += not (table == "identity" and pk.startswith(("EMAIL#", "LOGIN#", "EXT#google#")))
    return found, len(found.rows) + orphaned + found.unclassified


def run_execute(args, target, account):
    plan, hasher = load_plan(args.plan, args.plan_hash, args.ticket, target, account)
    if plan["expiresAt"] <= time.time():
        raise Stop("PLAN_EXPIRED", REFUSED)
    if args.confirm != erase_phrase(plan):
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    if not args.execute:
        raise Stop("EXECUTE_FLAG_MISSING", REFUSED)
    with open_ledger(args.ledger, args.ticket) as ledger:
        status, found = read_status(target, account), take_inventory(target, account)
        require_stopped(status, found)
        if status["version"] != plan["statusVersion"]:
            raise Stop("ACCOUNT_STATUS_CHANGED", CHANGED)
        require_unchanged(plan, hasher, found)
        ledger.write("erase_started", found.counts())
        deleted, finished = Counter(), False
        try:
            for batch in batches(found.rows):
                delete_batch(target, account, plan["statusVersion"], batch)
                deleted.update(row.kind for row in batch)
            finished = True
        finally:
            # 응답을 받지 못한 마지막 묶음은 세지 않는다. 다시 실행하면 남은 행만 지운다.
            ledger.write("erase_finished" if finished else "erase_interrupted", dict(sorted(deleted.items())))
            say(step="execute", finished=finished, deleted=dict(sorted(deleted.items())), total=sum(deleted.values()))
        return report_verify(target, account, plan, hasher, ledger)


def report_verify(target, account, plan, hasher, ledger):
    found, remaining = leftovers(target, account, plan, hasher)
    ledger.write("verified_zero" if remaining == 0 else "verify_found_rows", {"remaining": remaining})
    say(step="verify", remaining=remaining, status_row="kept_until_contract_allows",
        **summary(found, read_status(target, account)))
    return OK if remaining == 0 else LEFTOVER


def run_verify(args, target, account):
    plan, hasher = load_plan(args.plan, args.plan_hash, args.ticket, target, account)
    with open_ledger(args.ledger, args.ticket) as ledger:
        return report_verify(target, account, plan, hasher, ledger)


def run_cleanup(args, target, _account):
    """로그인을 끝내지 않아 계정과 이어지지 않은 LoginInteraction 행 중 만료된 것. 이 행에는 TTL 속성이 없다."""
    cutoff = int(time.time()) - CLEANUP_GRACE_SECONDS
    expired = [item for item in scan(target, "oauth")
               if text(item, "pk").startswith("LoginInteraction#") and "accountId" not in item
               and re.fullmatch(r"[0-9]+", item.get("expiresAt", {}).get("N", ""))
               and int(item["expiresAt"]["N"]) < cutoff]
    if not args.execute:
        say(step="cleanup", expired=len(expired), deleted=0, confirm=f"CLEANUP {len(expired)}")
        return OK
    if not args.ticket or not args.ledger:
        raise Stop("TICKET_AND_LEDGER_REQUIRED", USAGE)
    # 확인한 뒤 늘어난 만료 행은 이번에 지우지 않는다. 그 사이 줄었으면 다시 확인하게 한다.
    match = re.fullmatch(r"CLEANUP ([0-9]+)", args.confirm or "")
    if not match or int(match[1]) > len(expired):
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    result = Counter(deleted=0, skipped=0, failed=0)
    with open_ledger(args.ledger, args.ticket) as ledger:
        ledger.write("cleanup_started", {"expired": int(match[1])})
        try:
            for item in expired[:int(match[1])]:
                try:
                    target.client.delete_item(
                        TableName=target.tables["oauth"], Key=key_of("oauth", item),
                        ConditionExpression="attribute_not_exists(#a) AND #e < :cutoff",
                        ExpressionAttributeNames={"#a": "accountId", "#e": "expiresAt"},
                        ExpressionAttributeValues={":cutoff": {"N": str(cutoff)}})
                    result["deleted"] += 1
                except target.client.exceptions.ConditionalCheckFailedException:
                    result["skipped"] += 1
                except (ClientError, BotoCoreError):
                    result["failed"] += 1
        finally:
            ledger.write("cleanup_finished", dict(result))
            say(step="cleanup", **result)
    return FAILED if result["failed"] else OK


def ticket(value):
    if not TICKET_RE.fullmatch(value):
        raise argparse.ArgumentTypeError("DSR-YYYYMMDD-NNNN 형식이어야 한다")
    return value


class QuietParser(argparse.ArgumentParser):
    def error(self, _message):  # 기본 메시지는 잘못 붙여 넣은 값을 그대로 되풀이한다.
        self.print_usage(sys.stderr)
        raise Stop("INVALID_ARGUMENTS", USAGE)


def parser():
    common = QuietParser(add_help=False, allow_abbrev=False)
    common.add_argument("--region", required=True)
    for name in ("identity", "account-status", "handoff", "oauth"):
        common.add_argument(f"--{name}-table", required=True)
    common.add_argument("--aws-account-id", help="호출자의 AWS 계정과 같아야 한다")
    common.add_argument("--local-endpoint", help="시험 전용. 이 컴퓨터의 DynamoDB Local 주소만 받는다")
    root = QuietParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter, allow_abbrev=False)
    commands = root.add_subparsers(dest="command", required=True, parser_class=QuietParser)
    for name, run in (("inventory", run_inventory), ("plan", run_plan), ("execute", run_execute),
                      ("verify", run_verify), ("cleanup", run_cleanup)):
        command = commands.add_parser(name, parents=[common], allow_abbrev=False)
        command.set_defaults(run=run)
        if name != "inventory":
            command.add_argument("--ticket", type=ticket, required=name != "cleanup")
        if name in ("plan", "execute", "verify"):
            command.add_argument("--plan", required=True)
        if name in ("execute", "verify"):
            command.add_argument("--plan-hash")
        if name in ("execute", "verify", "cleanup"):
            command.add_argument("--ledger", required=name != "cleanup")
        if name in ("execute", "cleanup"):
            command.add_argument("--confirm")
            command.add_argument("--execute", action="store_true")
    return root


def read_account():
    raw = getpass.getpass("account id: ") if sys.stdin.isatty() else sys.stdin.readline()
    account = raw.strip().lower()
    if not UUID_RE.fullmatch(account):
        raise Stop("ACCOUNT_ID_INVALID", USAGE)
    return account


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    if not argv or (argv[0].startswith("--") and argv[0] != "--help"):
        argv.insert(0, "inventory")
    try:
        args = parser().parse_args(argv)
        account = None if args.command == "cleanup" else read_account()
        return args.run(args, connect(args), account)
    except Stop as stop:
        say(stopped=stop.code)
        return stop.exit_code
    except ClientError as error:
        say(stopped="AWS_ERROR", type=str(error.response.get("Error", {}).get("Code", "UNKNOWN")))
    except Exception as error:  # 오류 원문과 스택에는 행 값이 섞일 수 있어 종류만 남긴다.
        say(stopped="UNEXPECTED_ERROR", type=type(error).__name__)
    return FAILED


if __name__ == "__main__":
    sys.exit(main())
