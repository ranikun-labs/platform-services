#!/usr/bin/env python3
"""Decide whether the DEV release caller should deploy the Gateway (fail-safe).

Used by the `plan` job of .github/workflows/dev-ecs-release.yml (RPL-651). Output is `gateway=true|false` and
`core=true|false` lines appended to $GITHUB_OUTPUT when set, and printed to stdout.

Rules (any doubt means deploy):
- Not a push, first push, no baseline, baseline not an ancestor of head, diff failure, or baseline == head: deploy.
- Gateway is skipped only when every changed file is under a known-unrelated prefix (platform-core/, docs/, or *.md).
  Gateway-app, shared build config, and the release workflow always deploy. Unknown paths deploy.
- Core always deploys. The shared release workflow reports a successful run even when it skipped the deploy
  (empty DB_APPLIED_SHA_CORE or pending migrations), so a successful Core run is not proof that the code is deployed.
  Core skipping is therefore not implemented (recorded as a limitation in the PR body).

The Gateway baseline is the head SHA of the last completed push run of this workflow on dev whose
"Record Gateway DEV deploy" job concluded success. That record job runs only when the shared release job reported
a real deploy (deploy_mode live, dormant or woken). The shared workflow also reports success when it skipped the
deploy (deploy_mode skipped), so the release job's own conclusion is not used as proof.
The run's own conclusion is not used either: a run fails when Core is blocked (RPL-249), and the Gateway deploy in
that run may still have succeeded. Only the record job is checked.

Run the self-test with: python3 scripts/test-dev-release-plan.py
"""
import json
import os
import subprocess
import sys

GATEWAY_UNRELATED_PREFIXES = ("platform-core/", "docs/")
GATEWAY_UNRELATED_SUFFIXES = (".md",)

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

# Must match the `name:` of the record job in .github/workflows/dev-ecs-release.yml (checked by the contract test).
RECORD_GATEWAY_JOB_NAME = "Record Gateway DEV deploy"


def gateway_decision(changed):
    for path in changed:
        if path.startswith(SHARED_FORCE_DEPLOY):
            return True, f"gateway affected by {path}"
        if path.startswith(GATEWAY_UNRELATED_PREFIXES) or path.endswith(GATEWAY_UNRELATED_SUFFIXES):
            continue
        return True, f"unknown or unrelated-to-skip path {path}"
    return False, "only platform-core/ and docs/ changed since the last recorded Gateway deploy"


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
        return True, "core always deploys (skip not implemented; a success run may not mean deployed)"
    return gateway_decision(changed)


def is_ancestor(base, head, cwd=None):
    """True only when base is an ancestor of head. Any git error counts as not an ancestor."""
    result = subprocess.run(
        ["git", "merge-base", "--is-ancestor", base, head],
        capture_output=True, text=True, check=False, cwd=cwd,
    )
    return result.returncode == 0


def changed_files(base, head, cwd=None):
    """Paths changed from base to head (base..head), or None when base is not an ancestor or git fails.

    The two-dot range is required. A three-dot range (base...head) hides changes that exist only on base,
    for example a Gateway change that was force-pushed off dev.
    """
    if not base or not head:
        return None
    if not is_ancestor(base, head, cwd=cwd):
        return None
    result = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", f"{base}..{head}"],
        capture_output=True, text=True, check=False, cwd=cwd,
    )
    if result.returncode != 0:
        return None
    return [line for line in result.stdout.splitlines() if line.strip()]


def pick_baseline(runs, jobs_for):
    """Head SHA of the first run (newest first) whose record job concluded success, or None.

    `runs` is the `workflow_runs` list from the GitHub API. `jobs_for(run_id)` returns the `jobs` list for that run.
    Only the exact record job name counts. Release job names such as "Release Gateway to DEV / deploy" do not.
    """
    for run in runs:
        for job in jobs_for(run["id"]):
            if job.get("name") == RECORD_GATEWAY_JOB_NAME and job.get("conclusion") == "success":
                return run.get("head_sha")
    return None


def last_success_sha(repo):
    """Baseline for the Gateway (see pick_baseline). Raises on an API error; the caller treats that as deploy.

    Reads every completed push run (not only successful ones), so a run that failed on Core still counts.
    If no record is found in the newest 30 runs, the result is None and the caller deploys the Gateway.
    """
    runs = gh_json(f"repos/{repo}/actions/workflows/dev-ecs-release.yml/runs?branch=dev&event=push&status=completed&per_page=30")
    return pick_baseline(
        runs.get("workflow_runs", []),
        lambda run_id: gh_json(f"repos/{repo}/actions/runs/{run_id}/jobs?per_page=100").get("jobs", []),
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
            # Core always deploys, so only the Gateway needs a baseline lookup.
            baseline = last_success_sha(repo) if (event == "push" and service == "gateway") else None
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
