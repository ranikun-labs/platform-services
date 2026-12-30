#!/usr/bin/env python3
"""Decide whether the DEV release caller should deploy Gateway or Core (fail-safe).

Used by the `plan` job of .github/workflows/dev-ecs-release.yml (RPL-651, RPL-249). Output is `gateway=true|false` and
`core=true|false` lines appended to $GITHUB_OUTPUT when set, and printed to stdout.

Rules (any doubt means deploy):
- Not a push, first push, no baseline, baseline not an ancestor of head, diff failure, or baseline == head: deploy.
- A service is skipped only when every changed file is under a known-unrelated path for that service.
  Shared build config, the release workflow and scripts/ always deploy. Unknown paths deploy. (Gateway has the narrow exceptions below)
  - Gateway: unrelated = platform-core/, docs/, any *.md. Also, the document-hub and dev_ai files listed in
    GATEWAY_NOT_FORCED_FILES / GATEWAY_NOT_FORCED_PREFIXES do not force a Gateway deploy (RPL-647): the Gateway image
    (gateway-app/Dockerfile copies only gradle files and src), the gateway tests and this workflow's plan and deploy
    steps never read them. Any other path under a forced prefix still deploys.
  - Core: unrelated = docs/, gateway-app/, any *.md outside platform-core/. Core's own module and markdown
    inside platform-core/ deploy.

Baseline per service: the head SHA of the last completed push run of this workflow on dev whose record job
concluded success ("Record Gateway DEV deploy" or "Record Core DEV deploy"). A record job runs only when the shared
release job reported a real deploy (deploy_mode live, dormant or woken). Dormant means the new revision was registered
on an idle service and starts on the next wake; woken means the service was started on that revision during the
release, unverified. Both leave the service on the recorded revision, as with Gateway. The shared workflow also
reports success when it skipped the deploy (deploy_mode skipped, migration gate, superseded), so the release job's own
conclusion is not used as proof. The run's own conclusion is not used either: a run fails when Core is blocked
(RPL-249), and the other service's deploy in that run may still have succeeded. Only the record job is checked.

Known limit: a manual rollback outside this workflow changes the live revision without a record, so the baseline can
stop matching the running revision. Gateway has the same limit; the runbook says to roll back through dev.

Run the self-test with: python3 scripts/test-dev-release-plan.py
"""
import json
import os
import subprocess
import sys

GATEWAY_UNRELATED_PREFIXES = ("platform-core/", "docs/")
GATEWAY_UNRELATED_SUFFIXES = (".md",)
CORE_UNRELATED_PREFIXES = ("docs/", "gateway-app/")

# Changes here force a Gateway deploy even inside platform-core/ or docs/.
SHARED_FORCE_DEPLOY = (
    "gateway-app/",
    ".github/",
    "gradle/",
    "gradlew",
    "gradlew.bat",
    "gradle.properties",
    "settings.gradle.kts",
    "build.gradle.kts",
    "platform-core/build.gradle.kts",
    "platform-core/settings.gradle.kts",
    "scripts/",
)
# Gateway-only exceptions to SHARED_FORCE_DEPLOY (RPL-647). Checked against the tracked files at 549e6e96:
#   - .github/workflows/dev-ecs-release-pr-ci.yml (pull_request only; not read by the Gateway image or deploy)
#   - .github/workflows/dev-document-hub-release.yml, dev-document-hub-rollback.yml
#   - scripts/dev_ai_*.py, scripts/dev_ai_withdrawal_package.sh, scripts/test-dev-ai-*.py
#   - scripts/deploy/dev-document-hub-classify.sh, scripts/test-dev-document-hub-release-contract.py
# Any new file under these prefixes is skipped too; move a file out of them if the Gateway ever reads it.
GATEWAY_NOT_FORCED_FILES = (".github/workflows/dev-ecs-release-pr-ci.yml",)
GATEWAY_NOT_FORCED_PREFIXES = (
    # RPL-647: the identity caller workflows are read by the identity release only (not by the Gateway image).
    ".github/workflows/dev-identity-",
    "scripts/test-dev-identity-",
    ".github/workflows/dev-document-hub-",
    "scripts/dev_ai_",
    "scripts/test-dev-ai-",
    "scripts/deploy/dev-document-hub-",
    "scripts/test-dev-document-hub-",
)
# Core never skips for shared inputs. gateway-app/ is a separate module, so it is not forced for Core.
CORE_FORCE_DEPLOY = tuple(prefix for prefix in SHARED_FORCE_DEPLOY if prefix != "gateway-app/")

# Must match the `name:` of the record jobs in .github/workflows/dev-ecs-release.yml (checked by the contract test).
RECORD_GATEWAY_JOB_NAME = "Record Gateway DEV deploy"
RECORD_CORE_JOB_NAME = "Record Core DEV deploy"
RECORD_JOB_NAMES = {"gateway": RECORD_GATEWAY_JOB_NAME, "core": RECORD_CORE_JOB_NAME}


def is_markdown_outside_core(path):
    return path.endswith(".md") and not path.startswith("platform-core/")


