#!/usr/bin/env python3
"""Self-test for scripts/dev_release_plan.py (RPL-651).

Pure decision cases, a fixture of the GitHub jobs API shape, and a temporary git repository for the ancestor check.
Run from the repository root: python3 scripts/test-dev-release-plan.py
"""
import io
import os
import subprocess
import sys
import tempfile
from contextlib import redirect_stdout
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import dev_release_plan  # noqa: E402
from dev_release_plan import changed_files, decide, last_success_sha  # noqa: E402

OLD = "a" * 40
NEW = "b" * 40
RECORD = "Record Gateway DEV deploy"
RECORD_CORE = "Record Core DEV deploy"
RELEASE_PUBLISH = "Release Gateway to DEV / publish"
RELEASE_DEPLOY = "Release Gateway to DEV / deploy"

failures = []


def expect(name, got, want):
    if got[0] != want:
        failures.append(f"{name}: expected deploy={want}, got {got}")


def push(service, changed, baseline=OLD, head=NEW):
    return decide(service, "push", baseline, head, changed)


def job(name, conclusion):
    return {"name": name, "conclusion": conclusion}


def fake_api(runs, jobs_by_run):
    """Return a gh_json stand-in that serves the runs list and each run's jobs list.

    The runs list honors the `status=` query like the GitHub API: status=success returns only successful runs,
    status=completed returns every finished run. A run with a failed Core deploy therefore has no `success` conclusion.
    """
    def gh_json(path):
        if "/actions/workflows/" in path:
            if "status=success" in path:
                return {"workflow_runs": [run for run in runs if run.get("conclusion") == "success"]}
            return {"workflow_runs": runs}
        run_id = int(path.split("/actions/runs/")[1].split("/")[0])
        return {"jobs": jobs_by_run.get(run_id, [])}
    return gh_json


def baseline_for(runs, jobs_by_run, record_name=RECORD):
    original = dev_release_plan.gh_json
    dev_release_plan.gh_json = fake_api(runs, jobs_by_run)
    try:
        return last_success_sha("ranikun-labs/platform-services", record_name)
    finally:
        dev_release_plan.gh_json = original


def git(repo, *args, env=None):
    result = subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True, check=False, env=env)
    if result.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed: {result.stderr}")
    return result.stdout.strip()


def commit(repo, path, message):
    file = Path(repo) / path
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_text(message + "\n", encoding="utf-8")
    git(repo, "add", path)
    git(repo, "commit", "-q", "-m", message)
    return git(repo, "rev-parse", "HEAD")


