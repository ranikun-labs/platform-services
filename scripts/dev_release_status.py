#!/usr/bin/env python3
"""Summarize the DEV release of Core and Gateway as deployed, failed, blocked, skipped or unknown (RPL-651, RPL-249).

Used by the `status` job of .github/workflows/dev-ecs-release.yml. It only reads state and writes the run summary,
the warnings and the `core_blocked` output. It never deploys and never calls AWS. The run result is changed by the
separate `core-blocked` job, which fails only when this script reports a Core block (RPL-249, Owner 2026-12-27).

The shared workflow (platform-infra dev-ecs-release.yml) reports job success when it skipped the deploy, and it
emits deploy_mode=skipped for two different reasons without saying which one: a newer commit on dev (stale-commit
gate) or a DB migration the operator has not confirmed (migration gate). This module repeats those two checks
in the same order as the shared workflow, so the reason can be shown without changing the shared workflow.

Deploy modes (shared workflow output): live (rollout verified), dormant (idle service, revision registered,
starts on next wake), woken (service woken during release, not verified by the shared workflow). A manual run with
deploy=false has no deploy_mode at all: it is publish-only and is shown as skipped, not as a failure.

Run the self-test with: python3 scripts/test-dev-release-status.py
"""
import json
import os
import re
import subprocess
import sys

DEPLOYED = "배포됨"
FAILED = "실패"
BLOCKED = "막힘"
SKIPPED = "건너뜀"
UNKNOWN = "확인 안 됨"

# Registered (dormant) and woken services are not verified as running, so they are never DEPLOYED. They keep the
# run green as before (only UNKNOWN fails the run through gate_flags). Their own labels keep them out of the
# deployed count and out of the UNKNOWN gate on purpose.
REGISTERED = "확인 안 됨 (등록만 됨)"
WOKEN_UNVERIFIED = "확인 안 됨 (깨움, 미검증)"
NOT_VERIFIED_STATES = (REGISTERED, WOKEN_UNVERIFIED)
LIVE_REASON = "live: 롤아웃이 확인된 배포"
REGISTERED_REASON = ("dormant: 유휴 서비스에 새 리비전만 등록됨 (실행 확인 안 됨, 다음 기동 때 반영). "
                     "배포됨으로 세지 않음")
WOKEN_REASON = "woken: 배포 중 서비스를 깨웠지만 공유 워크플로가 실행 여부를 확인하지 않음. 배포됨으로 세지 않음"

CORE_BLOCKED_JOB_NAME = "Core DEV 배포 안 됨 (DB 변경 대기)"
CORE_UNKNOWN_JOB_NAME = "Core DEV 배포 확인 안 됨"
GATEWAY_UNKNOWN_JOB_NAME = "Gateway DEV 배포 확인 안 됨"
CORE_SHA_LINE = "Core 실제 배포 SHA: 확인 안 됨 (이 저장소 정보로는 AWS에 배포된 SHA를 알 수 없음)"

ZERO_SHA = "0" * 40
SHA40 = re.compile(r"^[0-9a-f]{40}$")


def classify(service, plan, release_result, mode, migration_blocked, superseded,
             test_result="", event="", deploy_requested=True):
    """Return (state, reason) for one service.

    `migration_blocked` and `superseded` are zero-argument callables. They are called only when the shared
    workflow skipped the deploy, and never for the Gateway's migration check (the Gateway has no DB gate).
    `test_result` is the result of the test job that gates the release job. `event` is the workflow event name.
    `deploy_requested` is False only for a manual run with deploy=false.
    """
    if plan == "false":
        return SKIPPED, "관련 변경이 없어서 배포 작업을 만들지 않음"
    if release_result == "failure":
        return FAILED, "배포 작업이 실패함 (실행 로그에서 실패 단계 확인)"
    if release_result == "cancelled":
        return UNKNOWN, "배포 작업이 취소됨 (반영 여부 확인 안 됨)"
    if release_result == "skipped":
        # The release job is gated on its test job, so the test result says why it did not run.
        if test_result == "failure":
            return FAILED, "테스트 실패로 배포 작업이 건너뜀 (배포 안 됨)"
        if test_result == "cancelled":
            return UNKNOWN, "테스트가 취소되어 배포 작업이 건너뜀 (배포 여부 확인 안 됨)"
        if event == "workflow_dispatch" and test_result == "skipped":
            return SKIPPED, "수동 실행에서 이 서비스를 선택하지 않음"
        return UNKNOWN, "배포 작업이 건너뜀, 이유를 확인할 수 없음"
    if release_result != "success":
        return UNKNOWN, f"배포 작업 결과가 success가 아님 ({release_result or '없음'})"
    if mode == "live":
        return f"{DEPLOYED} (live)", LIVE_REASON
    if mode == "dormant":
        return REGISTERED, REGISTERED_REASON
    if mode == "woken":
        return WOKEN_UNVERIFIED, WOKEN_REASON
    if mode == "skipped":
        # Same order as the shared workflow: the DB gate is checked after the stale-commit gate there. A DB
        # blocker is shown first because it needs a person to act, and a superseded run is covered by the newer run.
        if service == "core" and migration_blocked():
            return BLOCKED, "DB 변경 검사에서 멈춤"
        if superseded():
            return SKIPPED, "더 새 커밋이 있어서 이 실행은 배포하지 않음"
        return UNKNOWN, "건너뜀 이유를 확인할 수 없음"
    if mode == "" and event == "workflow_dispatch" and not deploy_requested:
        return SKIPPED, "수동 실행이 publish만 함 (deploy=false), 배포 안 함"
    return UNKNOWN, f"deploy_mode 값이 비었거나 모름 ({mode or '없음'})"