def gateway_decision(changed):
    for path in changed:
        if path in GATEWAY_NOT_FORCED_FILES or path.startswith(GATEWAY_NOT_FORCED_PREFIXES):
            continue
        if path.startswith(SHARED_FORCE_DEPLOY):
            return True, f"gateway affected by {path}"
        if path.startswith(GATEWAY_UNRELATED_PREFIXES) or path.endswith(GATEWAY_UNRELATED_SUFFIXES):
            continue
        return True, f"unknown or unrelated-to-skip path {path}"
    return False, "only Gateway-unrelated files changed since the last recorded Gateway deploy"


def core_decision(changed):
    for path in changed:
        if path.startswith(CORE_FORCE_DEPLOY):
            return True, f"core affected by {path}"
        if path.startswith(CORE_UNRELATED_PREFIXES) or is_markdown_outside_core(path):
            continue
        return True, f"unknown or core-related path {path}"
    return False, "only docs/, gateway-app/ and markdown outside platform-core/ changed since the last recorded Core deploy"


def decide(service, event, baseline, head, changed):
    """Return (deploy: bool, reason: str). `changed` is a list of paths, or None when the diff failed."""
    if service not in ("gateway", "core"):
        return True, "unknown service"
    if event != "push":
        return True, f"event {event} is not a push"
    if not baseline:
        return True, "no recorded baseline deploy"
    if not head:
        return True, "head SHA unknown"
    if baseline == head:
        return True, "baseline equals head"
    if changed is None:
        return True, "diff failed or baseline is not an ancestor of head"
    if not changed:
        return True, "empty diff reported; deploy to be safe"
    if service == "core":
        return core_decision(changed)
    return gateway_decision(changed)


def is_ancestor(base, head, cwd=None):
    """True only when base is an ancestor of head. Any git error counts as not an ancestor."""
    result = subprocess.run(
        ["git", "merge-base", "--is-ancestor", base, head],
        capture_output=True, text=True, check=False, cwd=cwd,
    )
    return result.returncode == 0


def changed_files(base, head, cwd=None):
    """Paths touched by any commit in base..head, or None when base is not an ancestor or git fails.

    Every commit in the range counts, not only the start-to-end diff. A start-to-end diff hides a change that was
    reverted inside the range (baseline A, Core changed, Core restored, docs commit): the two Core states match, so the
    diff would show only the docs file and skip a deploy that must happen (RPL-249 review M1).
    The two-dot range is required. A three-dot range (base...head) hides changes that exist only on base,
    for example a Gateway change that was force-pushed off dev.
    `-m` also lists the paths of merge commits against each parent. Paths are de-duplicated in order.
    """
    if not base or not head:
        return None
    if not is_ancestor(base, head, cwd=cwd):
        return None
    result = subprocess.run(
        ["git", "log", "--format=", "--name-only", "--no-renames", "-m", f"{base}..{head}"],
        capture_output=True, text=True, check=False, cwd=cwd,
    )
    if result.returncode != 0:
        return None
    seen = {}
    for line in result.stdout.splitlines():
        path = line.strip()
        if path:
            seen.setdefault(path, None)
    return list(seen)


def pick_baseline(runs, jobs_for, record_name=RECORD_GATEWAY_JOB_NAME):
    """Head SHA of the first run (newest first) whose record job named `record_name` concluded success, or None.

    `runs` is the `workflow_runs` list from the GitHub API. `jobs_for(run_id)` returns the `jobs` list for that run.
    Only the exact record job name counts. Release job names such as "Release Core to DEV / deploy" do not.
    """
    for run in runs:
        for job in jobs_for(run["id"]):
            if job.get("name") == record_name and job.get("conclusion") == "success":
                return run.get("head_sha")
    return None


def last_success_sha(repo, record_name=RECORD_GATEWAY_JOB_NAME):
    """Baseline for one service (see pick_baseline). Raises on an API error; the caller treats that as deploy.

    Reads every completed push run (not only successful ones), so a run that failed on the other service still counts.
    If no record is found in the newest 30 runs, the result is None and the caller deploys the service.
    """
    runs = gh_json(f"repos/{repo}/actions/workflows/dev-ecs-release.yml/runs?branch=dev&event=push&status=completed&per_page=30")
    return pick_baseline(
        runs.get("workflow_runs", []),
        lambda run_id: gh_json(f"repos/{repo}/actions/runs/{run_id}/jobs?per_page=100").get("jobs", []),
        record_name,
    )


def gh_json(path):
    result = subprocess.run(["gh", "api", path], capture_output=True, text=True, check=False)
    if result.returncode != 0:
        raise RuntimeError(f"gh api failed for {path}")
    return json.loads(result.stdout)


def main():
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    event = os.environ.get("EVENT_NAME", "")
    head = os.environ.get("HEAD_SHA", "")
    lines = []
    for service in ("gateway", "core"):
        try:
            # Baseline lookup only for push runs; anything else deploys.
            baseline = last_success_sha(repo, RECORD_JOB_NAMES[service]) if event == "push" else None
            changed = changed_files(baseline, head) if baseline else None
            deploy, reason = decide(service, event, baseline, head, changed)
        except Exception as failure:  # fail-safe: any lookup error means deploy
            deploy, reason = True, f"lookup error: {type(failure).__name__}"
        print(f"{service}={'true' if deploy else 'false'} ({reason})")
        lines.append(f"{service}={'true' if deploy else 'false'}")
    out = os.environ.get("GITHUB_OUTPUT")
    if out:
        with open(out, "a", encoding="utf-8") as handle:
            handle.write("\n".join(lines) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
