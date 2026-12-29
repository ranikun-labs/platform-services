#!/usr/bin/env python3
"""탈퇴 계정의 문서 허브 자료를 기한 안에 자동으로 지우는 처리기 (RPL-633). 기본은 점검만 한다(쓰기 0건).

흐름: 계정 상태 표를 끝까지 읽어 WITHDRAWN 계정을 찾고, 탈퇴 시각이 오래된 순서로 처리한다.
- 시작: 탈퇴 시각 + 24시간이 지난 계정만 지운다. START_HOURS 설정은 계약값 24만 받고, 다른 값이면 실행을 거부한다.
- 기한: 탈퇴 시각 + DEADLINE_HOURS(기본 120시간). 96~120시간만 받고, 다른 값이면 실행을 거부하고 CONFIG_REJECTED 지표를 낸다.
  첫 실행은 탈퇴 뒤 24~48시간 사이다. 하루 한 번 실행으로 기한 안에 세 번이 들어가려면 96시간이 필요하다.
- 기한까지 48시간 이하로 남았는데 끝나지 않은 계정은 DEADLINE_NEAR로 센다. 기한 전에 남은 실행이 한 번뿐일 때 미리 알린다.
- 기한이 지난 계정도 건너뛰지 않고 계속 지우되, DEADLINE_EXCEEDED로 따로 센다. 이번 실행에서 끝냈어도 기한을 넘겼으면 센다.
  끝낸 계정은 0건을 확인한 시각, 끝내지 못한 계정은 실행이 끝난 시각으로 판정한다.
  이전 실행에서 이미 끝난 계정은 세지 않는다.
- 한 번 실행에서 지우기를 끝내는 계정 수는 DEV_AI_HUB_ERASE_BATCH_SIZE(기본 10, 1~10)로 제한하고, 남은 계정은 BACKLOG로 센다.
  이미 끝난 계정과 실패한 계정은 이 수에 넣지 않는다. 그런 계정이 많아도 다른 계정은 계속 지운다.
  남은 실행 시간이 계정 하나를 끝낼 만큼 없으면 새 계정을 시작하지 않는다. 대상이 있는데 한 계정도 시도하지 못했으면 실패로 끝낸다.

쓰기는 DEV_AI_WITHDRAWAL_HUB_ERASE_MODE 값이 정확히 EXECUTE_V1일 때만 한다. 그 밖의 값, 없는 값, 이벤트 입력은
쓰기를 켤 수 없다. 쓰기 대상은 문서 허브 표의 이 계정 파티션뿐이다. 상태 표는 조건 확인(ConditionCheck)으로만 읽고,
계정 정보·OAuth·다른 제품 표에는 호출하지 않는다.

계정마다 (1) 상태 표 강한 일관 읽기 (2) WITHDRAWN 조건 확인과 닫힘 표시(CLOSED)를 한 거래로 (3) 행 삭제 (4) 0건 재확인.
실패한 계정은 그 계정만 실패로 세고 다음 계정으로 넘어간다. 다시 실행하면 상태 표에서 다시 읽으므로 이어서 처리된다.
실패가 이어져도 스스로 멈추지 않고 0건이 될 때까지 매일 계속한다.
상태가 맞지 않거나 모르는 종류의 행이 있는 계정은 지우지 않는다. 매일 다시 확인하고 실패로 센다. 기한이 지났으면 기한 초과로도 센다.

로그와 지표에는 계정 번호와 그 해시, 계정별 시각, 문서 제목, 본문을 쓰지 않는다.
요약 한 줄이 실행 기록이다. 개수와 함께 시작 시각, 적용한 기한, 이번에 지운 계정 수(erased)와 그중 가장 오래 걸린 시간
(max_elapsed_hours, 탈퇴부터 0건 확인까지, 시간 단위 내림), 코드 파일의 SHA-256을 남긴다.
Lambda 진입점은 handler(event, context)다. event는 읽지도 기록하지도 않는다.
종료: 실패·기한 초과·확인 불가가 있으면 예외로 끝나 Lambda Errors에 잡힌다. 지표는 항상 먼저 남긴다.
"""
import hashlib
import json
import os
import re
import sys
import time

