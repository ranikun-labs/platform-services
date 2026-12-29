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
sys.path.insert(0, str(ROOT / "scripts"))

from dev_release_plan import RECORD_CORE_JOB_NAME, RECORD_GATEWAY_JOB_NAME  # noqa: E402

WORKFLOW = ROOT / ".github/workflows/dev-ecs-release.yml"
SHARED = "ranikun-labs/platform-infra/.github/workflows/dev-ecs-release.yml@"
SHA40 = re.compile(r"^[0-9a-f]{40}$")
MIGRATION_REGEX = "^platform-core/identity/src/main/resources/db/migration/"
# Exact release gates. A plan failure or missing output deploys; only a plan output of 'false' skips.
GATEWAY_IF = "${{ always() && needs.test-gateway.result == 'success' && needs.plan.outputs.gateway != 'false' }}"
CORE_IF = "${{ always() && needs.test-core.result == 'success' && needs.plan.outputs.core != 'false' }}"
# The record job runs only for a real deploy reported by the shared workflow (not for skipped).
RECORD_IF = ("${{ needs.release-gateway.result == 'success' && (needs.release-gateway.outputs.deploy_mode == 'live'"
             " || needs.release-gateway.outputs.deploy_mode == 'dormant'"
             " || needs.release-gateway.outputs.deploy_mode == 'woken') }}")

RECORD_CORE_IF = ("${{ needs.release-core.result == 'success' && (needs.release-core.outputs.deploy_mode == 'live'"
                  " || needs.release-core.outputs.deploy_mode == 'dormant'"
                  " || needs.release-core.outputs.deploy_mode == 'woken') }}")

failures = []


def check(condition, message):
    if not condition:
        failures.append(message)


def plan_script_step_present(job):
    return any("scripts/dev_release_plan.py" in str(step.get("run", "")) for step in job.get("steps", []))