def migration_blocked(applied, test_sha, regex, cwd=None):
    """True when the shared DB migration gate would skip the Core deploy (or when this check cannot prove otherwise).

    Mirrors the shared gate: db_applied_sha must be a full non-zero SHA, exist, and be an ancestor of test_sha.
    Then any changed path between db_applied_sha and test_sha that matches the regex blocks. Any git error blocks,
    so a failed check is shown as a blocker instead of being hidden.
    """
    if not regex:
        return False
    if not SHA40.match(applied or "") or applied == ZERO_SHA:
        return True
    try:
        exists = subprocess.run(["git", "cat-file", "-e", f"{applied}^{{commit}}"], cwd=cwd,
                                capture_output=True, check=False).returncode == 0
        if not exists:
            return True
        ancestor = subprocess.run(["git", "merge-base", "--is-ancestor", applied, test_sha], cwd=cwd,
                                  capture_output=True, check=False).returncode == 0
        if not ancestor:
            return True
        result = subprocess.run(["git", "diff", "--name-only", "--no-renames", applied, test_sha], cwd=cwd,
                                capture_output=True, text=True, check=False)
        if result.returncode != 0:
            return True
    except OSError:
        return True
    return any(re.search(regex, line) for line in result.stdout.splitlines())


def superseded(repo, deploy_ref, test_sha, api=None):
    """True when the tip of deploy_ref is not the tested SHA (a newer commit exists). Any API error returns False."""
    if not repo or not deploy_ref or not SHA40.match(test_sha or ""):
        return False
    try:
        if api is None:
            result = subprocess.run(["gh", "api", f"repos/{repo}/git/ref/heads/{deploy_ref}"],
                                    capture_output=True, text=True, check=False)
            if result.returncode != 0:
                return False
            tip = json.loads(result.stdout)["object"]["sha"]
        else:
            tip = api(repo, deploy_ref)
    except (ValueError, KeyError, TypeError):
        return False
    return bool(SHA40.match(tip or "")) and tip != test_sha


def gate_flags(gateway_state, core_state):
    """Outputs the gate jobs read. Blocked (막힘) and unverified (exactly 확인 안 됨) fail the run; every other state does
    not. Registered and woken labels (확인 안 됨 (...)) are not the exact UNKNOWN value, so they keep the run green as
    before (RPL-249: no change to the run result).

    Failed (실패) needs no flag: the failed release job already makes the run red. Skipped (건너뜀) is a real,
    planned or superseded outcome and stays green.
    """
    return {
        "core_blocked": core_state == BLOCKED,
        "core_unknown": core_state == UNKNOWN,
        "gateway_unknown": gateway_state == UNKNOWN,
    }