import boto3

import dev_ai_account_erasure as erase
import dev_ai_withdrawal_deadline_check as check

ENABLE_ENV = "DEV_AI_WITHDRAWAL_HUB_ERASE_MODE"
ENABLE_VALUE = "EXECUTE_V1"
START_ENV, DEADLINE_ENV, CAP_ENV = "DEV_AI_HUB_ERASE_START_HOURS", "DEV_AI_HUB_ERASE_DEADLINE_HOURS", "DEV_AI_HUB_ERASE_BATCH_SIZE"
DEFAULT_START_HOURS, DEFAULT_DEADLINE_HOURS, DEFAULT_CAP = 24, 120, 10
MIN_DEADLINE_HOURS, MAX_DEADLINE_HOURS = check.MIN_DEADLINE_HOURS, check.MAX_DEADLINE_HOURS  # 기한 확인 도구와 같은 범위
MAX_CAP = 10  # 한 번 실행에서 지우기를 끝내는 계정 수. 운영 설정은 1~10만 허용한다
NEAR_SECONDS = 2 * erase.DAY  # 기한까지 48시간 이하 남으면 기한 임박. 하루 한 번 실행이라 남은 실행이 한 번뿐이다
ACCOUNT_RESERVE_MS = 120000  # 계정 하나를 끝내는 데 남겨 둘 시간(보수적 상한)
HOUR = 3600
DIGITS = re.compile(r"[0-9]{1,4}")
METRIC_NAMESPACE = "DevAI/DocumentHub"
METRICS = ("WithdrawalHubEraseAttempts", "WithdrawalHubEraseCompleted", "WithdrawalHubEraseFailed",
           "WithdrawalHubEraseDeadlineNear", "WithdrawalHubEraseDeadlineExceeded", "WithdrawalHubEraseBacklog",
           "WithdrawalHubEraseUnreadable", "WithdrawalHubEraseConfigRejected", "WithdrawalHubEraseHeartbeat")
WITHDRAWN = "WITHDRAWN"
# completed는 이번 실행에서 0건을 확인한 계정 수(이전에 끝난 계정 포함), erased는 그중 이번에 지운 계정 수다.
COUNT_KEYS = ("attempts", "completed", "erased", "failed", "deadline_near", "deadline_exceeded", "backlog", "unreadable", "not_due")
SUCCESS_RESULTS = ("COMPLETE", "CAP_REACHED", "TIME_SHORT")


class ConfigRejected(Exception):
    """설정이 맞지 않으면 실행하지 않는다. 코드만 남긴다."""

    def __init__(self, code):
        super().__init__(code)
        self.code = code


class NullLedger:
    """문서 허브 지우기 도구가 대장에 쓰는 자리. 이 처리기는 대장 파일을 만들지 않으므로 기록하지 않는다."""

    def write(self, step, counts, result="OK"):
        del step, counts, result


def hours_value(environ, name, default):
    raw = environ.get(name)
    if raw is None or raw == "":
        return default
    if not DIGITS.fullmatch(raw):
        raise ConfigRejected("CONFIG_NOT_INTEGER")
    return int(raw)


def parse_config(environ):
    """시작 시각, 기한, 한 번에 처리할 계정 수를 읽는다. 기본값은 24시간·120시간·10계정이다. 시작 시각은 24시간만 받는다."""
    start = hours_value(environ, START_ENV, DEFAULT_START_HOURS)
    deadline = hours_value(environ, DEADLINE_ENV, DEFAULT_DEADLINE_HOURS)
    cap = hours_value(environ, CAP_ENV, DEFAULT_CAP)
    if not MIN_DEADLINE_HOURS <= deadline <= MAX_DEADLINE_HOURS:
        raise ConfigRejected("DEADLINE_OUT_OF_RANGE")
    if start != DEFAULT_START_HOURS:  # 계약 §10의 첫 시도 시각. 다른 값으로 바꾸지 못한다
        raise ConfigRejected("START_NOT_CONTRACT_VALUE")
    if cap < 1 or cap > MAX_CAP:
        raise ConfigRejected("CAP_OUT_OF_RANGE")
    return {"start": start * HOUR, "deadline": deadline * HOUR, "cap": cap}