def main():
    doc = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
    # PyYAML parses the bare key `on` as boolean True.
    triggers = doc.get(True, doc.get("on"))
    jobs = doc["jobs"]

    push = triggers.get("push", {})
    check(push.get("branches") == ["dev"], "push must be limited to branches: [dev]")
    check("paths" not in push and "paths-ignore" not in push,
          "push must not use path filters: the plan job decides per service")
    # RPL-651: a read-only plan job decides per service; release jobs are gated on its output.
    plan = jobs.get("plan", {})
    check(plan.get("permissions") == {"contents": "read", "actions": "read"},
          "plan permissions must be contents read and actions read only")
    check(set(plan.get("outputs", {})) == {"gateway", "core"}, "plan must expose gateway and core outputs")
    check(plan_script_step_present(plan), "plan must run scripts/dev_release_plan.py")
    check("plan" in jobs.get("release-gateway", {}).get("needs", []), "release-gateway must need plan")
    check("plan" in jobs.get("release-core", {}).get("needs", []), "release-core must need plan")
    check(jobs.get("release-gateway", {}).get("if") == GATEWAY_IF,
          "release-gateway if must be exactly the plan-output gate (no plan.result check)")
    check(jobs.get("release-core", {}).get("if") == CORE_IF,
          "release-core if must be exactly the plan-output gate (no plan.result check)")

    # Recorded baseline: the record job's exact name is what the plan job searches for in the API.
    record = next((job for job in jobs.values() if job.get("name") == RECORD_GATEWAY_JOB_NAME), None)
    check(record is not None, f"a job named '{RECORD_GATEWAY_JOB_NAME}' must exist (plan baseline record)")
    if record is not None:
        needs = record.get("needs")
        check((needs if isinstance(needs, list) else [needs]) == ["release-gateway"],
              "record job must need only release-gateway")
        check(record.get("if") == RECORD_IF, "record job if must be exactly the real-deploy gate")
        check(record.get("permissions") in (None, {"contents": "read"}), "record job must be read-only")

    # RPL-249: the Core baseline record. Same real-deploy gate as Gateway, for release-core.
    record_core = next((job for job in jobs.values() if job.get("name") == RECORD_CORE_JOB_NAME), None)
    check(record_core is not None, f"a job named '{RECORD_CORE_JOB_NAME}' must exist (plan Core baseline record)")
    if record_core is not None:
        needs = record_core.get("needs")
        check((needs if isinstance(needs, list) else [needs]) == ["release-core"],
              "Core record job must need only release-core")
        check(record_core.get("if") == RECORD_CORE_IF, "Core record job if must be exactly the real-deploy gate")
        check(record_core.get("permissions") in (None, {"contents": "read"}), "Core record job must be read-only")

    # RPL-651: the status job only summarizes. It must run always, never deploy, and never add permissions.
    status = jobs.get("status", {})
    check(status.get("name") == "DEV release status", "status job must be named 'DEV release status'")
    check(set(status.get("needs", [])) == {"plan", "test-gateway", "test-core", "release-gateway", "release-core"},
          "status job must need plan, both tests and both release jobs")
    check(status.get("if") == "${{ always() }}", "status job must run always (it reports skipped and blocked states)")
    check(status.get("permissions") == {"contents": "read"}, "status job permissions must be contents: read only")
    status_env = next((step.get("env", {}) for step in status.get("steps", [])
                       if "scripts/dev_release_status.py" in str(step.get("run", ""))), {})
    check(status_env.get("MIGRATION_PATH_REGEX") == MIGRATION_REGEX,
          "status MIGRATION_PATH_REGEX must match release-core's migration_path_regex")
    check(status_env.get("DB_APPLIED_SHA_CORE") == "${{ vars.DB_APPLIED_SHA_CORE }}",
          "status must read the same DB_APPLIED_SHA_CORE variable as release-core")
    # RPL-249: the status job tells failure, cancel and test-skip apart, so it needs the test results and the event.
    check(status_env.get("TEST_CORE_RESULT") == "${{ needs.test-core.result }}", "status must read the test-core result")
    check(status_env.get("TEST_GATEWAY_RESULT") == "${{ needs.test-gateway.result }}",
          "status must read the test-gateway result")
    check(status_env.get("EVENT_NAME") == "${{ github.event_name }}", "status must read the event name")
    check(status_env.get("DEPLOY_REQUESTED") == "${{ github.event_name == 'push' || inputs.deploy }}",
          "status must read whether this run requested a deploy (publish-only manual runs are skipped, not failed)")
    status_step_id = next((step.get("id") for step in status.get("steps", [])
                           if "scripts/dev_release_status.py" in str(step.get("run", ""))), None)
    check(status_step_id is not None, "status summary step must have an id so its outputs can be read")
    check(status.get("outputs", {}).get("core_blocked") == f"${{{{ steps.{status_step_id}.outputs.core_blocked }}}}",
          "status job must expose the core_blocked output from the summary step")

    # RPL-249: a Core block makes the run fail through its own job, so the run is not green. The job name says it.
    gate = jobs.get("core-blocked", {})
    check(gate.get("name") == "Core DEV 배포 안 됨 (DB 변경 대기)",
          "the Core block gate job must be named 'Core DEV 배포 안 됨 (DB 변경 대기)'")
    gate_needs = gate.get("needs")
    check((gate_needs if isinstance(gate_needs, list) else [gate_needs]) == ["status"],
          "the Core block gate job must need only status")
    check(gate.get("if") == "${{ always() && needs.status.outputs.core_blocked == 'true' }}",
          "the Core block gate job must run only when status reports a Core block")
    check(gate.get("permissions") == {"contents": "read"}, "the Core block gate job must be contents: read only")
    gate_text = yaml.safe_dump(gate)
    check("exit 1" in gate_text, "the Core block gate job must fail the run (exit 1)")
    check("DB_APPLIED_SHA_CORE" in gate_text, "the Core block gate job must name the variable the Owner updates")

    # RPL-249 (2026-12-27 follow-up): an unverified state (확인 안 됨) fails the run for Core and for Gateway too.
    status_outputs = status.get("outputs", {})
    for key in ("core_unknown", "gateway_unknown"):
        check(status_outputs.get(key) == f"${{{{ steps.{status_step_id}.outputs.{key} }}}}",
              f"status job must expose the {key} output from the summary step")
    unverified = {
        "core-unknown": ("Core DEV 배포 확인 안 됨", "core_unknown"),
        "gateway-unknown": ("Gateway DEV 배포 확인 안 됨", "gateway_unknown"),
    }
    for job_id, (job_name, output) in unverified.items():
        gate_job = jobs.get(job_id, {})
        check(gate_job.get("name") == job_name, f"job {job_id} must be named '{job_name}'")
        gate_job_needs = gate_job.get("needs")
        check((gate_job_needs if isinstance(gate_job_needs, list) else [gate_job_needs]) == ["status"],
              f"job {job_id} must need only status")
        check(gate_job.get("if") == f"${{{{ always() && needs.status.outputs.{output} == 'true' }}}}",
              f"job {job_id} must run only when status reports {output}")
        check(gate_job.get("permissions") == {"contents": "read"}, f"job {job_id} must be contents: read only")
        check("exit 1" in yaml.safe_dump(gate_job), f"job {job_id} must fail the run (exit 1)")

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
    check(pr_ci[True]["pull_request"].get("branches") == ["dev"], "PR CI must target branches: [dev]")
    # RPL-249: the status script and its self-test run in the PR CI, so their changes must trigger it.
    pr_paths = pr_ci[True]["pull_request"].get("paths", [])
    for required_path in ("scripts/dev_release_status.py", "scripts/test-dev-release-status.py"):
        check(required_path in pr_paths, f"PR CI path filter must include {required_path}")
    # RPL-633: the account re-delete tool after restore (PR 230) and its test run inside the account-erasure-tool job.
    # If their paths are missing from the filter, a change to only those files never starts that job.
    for required_path in ("scripts/dev_ai_account_restore_redelete.py",
                          "scripts/test-dev-ai-account-restore-redelete.py"):
        check(required_path in pr_paths, f"PR CI path filter must include {required_path}")
    # Every dev AI account / restore tool or test under scripts/ must be in the filter, present now or added later.
    for tool_path in sorted(list((ROOT / "scripts").glob("dev_ai_*.py")) + list((ROOT / "scripts").glob("test-dev-ai-*.py"))):
        relative = tool_path.relative_to(ROOT).as_posix()
        check(relative in pr_paths, f"PR CI path filter must include {relative}")

    if failures:
        for message in failures:
            print(f"FAIL: {message}", file=sys.stderr)
        return 1
    print("PASS: dev-ecs-release caller contract")
    return 0


if __name__ == "__main__":
    sys.exit(main())