def ancestry_cases():
    """Real git history: a Gateway change that is no longer on dev (force-pushed away), then a docs-only dev commit."""
    # CI runners have no git identity. Set one for every git call in this process (the helpers inherit os.environ).
    os.environ.update(GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
                      GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid")
    env = None
    with tempfile.TemporaryDirectory() as tmp:
        repo = str(Path(tmp) / "repo")
        Path(repo).mkdir()
        subprocess.run(["git", "init", "-q", "-b", "dev", repo], check=True, env=env)
        root = commit(repo, "README.md", "root")
        # Baseline X: a Gateway change on a branch that dev later drops.
        git(repo, "checkout", "-q", "-b", "old", root)
        dropped = commit(repo, "gateway-app/src/main/A.kt", "gateway change")
        # Dev history without X: a docs-only commit on top of root.
        git(repo, "checkout", "-q", "dev")
        git(repo, "reset", "-q", "--hard", root)
        head = commit(repo, "docs/runbook.md", "docs only")

        # The old three-dot form sees only the docs change and would skip the Gateway deploy.
        if changed_files(dropped, head, cwd=repo) is not None:
            failures.append("baseline that is not an ancestor of head must give None (deploy)")
        # A real ancestor baseline still gives the changed paths.
        if changed_files(root, head, cwd=repo) != ["docs/runbook.md"]:
            failures.append("ancestor baseline must list the two-dot changes")
        if changed_files(None, head, cwd=repo) is not None:
            failures.append("missing baseline must give None")


def revert_cases():
    """A Core change that is reverted inside the range must still count (RPL-249 review M1).

    The baseline is the last recorded deploy. Core changed and then restored, so the range's start and end hold the same
    Core files. A start-to-end diff sees only the docs commit and would skip a deploy that must happen.
    """
    os.environ.update(GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
                      GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid")
    core_file = "platform-core/app/Core.kt"
    with tempfile.TemporaryDirectory() as tmp:
        repo = str(Path(tmp) / "repo")
        Path(repo).mkdir()
        subprocess.run(["git", "init", "-q", "-b", "dev", repo], check=True)
        baseline = commit(repo, core_file, "v1")
        docs_head = commit(repo, "docs/x.md", "docs only")
        docs_changed = changed_files(baseline, docs_head, cwd=repo)
        expect("core: docs-only range still skips", decide("core", "push", baseline, docs_head, docs_changed), False)
        commit(repo, core_file, "v2")
        head = commit(repo, core_file, "v1")
        changed = changed_files(baseline, head, cwd=repo)
        if core_file not in (changed or []):
            failures.append(f"change then revert must list {core_file} in the range, got {changed}")
        expect("core: change then revert deploys", decide("core", "push", baseline, head, changed), True)
        # Same function for Gateway: a reverted gateway-app change in the range must still deploy the Gateway.
        gateway_file = "gateway-app/src/main/A.kt"
        commit(repo, gateway_file, "g1")
        commit(repo, gateway_file, "g2")
        gateway_head = commit(repo, gateway_file, "g1")
        gateway_changed = changed_files(baseline, gateway_head, cwd=repo)
        if gateway_file not in (gateway_changed or []):
            failures.append(f"gateway change then revert must list {gateway_file}, got {gateway_changed}")
        expect("gateway: change then revert deploys", decide("gateway", "push", baseline, gateway_head, gateway_changed), True)


def gateway_only_record_main_case():
    """With only a Gateway record on dev, main() must still decide Core = true (Core has no baseline)."""
    saved_api = dev_release_plan.gh_json

    def fake(path):
        if "/actions/workflows/" in path:
            return {"workflow_runs": [{"id": 1, "head_sha": OLD, "conclusion": "success"}]}
        return {"jobs": [job(RECORD, "success")]}

    saved_env = {key: os.environ.get(key) for key in ("GITHUB_REPOSITORY", "EVENT_NAME", "HEAD_SHA", "GITHUB_OUTPUT")}
    os.environ.update(GITHUB_REPOSITORY="ranikun-labs/platform-services", EVENT_NAME="push", HEAD_SHA=NEW)
    os.environ.pop("GITHUB_OUTPUT", None)
    dev_release_plan.gh_json = fake
    buffer = io.StringIO()
    try:
        with redirect_stdout(buffer):
            dev_release_plan.main()
    finally:
        dev_release_plan.gh_json = saved_api
        for key, value in saved_env.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
    output = buffer.getvalue()
    if not any(line.startswith("core=true") for line in output.splitlines()):
        failures.append(f"Gateway-only record must give core=true, got: {output!r}")
    if "core=false" in output:
        failures.append(f"Gateway-only record must not skip Core, got: {output!r}")


PR256_FILES = [
    ".github/workflows/dev-ecs-release-pr-ci.yml",
    "docs/runbooks/dev-ai-account-erasure.md",
    "scripts/dev_ai_account_restore_redelete.py",
    "scripts/dev_ai_withdrawal_deadline_check.py",
    "scripts/dev_ai_withdrawal_hub_erase.py",
    "scripts/dev_ai_withdrawal_package.sh",
    "scripts/test-dev-ai-account-erasure.py",
    "scripts/test-dev-ai-account-restore-redelete.py",
    "scripts/test-dev-ai-withdrawal-deadline-check.py",
    "scripts/test-dev-ai-withdrawal-hub-erase.py",
    "scripts/test-dev-ai-withdrawal-package.py",
]
PR254_FILES = [
    ".github/workflows/dev-document-hub-release.yml",
    ".github/workflows/dev-document-hub-rollback.yml",
    "docs/runbooks/document-hub-lambda-unit.md",
    "scripts/deploy/dev-document-hub-classify.sh",
    "scripts/test-dev-document-hub-release-contract.py",
]


def document_hub_skip_cases():
    # RPL-647: these files are read only by the Gateway-unrelated pipelines (document hub, dev_ai tools, PR CI).
    expect("gateway: PR 256 file list skips", push("gateway", PR256_FILES), False)
    expect("gateway: PR 254 file list skips", push("gateway", PR254_FILES), False)
    # RPL-647: identity caller workflows and their contract test do not force a Gateway deploy.
    expect("gateway: identity release caller skips", push("gateway", [".github/workflows/dev-identity-release.yml"]), False)
    expect("gateway: identity rollback caller skips", push("gateway", [".github/workflows/dev-identity-rollback.yml"]), False)
    expect("gateway: identity contract test skips", push("gateway", ["scripts/test-dev-identity-release-contract.py"]), False)
    expect("gateway: pr-ci workflow alone skips", push("gateway", [".github/workflows/dev-ecs-release-pr-ci.yml"]), False)
    expect("gateway: release workflow deploys", push("gateway", [".github/workflows/dev-ecs-release.yml"]), True)
    expect("gateway: release plan script deploys", push("gateway", ["scripts/dev_release_plan.py"]), True)
    expect("gateway: e2e script deploys", push("gateway", ["scripts/e2e/gateway_identity_e2e.py"]), True)
    expect("gateway: unclassified scripts file deploys", push("gateway", ["scripts/new_tool.py"]), True)
    expect("gateway: gateway-app deploys", push("gateway", ["gateway-app/src/main/kotlin/A.kt"]), True)
    expect("gateway: PR 256 list plus gateway-app deploys", push("gateway", PR256_FILES + ["gateway-app/A.kt"]), True)
    expect("gateway: PR 254 list plus unclassified script deploys", push("gateway", PR254_FILES + ["scripts/new_tool.py"]), True)
    # Core rule is unchanged: Core still forces scripts/ and .github/.
    expect("core: PR 256 list still deploys core", push("core", PR256_FILES), True)


def main():
    # Fail-safe: anything uncertain deploys.
    expect("first push has no baseline", push("gateway", ["docs/a.md"], baseline=None), True)
    expect("diff failed", push("gateway", None), True)
    expect("empty diff", push("gateway", []), True)
    expect("baseline equals head", push("gateway", ["docs/a.md"], baseline=NEW), True)
    expect("unknown head", decide("gateway", "push", OLD, "", ["docs/a.md"]), True)
    expect("workflow_dispatch", decide("gateway", "workflow_dispatch", OLD, NEW, ["docs/a.md"]), True)
    expect("unknown service", decide("other", "push", OLD, NEW, ["docs/a.md"]), True)

    # Gateway skip only for known-unrelated paths.
    expect("gateway: docs only skips", push("gateway", ["docs/runbooks/x.md"]), False)
    expect("gateway: markdown at root skips", push("gateway", ["README.md"]), False)
    expect("gateway: platform-core only skips", push("gateway", ["platform-core/identity/src/main/A.java"]), False)
    expect("gateway: mixed docs and core skips", push("gateway", ["docs/a.md", "platform-core/x/B.kt"]), False)
    expect("gateway: gateway-app deploys", push("gateway", ["gateway-app/src/main/kotlin/A.kt"]), True)
    expect("gateway: workflow deploys", push("gateway", [".github/workflows/dev-ecs-release.yml"]), True)
    expect("gateway: shared gradle deploys", push("gateway", ["gradle/libs.versions.toml"]), True)
    expect("gateway: settings deploys", push("gateway", ["platform-core/settings.gradle.kts"]), True)
    expect("gateway: unknown path deploys", push("gateway", ["tools/new/thing.txt"]), True)
    expect("gateway: mixed gateway and docs deploys", push("gateway", ["docs/a.md", "gateway-app/A.kt"]), True)

    # Core skip only for known-unrelated paths (docs/, gateway-app/, markdown outside platform-core/).
    expect("core: docs only skips", push("core", ["docs/runbooks/x.md"]), False)
    expect("core: root markdown skips", push("core", ["README.md"]), False)
    expect("core: gateway-app only skips", push("core", ["gateway-app/src/main/A.kt"]), False)
    expect("core: mixed docs and gateway-app skips", push("core", ["docs/a.md", "gateway-app/B.kt"]), False)
    expect("core: markdown inside platform-core deploys", push("core", ["platform-core/app/README.md"]), True)
    expect("core: platform-core source deploys", push("core", ["platform-core/app/src/main/A.java"]), True)
    expect("core: test-only deploys", push("core", ["platform-core/identity/src/test/A.java"]), True)
    expect("core: mixed docs and core deploys", push("core", ["docs/a.md", "platform-core/x/B.kt"]), True)
    expect("core: shared gradle deploys", push("core", ["gradle/libs.versions.toml"]), True)
    expect("core: root gradlew deploys", push("core", ["gradlew"]), True)
    expect("core: platform-core settings deploys", push("core", ["platform-core/settings.gradle.kts"]), True)
    expect("core: workflow deploys", push("core", [".github/workflows/dev-ecs-release.yml"]), True)
    expect("core: release script deploys", push("core", ["scripts/dev_release_plan.py"]), True)
    expect("core: unknown path deploys", push("core", ["tools/new/thing.txt"]), True)

    # Baseline: only the record job's success counts, and the GitHub API job names are matched exactly.
    # Release job success with deploy_mode=skipped is not a deploy (the record job is then skipped).
    skipped_release = [{"id": 2, "head_sha": OLD}]
    skipped_jobs = {2: [job(RELEASE_PUBLISH, "success"), job(RELEASE_DEPLOY, "success"),
                        job("Release Gateway to DEV", "success"), job(RECORD, "skipped")]}
    if baseline_for(skipped_release, skipped_jobs) is not None:
        failures.append("skipped deploy (record job skipped) must not be a baseline")

    # Release job name alone (old rule) must not count, even if it is named exactly like the old job.
    old_rule_jobs = {2: [job("Release Gateway to DEV", "success")]}
    if baseline_for(skipped_release, old_rule_jobs) is not None:
        failures.append("release job success without the record job must not be a baseline")

    # The API prefixes reusable-workflow job names; a prefix match must not count either.
    prefixed = {2: [job(RELEASE_DEPLOY, "success"), job(RECORD + " / x", "success")]}
    if baseline_for(skipped_release, prefixed) is not None:
        failures.append("prefix or near-name match must not be a baseline")

    # A recorded deploy is the baseline. The newest matching run wins.
    recorded = [{"id": 3, "head_sha": NEW, "conclusion": "success"}, {"id": 2, "head_sha": OLD, "conclusion": "success"}]
    recorded_jobs = {3: [job(RECORD, "failure")], 2: [job(RECORD, "success")]}
    if baseline_for(recorded, recorded_jobs) != OLD:
        failures.append("a failed record job must be skipped; the older successful record is the baseline")

    # RPL-249 / RPL-651 regression: the newest run failed because Core was blocked (the run conclusion is failure),
    # but its Gateway record job succeeded. The baseline must still be that run, or Gateway is redeployed every time.
    core_blocked_run = [{"id": 4, "head_sha": NEW, "conclusion": "failure"}]
    core_blocked_jobs = {4: [job(RECORD, "success"), job("Core DEV 배포 안 됨 (DB 변경 대기)", "failure")]}
    if baseline_for(core_blocked_run, core_blocked_jobs) != NEW:
        failures.append("a failed run (Core blocked) with a successful Gateway record must be the Gateway baseline")

    # The query must read completed runs, not only successful ones.
    seen_paths = []
    original_api = dev_release_plan.gh_json

    def recording_api(path):
        seen_paths.append(path)
        return fake_api(core_blocked_run, core_blocked_jobs)(path)
    dev_release_plan.gh_json = recording_api
    try:
        last_success_sha("ranikun-labs/platform-services")
    finally:
        dev_release_plan.gh_json = original_api
    if not any("status=completed" in path for path in seen_paths):
        failures.append("baseline lookup must query status=completed, not status=success")

    # A failed run whose record job did not succeed (Gateway not recorded) is not a baseline.
    not_recorded = [{"id": 5, "head_sha": NEW, "conclusion": "failure"}]
    if baseline_for(not_recorded, {5: [job(RECORD, "skipped")]}) is not None:
        failures.append("a failed run without a successful record job must not be a baseline")

    # Core baseline: only the Core record job counts. A Gateway record does not make a Core baseline.
    core_deployed = [{"id": 6, "head_sha": OLD, "conclusion": "success"}]
    if baseline_for(core_deployed, {6: [job(RECORD_CORE, "success")]}, RECORD_CORE) != OLD:
        failures.append("a successful Core record job must be the Core baseline")
    if baseline_for(core_deployed, {6: [job(RECORD, "success")]}, RECORD_CORE) is not None:
        failures.append("a Gateway record must not be the Core baseline")
    # Previous run succeeded but Core was not really deployed (record skipped, e.g. migration gate or superseded).
    core_not_deployed = [{"id": 7, "head_sha": OLD, "conclusion": "success"}]
    not_deployed_jobs = {7: [job("Release Core to DEV / deploy", "success"), job(RECORD_CORE, "skipped")]}
    if baseline_for(core_not_deployed, not_deployed_jobs, RECORD_CORE) is not None:
        failures.append("a Core run whose record job was skipped must not be a Core baseline")
    # Core blocked run fails overall, but an earlier real deploy stays the baseline.
    core_blocked = [{"id": 8, "head_sha": NEW, "conclusion": "failure"}, {"id": 9, "head_sha": OLD, "conclusion": "success"}]
    core_blocked_jobs = {8: [job(RECORD_CORE, "skipped")], 9: [job(RECORD_CORE, "success")]}
    if baseline_for(core_blocked, core_blocked_jobs, RECORD_CORE) != OLD:
        failures.append("a blocked Core run must not replace the last real Core deploy as baseline")

    # Core decisions need a real baseline and a push; anything else deploys.
    expect("core: no baseline deploys", push("core", ["docs/a.md"], baseline=None), True)
    expect("core: workflow_dispatch deploys", decide("core", "workflow_dispatch", OLD, NEW, ["docs/a.md"]), True)

    document_hub_skip_cases()
    ancestry_cases()
    revert_cases()
    gateway_only_record_main_case()

    if failures:
        for message in failures:
            print(f"FAIL: {message}", file=sys.stderr)
        return 1
    print("PASS: dev release plan decisions, baseline record, ancestor check")
    return 0


if __name__ == "__main__":
    sys.exit(main())
