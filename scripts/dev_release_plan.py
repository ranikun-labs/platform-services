#!/usr/bin/env python3
"""Decide whether the DEV release caller should deploy the Gateway (fail-safe).

Used by the `plan` job of .github/workflows/dev-ecs-release.yml (RPL-651). Output is `gateway=true|false` and
`core=true|false` lines appended to $GITHUB_OUTPUT when set, and printed to stdout.

Rules (any doubt means deploy):
- Not a push, first push, no baseline, force push, diff failure, or baseline == head: deploy.
- Gateway is skipped only when every changed file is under a known-unrelated prefix (platform-core/, docs/, or *.md).
  Gateway-app, shared build config, and the release workflow always deploy. Unknown paths deploy.
- Core always deploys. The shared release workflow reports a successful run even when it skipped the deploy
  (empty DB_APPLIED_SHA_CORE or pending migrations), so a successful Core run is not proof that the code is deployed.
  Core skipping is therefore not implemented (recorded as a limitation in the PR body).

The baseline for the Gateway is the head SHA of the last successful push run of this workflow on dev whose
"Release Gateway to DEV" job concluded success. Gateway has no migration, so a successful run means it was deployed.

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

RELEASE_JOB_NAME = {"gateway": "Release Gateway to DEV", "core": "Release Core to DEV"}


def gateway_decision(changed):
    for path in changed:
        if path.startswith(SHARED_FORCE_DEPLOY):
            return True, f"gateway affected by {path}"
        if path.startswith(GATEWAY_UNRELATED_PREFIXES) or path.endswith(GATEWAY_UNRELATED_SUFFIXES):
            continue
        return True, f"unknown or unrelated-to-skip path {path}"
    return False, "only platform-core/ and docs/ changed since the last successful Gateway release"


def decide(service, event, baseline, head, changed):
    """Return (deploy: bool, reason: str). `changed` is a list of paths, or None when the diff failed."""
    if service not in ("gateway", "core"):
        return True, "unknown service"
    if event != "push":
        return True, f"event {event} is not a push"
    if not baseline:
        return True, "no successful baseline release"
    if not head:
        return True, "head SHA unknown"
    if baseline == head:
        return True, "baseline equals head"
    if changed is None:
        return True, "diff failed"
    if not changed:
        return True, "empty diff reported; deploy to be safe"
    if service == "core":
        return True, "core always deploys (skip not implemented; a success run may not mean deployed)"
    return gateway_decision(changed)


def changed_files(base, head):
    """Paths changed between base and head, or None when git cannot compare them."""
    if not base or not head:
        return None
    result = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", f"{base}...{head}"],
        capture_output=True, text=True, check=False,
    )
    if result.returncode != 0:
        return None
    return [line for line in result.stdout.splitlines() if line.strip()]


def last_success_sha(repo, service):
    """Head SHA of the last successful dev push run whose release job for `service` succeeded, or None."""
    job_name = RELEASE_JOB_NAME[service]
    runs = gh_json(f"repos/{repo}/actions/workflows/dev-ecs-release.yml/runs?branch=dev&event=push&status=success&per_page=30")
    for run in runs.get("workflow_runs", []):
        jobs = gh_json(f"repos/{repo}/actions/runs/{run['id']}/jobs?per_page=100")
        for job in jobs.get("jobs", []):
            if job.get("name") == job_name and job.get("conclusion") == "success":
                return run.get("head_sha")
    return None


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
            baseline = last_success_sha(repo, service) if event == "push" else None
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
