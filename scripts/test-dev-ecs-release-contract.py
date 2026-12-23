#!/usr/bin/env python3
"""Static contract checks for the DEV release caller workflow.

Checks the caller's trigger, path scope, service split, shared-workflow pin and migration-gate wiring.
It does not run GitHub Actions or touch AWS. Run from the repository root: python3 scripts/test-dev-ecs-release-contract.py
"""
import re
import sys
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parent.parent
WORKFLOW = ROOT / ".github/workflows/dev-ecs-release.yml"
SHARED = "ranikun-labs/platform-infra/.github/workflows/dev-ecs-release.yml@"
SHA40 = re.compile(r"^[0-9a-f]{40}$")
MIGRATION_REGEX = "^platform-core/identity/src/main/resources/db/migration/"

failures = []


def check(condition, message):
    if not condition:
        failures.append(message)


def main():
    doc = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
    # PyYAML parses the bare key `on` as boolean True.
    triggers = doc.get(True, doc.get("on"))
    jobs = doc["jobs"]

    push = triggers.get("push", {})
    check(push.get("branches") == ["dev"], "push must be limited to branches: [dev]")
    check("paths" not in push and "paths-ignore" not in push,
          "push must not use path filters: every dev push releases both services")
    check("plan" not in jobs, "the path-based plan job must not exist")

    dispatch = triggers.get("workflow_dispatch", {})
    inputs = dispatch.get("inputs", {})
    check(inputs.get("service", {}).get("options") == ["gateway", "core"], "dispatch service choices changed")
    check(inputs.get("deploy", {}).get("default") is False, "dispatch deploy must default to false")

    check(doc.get("permissions") == {"contents": "read"}, "top-level permissions must be contents: read")

    for name in ("test-gateway", "test-core"):
        step_text = yaml.safe_dump(jobs[name])
        check("refs/heads/dev" in step_text, f"{name} must guard on refs/heads/dev")
        check("refs/heads/main" not in step_text, f"{name} must not reference refs/heads/main")

    for name in ("release-gateway", "release-core"):
        job = jobs[name]
        check("github.event_name == 'push'" in job["with"]["deploy_enabled"],
              f"{name} must deploy on every push")
        check(job.get("permissions") == {"contents": "read", "id-token": "write"},
              f"{name} permissions must be contents read and id-token write only")
        check(job["uses"].startswith(SHARED), f"{name} must call the shared workflow")
        check(SHA40.match(job["uses"].split("@", 1)[1]) is not None, f"{name} shared workflow pin must be a full SHA")
        check(job["with"].get("deploy_ref") == "dev", f"{name} must set deploy_ref: dev")
        check(job.get("concurrency", {}).get("cancel-in-progress") is False, f"{name} must not cancel in progress")

    gw_group = jobs["release-gateway"]["concurrency"]["group"]
    core_group = jobs["release-core"]["concurrency"]["group"]
    check(gw_group != core_group, "release jobs must use distinct per-service concurrency groups")

    gw_with = jobs["release-gateway"]["with"]
    check("db_applied_sha" not in gw_with and "migration_path_regex" not in gw_with,
          "gateway has no database and must not pass migration inputs")

    core_with = jobs["release-core"]["with"]
    check(core_with.get("db_applied_sha") == "${{ vars.DB_APPLIED_SHA_CORE }}",
          "core db_applied_sha must come from vars.DB_APPLIED_SHA_CORE")
    check(core_with.get("migration_path_regex") == MIGRATION_REGEX, "core migration_path_regex changed")
    check((ROOT / "platform-core/identity/src/main/resources/db/migration").is_dir(),
          "core migration_path_regex points at a missing directory")

    for name, job in jobs.items():
        for step in job.get("steps", []):
            uses = step.get("uses")
            if uses and not uses.startswith("./"):
                ref = uses.split("@", 1)[1] if "@" in uses else ""
                check(SHA40.match(ref) is not None, f"{name}: external action {uses} must be pinned to a full SHA")

    pr_ci = yaml.safe_load((ROOT / ".github/workflows/dev-ecs-release-pr-ci.yml").read_text(encoding="utf-8"))
    check(pr_ci[True]["pull_request"].get("branches") == ["dev", "epic/RPL-559-identity-dynamodb"],
          "PR CI must target branches: [dev, epic/RPL-559-identity-dynamodb]")

    if failures:
        for message in failures:
            print(f"FAIL: {message}", file=sys.stderr)
        return 1
    print("PASS: dev-ecs-release caller contract")
    return 0


if __name__ == "__main__":
    sys.exit(main())
