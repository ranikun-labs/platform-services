#!/usr/bin/env python3
"""Summarize the DEV release of Core and Gateway as deployed, skipped, blocked or unknown (RPL-651).

Used by the `status` job of .github/workflows/dev-ecs-release.yml. It only reads state and writes the run summary
and warnings. It never changes the run result, never deploys and never calls AWS.

The shared workflow (platform-infra dev-ecs-release.yml) reports job success when it skipped the deploy, and it
emits deploy_mode=skipped for two different reasons without saying which one: a newer commit on dev (stale-commit
gate) or a DB migration the operator has not confirmed (migration gate). This module repeats those two checks
in the same order as the shared workflow, so the reason can be shown without changing the shared workflow.

Deploy modes (shared workflow output): live (rollout verified), dormant (idle service, revision registered,
starts on next wake), woken (service woken during release, not verified by the shared workflow).

Run the self-test with: python3 scripts/test-dev-release-status.py
"""
import json
import os
import re
import subprocess
import sys

DEPLOYED = "배포됨"
SKIPPED = "건너뜀"
BLOCKED = "막힘"
UNKNOWN = "확인 안 됨"

DEPLOYED_MODES = {
    "live": "live: 롤아웃이 확인된 배포",
    "dormant": "dormant: 유휴 서비스에 새 리비전만 등록, 다음 기동 때 반영",
    "woken": "woken: 배포 중 서비스를 깨움 (공유 워크플로가 검증하지 않음)",
}

ZERO_SHA = "0" * 40
SHA40 = re.compile(r"^[0-9a-f]{40}$")


def classify(service, plan, release_result, mode, migration_blocked, superseded):
    """Return (state, reason) for one service.

    `migration_blocked` and `superseded` are zero-argument callables. They are called only when the shared
    workflow skipped the deploy, and never for the Gateway's migration check (the Gateway has no DB gate).
    """
    if plan == "false":
        return SKIPPED, "관련 변경이 없어서 배포 작업을 만들지 않음"
    if release_result != "success":
        return UNKNOWN, f"배포 작업 결과가 success가 아님 ({release_result or '없음'})"
    if mode in DEPLOYED_MODES:
        return DEPLOYED, DEPLOYED_MODES[mode]
    if mode == "skipped":
        # Same order as the shared workflow: the DB gate is checked after the stale-commit gate there. A DB
        # blocker is shown first because it needs a person to act, and a superseded run is covered by the newer run.
        if service == "core" and migration_blocked():
            return BLOCKED, "DB 변경 검사에서 멈춤"
        if superseded():
            return SKIPPED, "더 새 커밋이 있어서 이 실행은 배포하지 않음"
        return UNKNOWN, "건너뜀 이유를 확인할 수 없음"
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


def write_summary(rows, summary_path):
    lines = ["## DEV 배포 상태 (Core · Gateway)", "", "| 서비스 | 상태 | 이유 |", "| --- | --- | --- |"]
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

    gateway_state, gateway_reason = classify(
        "gateway", env.get("PLAN_GATEWAY", ""), env.get("GATEWAY_RESULT", ""), env.get("GATEWAY_MODE", ""),
        lambda: False,
        lambda: superseded(repo, deploy_ref, gateway_test_sha),
    )
    core_state, core_reason = classify(
        "core", env.get("PLAN_CORE", ""), env.get("CORE_RESULT", ""), env.get("CORE_MODE", ""),
        lambda: migration_blocked(applied, core_test_sha, regex),
        lambda: superseded(repo, deploy_ref, core_test_sha),
    )
    rows = [("Gateway", gateway_state, gateway_reason), ("Core", core_state, core_reason)]
    write_summary(rows, env.get("GITHUB_STEP_SUMMARY", ""))

    if core_state == BLOCKED:
        print(f"::warning title=DEV Core 배포 막힘::{core_reason}. Core 배포가 되지 않았습니다. "
              "DB 마이그레이션을 먼저 적용한 뒤, Owner가 저장소 변수 DB_APPLIED_SHA_CORE를 적용된 SHA로 바꾸고 "
              "배포를 다시 실행해야 합니다.")
    # Always exit 0: the blocker is shown as a warning and the run stays successful (decided in RPL-651).
    return 0


if __name__ == "__main__":
    sys.exit(main())
