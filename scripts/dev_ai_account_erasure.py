#!/usr/bin/env python3
"""Dev AI 계정 삭제 운영자 도구 (RPL-626). 사용법: docs/runbooks/dev-ai-account-erasure.md

inventory(기본, 읽기만) -> plan -> execute -> verify, 그리고 별도 명령 cleanup.
execute와 cleanup은 --execute와 확인 문자열이 모두 맞을 때만 지운다.

- 지우는 것은 가입 정보(이메일·아이디·Google 잠금, 프로필, 비밀번호 해시, 인증 코드, 로그인 실패 횟수)뿐이다.
- 인증된 계정은 정지(SUSPENDED)되고 회수된 뒤에만, 미인증 계정은 INACTIVE이고 자격·회수 값이 없을 때만 지운다.
- 외부 AI 연결 기록과 토큰은 지우지 않고 건수만 알린다(retained). ttl로 만료된다.
- 상태 행·이력처럼 상태 행 단계에서 지울 기록은 건수만 알린다(deferred). 계약 발효 전이라 그 단계는 이 도구에 없다.
- 다른 제품의 이용 기록(일반 로그인 세션, Finance 이용 자격)이 있으면 지우지 않고 멈춘다(undecided).
- 계정 번호는 표준 입력으로만 받는다. 화면에는 건수만 남긴다. 계정 번호는 복원 뒤 재삭제용 대장에만 적는다.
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
import stat
import sys
import time
from collections import Counter
from contextlib import contextmanager
from urllib.parse import urlsplit

import boto3
from botocore.config import Config
from botocore.exceptions import BotoCoreError, ClientError

TOOL_VERSION = "2"  # 대장에 남는다. 지우는 대상이나 조건을 바꾸면 올린다.
REGION = "ap-northeast-2"
# 기존 부여·회수 CLI(TrustedDevTarget)와 같은 고정 경로다. 값은 Terraform이 소유하고 이 도구는 읽기만 한다.
SSM_PREFIX = "/dev/platform/devai-grant/"
OAUTH_TABLE = "dev-platform-oauth-state"
# --local-endpoint(시험)에서만 허용하는 이름. 실제 이름과 겹치지 않는다.
LOCAL_TABLES = {"identity": "local-identity", "status": "local-account-status",
                "handoff": "local-identity-handoff", "oauth": "local-oauth-state"}
PLAN_SECONDS = 30 * 60
MAX_ROWS = 99  # 트랜잭션 한도 100개에서 계정 상태 확인 1개를 뺀다. 실제 계정은 10행 안팎이다.
CONFLICT_ATTEMPTS = 3
CLEANUP_GRACE_SECONDS = 3600

UUID_RE = re.compile(r"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
TICKET_RE = re.compile(r"DSR-[0-9]{8}-[0-9]{4}")
APPROVAL_RE = re.compile(r"[A-Z]{2,10}-[0-9]{1,6}(:[0-9]{1,10})?")

OK, FAILED, USAGE, REFUSED, NOTHING, CHANGED, LEFTOVER = 0, 1, 2, 3, 4, 7, 8

# 인증 계약 부록 N.2의 기록 종류별 표와 맞춘다. 이 계정 번호가 든 행이 여기 없는 종류면 지우지 않고 멈춘다.
ACCOUNT_ROWS = {"PROFILE": "profile", "CRED#PASSWORD": "password", "LOGINFAIL": "login_failures", "EMAILCODE": "email_code"}
ACCOUNT_ROW_PREFIXES = {"AUDIT#": "audit", "RFAM#": "login_family", "EXT#google#": "google_link"}
LOCKS = {"LOGIN#": "login_id_lock", "EMAIL#": "email_lock", "EXT#google#": "google_lock"}
MARKERS = {"REVOKE_PENDING#": "REVOKE", "GRANT_PENDING#": "GRANT"}
TOKEN_KINDS = frozenset({"Grant", "AccessToken", "RefreshToken", "AuthorizationCode"})
OAUTH_KINDS = TOKEN_KINDS | {
    "Consent", "AuthTx", "GrantHistory", "RevokedChain", "RevokeRetry", "Session", "Interaction", "LoginOnce",
    "DisconnectInteraction", "DisconnectOp", "LoginInteraction"}
ERASED = frozenset({"profile", "password", "login_failures", "email_code", "google_link", *LOCKS.values()})
DEFERRED = frozenset({"login_family", "audit", "access_marker", "oauth_DisconnectOp", "oauth_LoginInteraction"})
# 알고 있지만 삭제할 때의 처리를 계약이 정하지 않은 기록과 그 이유. 하나라도 있으면 아무것도 지우지 않고 멈춘다.
# 다른 제품의 이용 정보가 있는 계정은 이 절차의 대상이 아니다(부록 N 적용 범위). 정해지면 여기서 빼고 처리를 구현한다.
UNDECIDED = {
    "general_session": "일반 로그인 세션을 삭제 절차에서 어떻게 다룰지 정해지지 않았다",
    "general_session_token": "일반 로그인 세션을 찾는 토큰 기록을 삭제 절차에서 어떻게 다룰지 정해지지 않았다",
    "finance_entitlement": "회수 사실을 남겨야 하는지와 회수 목록의 보관 위치(O-28)가 정해지지 않았다",
}
FINANCE_ENTITLEMENT_SK = "ENT#FINANCE_HARNESS"  # 다른 ENT#는 모르는 종류로 두어 멈춘다.


class Stop(Exception):
    """고정 코드와 종료 코드만 담는다. 식별자나 오류 원문을 넣지 않는다."""

    def __init__(self, code, exit_code):
        super().__init__(code)
        self.code, self.exit_code = code, exit_code


# ---------- 대상 확인 ----------

class Target:
    def __init__(self, client, tables, aws_account, executor):
        self.client, self.tables, self.aws_account, self.executor = client, tables, aws_account, executor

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
        return Target(client, given, "local", "local")
    if any(name.startswith("AWS_ENDPOINT_URL") for name in os.environ):
        raise Stop("ENDPOINT_OVERRIDE_NOT_ALLOWED", REFUSED)
    if not re.fullmatch(r"[0-9]{12}", args.aws_account_id or ""):
        raise Stop("AWS_ACCOUNT_REQUIRED", USAGE)
    caller = boto3.client("sts", **options).get_caller_identity()
    if caller["Account"] != args.aws_account_id:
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
    # 역할 이름만 쓴다. 세션 이름에는 이메일이 들어갈 수 있다.
    role = re.search(r":assumed-role/([^/]+)/", caller["Arn"])
    if not role:
        raise Stop("CALLER_NOT_A_ROLE", REFUSED)
    return Target(boto3.client("dynamodb", **options), given, args.aws_account_id, role[1])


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


def key_of(table, item):
    names = {"identity": ("pk", "sk"), "oauth": ("pk",), "handoff": ("nonceHash",)}[table]
    return {name: item[name] for name in names}


class Inventory:
    def __init__(self, unverified):
        self.unverified = unverified
        self.rows, self.seen = [], []  # rows에는 identity 테이블에서 지울 (종류, 행)만 담는다.
        self.retained, self.deferred, self.undecided = Counter(), Counter(), Counter()
        self.foreign = self.unknown = self.same_email = self.open_markers = self.live_tokens = 0
        self.lock_verified = False

    def add(self, kind, item):
        # 미인증 계정의 종결된 표식은 가입 정보와 한 트랜잭션으로 지운다(부록 N.3 U4).
        if kind in ERASED or (self.unverified and kind == "access_marker"):
            self.rows.append((kind, item))
        elif kind in DEFERRED:
            self.deferred[kind] += 1
        elif kind in UNDECIDED:
            self.undecided[kind] += 1
        else:
            self.retained[kind] += 1

    def counts(self):
        return dict(sorted(Counter(kind for kind, _ in self.rows).items()))


def identity_kind(pk, sk, owner, account):
    """이 계정의 행이면 종류, 아니면 None."""
    if pk == "ACCT#" + account and sk == FINANCE_ENTITLEMENT_SK:
        return "finance_entitlement"
    if (pk, sk) == ("GSESS#" + account, "SESSION"):
        return "general_session"
    if owner == account and pk.startswith("GSESS_TOKEN#") and sk == "TOKEN":
        return "general_session_token"
    if pk == "ACCT#" + account:
        return ACCOUNT_ROWS.get(sk) or next((k for p, k in ACCOUNT_ROW_PREFIXES.items() if sk.startswith(p)), None)
    if any((pk, sk) == (prefix + account, marker_sk) for prefix, marker_sk in MARKERS.items()):
        return "access_marker"
    if owner == account and pk.startswith("RT#") and sk == "TOKEN":
        return "login_token"
    if owner == account and sk == "OWNER":
        return next((k for p, k in LOCKS.items() if pk.startswith(p)), None)
    return None


def read_identity(target, account, found):
    owned_email_keys, my_email, mine = set(), None, "ACCT#" + account
    found.seen = list(scan(target, "identity"))
    for item in found.seen:
        pk, sk = text(item, "pk"), text(item, "sk")
        kind = identity_kind(pk, sk, text(item, "accountId"), account)
        if kind:
            found.add(kind, item)
            if kind == "profile":
                my_email = text(item, "primaryEmail")
            elif kind == "email_lock":
                owned_email_keys.add(pk)
                found.lock_verified = "verifiedAt" in item
            elif kind == "access_marker":
                found.open_markers += "resolvedAt" not in item
        elif mentions(item, account):
            # 다른 계정의 이력에 이 계정 번호가 적힌 경우(이메일 잠금 인수 기록). 남의 행이라 지우지 않고 건수만 알린다.
            if pk.startswith("ACCT#") and pk != mine and sk.startswith("AUDIT#"):
                found.foreign += 1
            else:
                found.unknown += 1
    for item in found.seen:
        pk, sk = text(item, "pk"), text(item, "sk")
        if pk in owned_email_keys and sk in ("CODESENDS", "CODEATTEMPTS"):
            found.add("email_counter", item)
        if my_email and sk == "PROFILE" and pk != mine and text(item, "primaryEmail") == my_email:
            found.same_email += 1


def is_live(item):
    """만료 시각이 없으면 아직 살아 있는 것으로 본다."""
    return "expiresAt" not in item or int(item["expiresAt"]["N"]) > time.time()


def read_connections(target, account, found):
    for item in scan(target, "handoff"):
        if text(item, "accountId") == account:
            found.add("handoff", item)
        elif mentions(item, account):
            found.unknown += 1
    grants, chains, unlinked = set(), set(), []
    for item in scan(target, "oauth"):
        pk, owner = text(item, "pk"), text(item, "accountId")
        kind, _, key = pk.partition("#")
        if owner is not None and owner != account:
            found.foreign += mentions(item, account)
        elif not mentions(item, account):
            unlinked.append((kind, key, item))
        elif kind not in OAUTH_KINDS:
            found.unknown += 1
        else:
            found.add("oauth_" + kind, item)
            found.live_tokens += kind in TOKEN_KINDS and is_live(item)
            grants.update(item.get("grantIds", {}).get("SS", []), item.get("grants", {}).get("M", {}))
            grants.update([key] if kind == "Grant" else filter(None, [text(item, "grantId")]))
            if kind == "RefreshToken":
                chains.update({pk, text(item, "chain") or pk})
    # 폐기 표식에는 계정 번호가 없을 수 있다. 연결 번호와 토큰 사슬로 이 계정의 것인지 확인한다.
    for kind, key, item in unlinked:
        if (kind == "RevokeRetry" and key in grants) or (kind == "RevokedChain" and text(item, "chain") in chains):
            found.add("oauth_" + kind, item)


VERIFIED, UNVERIFIED = "SUSPENDED", "INACTIVE"
ACCESS_ATTRIBUTES = ("devAiAccess", "revokedAfter", "mcpRevokedAfter")


def take_inventory(target, account, status):
    """끝까지 읽지 못하면 예외로 끝난다. 일부만 읽은 결과를 0건으로 보고하지 않는다."""
    found = Inventory(bool(status) and status["state"] == UNVERIFIED)
    read_connections(target, account, found)
    read_identity(target, account, found)
    return found


def read_status(target, account):
    item = target.client.get_item(TableName=target.tables["status"], Key={"accountId": {"S": account}},
                                  ConsistentRead=True).get("Item")
    if not item:
        return None
    return {"state": text(item, "accountStatus"), "version": item["version"]["N"],
            "revoked": text(item, "devAiAccess") == "REVOKED",
            "access_history": any(name in item for name in ACCESS_ATTRIBUTES)}


def require_eligible(status, found):
    if status is None:
        raise Stop("STATUS_ROW_MISSING", REFUSED)
    if found.unknown:
        raise Stop("UNKNOWN_ROWS_FOUND", REFUSED)
    if found.undecided:
        raise Stop("PRODUCT_RECORDS_FOUND", REFUSED)
    if status["state"] == UNVERIFIED:
        if status["access_history"] or found.lock_verified:
            raise Stop("UNVERIFIED_ACCOUNT_NEEDS_REVIEW", REFUSED)
        # 활성화된 적이 없는 계정에는 로그인 묶음이나 연결 기록이 있을 수 없다.
        if any(kind.startswith("oauth_") or kind in ("handoff", "login_token", "login_family")
               for kind in found.retained + found.deferred):
            raise Stop("UNVERIFIED_HAS_CONNECTION_RECORDS", REFUSED)
    elif status["state"] != VERIFIED:
        raise Stop("ACCOUNT_NOT_SUSPENDED", REFUSED)
    elif not status["revoked"]:
        raise Stop("ACCOUNT_NOT_REVOKED", REFUSED)
    if found.open_markers:
        raise Stop("ACCESS_CHANGE_NOT_FINISHED", REFUSED)
    if len(found.rows) > MAX_ROWS:
        raise Stop("TOO_MANY_ROWS", REFUSED)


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

    def key(self, item):
        return self.of(key_of("identity", item))


def build_plan(target, account, ticket, now):
    status = read_status(target, account)
    found = take_inventory(target, account, status)
    require_eligible(status, found)
    if not found.rows:
        raise Stop("NOTHING_TO_ERASE", NOTHING)
    salt = secrets.token_hex(16)
    hasher = Hasher(account, salt)
    plan = {"format": 2, "ticket": ticket, "salt": salt, "account": hasher.of("account"),
            "target": target.fingerprint(), "statusVersion": status["version"], "accountStatus": status["state"],
            "createdAt": now, "expiresAt": now + PLAN_SECONDS, "counts": found.counts(),
            "rows": {hasher.key(item): hasher.of(item) for _, item in found.rows}}
    return plan, found, status


def load_plan(path, plan_hash, ticket, target, account):
    try:
        with open(path, encoding="utf-8") as source:
            plan = json.load(source)
        hasher = Hasher(account, plan["salt"])
        matches = {"PLAN_HASH_MISMATCH": hmac.compare_digest(digest_of(plan), plan_hash or ""),
                   "PLAN_ACCOUNT_MISMATCH": hmac.compare_digest(plan["account"], hasher.of("account")),
                   "PLAN_TARGET_MISMATCH": plan["target"] == target.fingerprint(),
                   "PLAN_TICKET_MISMATCH": plan["ticket"] == ticket and plan["format"] == 2}
    except (OSError, ValueError, KeyError, TypeError):
        raise Stop("PLAN_UNREADABLE", REFUSED) from None
    for code, matched in matches.items():
        if not matched:
            raise Stop(code, REFUSED)
    return plan, hasher


def require_unchanged(plan, hasher, found):
    """남은 행이 계획의 부분집합이고 내용이 같아야 한다. 이미 지워진 행은 정상이다(재실행)."""
    current = {hasher.key(item): hasher.of(item) for _, item in found.rows}
    if any(plan["rows"].get(key) != value for key, value in current.items()):
        raise Stop("ROWS_CHANGED_SINCE_PLAN", CHANGED)
    seen = {hasher.key(item) for item in found.seen}
    if (seen & plan["rows"].keys()) - current.keys():
        raise Stop("ROW_OWNER_CHANGED_SINCE_PLAN", CHANGED)


# ---------- 삭제 ----------

def unchanged_delete(target, item):
    """읽은 속성이 모두 그대로일 때만 지우는 Delete. 이메일·아이디 잠금의 주인(accountId)도 여기서 함께 확인된다."""
    names = sorted(item)
    return {"Delete": {
        "TableName": target.tables["identity"], "Key": key_of("identity", item),
        "ConditionExpression": " AND ".join(f"#n{i} = :v{i}" for i in range(len(names))),
        "ExpressionAttributeNames": {f"#n{i}": name for i, name in enumerate(names)},
        "ExpressionAttributeValues": {f":v{i}": item[name] for i, name in enumerate(names)}}}


def status_guard(target, account, state, version):
    names = {"#s": "accountStatus", "#v": "version"}
    values = {":state": {"S": state}, ":version": {"N": version}}
    condition = "#s = :state AND #v = :version"
    if state == UNVERIFIED:
        for index, name in enumerate(ACCESS_ATTRIBUTES):
            names[f"#a{index}"] = name
            condition += f" AND attribute_not_exists(#a{index})"
    else:
        names["#d"], values[":revoked"] = "devAiAccess", {"S": "REVOKED"}
        condition += " AND #d = :revoked"
    return {"ConditionCheck": {
        "TableName": target.tables["status"], "Key": {"accountId": {"S": account}}, "ConditionExpression": condition,
        "ExpressionAttributeNames": names, "ExpressionAttributeValues": values}}


def erase(target, account, state, version, rows):
    """가입 정보를 한 트랜잭션으로 지운다. 상태나 행이 하나라도 다르면 아무것도 지워지지 않는다."""
    items = [status_guard(target, account, state, version)] + [unchanged_delete(target, item) for _, item in rows]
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

def utc(seconds):
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(seconds))


class Ledger:
    """백업 복원 뒤 다시 지울 계정을 찾기 위한 JSON Lines 파일. 계정 번호가 들어 있어 소유자만 읽을 수 있어야 한다.

    이메일·로그인 아이디와 그 해시는 적지 않는다. 잠금으로 같은 대장을 쓰는 실행을 하나로 제한한다.
    """

    def __init__(self, stream, base):
        self.stream, self.base = stream, base

    def write(self, step, counts, result="OK"):
        line = {**self.base, "at": utc(time.time()), "step": step, "result": result, "counts": counts}
        try:
            self.stream.write(json.dumps(line, sort_keys=True) + "\n")
            self.stream.flush()
            os.fsync(self.stream.fileno())
        except OSError:
            raise Stop("LEDGER_NOT_WRITABLE", REFUSED) from None

    def require_no_other_request(self):
        """같은 계정을 다른 접수 번호로 지우다 만 기록이 있으면 멈춘다. 이어서 할 때는 같은 접수 번호를 쓴다."""
        last = None
        try:
            self.stream.seek(0)
            for line in self.stream:
                entry = json.loads(line)
                if entry["accountId"] == self.base["accountId"]:
                    last = (entry["ticket"], entry["step"])
        except (OSError, ValueError, KeyError, TypeError):
            raise Stop("LEDGER_UNREADABLE", REFUSED) from None
        if last and last[0] != self.base["ticket"] and last[1] != "verified_zero":
            raise Stop("OTHER_REQUEST_IN_PROGRESS", REFUSED)


@contextmanager
def open_ledger(args, target, account=None, plan=None):
    if not args.ledger or not args.approval:
        raise Stop("LEDGER_AND_APPROVAL_REQUIRED", USAGE)
    try:
        # 새로 만들지 않는다. 경로를 잘못 적어 기록이 흩어지는 일을 막는다.
        descriptor = os.open(args.ledger, os.O_RDWR | os.O_APPEND | os.O_NOFOLLOW | os.O_NONBLOCK)
    except OSError:
        raise Stop("LEDGER_NOT_WRITABLE", REFUSED) from None
    info = os.fstat(descriptor)
    if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600 or info.st_uid != os.geteuid():
        os.close(descriptor)
        raise Stop("LEDGER_NOT_PRIVATE", REFUSED)
    with os.fdopen(descriptor, "a+", encoding="utf-8") as stream:
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            raise Stop("LEDGER_IN_USE", REFUSED) from None
        base = {"ticket": args.ticket, "approval": args.approval, "tool_version": TOOL_VERSION, "executor": target.executor,
                "accountId": account, "target": "expired_login_starts", "basis_at": utc(time.time())}
        if plan:
            base["target"] = "unverified_account" if plan["accountStatus"] == UNVERIFIED else "suspended_account"
            base["basis_at"] = utc(plan["createdAt"])  # 다시 실행해도 같은 값이다.
        ledger = Ledger(stream, base)
        if plan:
            ledger.require_no_other_request()
        yield ledger


# ---------- 명령 ----------

def say(**fields):
    print(json.dumps(fields, sort_keys=True))


def summary(found, status):
    # 상태 행 단계는 계약 발효 전이라 항상 막혀 있다. 나머지 셋은 발효 뒤에도 0이어야 시작할 수 있다.
    blockers = {"contract_not_in_force": 1, "open_markers": found.open_markers,
                "revoke_retry": found.retained["oauth_RevokeRetry"], "live_tokens": found.live_tokens}
    return {"rows": found.counts(), "total": len(found.rows), "retained": dict(sorted((+found.retained).items())),
            "retained_total": sum(found.retained.values()),
            "deferred": {**dict(sorted(found.deferred.items())), "account_status": int(status is not None)},
            "undecided": dict(sorted(found.undecided.items())),
            "status_row_stage_blockers": blockers, "account_status": status["state"] if status else None,
            "revoked": bool(status and status["revoked"]), "unknown_rows": found.unknown,
            "other_account_mentions": found.foreign, "other_accounts_with_same_email": found.same_email}


def run_inventory(args, target, account):
    status = read_status(target, account)
    say(step="inventory", **summary(take_inventory(target, account, status), status))
    return OK


def run_plan(args, target, account):
    plan, found, status = build_plan(target, account, args.ticket, int(time.time()))
    try:
        with os.fdopen(os.open(args.plan, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as out:
            json.dump(plan, out)
    except OSError:
        raise Stop("PLAN_NOT_WRITABLE", REFUSED) from None
    say(step="plan", plan_hash=digest_of(plan), confirm=erase_phrase(plan), expires_in_seconds=PLAN_SECONDS,
        **summary(found, status))
    return OK


def erase_phrase(plan):
    return f"ERASE {plan['ticket']} {len(plan['rows'])}"


def run_execute(args, target, account):
    plan, hasher = load_plan(args.plan, args.plan_hash, args.ticket, target, account)
    if plan["expiresAt"] <= time.time():
        raise Stop("PLAN_EXPIRED", REFUSED)
    if args.confirm != erase_phrase(plan):
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    if not args.execute:
        raise Stop("EXECUTE_FLAG_MISSING", REFUSED)
    with open_ledger(args, target, account, plan) as ledger:
        status = read_status(target, account)
        found = take_inventory(target, account, status)
        require_eligible(status, found)
        if (status["version"], status["state"]) != (plan["statusVersion"], plan["accountStatus"]):
            raise Stop("ACCOUNT_STATUS_CHANGED", CHANGED)
        require_unchanged(plan, hasher, found)
        ledger.write("erase_started", found.counts())
        try:
            if found.rows:
                erase(target, account, status["state"], status["version"], found.rows)
        except Exception as error:
            # 저장소가 거절한 경우가 아니면 지워졌는지 알 수 없다. 다시 실행해 읽기 전에는 완료로 적지 않는다.
            ledger.write("erase_interrupted", {}, error.code if isinstance(error, Stop) else "RESULT_UNKNOWN")
            raise
        ledger.write("erase_finished", found.counts())
        say(step="execute", deleted=found.counts(), total=len(found.rows))
        return report_verify(target, account, ledger)


def report_verify(target, account, ledger):
    status = read_status(target, account)
    found = take_inventory(target, account, status)
    remaining = len(found.rows) + found.unknown + sum(found.undecided.values())
    ledger.write("verified_zero" if remaining == 0 else "verify_found_rows", {
        "remaining": remaining, "retained": sum(found.retained.values()),
        "deferred": sum(found.deferred.values()) + (status is not None)}, "OK" if remaining == 0 else "ROWS_REMAIN")
    say(step="verify", remaining=remaining, **summary(found, status))
    return OK if remaining == 0 else LEFTOVER


def run_verify(args, target, account):
    plan, _ = load_plan(args.plan, args.plan_hash, args.ticket, target, account)
    with open_ledger(args, target, account, plan) as ledger:
        return report_verify(target, account, ledger)


def run_cleanup(args, target, _account):
    """로그인을 끝내지 않아 계정과 이어지지 않은 LoginInteraction 행 중 만료된 것을 정리한다."""
    cutoff = int(time.time()) - CLEANUP_GRACE_SECONDS
    expired = [item for item in scan(target, "oauth")
               if text(item, "pk").startswith("LoginInteraction#") and "accountId" not in item
               and re.fullmatch(r"[0-9]+", item.get("expiresAt", {}).get("N", ""))
               and int(item["expiresAt"]["N"]) < cutoff]
    if not args.execute:
        say(step="cleanup", expired=len(expired), deleted=0, confirm=f"CLEANUP {len(expired)}")
        return OK
    if not args.ticket:
        raise Stop("TICKET_REQUIRED", USAGE)
    # 확인한 뒤 늘어난 만료 행은 이번에 지우지 않는다. 그 사이 줄었으면 다시 확인하게 한다.
    match = re.fullmatch(r"CLEANUP ([0-9]+)", args.confirm or "")
    if not match or int(match[1]) > len(expired):
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    result = Counter(deleted=0, skipped=0, failed=0)
    with open_ledger(args, target) as ledger:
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
            ledger.write("cleanup_finished", dict(result), "ROWS_FAILED" if result["failed"] else "OK")
            say(step="cleanup", **result)
    return FAILED if result["failed"] else OK


def ticket(value):
    if not TICKET_RE.fullmatch(value):
        raise argparse.ArgumentTypeError("DSR-YYYYMMDD-NNNN 형식이어야 한다")
    return value


def approval(value):
    if not APPROVAL_RE.fullmatch(value):
        raise argparse.ArgumentTypeError("승인을 남긴 Jira 키 또는 '키:코멘트 번호'여야 한다")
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
            command.add_argument("--ledger")
            command.add_argument("--approval", type=approval)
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
