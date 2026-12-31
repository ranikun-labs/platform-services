#!/usr/bin/env python3
"""Dev AI 계정 삭제 운영자 도구 (RPL-626). 사용법: docs/runbooks/dev-ai-account-erasure.md

탈퇴한 계정(인증 계약 부록 N.2): start(W1) -> [운영자 CLI withdraw = W2] -> plan -> execute(W3-W5-1) -> 91일 뒤 finish(W6-W7)
이메일 인증을 마치지 않은 계정(N.3): plan -> execute, 또는 7일이 지난 계정을 한 번에 cleanup-unverified
읽기만: inventory(기본). 다시 확인: verify. 계정과 무관한 만료 기록 정리: cleanup

- 지우는 명령은 --execute와 확인 문자열이 모두 맞을 때만 지운다. 그 밖에는 미리보기다.
- 외부 AI 연결 기록과 토큰은 지우지 않고 건수만 알린다(retained). ttl로 만료된다.
- 문서 허브 표가 있으면 --document-hub-table이 꼭 필요하다. 표가 없는 환경에서는 "NOT_CHECKED"로 남긴다(지웠다는 뜻이 아니다).
- 계정 번호는 표준 입력으로만 받는다. 화면에는 건수만 남긴다. 계정 번호는 복원 뒤 재삭제용 대장에만 적는다.
- 계정 번호로 바로 찾을 색인이 없어 문서 허브를 뺀 테이블을 강한 일관성 Scan으로 끝까지 읽는다.
  한계: 한 테이블을 메모리에 올린다. 수십만 행이 되면 accountId 색인을 추가한다.
"""
import argparse
import fcntl
import getpass
import hashlib
import hmac
import json
import os
import random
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

TOOL_VERSION = "4"  # 대장에 남는다. 지우는 대상이나 조건을 바꾸면 올린다.
REGION = "ap-northeast-2"
# 기존 부여·회수 CLI(TrustedDevTarget)와 같은 고정 경로다. 값은 Terraform이 소유하고 이 도구는 읽기만 한다.
SSM_PREFIX = "/dev/platform/devai-grant/"
OAUTH_TABLE = "dev-platform-oauth-state"
DOCUMENT_HUB_TABLE = "dev-platform-document-hub"
# --local-endpoint(시험)에서만 허용하는 이름. 실제 이름과 겹치지 않는다.
LOCAL_TABLES = {"identity": "local-identity", "status": "local-account-status",
                "handoff": "local-identity-handoff", "oauth": "local-oauth-state"}
LOCAL_DOCUMENT_HUB = "local-document-hub"
PLAN_SECONDS = 30 * 60
MAX_ROWS = 99  # 트랜잭션 한도 100개에서 계정 상태 확인 1개를 뺀다. 실제 계정은 10행 안팎이다.
CONFLICT_ATTEMPTS = 3
CLEANUP_GRACE_SECONDS = 3600
DAY = 86400
# 부록 N.2의 잠정 기간. 하한보다 오래 사는 토큰이 남아 있으면 live_tokens가 finish를 막는다.
# 하한은 동의 재사용 8시간 + refresh 절대 수명 90일 + 10초를 날 단위로 올린 값이다. 상한을 넘기면 past_upper_bound로 알린다.
FLOOR_SECONDS, CEILING_SECONDS = 91 * DAY, 100 * DAY
UNVERIFIED_DAYS = 7  # 부록 N.3.1의 잠정값. 실행할 때는 --min-days로 늘릴 수만 있다.
MAX_ACCOUNTS_PER_RUN = 50
# 메일 발송 서비스의 수신 거부 목록 확인 결과(runbook §4-1). 가입 정보를 지운 뒤에는 주소를 알 수 없어 먼저 확인한다.
MAIL_SUPPRESSION = {"not-listed": "NOT_LISTED", "deleted": "DELETED", "failed": "FAILED"}