def write_summary(rows, core_state, core_reason, gateway_state, gateway_reason, summary_path):
    lines = ["## DEV 배포 상태 (Core · Gateway)", ""]
    if core_state == BLOCKED:
        lines += [
            f"**Core: 배포 안 됨 (DB 변경 대기)** — 이유: {core_reason}.",
            f"실행 결과: '{CORE_BLOCKED_JOB_NAME}' 작업이 실패로 표시됩니다. 실행 전체가 성공으로 보이지 않습니다.",
            "다음 행동: DB 마이그레이션을 먼저 적용한 뒤, Owner가 저장소 변수 DB_APPLIED_SHA_CORE를 "
            "적용된 SHA로 바꾸고 배포를 다시 실행합니다.",
            "",
        ]
    for name, state, reason in (("Core", core_state, core_reason), ("Gateway", gateway_state, gateway_reason)):
        if state in NOT_VERIFIED_STATES:
            lines += [
                f"**{name}: 확인 안 됨** — 이유: {reason}.",
                "배포됨으로 세지 않습니다.",
                "전체 실행 결과: 이 상태만으로는 전체 실행이 실패로 표시되지 않습니다 (기존 동작 유지).",
                f"다음 행동: {name} 서비스가 새 버전으로 실행 중인지 확인합니다.",
                "",
            ]
    for name, state, reason, job_name in (
            ("Core", core_state, core_reason, CORE_UNKNOWN_JOB_NAME),
            ("Gateway", gateway_state, gateway_reason, GATEWAY_UNKNOWN_JOB_NAME)):
        if state == UNKNOWN:
            lines += [
                f"**{name}: 확인 안 됨** — 이유: {reason}.",
                f"실행 결과: '{job_name}' 작업이 실패로 표시됩니다. 실행 전체가 성공으로 보이지 않습니다.",
                f"다음 행동: 배포 작업 로그에서 {name} 배포 반영 여부를 확인한 뒤 배포를 다시 실행합니다.",
                "",
            ]
    lines += [CORE_SHA_LINE, "", "| 서비스 | 상태 | 이유 |", "| --- | --- | --- |"]
    for service, state, reason in rows:
        lines.append(f"| {service} | {state} | {reason} |")
    text = "\n".join(lines) + "\n"
    print(text)
    if summary_path:
        with open(summary_path, "a", encoding="utf-8") as handle:
            handle.write(text)


def main():
    env = os.environ
    repo = env.get("GITHUB_REPOSITORY", "")
    deploy_ref = env.get("DEPLOY_REF", "dev")
    regex = env.get("MIGRATION_PATH_REGEX", "")
    applied = env.get("DB_APPLIED_SHA_CORE", "")
    core_test_sha = env.get("CORE_TEST_SHA", "")
    gateway_test_sha = env.get("GATEWAY_TEST_SHA", "")
    event = env.get("EVENT_NAME", "")
    # Only an explicit "false" means a publish-only manual run. Anything else keeps the deploy assumption.
    deploy_requested = env.get("DEPLOY_REQUESTED", "") != "false"

    gateway_state, gateway_reason = classify(
        "gateway", env.get("PLAN_GATEWAY", ""), env.get("GATEWAY_RESULT", ""), env.get("GATEWAY_MODE", ""),
        lambda: False,
        lambda: superseded(repo, deploy_ref, gateway_test_sha),
        test_result=env.get("TEST_GATEWAY_RESULT", ""), event=event, deploy_requested=deploy_requested,
    )
    core_state, core_reason = classify(
        "core", env.get("PLAN_CORE", ""), env.get("CORE_RESULT", ""), env.get("CORE_MODE", ""),
        lambda: migration_blocked(applied, core_test_sha, regex),
        lambda: superseded(repo, deploy_ref, core_test_sha),
        test_result=env.get("TEST_CORE_RESULT", ""), event=event, deploy_requested=deploy_requested,
    )
    rows = [("Gateway", gateway_state, gateway_reason), ("Core", core_state, core_reason)]
    write_summary(rows, core_state, core_reason, gateway_state, gateway_reason, env.get("GITHUB_STEP_SUMMARY", ""))

    if core_state == BLOCKED:
        print(f"::warning title=DEV Core 배포 안 됨::{core_reason}. Core 배포가 되지 않았습니다. "
              "DB 마이그레이션을 먼저 적용한 뒤, Owner가 저장소 변수 DB_APPLIED_SHA_CORE를 적용된 SHA로 바꾸고 "
              "배포를 다시 실행해야 합니다.")
    flags = gate_flags(gateway_state, core_state)
    out = env.get("GITHUB_OUTPUT")
    if out:
        with open(out, "a", encoding="utf-8") as handle:
            for key, value in flags.items():
                handle.write(f"{key}={'true' if value else 'false'}\n")
    # Exit 0 for every state, including a Core block. The run fails through the core-blocked job, not here.
    return 0


if __name__ == "__main__":
    sys.exit(main())