def say(**fields):
    print(json.dumps(fields, sort_keys=True))


def empty_counts():
    counts = {key: 0 for key in COUNT_KEYS}
    counts["result"] = "NOT_STARTED"
    counts["mode"] = "PREVIEW"
    counts["max_elapsed_hours"] = None  # 이번에 지운 계정이 없으면 비워 둔다
    return counts


def code_sha256():
    """실행 중인 세 파일의 SHA-256. 묶음 manifest의 source_sha256_<파일 이름>과 대조한다. 읽지 못하면 UNKNOWN이다."""
    found = {}
    for name, loader, path in (("dev_ai_account_erasure.py", erase.__loader__, erase.__file__),
                               ("dev_ai_withdrawal_deadline_check.py", check.__loader__, check.__file__),
                               ("dev_ai_withdrawal_hub_erase.py", __loader__, __file__)):
        try:
            found[name] = hashlib.sha256(loader.get_data(path)).hexdigest()
        except Exception:  # 기록을 만들지 못해도 삭제 결과와 지표는 남긴다
            found[name] = "UNKNOWN"
    return found


def erase_target(client, status_table, hub_table):
    # 상태 표는 조건 확인에만 쓰인다. 허브 표만 쓴다.
    return erase.Target(client, {"status": status_table, "hub": hub_table}, "", "withdrawal-hub-erase")


def read_state(target, account, withdrawn_at):
    """강한 일관 읽기로 이 계정이 아직 WITHDRAWN이고 탈퇴 시각이 같은지 본다. 아니면 None."""
    status = erase.read_status(target, account)
    if status is None or status["state"] != WITHDRAWN or status["withdrawn_at"] != withdrawn_at:
        return None
    return status


def erase_one(target, account, withdrawn_at, execute):
    """계정 하나. 반환: DONE(이번에 지움), ALREADY_DONE, WOULD_ERASE, SKIPPED(상태 불일치), UNREADABLE, FAILED. 계정 번호는 돌려주지 않는다."""
    status = read_state(target, account, withdrawn_at)
    if status is None:
        return "SKIPPED"
    found = erase.read_document_hub(target, account)
    if found.unknown:
        return "UNREADABLE"
    finished = found.usage_status == "CLOSED" and not found.rows
    if finished:
        return "ALREADY_DONE"  # 닫힘 표시와 0건을 방금 다시 확인했다
    if not execute:
        return "WOULD_ERASE"
    # 닫힘 표시 쓰기와 상태 조건 확인은 기존 도구의 한 거래다(status_guard는 ConditionCheck만 쓴다).
    # 닫힘 표시가 이미 있으면 상태 조건만 확인하는 거래를 따로 낸다.
    if found.usage_status == "CLOSED":
        erase.transact(target, erase.status_guard(target, account, status), [])
    else:
        erase.close_document_hub(target, account, status)
    # 지우기 직전에 상태를 다시 읽는다. 바뀌었으면 지우지 않는다.
    if read_state(target, account, withdrawn_at) is None:
        return "SKIPPED"
    _, error = erase.erase_document_hub(target, account, NullLedger(), "withdrawal_hub_erase")
    if error is not None:
        return "FAILED"
    after = erase.read_document_hub(target, account)
    if after.unknown or after.rows or after.usage_status != "CLOSED":
        return "FAILED"
    return "DONE"


def due_accounts(accounts, now):
    """탈퇴 시각이 확인되고 미래가 아닌 계정만. 오래된 순서(기한이 가까운 순서)로 정렬한다."""
    valid, unreadable = [], 0
    for account, withdrawn_at in accounts:
        if withdrawn_at is None or withdrawn_at > now + check.CLOCK_SKEW_SECONDS:
            unreadable += 1
            continue
        valid.append((withdrawn_at, account))
    valid.sort()
    return valid, unreadable


