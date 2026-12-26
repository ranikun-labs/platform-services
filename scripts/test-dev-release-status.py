#!/usr/bin/env python3
"""Self-test for scripts/dev_release_status.py (RPL-651).

Pure decision cases per state (deployed, skipped, blocked, unknown), empty and unknown deploy_mode values,
and a temporary git repository for the DB migration gate check. No GitHub API or AWS call is made.
Run from the repository root: python3 scripts/test-dev-release-status.py
"""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from dev_release_status import BLOCKED, DEPLOYED, SKIPPED, UNKNOWN, classify, migration_blocked  # noqa: E402

REGEX = "^platform-core/identity/src/main/resources/db/migration/"
ZERO = "0" * 40
OLD = "a" * 40
NEW = "b" * 40

failures = []


def expect(name, got, want_state):
    if got[0] != want_state:
        failures.append(f"{name}: expected state {want_state}, got {got}")


def never(name):
    """A callable that must not be called for this case (an extra API or git call would be a regression)."""
    def fail():
        failures.append(f"{name}: a lookup was called when it should not be")
        return True
    return fail


def const(value):
    return lambda: value


def check_pure_cases():
    # Deployed: only the three real deploy modes with a successful release job.
    for service in ("gateway", "core"):
        for mode in ("live", "dormant", "woken"):
            expect(f"{service} {mode} is deployed", classify(service, "true", "success", mode, never("m"), never("s")), DEPLOYED)

    # Skipped by the shared workflow: stale-commit skip (no DB gate for the Gateway).
    expect("gateway superseded skip", classify("gateway", "true", "success", "skipped", never("m"), const(True)), SKIPPED)
    expect("core superseded skip", classify("core", "true", "success", "skipped", const(False), const(True)), SKIPPED)

    # Skipped by the DB migration gate. The blocker wins even when the commit is also superseded.
    expect("core migration block", classify("core", "true", "success", "skipped", const(True), const(False)), BLOCKED)
    expect("core migration block with newer commit", classify("core", "true", "success", "skipped", const(True), const(True)), BLOCKED)

    # The Gateway has no migration gate, so a migration lookup is never made for it.
    expect("gateway never blocked by migration", classify("gateway", "true", "success", "skipped", never("m"), const(False)), UNKNOWN)

    # Skipped with no known reason.
    expect("core skip reason unknown", classify("core", "true", "success", "skipped", const(False), const(False)), UNKNOWN)
    expect("gateway skip reason unknown", classify("gateway", "true", "success", "skipped", never("m"), const(False)), UNKNOWN)

    # Empty or unknown deploy_mode is never shown as deployed.
    for mode in ("", "weird", "LIVE", "deployed"):
        expect(f"core mode {mode!r} unknown", classify("core", "true", "success", mode, never("m"), never("s")), UNKNOWN)
        expect(f"gateway mode {mode!r} unknown", classify("gateway", "true", "success", mode, never("m"), never("s")), UNKNOWN)

    # A release job that did not succeed is not a deploy, even if an output was written before a failure.
    expect("release failure with live mode", classify("core", "true", "failure", "live", never("m"), never("s")), UNKNOWN)
    expect("release skipped (test failed)", classify("gateway", "true", "skipped", "", never("m"), never("s")), UNKNOWN)

    # Plan decided no change for the service: the release job is skipped on purpose.
    expect("plan false is skipped", classify("gateway", "false", "skipped", "", never("m"), never("s")), SKIPPED)
    expect("plan false core is skipped", classify("core", "false", "skipped", "", never("m"), never("s")), SKIPPED)


def git(repo, *args):
    result = subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True, check=False)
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


def check_migration_gate():
    os.environ.update(GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
                      GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid")
    with tempfile.TemporaryDirectory() as tmp:
        repo = str(Path(tmp) / "repo")
        Path(repo).mkdir()
        subprocess.run(["git", "init", "-q", "-b", "dev", repo], check=True)
        applied = commit(repo, "README.md", "applied base")
        # A migration commit on a branch that dev later drops: the applied SHA is not an ancestor of the new test SHA.
        git(repo, "checkout", "-q", "-b", "other", applied)
        other = commit(repo, "platform-core/identity/src/main/resources/db/migration/V9__x.sql", "other migration")
        git(repo, "checkout", "-q", "dev")
        docs_head = commit(repo, "docs/runbook.md", "docs only")
        migration_head = commit(repo, "platform-core/identity/src/main/resources/db/migration/V7__y.sql", "migration")

        if not migration_blocked("", docs_head, REGEX, cwd=repo):
            failures.append("empty db_applied_sha must block (cannot prove no migration is unapplied)")
        if not migration_blocked(ZERO, docs_head, REGEX, cwd=repo):
            failures.append("all-zero db_applied_sha must block")
        if not migration_blocked("c" * 40, docs_head, REGEX, cwd=repo):
            failures.append("unknown db_applied_sha must block")
        if not migration_blocked(other, docs_head, REGEX, cwd=repo):
            failures.append("db_applied_sha that is not an ancestor of test_sha must block")
        if migration_blocked(applied, docs_head, REGEX, cwd=repo):
            failures.append("docs-only change after applied SHA must not block")
        if not migration_blocked(applied, migration_head, REGEX, cwd=repo):
            failures.append("migration change after applied SHA must block")
        if migration_blocked(applied, migration_head, "", cwd=repo):
            failures.append("empty migration regex disables the gate (must not block)")
        not_a_repo = str(Path(tmp) / "plain")
        Path(not_a_repo).mkdir()
        if not migration_blocked(applied, migration_head, REGEX, cwd=not_a_repo):
            failures.append("git failure (not a repository) must fail visible (block), not pass")


def main():
    check_pure_cases()
    check_migration_gate()
    if failures:
        for message in failures:
            print(f"FAIL: {message}", file=sys.stderr)
        return 1
    print("PASS: dev release status states, empty and unknown modes, migration gate")
    return 0


if __name__ == "__main__":
    sys.exit(main())