UUID_RE = re.compile(r"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
TICKET_RE = re.compile(r"DSR-[0-9]{8}-[0-9]{4}")
APPROVAL_RE = re.compile(r"[A-Z]{2,10}-[0-9]{1,6}(:[0-9]{1,10})?")

OK, FAILED, USAGE, REFUSED, NOTHING, CHANGED, LEFTOVER = 0, 1, 2, 3, 4, 7, 8
WITHDRAWN, UNVERIFIED = "WITHDRAWN", "INACTIVE"

# 연령 확인과 약관 동의 기록(버전마다 한 행). 가입 동의 구현(RPL-557)과 같은 이름이다.
# 동의 확인 토큰은 다른 파티션(pk가 CONSENT#...)이고 이것은 ACCT#<accountId> 아래의 sk라 겹치지 않는다.
TERMS_CONSENT_PREFIX = "CONSENT_TERMS#"
# 부록 M·O·P의 단기 기록. ttl로만 정리되므로 지우지 않으며, ttl이 없으면 모르는 종류로 본다.
# PWRESETCODE는 RPL-631, 나머지 셋은 RPL-557 구현과 같은 이름이다.
SHORT_LIVED_ACCOUNT_ROWS = {"PWRESETCODE": "reset_code", "CONNECTCHECK#": "connect_check", "LOGINUSE#": "login_use"}
EMAIL_COUNTERS = ("CODESENDS", "CODEATTEMPTS", "PWRESETATTEMPTS", "PWRESETSENDS", "PWRESETGAP",
                  "CONNECTSENDS", "CONNECTATTEMPTS", "NOTICESENDS")
SHORT_LIVED_PARTITIONS = {"GSIGNUP#": "terms_pending"}

# 인증 계약 부록 N.2의 기록 종류별 표와 맞춘다. 이 계정 번호가 든 행이 여기 없는 종류면 지우지 않고 멈춘다.
ACCOUNT_ROWS = {"PROFILE": "profile", "CRED#PASSWORD": "password", "LOGINFAIL": "login_failures", "EMAILCODE": "email_code",
                "SIGNUPMARKER": "signup_marker"}  # 아이디 없는 가입의 표식(RPL-673). 인증 뒤에는 값이 없는 행이다.
ACCOUNT_ROW_PREFIXES = {"AUDIT#": "audit", "RFAM#": "login_family", "EXT#google#": "google_link",
                        TERMS_CONSENT_PREFIX: "terms_consent"}
LOCKS = {"LOGIN#": "login_id_lock", "EMAIL#": "email_lock", "EXT#google#": "google_lock"}
MARKERS = {"REVOKE_PENDING#": "REVOKE", "GRANT_PENDING#": "GRANT"}
TOKEN_KINDS = frozenset({"Grant", "AccessToken", "RefreshToken", "AuthorizationCode"})
OAUTH_KINDS = TOKEN_KINDS | {
    "Consent", "AuthTx", "GrantHistory", "RevokedChain", "RevokeRetry", "Session", "Interaction", "LoginOnce",
    "DisconnectInteraction", "DisconnectOp", "LoginInteraction"}
SIGNUP = frozenset({"profile", "password", "login_failures", "email_code", "signup_marker", "google_link", "terms_consent", *LOCKS.values()})
HISTORY = frozenset({"login_family", "audit", "access_marker"})
FINAL = frozenset({"oauth_DisconnectOp", "oauth_LoginInteraction"})
# 활성화된 적이 없는 계정에 있을 수 없는 기록. 하나라도 있으면 사람이 확인한다(N.3 U5·U6).
ACTIVE_ONLY = frozenset({"handoff", "login_token", "login_family", *SHORT_LIVED_ACCOUNT_ROWS.values(),
                         *SHORT_LIVED_PARTITIONS.values()})

# 문서 허브 표의 종류와 정렬 키 모양(DocumentHubItems와 같다). 둘이 맞지 않거나 여기 없는 행을 만나면 지우지 않고 멈춘다.
# DEL(지움 표시)은 허브가 쓰기 전에 이 도구가 먼저 안다(문서 허브 계약 §10.1 배포 순서). 문서 번호는 UUID다.
HUB_ROWS = {"USAGE": r"USAGE", "CAT": r"CAT#.+", "CATNAME": r"CATNAME#.+", "DOC": r"DOC#.+", "BODY": r"BODY#.+",
            "IDEM": r"IDEM#(category|document)\.create#.+", "MCP_FP": r"IDEM#mcp-fp#.+", "RL": r"(MINUTE|DAY)#[0-9]+",
            "DEL": r"DEL#[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"}
HUB_REQUEST_KINDS = ("READ", "WEB_WRITE", "AI_CREATE")
HUB_SCHEMA_VERSION = 1
HUB_ERASE_ROUNDS = 3  # 지우는 사이 늦은 요청이 횟수 기록을 다시 만들 수 있다. 이만큼 되풀이해도 남으면 멈춘다.


class Stop(Exception):
    """고정 코드와 종료 코드만 담는다. 식별자나 오류 원문을 넣지 않는다."""

    def __init__(self, code, exit_code):
        super().__init__(code)
        self.code, self.exit_code = code, exit_code


# ---------- 제한 오류 기다림 (운영자 도구만) ----------

THROTTLE_CODES = ("ThrottlingException", "ProvisionedThroughputExceededException", "RequestLimitExceeded")
THROTTLE_DEFAULT_MINUTES = 15  # 한 번 실행에서 기다리는 전체 상한. 넘으면 멈추고, 다시 실행하면 이어진다.
THROTTLE_REASON_CODES = ("ThrottlingError", "ProvisionedThroughputExceeded")  # 거래 취소 사유 중 제한에 해당하는 것
THROTTLE_BASE_SECONDS, THROTTLE_CAP_SECONDS = 0.1, 5.0
TOKEN_SAFE_SECONDS = 8 * 60  # 거래 번호는 10분 동안만 같은 요청으로 본다. 여유를 두고 8분을 넘기지 않는다.
TRANSACTION_TOKEN_SECONDS = 10 * 60  # 거래 번호의 유효 기간(DynamoDB)
DYNAMO_CONNECT_SECONDS, DYNAMO_READ_SECONDS, DYNAMO_RETRIES = 5, 10, 4  # 재시도 4회 = 첫 시도 뒤 최대 4번 다시 보내 총 5회
BOTO_MAX_BACKOFF_SECONDS = 20  # botocore standard 재시도의 최대 대기


def worst_send_seconds(retries, connect_seconds, read_seconds, max_backoff=BOTO_MAX_BACKOFF_SECONDS):
    """한 번 보낼 때 botocore가 내부 재시도까지 합쳐 기다릴 수 있는 최대 시간(초). 재시도 대기는 2^n초의 상한까지 본다."""
    backoff = sum(min(max_backoff, 2 ** n) for n in range(retries))
    return (retries + 1) * (connect_seconds + read_seconds) + backoff
WAITING_OPERATIONS = ("transact_write_items", "delete_item", "put_item", "update_item", "get_item", "query", "scan")


def throttle_minutes(value):
    if not re.fullmatch(r"[0-9]{1,2}", value) or not 1 <= int(value) <= 60:
        raise argparse.ArgumentTypeError("1~60분이어야 한다")
    return int(value)


def throttled_only(error):
    """요청이 반영되지 않았다고 확실히 말할 수 있는 제한 오류만 본다. 시간 초과·5xx처럼 결과를 모르는 오류는 여기 없다."""
    response = error.response or {}
    code = response.get("Error", {}).get("Code")
    if code in THROTTLE_CODES:
        return True
    if code == "TransactionCanceledException":
        # 제한에 걸리지 않은 항목의 사유는 None이다. None을 뺀 사유가 하나 이상이고 모두 제한이어야 기다린다.
        reasons = [reason.get("Code") for reason in response.get("CancellationReasons") or []
                   if reason.get("Code") not in (None, "None")]
        return bool(reasons) and all(reason in THROTTLE_REASON_CODES for reason in reasons)
    return False


class ThrottleWait:
    """제한 오류만 기다렸다가 다시 한다. 기다림은 점점 늘고 무작위가 섞인다. 전체 기다림이 상한을 넘으면 멈춘다.
    거래는 처음 보낼 때 번호를 한 번 정하고 재전송마다 같은 번호를 쓴다. 번호는 10분만 유효하므로 첫 전송 뒤 8분을 넘기지 않는다.
    sleep·random_value·clock은 시험에서 바꿔 실제로 기다리지 않게 한다."""

    def __init__(self, max_seconds=THROTTLE_DEFAULT_MINUTES * 60, sleep=time.sleep, random_value=random.random,
                 clock=time.monotonic):
        self.max_seconds, self.sleep, self.random_value, self.clock = max_seconds, sleep, random_value, clock
        self.waited = 0.0

    def run(self, operation, arguments, transact=False):
        if transact and "ClientRequestToken" not in arguments:
            arguments = {**arguments, "ClientRequestToken": secrets.token_hex(16)}  # 재전송에도 이 값을 그대로 쓴다
        started, attempt = self.clock(), 0
        while True:
            try:
                return operation(**arguments)
            except ClientError as error:
                if not throttled_only(error):
                    raise
                delay = min(THROTTLE_CAP_SECONDS, THROTTLE_BASE_SECONDS * 2 ** attempt) * (0.5 + 0.5 * self.random_value())
                if self.waited + delay > self.max_seconds:
                    raise Stop("THROTTLE_LIMIT_REACHED", LEFTOVER) from None
                if transact and self.clock() - started + delay > TOKEN_SAFE_SECONDS:
                    raise Stop("WRITE_RESULT_UNKNOWN", LEFTOVER) from None  # 번호가 만료되기 전에 끊는다. 결과를 모른다고 적는다.
                self.waited += delay
                self.sleep(delay)
                attempt += 1


class WaitingClient:
    """DynamoDB 클라이언트를 감싼다. 허브 요청의 제한 오류만 ThrottleWait로 기다린다. 나머지는 그대로 넘긴다.
    connect()(운영자 도구)에서만 감싼다. 확인 도구는 감싸지 않으므로 기다리지 않는다."""

    def __init__(self, client, waiter):
        self._client, self._waiter = client, waiter

    def __getattr__(self, name):
        attribute = getattr(self._client, name)
        if name not in WAITING_OPERATIONS:
            return attribute

        def call(**arguments):
            return self._waiter.run(attribute, arguments, transact=name == "transact_write_items")
        return call


def throttle_waiter(args):
    return ThrottleWait(max_seconds=getattr(args, "throttle_max_minutes", THROTTLE_DEFAULT_MINUTES) * 60,
                        sleep=getattr(args, "throttle_sleep", time.sleep))


# ---------- 대상 확인 ----------

class Target:
    def __init__(self, client, tables, aws_account, executor):
        self.client, self.tables, self.aws_account, self.executor = client, tables, aws_account, executor

    def fingerprint(self):
        return digest_of([REGION, self.aws_account, self.tables])


def require_hub_table(client, given, name):
    """표가 있는데 이름을 빼먹으면 거부한다. 있는지 확인하지 못하면 없다고 보지 않는다."""
    if given not in (None, name):
        raise Stop("TABLE_NOT_ALLOWED", REFUSED)
    try:
        client.describe_table(TableName=name)
    except ClientError as error:
        if error.response.get("Error", {}).get("Code") != "ResourceNotFoundException":
            raise Stop("DOCUMENT_HUB_STATE_UNKNOWN", REFUSED) from None
        if given:
            raise Stop("DOCUMENT_HUB_TABLE_MISSING", REFUSED) from None
        return {}
    if not given:
        raise Stop("DOCUMENT_HUB_TABLE_REQUIRED", REFUSED)
    return {"hub": name}


def connect(args):
    given = {"identity": args.identity_table, "status": args.account_status_table,
             "handoff": args.handoff_table, "oauth": args.oauth_table}
    if args.region != REGION:
        raise Stop("REGION_NOT_ALLOWED", REFUSED)
    # 연결 5초, 읽기 10초. 1MB 페이지 한 장은 보통 수백 밀리초 안에 와서 10초는 넉넉하다(추정, 실측 아님).
    options = {"region_name": REGION, "config": Config(
        retries={"mode": "standard", "max_attempts": DYNAMO_RETRIES}, connect_timeout=DYNAMO_CONNECT_SECONDS,
        read_timeout=DYNAMO_READ_SECONDS, ignore_configured_endpoint_urls=True)}
    if args.local_endpoint:
        url = urlsplit(args.local_endpoint)
        if url.scheme != "http" or url.hostname not in ("127.0.0.1", "localhost") or url.username:
            raise Stop("LOCAL_ENDPOINT_NOT_LOOPBACK", REFUSED)
        if given != LOCAL_TABLES:
            raise Stop("TABLE_NOT_ALLOWED", REFUSED)
        # 고정된 가짜 자격 증명만 쓴다. 이 경로로는 실제 AWS에 닿을 수 없다.
        client = boto3.client("dynamodb", endpoint_url=args.local_endpoint, aws_access_key_id="local",
                              aws_secret_access_key="local", **options)
        given |= require_hub_table(client, args.document_hub_table, LOCAL_DOCUMENT_HUB)
        return Target(WaitingClient(client, throttle_waiter(args)), given, "local", "local")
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
    client = boto3.client("dynamodb", **options)
    given |= require_hub_table(client, args.document_hub_table, DOCUMENT_HUB_TABLE)
    return Target(WaitingClient(client, throttle_waiter(args)), given, args.aws_account_id, role[1])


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
    """단계별로 지울 (종류, 행)과 남기는 기록의 건수.

    signup은 가입 정보(W4), history는 로그인 묶음·종결된 표식·감사(W5-1), final은 상태 행 직전에 지울 연결 기록(W6)이다.
    미인증 계정은 history까지 한 트랜잭션으로 지우므로 모두 signup에 담는다.
    """

    def __init__(self, unverified):
        self.unverified = unverified
        self.signup, self.history, self.final, self.seen = [], [], [], []
        self.retained = Counter()
        self.foreign = self.unknown = self.same_email = self.open_markers = self.live_tokens = 0
        self.lock_verified = False
        self.signed_up_at = None
        self.waiting_until = 0  # 가입 대기 기한과 인증 코드 만료 중 늦은 쪽(N.3 U3)
        self.hub = None  # 문서 허브 표를 확인하지 않았으면 None

    def add(self, kind, item):
        if kind in SIGNUP or (self.unverified and kind in HISTORY):
            self.signup.append((kind, item))
        elif kind in HISTORY:
            self.history.append((kind, item))
        elif kind in FINAL:
            self.final.append((kind, item))
        else:
            self.retained[kind] += 1

    def kinds(self):
        return {kind for kind, _ in self.signup + self.history + self.final} | set(self.retained)


def counts(rows):
    return dict(sorted(Counter(kind for kind, _ in rows).items()))


def identity_kind(item, account):
    """이 계정의 행이면 종류, 아니면 None."""
    pk, sk, owner = text(item, "pk"), text(item, "sk"), text(item, "accountId")
    short_lived = None
    if pk == "ACCT#" + account:
        known = ACCOUNT_ROWS.get(sk) or next((k for p, k in ACCOUNT_ROW_PREFIXES.items() if sk.startswith(p)), None)
        if known:
            return known
        short_lived = next((k for p, k in SHORT_LIVED_ACCOUNT_ROWS.items()
                            if sk == p or (p.endswith("#") and sk.startswith(p))), None)
    elif owner == account:
        short_lived = next((k for p, k in SHORT_LIVED_PARTITIONS.items() if pk.startswith(p)), None)
    if short_lived:
        return short_lived if "ttl" in item else None
    if any((pk, sk) == (prefix + account, marker_sk) for prefix, marker_sk in MARKERS.items()):
        return "access_marker"
    if owner == account and pk.startswith("RT#") and sk == "TOKEN":
        return "login_token"
    if owner == account and sk == "OWNER":
        return next((k for p, k in LOCKS.items() if pk.startswith(p)), None)
    return None


def epoch(item, name, missing=None):
    value = item.get(name, {}).get("N", "")
    return int(value) if re.fullmatch(r"[0-9]+", value) else missing


def read_identity(rows, account, found):
    owned_email_keys, my_email, mine = set(), None, "ACCT#" + account
    found.seen = rows
    for item in found.seen:
        pk, sk = text(item, "pk"), text(item, "sk")
        kind = identity_kind(item, account)
        if kind:
            found.add(kind, item)
            if kind == "profile":
                my_email, found.signed_up_at = text(item, "primaryEmail"), epoch(item, "createdAt")
            elif kind == "email_lock":
                owned_email_keys.add(pk)
                found.lock_verified = "verifiedAt" in item
                found.waiting_until = max(found.waiting_until, epoch(item, "pendingExpiresAt", sys.maxsize))
            elif kind == "email_code":
                found.waiting_until = max(found.waiting_until, epoch(item, "expiresAt", sys.maxsize))
            elif kind == "login_token":
                found.live_tokens += is_live(item)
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
        if pk in owned_email_keys and sk in EMAIL_COUNTERS:
            found.add("email_counter", item)
        if my_email and sk == "PROFILE" and pk != mine and text(item, "primaryEmail") == my_email:
            found.same_email += 1


def is_live(item):
    """만료 시각이 없으면 아직 살아 있는 것으로 본다."""
    return epoch(item, "expiresAt", sys.maxsize) > time.time()


def read_connections(handoffs, oauth, account, found):
    for item in handoffs:
        if text(item, "accountId") == account:
            found.add("handoff", item)
        elif mentions(item, account):
            found.unknown += 1
    grants, chains, unlinked = set(), set(), []
    for item in oauth:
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


class DocumentHub:
    """문서 허브의 이 계정 파티션 넷을 읽은 결과. rows에는 사용량 항목을 넣지 않는다."""

    def __init__(self):
        self.rows, self.usage, self.usage_status, self.unknown = [], None, None, 0
        self.remaining = Counter()

    def everything(self):
        """사용량이 마지막이다. 먼저 지우면 새 계정처럼 열린 상태로 보인다."""
        return self.rows + ([("USAGE", self.usage)] if self.usage else [])

    def unfinished(self):
        """탈퇴한 계정에서 아직 할 일. 닫는 일도 하나로 센다."""
        return len(self.rows) + self.unknown + (self.usage_status != "CLOSED")

    def report(self):
        return {"rows": counts(self.rows), "usage_status": self.usage_status, "unknown_rows": self.unknown}


# 문서 허브에서 읽는 다섯 항목. 읽기와 지우기 뒤 다시 읽기가 같은 묶음을 쓴다. 글 제목·본문은 여기 없다.
HUB_PROJECTION = "#p, #k, #t, #v, #s"
HUB_PROJECTION_NAMES = {"#p": "pk", "#k": "sk", "#t": "type", "#v": "schemaVersion", "#s": "status"}


def read_document_hub(target, account):
    """계정 번호와 정확히 같은 파티션만 끝까지 읽는다. 제목과 본문은 읽지 않는다."""
    found = DocumentHub()
    partitions = {"ACCOUNT": "ACCT#" + account, **{kind: f"RL#{account}#{kind}" for kind in HUB_REQUEST_KINDS}}
    for partition, pk in partitions.items():
        arguments = {"TableName": target.tables["hub"], "ConsistentRead": True, "KeyConditionExpression": "#p = :p",
                     "ProjectionExpression": HUB_PROJECTION, "Select": "SPECIFIC_ATTRIBUTES",
                     "ExpressionAttributeValues": {":p": {"S": pk}}, "ExpressionAttributeNames": dict(HUB_PROJECTION_NAMES)}
        found.remaining[partition] = 0
        while True:
            page = target.client.query(**arguments)
            for item in page.get("Items", []):
                kind = text(item, "type")
                known = (text(item, "pk") == pk and kind in HUB_ROWS and re.fullmatch(HUB_ROWS[kind], text(item, "sk"))
                         and (kind == "RL") == (partition != "ACCOUNT") and epoch(item, "schemaVersion") == HUB_SCHEMA_VERSION)
                if known and kind == "USAGE" and text(item, "status") in ("OPEN", "CLOSED"):
                    found.usage, found.usage_status = item, text(item, "status")
                    continue
                found.remaining[partition] += 1
                if known and kind != "USAGE":
                    found.rows.append((kind, item))
                else:
                    found.unknown += 1
            if not page.get("LastEvaluatedKey"):
                break
            arguments["ExclusiveStartKey"] = page["LastEvaluatedKey"]
    return found


ACCESS_ATTRIBUTES = ("devAiAccess", "revokedAfter", "mcpRevokedAfter")


def take_inventory(target, account, status, read=scan):
    """끝까지 읽지 못하면 예외로 끝난다. 일부만 읽은 결과를 0건으로 보고하지 않는다."""
    found = Inventory(bool(status) and status["state"] == UNVERIFIED)
    read_connections(read(target, "handoff"), read(target, "oauth"), account, found)
    read_identity(list(read(target, "identity")), account, found)
    if "hub" in target.tables:
        found.hub = read_document_hub(target, account)
    return found


def parse_status(item):
    return {"state": text(item, "accountStatus"), "version": item["version"]["N"],
            "revoked": text(item, "devAiAccess") == "REVOKED", "withdrawn_at": epoch(item, "withdrawnAt"),
            "markers": (epoch(item, "revokedAfter", -1), epoch(item, "mcpRevokedAfter", -1)),
            "access_history": any(name in item for name in ACCESS_ATTRIBUTES)}


def read_status(target, account):
    item = target.client.get_item(TableName=target.tables["status"], Key={"accountId": {"S": account}},
                                  ConsistentRead=True).get("Item")
    return parse_status(item) if item else None


def require_closed(status):
    """부록 N.2 W3. 이 값만으로 로그인, refresh, 연결, MCP 호출이 모두 거부된다."""
    if status is None:
        raise Stop("STATUS_ROW_MISSING", REFUSED)
    if status["state"] != WITHDRAWN:
        raise Stop("ACCOUNT_NOT_WITHDRAWN", REFUSED)
    if not status["revoked"] or status["withdrawn_at"] is None or min(status["markers"]) < status["withdrawn_at"]:
        raise Stop("WITHDRAWAL_NOT_COMPLETE", REFUSED)


def require_unverified(status, found, min_days, mailbox_confirmed):
    """부록 N.3 U1-U3, U5, U6. 하나라도 어긋나거나 읽지 못하면 지우지 않는다."""
    if status["access_history"] or found.lock_verified:
        raise Stop("UNVERIFIED_ACCOUNT_NEEDS_REVIEW", REFUSED)
    if any(kind.startswith("oauth_") or kind in ACTIVE_ONLY for kind in found.kinds()) \
            or found.hub and (found.hub.everything() or found.hub.unknown):
        raise Stop("UNVERIFIED_HAS_CONNECTION_RECORDS", REFUSED)
    if mailbox_confirmed:
        return
    if found.signed_up_at is None:
        raise Stop("SIGNUP_TIME_UNKNOWN", REFUSED)
    if max(found.signed_up_at + min_days * DAY, found.waiting_until) > time.time():
        raise Stop("SIGNUP_STILL_OPEN", REFUSED)


def require_eligible(status, found, mailbox_confirmed=False, min_days=UNVERIFIED_DAYS):
    if status and status["state"] == UNVERIFIED:
        require_unverified(status, found, min_days, mailbox_confirmed)
    else:
        require_closed(status)
    if found.unknown:
        raise Stop("UNKNOWN_ROWS_FOUND", REFUSED)
    if found.open_markers:
        raise Stop("ACCESS_CHANGE_NOT_FINISHED", REFUSED)
    if len(found.signup) > MAX_ROWS:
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


def build_plan(target, account, args, now):
    status = read_status(target, account)
    found = take_inventory(target, account, status)
    require_eligible(status, found, args.mailbox_owner_confirmed)
    total = len(found.signup) + len(found.history) + found.unverified  # 미인증 계정은 상태 행도 함께 지운다.
    if found.hub and not found.unverified:
        total += found.hub.unfinished()
    if not total:
        raise Stop("NOTHING_TO_ERASE", NOTHING)
    salt = secrets.token_hex(16)
    hasher = Hasher(account, salt)
    plan = {"format": 3, "ticket": args.ticket, "salt": salt, "account": hasher.of("account"),
            "target": target.fingerprint(), "statusVersion": status["version"], "accountStatus": status["state"],
            "createdAt": now, "expiresAt": now + PLAN_SECONDS, "total": total,
            "mailboxOwnerConfirmed": args.mailbox_owner_confirmed,
            "rows": {hasher.key(item): hasher.of(item) for _, item in found.signup}}
    return plan, found, status


def load_plan(path, plan_hash, ticket, target, account):
    try:
        with open(path, encoding="utf-8") as source:
            plan = json.load(source)
        hasher = Hasher(account, plan["salt"])
        matches = {"PLAN_HASH_MISMATCH": hmac.compare_digest(digest_of(plan), plan_hash or ""),
                   "PLAN_ACCOUNT_MISMATCH": hmac.compare_digest(plan["account"], hasher.of("account")),
                   "PLAN_TARGET_MISMATCH": plan["target"] == target.fingerprint(),
                   "PLAN_TICKET_MISMATCH": plan["ticket"] == ticket and plan["format"] == 3}
    except (OSError, ValueError, KeyError, TypeError):
        raise Stop("PLAN_UNREADABLE", REFUSED) from None
    for code, matched in matches.items():
        if not matched:
            raise Stop(code, REFUSED)
    return plan, hasher


def require_unchanged(plan, hasher, found):
    """남은 가입 정보가 계획의 부분집합이고 내용이 같아야 한다. 이미 지워진 행은 정상이다(재실행)."""
    current = {hasher.key(item): hasher.of(item) for _, item in found.signup}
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


def status_guard(target, account, status, delete=False, exact_withdrawn_at=False):
    """읽은 상태 그대로일 때만 통과하는 조건. delete면 같은 조건으로 상태 행을 지운다."""
    values = {}
    if status is None:
        names, condition = {"#id": "accountId"}, "attribute_not_exists(#id)"
    else:
        names = {"#s": "accountStatus", "#v": "version"}
        values = {":state": {"S": status["state"]}, ":version": {"N": status["version"]}}
        condition = "#s = :state AND #v = :version"
        if status["state"] == UNVERIFIED:
            for index, name in enumerate(ACCESS_ATTRIBUTES):
                names[f"#a{index}"] = name
                condition += f" AND attribute_not_exists(#a{index})"
        else:
            latest = int(time.time()) - FLOOR_SECONDS if delete else status["withdrawn_at"]
            names.update({"#d": "devAiAccess", "#w": "withdrawnAt"})
            values.update({":revoked": {"S": "REVOKED"}, ":latest": {"N": str(latest)}})
            condition += " AND #d = :revoked AND #w " + ("=" if exact_withdrawn_at else "<=") + " :latest"
    return {"Delete" if delete else "ConditionCheck": {
        "TableName": target.tables["status"], "Key": {"accountId": {"S": account}}, "ConditionExpression": condition,
        "ExpressionAttributeNames": names, **({"ExpressionAttributeValues": values} if values else {})}}


def later_delete(target, kind, item, account):
    """여러 트랜잭션으로 나눠 지울 때의 Delete.

    가입 정보는 읽은 내용 그대로일 때만 지운다. 잠금은 이메일·아이디가 키라서 그 사이 새 가입자의 것이 될 수 있다.
    로그인 묶음과 감사 행은 키에, 연결 기록은 조건에 계정 번호가 있다. 표식은 종결된 것만 지운다.
    """
    if kind in SIGNUP:
        return unchanged_delete(target, item)
    table = "oauth" if kind in FINAL else "identity"
    delete = {"TableName": target.tables[table], "Key": key_of(table, item)}
    if kind == "access_marker":
        delete.update(ConditionExpression="attribute_exists(#r)", ExpressionAttributeNames={"#r": "resolvedAt"})
    elif table == "oauth":
        delete.update(ConditionExpression="#o = :account", ExpressionAttributeNames={"#o": "accountId"},
                      ExpressionAttributeValues={":account": {"S": account}})
    return {"Delete": delete}


def transact(target, guard, deletes):
    """한 트랜잭션으로 지운다. 상태나 행이 하나라도 다르면 아무것도 지워지지 않는다."""
    for attempt in range(CONFLICT_ATTEMPTS):
        try:
            target.client.transact_write_items(TransactItems=[guard, *deletes])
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


def erase_signup(target, account, status, found):
    """가입 정보를 한 트랜잭션으로 지운다(W4). 미인증 계정은 감사 행과 상태 행까지 같은 트랜잭션이다(N.3)."""
    if found.signup or found.unverified:
        transact(target, status_guard(target, account, status, delete=found.unverified),
                 [unchanged_delete(target, item) for _, item in found.signup])


def erase_later(target, account, status, rows):
    """건수가 계정마다 달라 여러 트랜잭션으로 나눈다. 트랜잭션마다 상태 행을 다시 확인한다."""
    for start in range(0, len(rows), MAX_ROWS):
        transact(target, status_guard(target, account, status),
                 [later_delete(target, kind, item, account) for kind, item in rows[start:start + MAX_ROWS]])


def erase_history(target, account, status):
    """W5와 W5-1. 가입 정보 0건을 확인하고, 로그인 묶음을 먼저 지운 뒤 종결된 표식과 감사 행을 지운다."""
    for kinds in ({"login_family"}, HISTORY - {"login_family"}):
        # 묶음이 남아 있으면 그 사이 감사 행이 새로 생길 수 있어 단계마다 다시 읽는다.
        found = take_inventory(target, account, status)
        require_eligible(status, found)
        if found.signup:
            raise Stop("SIGNUP_ROWS_REMAIN", LEFTOVER)
        if "login_family" not in kinds and "login_family" in found.kinds():
            raise Stop("LOGIN_FAMILY_REMAINS", LEFTOVER)
        erase_later(target, account, status, [row for row in found.history if row[0] in kinds])


def close_document_hub(target, account, status, exact_withdrawn_at=False):
    """문서 허브 1단계. 사용량을 CLOSED로 바꾸거나 만든다. 이때부터 문서 허브의 모든 저장 거래가 실패한다."""
    # 개수와 용량은 0으로 둔다. 문서를 지우는 동안 이 값을 읽는 곳이 없고, 뒤에 남길 이유도 없다.
    transact(target, status_guard(target, account, status, exact_withdrawn_at=exact_withdrawn_at), [{"Update": {
        "TableName": target.tables["hub"], "Key": {"pk": {"S": "ACCT#" + account}, "sk": {"S": "USAGE"}},
        "UpdateExpression": "SET #t = :usage, #v = :schema, #s = :closed, #b = :zero, #d = :zero, #c = :zero REMOVE #l",
        "ConditionExpression": "attribute_not_exists(#p) OR #t = :usage",
        "ExpressionAttributeNames": {"#p": "pk", "#t": "type", "#v": "schemaVersion", "#s": "status", "#b": "usedBytes",
                                     "#d": "documentCount", "#c": "categoryCount", "#l": "limitBytes"},
        "ExpressionAttributeValues": {":usage": {"S": "USAGE"}, ":closed": {"S": "CLOSED"}, ":zero": {"N": "0"},
                                      ":schema": {"N": str(HUB_SCHEMA_VERSION)}}}}])


def closed_mark_delete(target, account):
    return {"Delete": {
        "TableName": target.tables["hub"], "Key": {"pk": {"S": "ACCT#" + account}, "sk": {"S": "USAGE"}},
        "ConditionExpression": "#t = :usage AND #s = :closed", "ExpressionAttributeNames": {"#t": "type", "#s": "status"},
        "ExpressionAttributeValues": {":usage": {"S": "USAGE"}, ":closed": {"S": "CLOSED"}}}}


def delete_hub_row(target, kind, item):
    """행 하나를 지운다. 읽은 종류 그대로일 때만 지우고, 이미 없으면 False다. 배치를 쓰지 않아 일부만 처리되는 경우가 없다.

    조건이 맞지 않으면 옛 값을 요청하지 않는다. 같은 키를 문서 허브 읽기와 같은 다섯 항목으로 다시 읽어 종류를 보지 않고 있는지만 본다.
    행이 있으면 바뀐 것이므로 멈춘다. 없으면 그 사이 지워진 것이므로 계속한다. 다시 읽는 사이 또 바뀌어도 지우지 않고 멈춘다.
    """
    try:
        target.client.delete_item(
            TableName=target.tables["hub"], Key={"pk": item["pk"], "sk": item["sk"]}, ConditionExpression="#t = :t",
            ExpressionAttributeNames={"#t": "type"}, ExpressionAttributeValues={":t": {"S": kind}})
        return True
    except target.client.exceptions.ConditionalCheckFailedException:
        page = target.client.query(
            TableName=target.tables["hub"], ConsistentRead=True, KeyConditionExpression="#p = :p AND #k = :k",
            ProjectionExpression=HUB_PROJECTION, Select="SPECIFIC_ATTRIBUTES",
            ExpressionAttributeNames=dict(HUB_PROJECTION_NAMES),
            ExpressionAttributeValues={":p": item["pk"], ":k": item["sk"]})
        if page.get("Items"):
            raise Stop("ROW_CHANGED_DURING_ERASE", CHANGED) from None
        return False


def erase_document_hub(target, account, ledger, step, account_gone=False):
    """문서 허브 2-4단계. 사용량을 뺀 모든 행을 지우고, 다시 읽어 0건일 때만 끝난 것으로 적는다.

    account_gone이면 상태 행이 이미 없는 계정이라 사용량 행까지 지운다. 실제로 지운 건수만 센다.
    """
    ledger.write(step + "_started", {})
    deleted = Counter()
    try:
        for attempt in range(HUB_ERASE_ROUNDS + 1):
            found = read_document_hub(target, account)
            if found.unknown:
                raise Stop("DOCUMENT_HUB_UNKNOWN_ROWS", REFUSED)
            if not account_gone and found.usage_status != "CLOSED":
                raise Stop("DOCUMENT_HUB_NOT_CLOSED", CHANGED)
            rows = found.everything() if account_gone else found.rows
            if not rows:
                break
            if attempt == HUB_ERASE_ROUNDS:
                raise Stop("DOCUMENT_HUB_ROWS_REMAIN", LEFTOVER)
            for kind, item in rows:
                deleted[kind] += delete_hub_row(target, kind, item)
    except Exception as error:
        ledger.write(step + "_interrupted", dict(+deleted), error.code if isinstance(error, Stop) else "RESULT_UNKNOWN")
        return dict(+deleted), error
    ledger.write(step + "_finished", {**+deleted, "remaining": dict(found.remaining)})
    return dict(+deleted), None


# ---------- 대장 ----------

def utc(seconds):
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(seconds))