def run(client, status_table, hub_table, config, execute, now=None, remaining_ms=None):
    clock = time.time if now is None else (lambda: now)  # now를 주면 시각이 멈춘 것으로 본다(시험용)
    now = clock()
    counts = empty_counts()
    counts["mode"] = "EXECUTE" if execute else "PREVIEW"
    counts["started_at"], counts["deadline_hours"] = int(now), config["deadline"] // HOUR
    try:
        table = client.describe_table(TableName=hub_table)["Table"]
    except Exception:
        counts["result"] = "HUB_TABLE_UNREADABLE"
        return counts
    if not check.hub_shape_matches(table):
        counts["result"] = "HUB_TABLE_SHAPE_MISMATCH"
        return counts
    try:
        rows, accounts, broken = check.scan_status(client, status_table)
    except Exception:
        counts["result"] = "STATUS_TABLE_UNREADABLE"
        return counts
    if rows == 0:
        counts["result"] = "STATUS_TABLE_EMPTY"
        return counts
    counts["unreadable"] = broken
    order, unreadable = due_accounts(accounts, now)
    counts["unreadable"] += unreadable
    counts["failed"] = counts["unreadable"]  # 확인하지 못해 지우지 않는 계정은 실패다
    target = erase_target(client, status_table, hub_table)
    start, deadline = config["start"], config["deadline"]
    pending = [(w, a) for w, a in order if now - w >= start]
    counts["not_due"] = len(order) - len(pending)
    done, done_before, finished_at, used, index = set(), set(), {}, 0, 0  # done_before: 이전 실행에서 이미 끝난 계정
    counts["result"] = "COMPLETE"
    for index, (withdrawn_at, account) in enumerate(pending):
        if used >= config["cap"]:
            counts["result"] = "CAP_REACHED"
            break
        if remaining_ms is not None and remaining_ms() < ACCOUNT_RESERVE_MS:
            counts["result"] = "TIME_SHORT"
            break
        counts["attempts"] += 1
        try:
            outcome = erase_one(target, account, withdrawn_at, execute)
        except Exception:  # 예외 원문은 남기지 않는다. 이 계정만 실패로 세고 다음 계정으로 간다.
            outcome = "FAILED"
        if outcome == "DONE":
            finished_at[account] = clock()  # 0건 확인이 끝난 시각
        used += outcome in ("DONE", "WOULD_ERASE")
        if outcome in ("DONE", "ALREADY_DONE"):
            done.add(account)
            if outcome == "ALREADY_DONE":
                done_before.add(account)
            counts["completed"] += 1
        elif outcome != "WOULD_ERASE":  # 점검만 한 계정은 아직 끝나지 않았을 뿐 실패가 아니다
            counts["failed"] += 1
            counts["unreadable"] += outcome == "UNREADABLE"
    else:
        index = len(pending)
    # 이번에 끝내지 못한 계정: 실패·확인 불가 계정과 처리하지 못하고 남은 계정(밀림).
    left = [(w, a) for w, a in pending[index:]]
    if counts["result"] == "COMPLETE" and left:
        counts["result"] = "CAP_REACHED"
    counts["backlog"] = len(left) + sum(1 for w, a in pending[:index] if a not in done)
    counts["erased"] = len(finished_at)
    counts["max_elapsed_hours"] = max((int((finished_at[a] - w) // HOUR) for w, a in pending if a in finished_at), default=None)
    ended = clock()
    for withdrawn_at, account in pending:
        if account in done_before:
            continue
        remain = withdrawn_at + deadline - finished_at.get(account, ended)
        if remain <= 0:
            counts["deadline_exceeded"] += 1  # 이번 실행에서 끝냈어도 기한은 넘겼다
        elif remain <= NEAR_SECONDS and account not in done:
            counts["deadline_near"] += 1
    return counts


def publish(counts, timestamp_ms, heartbeat):
    """요약 한 줄과 지표 한 줄. 계정 번호·제목·본문은 없다."""
    say(**counts, code_sha256=code_sha256())
    values = {"WithdrawalHubEraseAttempts": counts["attempts"], "WithdrawalHubEraseCompleted": counts["completed"],
              "WithdrawalHubEraseFailed": counts["failed"], "WithdrawalHubEraseDeadlineNear": counts["deadline_near"],
              "WithdrawalHubEraseDeadlineExceeded": counts["deadline_exceeded"],
              "WithdrawalHubEraseBacklog": counts["backlog"], "WithdrawalHubEraseUnreadable": counts["unreadable"],
              "WithdrawalHubEraseConfigRejected": 0}
    if heartbeat:
        values["WithdrawalHubEraseHeartbeat"] = 1
    names = [{"Name": name, "Unit": "Count"} for name in values]
    body = {"_aws": {"Timestamp": timestamp_ms, "CloudWatchMetrics": [
        {"Namespace": METRIC_NAMESPACE, "Dimensions": [[]], "Metrics": names}]}, **values}
    print(json.dumps(body, sort_keys=True))


def publish_rejected(timestamp_ms):
    body = {"_aws": {"Timestamp": timestamp_ms, "CloudWatchMetrics": [
        {"Namespace": METRIC_NAMESPACE, "Dimensions": [[]],
         "Metrics": [{"Name": "WithdrawalHubEraseConfigRejected", "Unit": "Count"}]}]},
        "WithdrawalHubEraseConfigRejected": 1}
    print(json.dumps(body, sort_keys=True))


def is_clean(counts):
    if counts["result"] == "TIME_SHORT" and not counts["attempts"]:  # 대상이 있는데 한 계정도 시도하지 못했다
        return False
    return counts["result"] in SUCCESS_RESULTS and not counts["failed"] and not counts["deadline_exceeded"] \
        and not counts["unreadable"]


def remaining_of(context):
    return None if context is None else (lambda: context.get_remaining_time_in_millis())


def dynamo_client():
    return boto3.client("dynamodb", region_name=erase.REGION, config=check.aws_config())


def ssm_client():
    return boto3.client("ssm", region_name=erase.REGION, config=check.aws_config())


def run_from_environment(client, local, ssm, remaining_ms=None, environ=None):
    environ = os.environ if environ is None else environ
    check.reject_endpoint_override(environ)
    config = parse_config(environ)  # 잘못된 설정은 ConfigRejected로 나간다
    status, hub = check.resolve_tables(environ, local, check.BudgetedSsm(ssm, None) if ssm is not None else None)
    execute = environ.get(ENABLE_ENV) == ENABLE_VALUE
    return run(client, status, hub, config, execute, remaining_ms=remaining_ms)


def handler(event, context, client=None, ssm=None, local=None):
    """Lambda 진입점. event는 읽지도 기록하지도 않는다. 쓰기는 환경 변수로만 켜진다."""
    del event
    try:
        local = client is not None if local is None else local
        if ssm is None and not local:
            ssm = ssm_client()
        counts = run_from_environment(client or dynamo_client(), local, ssm, remaining_ms=remaining_of(context))
    except ConfigRejected as rejected:
        say(result="CONFIG_REJECTED", code=rejected.code)
        publish_rejected(int(time.time() * 1000))
        raise RuntimeError("CONFIG_REJECTED") from None
    except Exception:
        say(result="CHECK_FAILED")
        raise RuntimeError("CHECK_FAILED") from None
    publish(counts, int(time.time() * 1000), heartbeat=True)
    if not is_clean(counts):
        raise RuntimeError("WITHDRAWAL_HUB_ERASE_NEEDS_ATTENTION")
    return {key: counts[key] for key in COUNT_KEYS + ("result", "mode")}


def main(argv=None):
    if argv:
        say(result="ARGUMENT_ERROR")
        return 2
    try:
        counts = run_from_environment(dynamo_client(), False, ssm_client(), remaining_ms=None)
    except ConfigRejected as rejected:
        say(result="CONFIG_REJECTED", code=rejected.code)
        return 2
    except Exception:
        say(result="CHECK_FAILED")
        return 11
    publish(counts, int(time.time() * 1000), heartbeat=counts["result"] in SUCCESS_RESULTS)
    return 0 if is_clean(counts) else 11


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