class Ledger:
    """백업 복원 뒤 다시 지울 계정을 찾기 위한 JSON Lines 파일. 계정 번호가 들어 있어 소유자만 읽을 수 있어야 한다.

    이메일·로그인 아이디와 그 해시는 적지 않는다. 잠금으로 같은 대장을 쓰는 실행을 하나로 제한한다.
    """

    CLOSED = ("completed", "closed_unchanged")

    def __init__(self, stream, base):
        self.stream, self.base = stream, base

    def about(self, account, target, withdrawn_at=None):
        return Ledger(self.stream, {**self.base, "accountId": account, "target": target, "withdrawn_at": withdrawn_at})

    def write(self, step, counts, result="OK"):
        line = {**self.base, "at": utc(time.time()), "step": step, "result": result, "counts": counts}
        try:
            self.stream.write(json.dumps(line, sort_keys=True) + "\n")
            self.stream.flush()
            os.fsync(self.stream.fileno())
        except OSError:
            raise Stop("LEDGER_NOT_WRITABLE", REFUSED) from None

    def first_withdrawn_at(self):
        """이 계정의 줄 가운데 비어 있지 않은 첫 탈퇴 시각. 없으면 None. 기간은 이 값으로 센다(N.5의 4)."""
        try:
            self.stream.seek(0)
            for line in self.stream:
                entry = json.loads(line)
                if entry["accountId"] == self.base["accountId"] and entry.get("withdrawn_at") is not None:
                    return entry["withdrawn_at"]
        except (OSError, ValueError, KeyError, TypeError):
            raise Stop("LEDGER_UNREADABLE", REFUSED) from None
        return None

    def require_same_withdrawal(self):
        """상태 행의 탈퇴 시각이 대장의 처음 값과 다르면 멈춘다. 값은 출력하지 않는다."""
        first = self.first_withdrawn_at()
        if first is not None and first != self.base["withdrawn_at"]:
            raise Stop("WITHDRAWN_AT_MISMATCH", REFUSED)

    def last_steps(self):
        """계정마다 마지막 (접수 번호, 단계, 대상 종류)."""
        last = {}
        try:
            self.stream.seek(0)
            for line in self.stream:
                entry = json.loads(line)
                if entry["accountId"]:
                    last[entry["accountId"]] = (entry["ticket"], entry["step"], entry.get("target"))
        except (OSError, ValueError, KeyError, TypeError):
            raise Stop("LEDGER_UNREADABLE", REFUSED) from None
        return last

    def open_step(self):
        """이 접수로 진행 중이면 마지막 단계, 진행 중인 접수가 없으면 None. 다른 접수가 끝나지 않았으면 멈춘다."""
        ticket_id, step, _ = self.last_steps().get(self.base["accountId"], (None, None, None))
        if ticket_id is None or step in self.CLOSED:
            return None
        if ticket_id != self.base["ticket"]:
            raise Stop("OTHER_REQUEST_IN_PROGRESS", REFUSED)
        return step


@contextmanager
def open_ledger(args, target):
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
        yield Ledger(stream, {
            "ticket": args.ticket, "approval": args.approval, "tool_version": TOOL_VERSION, "executor": target.executor,
            "accountId": None, "target": "expired_login_starts", "withdrawn_at": None,
            "document_hub": "CHECKED" if "hub" in target.tables else "NOT_CHECKED"})


@contextmanager
def recorded(ledger, step, before):
    """시작과 결과를 대장에 남긴다. 저장소가 거절한 경우가 아니면 지워졌는지 알 수 없어 완료로 적지 않는다."""
    ledger.write(step + "_started", before)
    try:
        yield
    except Exception as error:
        ledger.write(step + "_interrupted", {}, error.code if isinstance(error, Stop) else "RESULT_UNKNOWN")
        raise
    ledger.write(step + "_finished", before)


# ---------- 명령 ----------

def say(**fields):
    print(json.dumps(fields, sort_keys=True))


def summary(found, status):
    now, withdrawn = time.time(), status["withdrawn_at"] if status else None
    blockers = {"days_until_allowed": None if withdrawn is None else max(0, -int((now - withdrawn - FLOOR_SECONDS) // DAY)),
                "earlier_stage_rows": len(found.signup) + len(found.history), "open_markers": found.open_markers,
                "revoke_retry": found.retained["oauth_RevokeRetry"], "live_tokens": found.live_tokens,
                "unknown_rows": found.unknown}
    if found.hub:
        # 횟수 기록은 finish가 마지막으로 한 번 더 지우므로 막지 않는다.
        blockers["document_hub_rows"] = found.hub.unfinished() - counts(found.hub.rows).get("RL", 0)
    return {"document_hub": found.hub.report() if found.hub else "NOT_CHECKED",
            "rows": counts(found.signup), "history_rows": counts(found.history), "finish_rows": counts(found.final),
            "retained": dict(sorted((+found.retained).items())), "finish_blockers": blockers,
            "past_upper_bound": withdrawn is not None and now > withdrawn + CEILING_SECONDS,
            "account_status": status["state"] if status else None,
            "other_account_mentions": found.foreign, "other_accounts_with_same_email": found.same_email}


def run_inventory(args, target, account):
    status = read_status(target, account)
    say(step="inventory", **summary(take_inventory(target, account, status), status))
    return OK


def run_start(args, target, account):
    """W1. 탈퇴 처리(W2)를 하기 전에 대장에 접수를 남긴다. 같은 계정의 진행 중 접수가 있으면 거부한다.

    탈퇴 처리 뒤에 다시 실행하면 탈퇴 시각을 한 번만 남긴다.
    """
    with open_ledger(args, target) as book:
        status = read_status(target, account)
        if status is None:
            raise Stop("STATUS_ROW_MISSING", REFUSED)
        if status["state"] == UNVERIFIED:
            raise Stop("UNVERIFIED_ACCOUNT_USES_PLAN", REFUSED)
        ledger = book.about(account, "withdrawn_account", status["withdrawn_at"])
        already = ledger.open_step()
        if not already:
            ledger.write("request_started", {})
        elif status["withdrawn_at"] is not None and ledger.first_withdrawn_at() is None:
            ledger.write("withdrawal_recorded", {})
        say(step="start", already_started=bool(already), withdrawal_time_recorded=ledger.first_withdrawn_at() is not None,
            account_status=status["state"], version=status["version"])
    return OK


def run_plan(args, target, account):
    plan, found, status = build_plan(target, account, args, int(time.time()))
    try:
        with os.fdopen(os.open(args.plan, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as out:
            json.dump(plan, out)
    except OSError:
        raise Stop("PLAN_NOT_WRITABLE", REFUSED) from None
    say(step="plan", plan_hash=digest_of(plan), confirm=erase_phrase(plan), total=plan["total"],
        expires_in_seconds=PLAN_SECONDS, **summary(found, status))
    return OK


def erase_phrase(plan):
    return f"ERASE {plan['ticket']} {plan['total']}"


def ledger_for(book, account, plan, status):
    unverified = plan["accountStatus"] == UNVERIFIED
    return book.about(account, "unverified_account" if unverified else "withdrawn_account",
                      status["withdrawn_at"] if status else None)


def run_execute(args, target, account):
    plan, hasher = load_plan(args.plan, args.plan_hash, args.ticket, target, account)
    if args.confirm != erase_phrase(plan):
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    if not args.execute:
        raise Stop("EXECUTE_FLAG_MISSING", REFUSED)
    with open_ledger(args, target) as book:
        status = read_status(target, account)
        ledger = ledger_for(book, account, plan, status)
        step = ledger.open_step()
        if status is None and plan["accountStatus"] != UNVERIFIED:
            raise Stop("STATUS_ROW_MISSING", REFUSED)
        if status is None and step and step != "mail_suppression":  # 미인증 계정: 지난 실행이 상태 행까지 지웠지만 끝을 확인하지 못했다.
            return report_verify(target, account, ledger, settle=True)
        if plan["expiresAt"] <= time.time():
            raise Stop("PLAN_EXPIRED", REFUSED)
        found = take_inventory(target, account, status)
        require_eligible(status, found, plan["mailboxOwnerConfirmed"])
        ledger.require_same_withdrawal()
        if (status["version"], status["state"]) != (plan["statusVersion"], plan["accountStatus"]):
            raise Stop("ACCOUNT_STATUS_CHANGED", CHANGED)
        if not found.unverified and not step:
            raise Stop("REQUEST_NOT_STARTED", REFUSED)
        require_unchanged(plan, hasher, found)
        if plan["expiresAt"] <= time.time():  # 확인하는 사이 계획이 만료됐을 수 있다. 첫 기록 전에 한 번 더 본다
            raise Stop("PLAN_EXPIRED", REFUSED)
        ledger.write("mail_suppression", {}, MAIL_SUPPRESSION[args.mail_suppression])
        if args.mail_suppression == "failed":
            raise Stop("MAIL_SUPPRESSION_NOT_CLEARED", REFUSED)
        hub, hub_error = "NOT_CHECKED", None
        if found.hub:
            hub = {}
            if not found.unverified:
                with recorded(ledger, "document_hub_close", {}):
                    close_document_hub(target, account, status)
                hub, hub_error = erase_document_hub(target, account, ledger, "document_hub_erase")
        with recorded(ledger, "erase", {**counts(found.signup), "account_status": int(found.unverified)}):
            erase_signup(target, account, status, found)
        if hub_error:
            # 가입 정보는 문서 허브를 기다리지 않는다(부록 N.10). 이력 삭제(W5-1)부터는 문서 허브가 끝난 뒤에 한다.
            say(step="execute", erased=counts(found.signup), history={}, account_status_row=0, document_hub=hub)
            raise hub_error
        if not found.unverified:
            with recorded(ledger, "history_erase", counts(found.history)):
                erase_history(target, account, status)
        say(step="execute", erased=counts(found.signup), history=counts(found.history),
            account_status_row=int(found.unverified), document_hub=hub)
        return report_verify(target, account, ledger)


def report_verify(target, account, ledger, settle=False):
    status = read_status(target, account)
    finishing = status is None and ledger.base["target"] == "withdrawn_account"
    if finishing and not (ledger.open_step() or "finish_").startswith("finish_"):
        # 탈퇴한 계정의 상태 행은 finish만 지운다. 그 전에 없어졌으면 정상이 아니므로 완료로 적지 않는다.
        raise Stop("STATUS_ROW_MISSING", REFUSED)
    found = take_inventory(target, account, status)
    late_hub = found.hub.everything() if found.hub else []
    if settle and status is None and (found.signup or found.history or late_hub):
        # 삭제와 겹친 요청이 주인 없는 행을 남긴 경우(N.4). 상태 행이 없음을 조건으로 이어서 지운다.
        erase_later(target, account, None, found.signup + found.history)
        if late_hub:
            _, hub_error = erase_document_hub(target, account, ledger, "finish_document_hub", account_gone=True)
            if hub_error:
                raise hub_error
        found = take_inventory(target, account, status)
    # 탈퇴한 계정의 상태 행과 finish 대상은 아직 남아 있는 것이 맞다. 상태 행이 없으면 finish 대상도 없어야 한다.
    remaining = len(found.signup) + len(found.history) + found.unknown
    remaining += len(found.final) if status is None else status["state"] != WITHDRAWN
    if found.hub:
        remaining += len(found.hub.everything()) + found.hub.unknown if status is None else found.hub.unfinished()
    done = "completed" if status is None else "signup_and_history_zero"
    ledger.write(done if remaining == 0 else "finish_verify_found_rows" if finishing else "verify_found_rows",
                 {"remaining": remaining, "retained": sum(found.retained.values()), "finish_rows": len(found.final)},
                 "OK" if remaining == 0 else "ROWS_REMAIN")
    say(step="verify", remaining=remaining, **summary(found, status))
    return OK if remaining == 0 else LEFTOVER


def run_verify(args, target, account):
    plan, _ = load_plan(args.plan, args.plan_hash, args.ticket, target, account)
    with open_ledger(args, target) as book:
        ledger = ledger_for(book, account, plan, read_status(target, account))
        if not ledger.open_step() and book.last_steps().get(account, (None,))[0] != args.ticket:
            raise Stop("REQUEST_NOT_STARTED", REFUSED)
        return report_verify(target, account, ledger)


# ---------- 탈퇴한 계정의 마지막 단계 (W6, W7) ----------

def require_finishable(found, status):
    if any(value != 0 for value in summary(found, status)["finish_blockers"].values()):
        raise Stop("FINISH_BLOCKED", REFUSED)


def restored_hub(target, account):
    """상태 행까지 지운 계정의 문서 허브 행만 되살아난 경우(허브 표만 복원)에 그 행 수. 다른 기록이 있으면 0이다."""
    if "hub" not in target.tables:
        return 0
    found = take_inventory(target, account, None)
    return 0 if found.signup or found.history or found.final or found.unknown else len(found.hub.everything())


def run_finish(args, target, account):
    status = read_status(target, account)
    if not args.execute:
        restored = restored_hub(target, account) if status is None else 0
        if restored:
            say(step="finish", deleted=0, confirm=f"FINISH {args.ticket} {restored}",
                **summary(take_inventory(target, account, None), None))
            return OK
        require_closed(status)
        found = take_inventory(target, account, status)
        say(step="finish", deleted=0, confirm=f"FINISH {args.ticket} {len(found.final) + 1}", **summary(found, status))
        require_finishable(found, status)
        return OK
    with open_ledger(args, target) as book:
        status = read_status(target, account)
        ledger = book.about(account, "withdrawn_account", status["withdrawn_at"] if status else None)
        step = ledger.open_step()
        if not step:
            # 이미 끝난 계정이라도 허브 표만 복원했으면 문서가 되살아난다. 대장에 완료 기록이 있을 때만 다시 지운다.
            completed = book.last_steps().get(account, (None, None, None))[1:] == ("completed", "withdrawn_account")
            restored = restored_hub(target, account) if status is None and completed else 0
            if not restored:
                raise Stop("REQUEST_NOT_STARTED", REFUSED)
            if args.confirm != f"FINISH {args.ticket} {restored}":
                raise Stop("CONFIRMATION_MISMATCH", REFUSED)
            return report_verify(target, account, ledger, settle=True)
        if status is None and step.startswith("finish_"):
            return report_verify(target, account, ledger, settle=True)  # 지난 실행이 상태 행까지 지웠다.
        require_closed(status)
        ledger.require_same_withdrawal()
        found = take_inventory(target, account, status)
        require_finishable(found, status)
        if args.confirm != f"FINISH {args.ticket} {len(found.final) + 1}":
            raise Stop("CONFIRMATION_MISMATCH", REFUSED)
        closed_mark = [closed_mark_delete(target, account)] if found.hub else []
        with recorded(ledger, "finish", {**counts(found.final), "account_status": 1,
                                         **({"document_hub_closed_mark": 1} if found.hub else {})}):
            erase_later(target, account, status, found.final)
            if found.hub:
                # 여기까지 왔으면 91일이 지나 모든 Access가 만료됐다. 늦게 생긴 횟수 기록을 한 번 더 지운다.
                _, hub_error = erase_document_hub(target, account, ledger, "finish_document_hub")
                if hub_error:
                    raise hub_error
            again = take_inventory(target, account, status)
            require_finishable(again, status)
            if again.final:
                raise Stop("FINISH_ROWS_REMAIN", LEFTOVER)
            # CLOSED는 상태 행과 한 거래로 지운다. 91일 조건이 함께 걸려 더 일찍 지울 수 없고, 한쪽만 남지도 않는다.
            transact(target, status_guard(target, account, status, delete=True), closed_mark)
        say(step="finish", deleted=len(found.final) + 1)
        return report_verify(target, account, ledger)


# ---------- 인증하지 않은 가입의 정리 (N.3.1) ----------

def find_unverified(target, days):
    """한 번 읽은 내용으로 N.3 조건을 모두 만족하는 계정을 가입이 오래된 순서로 고른다.

    상태 행을 먼저 읽는다. 그 뒤에 활성화된 계정은 version이 달라져 삭제 조건에서 걸린다.
    """
    statuses = {text(item, "accountId"): parse_status(item) for item in scan(target, "status")
                if text(item, "accountStatus") == UNVERIFIED}
    tables = {name: list(scan(target, name)) for name in ("handoff", "oauth", "identity")}
    signed_up = {text(item, "pk")[5:]: epoch(item, "createdAt", 0) for item in tables["identity"]
                 if text(item, "sk") == "PROFILE"}
    skipped, ready, over_limit = Counter(), [], 0
    for account in sorted(statuses, key=lambda one: (signed_up.get(one, 0), one)):
        if signed_up.get(account, 0) + days * DAY > time.time():
            skipped["NOT_OLD_ENOUGH"] += 1
        elif len(ready) == MAX_ACCOUNTS_PER_RUN:
            over_limit += 1
        else:
            found = take_inventory(target, account, statuses[account], lambda _target, name: tables[name])
            try:
                require_eligible(statuses[account], found, min_days=days)
                ready.append((account, statuses[account], found))
            except Stop as stop:
                skipped[stop.code] += 1
    return ready, dict(sorted(skipped.items())), over_limit


def run_cleanup_unverified(args, target, _account):
    ready, skipped, over_limit = find_unverified(target, args.min_days)
    # 승인은 확인한 계정 묶음에만 유효하다. 대상이나 version이 바뀌면 확인 문자열도 바뀐다.
    batch = digest_of([target.fingerprint(), args.min_days, [[a, s["version"]] for a, s, _ in ready]])[:16]
    phrase = f"CLEANUP-UNVERIFIED {len(ready)} {batch}"
    if not args.execute:
        say(step="cleanup-unverified", min_days=args.min_days, ready=len(ready), skipped=skipped, over_limit=over_limit,
            deleted=0, confirm=phrase)
        return OK
    if not args.ticket:
        raise Stop("TICKET_REQUIRED", USAGE)
    if args.confirm != phrase:
        raise Stop("CONFIRMATION_MISMATCH", REFUSED)
    result = Counter(deleted=0, changed=0, unconfirmed=0)
    with open_ledger(args, target) as book:
        for account, status, found in ready:
            ledger = book.about(account, "unverified_account")
            try:
                ledger.open_step()
            except Stop as stop:
                if stop.code != "OTHER_REQUEST_IN_PROGRESS":
                    raise
                result["changed"] += 1  # 다른 접수가 처리 중이다.
                continue
            try:
                with recorded(ledger, "erase", {**counts(found.signup), "account_status": 1}):
                    erase_signup(target, account, status, found)
                result["deleted"] += 1
            except Stop as stop:
                if stop.exit_code != CHANGED:
                    raise
                # 그 사이 인증을 마쳤거나 행이 바뀌었다. 트랜잭션이 취소돼 아무것도 지우지 않았다.
                result["changed"] += 1
                ledger.write("closed_unchanged", {}, stop.code)
        # 이번에 지운 계정과, 이 접수의 지난 실행이 끝을 확인하지 못한 계정을 다시 읽어 확인한다.
        for account, (ticket_id, step, kind) in book.last_steps().items():
            unfinished = (ticket_id, kind) == (args.ticket, "unverified_account") and step not in Ledger.CLOSED
            if unfinished and read_status(target, account) is None:
                code = report_verify(target, account, book.about(account, "unverified_account"), settle=True)
                result["unconfirmed"] += code != OK
    say(step="cleanup-unverified", over_limit=over_limit, **result)
    return LEFTOVER if result["unconfirmed"] or over_limit else OK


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
        except BaseException as error:  # 멈춘 이유를 남기고 그대로 다시 던진다. 중간에 멈췄으면 완료로 적지 않는다.
            ledger.write("cleanup_interrupted", dict(result), error.code if isinstance(error, Stop) else "RESULT_UNKNOWN")
            say(step="cleanup", **result)
            raise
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


def min_days(value):
    if not re.fullmatch(r"[0-9]{1,3}", value) or int(value) < UNVERIFIED_DAYS:
        raise argparse.ArgumentTypeError(f"{UNVERIFIED_DAYS}일 이상이어야 한다")
    return int(value)


class QuietParser(argparse.ArgumentParser):
    def error(self, _message):  # 기본 메시지는 잘못 붙여 넣은 값을 그대로 되풀이한다.
        self.print_usage(sys.stderr)
        raise Stop("INVALID_ARGUMENTS", USAGE)


def parser():
    common = QuietParser(add_help=False, allow_abbrev=False)
    common.add_argument("--region", required=True)
    for name in ("identity", "account-status", "handoff", "oauth"):
        common.add_argument(f"--{name}-table", required=True)
    common.add_argument("--document-hub-table", help="문서 허브 표가 있는 환경에서는 필수다. 빼먹으면 거부한다")
    common.add_argument("--aws-account-id", help="호출자의 AWS 계정과 같아야 한다")
    common.add_argument("--local-endpoint", help="시험 전용. 이 컴퓨터의 DynamoDB Local 주소만 받는다")
    common.add_argument("--throttle-max-minutes", type=throttle_minutes, default=THROTTLE_DEFAULT_MINUTES,
                        help="제한 오류를 기다리는 전체 상한(분, 1~60). 넘으면 멈춘다. 다시 실행하면 이어진다")
    root = QuietParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter, allow_abbrev=False)
    commands = root.add_subparsers(dest="command", required=True, parser_class=QuietParser)
    for name, run in (("inventory", run_inventory), ("start", run_start), ("plan", run_plan), ("execute", run_execute),
                      ("verify", run_verify), ("finish", run_finish), ("cleanup-unverified", run_cleanup_unverified),
                      ("cleanup", run_cleanup)):
        command = commands.add_parser(name, parents=[common], allow_abbrev=False)
        command.set_defaults(run=run)
        if name != "inventory":
            command.add_argument("--ticket", type=ticket, required=not name.startswith("cleanup"))
        if name in ("plan", "execute", "verify"):
            command.add_argument("--plan", required=True)
        if name == "plan":
            command.add_argument("--mailbox-owner-confirmed", action="store_true",
                                 help="미인증 계정의 본인이 메일함 소유를 확인하고 요청했을 때만 쓴다")
        if name in ("execute", "verify"):
            command.add_argument("--plan-hash")
        if name == "execute":
            command.add_argument("--mail-suppression", required=True, choices=MAIL_SUPPRESSION,
                                 help="수신 거부 목록 확인 결과. 주소는 넣지 않는다")
        if name not in ("inventory", "plan"):
            command.add_argument("--ledger")
            command.add_argument("--approval", type=approval)
        if name == "cleanup-unverified":
            command.add_argument("--min-days", type=min_days, default=UNVERIFIED_DAYS)
        if name in ("execute", "finish", "cleanup-unverified", "cleanup"):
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
        account = None if args.command.startswith("cleanup") else read_account()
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
