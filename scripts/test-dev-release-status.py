#!/usr/bin/env python3
"""Self-test for scripts/dev_release_status.py (RPL-651, RPL-249).

Pure decision cases per state (deployed, failed, blocked, skipped, unknown), empty and unknown deploy_mode values,
manual publish-only runs, and a temporary git repository for the DB migration gate check. No GitHub API or AWS call.
Run from the repository root: python3 scripts/test-dev-release-status.py
"""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from dev_release_status import classify, gate_flags, migration_blocked, write_summary  # noqa: E402

# The state labels are the contract the run summary shows. They are pinned here as literals on purpose.
DEPLOYED = "배포됨"
FAILED = "실패"
BLOCKED = "막힘"
SKIPPED = "건너뜀"
UNKNOWN = "확인 안 됨"
# Registered (dormant) and woken services: not verified as running, so never DEPLOYED. Kept distinct from UNKNOWN so
# the run result stays as before (they do not fail the run). Pinned as literals on purpose.
REGISTERED = "확인 안 됨 (등록만 됨)"
WOKEN = "확인 안 됨 (깨움, 미검증)"

REGEX = "^platform-core/identity/src/main/resources/db/migration/"
ZERO = "0" * 40
OLD = "a" * 40
NEW = "b" * 40

failures = []


def expect(name, got, want_state):
    # Deployed rows carry the mode after the category, e.g. "배포됨 (live)". Compare the category only.
    state = got[0]
    if state != want_state and not state.startswith(want_state + " ("):
        failures.append(f"{name}: expected state {want_state}, got {got}")


def expect_reason(name, got, fragment):
    if fragment not in got[1]:
        failures.append(f"{name}: reason should contain {fragment!r}, got {got[1]!r}")


def never(name):
    """A callable that must not be called for this case (an extra API or git call would be a regression)."""
    def fail():
        failures.append(f"{name}: a lookup was called when it should not be")
        return True
    return fail


def const(value):
    return lambda: value


def expect_exact(name, got, want_state):
    if got[0] != want_state:
        failures.append(f"{name}: expected exact state {want_state!r}, got {got[0]!r}")


def check_pure_cases():
    # Deployed: only a verified rollout (live) with a successful release job. The mode is shown in the state.
    for service in ("gateway", "core"):
        got = classify(service, "true", "success", "live", never("m"), never("s"))
        expect(f"{service} live is deployed", got, DEPLOYED)
        if "(live)" not in got[0]:
            failures.append(f"{service} live: state should show the mode, got {got[0]!r}")
        # Registered only (dormant) and woken without verification are not deployed (RPL-249 truth fix).
        expect_exact(f"{service} dormant is registered, not deployed",
                     classify(service, "true", "success", "dormant", never("m"), never("s")), REGISTERED)
        expect_exact(f"{service} woken is unverified, not deployed",
                     classify(service, "true", "success", "woken", never("m"), never("s")), WOKEN)
    if classify("core", "true", "success", "live", never("m"), never("s"))[0] == REGISTERED:
        failures.append("live must not look like registered")

    # Failed: the release job itself failed (not a skip, not an unknown). Before RPL-249 this showed as unknown.
    expect("core release failure", classify("core", "true", "failure", "", never("m"), never("s")), FAILED)
    expect("core release failure with live output", classify("core", "true", "failure", "live", never("m"), never("s")), FAILED)
    expect("gateway release failure", classify("gateway", "true", "failure", "", never("m"), never("s")), FAILED)
    # Release skipped because the test job failed: the deploy did not happen and the cause is a failure.
    got = classify("core", "true", "skipped", "", never("m"), never("s"), test_result="failure")
    expect("core test failure skips release", got, FAILED)
    expect_reason("core test failure skips release", got, "테스트 실패")

    # Cancelled: whether a deploy happened part-way is unknown, so it is not shown as success or failure.
    got = classify("core", "true", "cancelled", "", never("m"), never("s"))
    expect("core release cancelled", got, UNKNOWN)
    expect_reason("core release cancelled", got, "취소")
    got = classify("core", "true", "skipped", "", never("m"), never("s"), test_result="cancelled")
    expect("core test cancelled skips release", got, UNKNOWN)
    expect_reason("core test cancelled skips release", got, "취소")

    # Skipped by the shared workflow: stale-commit skip (no DB gate for the Gateway).
    expect("gateway superseded skip", classify("gateway", "true", "success", "skipped", never("m"), const(True)), SKIPPED)
    expect("core superseded skip", classify("core", "true", "success", "skipped", const(False), const(True)), SKIPPED)

    # Skipped by the DB migration gate. The blocker wins even when the commit is also superseded.
    got = classify("core", "true", "success", "skipped", const(True), const(False))
    expect("core migration block", got, BLOCKED)
    expect_reason("core migration block", got, "DB 변경 검사")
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

    # Manual run with deploy=false: publish only. Not a deploy and not a failure.
    got = classify("core", "true", "success", "", never("m"), never("s"), test_result="success",
                   event="workflow_dispatch", deploy_requested=False)
    expect("dispatch publish only is skipped", got, SKIPPED)
    expect_reason("dispatch publish only is skipped", got, "publish")
    expect("gateway dispatch publish only is skipped",
           classify("gateway", "true", "success", "", never("m"), never("s"), test_result="success",
                    event="workflow_dispatch", deploy_requested=False), SKIPPED)
    # Push with no deploy_mode is still unknown: a push always requests a deploy.
    expect("push with empty mode stays unknown",
           classify("core", "true", "success", "", never("m"), never("s"), test_result="success",
                    event="push", deploy_requested=True), UNKNOWN)

    # Manual run for the other service: the test job and release job were skipped by the service input.
    got = classify("gateway", "true", "skipped", "", never("m"), never("s"), test_result="skipped",
                   event="workflow_dispatch", deploy_requested=True)
    expect("dispatch other service is skipped", got, SKIPPED)
    expect_reason("dispatch other service is skipped", got, "선택하지 않음")

    # Plan decided no change for the service: the release job is skipped on purpose.
    expect("plan false is skipped", classify("gateway", "false", "skipped", "", never("m"), never("s")), SKIPPED)
    expect("plan false core is skipped", classify("core", "false", "skipped", "", never("m"), never("s")), SKIPPED)


def check_gate_flags():
    """Only blocked or unverified states fail the run. Every other state keeps the run green."""
    cases = [
        # (gateway state, core state, expected flags) where the flag names are the gate outputs.
        ("배포됨 (live)", "배포됨 (live)", dict(core_blocked=False, core_unknown=False, gateway_unknown=False)),
        ("건너뜀", "건너뜀", dict(core_blocked=False, core_unknown=False, gateway_unknown=False)),
        ("실패", "실패", dict(core_blocked=False, core_unknown=False, gateway_unknown=False)),
        (REGISTERED, "막힘", dict(core_blocked=True, core_unknown=False, gateway_unknown=False)),
        (WOKEN, "배포됨 (live)", dict(core_blocked=False, core_unknown=False, gateway_unknown=False)),
        ("확인 안 됨", "배포됨 (live)", dict(core_blocked=False, core_unknown=False, gateway_unknown=True)),
        ("배포됨 (live)", "확인 안 됨", dict(core_blocked=False, core_unknown=True, gateway_unknown=False)),
        ("확인 안 됨", "막힘", dict(core_blocked=True, core_unknown=False, gateway_unknown=True)),
        ("건너뜀", "확인 안 됨", dict(core_blocked=False, core_unknown=True, gateway_unknown=False)),
    ]
    for gateway_state, core_state, want in cases:
        got = gate_flags(gateway_state, core_state)
        if got != want:
            failures.append(f"gate flags for gateway={gateway_state!r} core={core_state!r}: want {want}, got {got}")

    # Shared-workflow skip that is a real reason stays green: newer commit (checked), manual publish-only,
    # service not selected by a manual run, and no plan. Unknown skip reasons are unknown (checked above).
    green_skips = [
        classify("core", "true", "success", "skipped", const(False), const(True)),
        classify("gateway", "true", "success", "skipped", never("m"), const(True)),
        classify("core", "true", "success", "", never("m"), never("s"), test_result="success",
                 event="workflow_dispatch", deploy_requested=False),
        classify("gateway", "true", "skipped", "", never("m"), never("s"), test_result="skipped",
                 event="workflow_dispatch", deploy_requested=True),
        classify("core", "false", "skipped", "", never("m"), never("s")),
    ]
    all_green = dict(core_blocked=False, core_unknown=False, gateway_unknown=False)
    for state, reason in green_skips:
        if state != SKIPPED:
            failures.append(f"expected a skipped state for a green skip, got {state!r} ({reason})")
        if gate_flags(state, state) != all_green:
            failures.append(f"a green skip must not fail the run: {reason}")

    # Unknown states the release job can end in: cancelled, a skipped release with a cancelled test, an unknown
    # deploy_mode, a superseded check that failed (shown as unknown), and a push with no deploy_mode.
    unknown_cases = [
        classify("core", "true", "cancelled", "", never("m"), never("s")),
        classify("gateway", "true", "skipped", "", never("m"), never("s"), test_result="cancelled"),
        classify("core", "true", "success", "weird", never("m"), never("s")),
        classify("core", "true", "success", "skipped", const(False), const(False)),
        classify("core", "true", "success", "", never("m"), never("s"), test_result="success", event="push",
                 deploy_requested=True),
    ]
    for state_reason in unknown_cases:
        if state_reason[0] != UNKNOWN:
            failures.append(f"expected an unknown state, got {state_reason}")


def check_missing_and_summary():
    """Missing results and unknown values fail toward unknown, never toward success. Registered and woken rows
    are labelled as not verified in the run summary, and do not fail the run."""
    # Missing release result (empty) is unknown, not success, and fails the run through the unknown gate.
    got = classify("core", "true", "", "live", never("m"), never("s"))
    expect_exact("empty release result is unknown", got, UNKNOWN)
    if gate_flags(got[0], got[0])["core_unknown"] is not True:
        failures.append("empty release result must set the core unknown gate")
    # Missing test result on a skipped release job of a push is unknown (the reason cannot be shown).
    expect("missing test result on push skip is unknown",
           classify("gateway", "true", "skipped", "", never("m"), never("s"), test_result="", event="push"), UNKNOWN)
    # Unknown deploy_mode spellings near the real values are not deployed, not registered, not woken.
    for mode in ("Live", "dormant ", "woken\n", "registered", "deployed"):
        got = classify("gateway", "true", "success", mode, never("m"), never("s"))
        if got[0] in (REGISTERED, WOKEN) or got[0].startswith(DEPLOYED):
            failures.append(f"unknown mode {mode!r} must not map to a real state, got {got[0]!r}")

    # Run summary: a registered or woken service is shown as 확인 안 됨, never as 배포됨, and says the run is not failed.
    import contextlib
    import io
    for service_state, reason in ((REGISTERED, "dormant: 등록만 됨"), (WOKEN, "woken: 미검증")):
        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            with tempfile.TemporaryDirectory() as tmp:
                path = str(Path(tmp) / "summary.md")
                write_summary([("Gateway", service_state, reason), ("Core", DEPLOYED + " (live)", "live: x")],
                              DEPLOYED + " (live)", "live: x", service_state, reason, path)
                text = Path(path).read_text(encoding="utf-8")
        if "**Gateway: 확인 안 됨**" not in text:
            failures.append(f"summary must label {service_state!r} as 확인 안 됨")
        if "배포됨으로 세지 않습니다" not in text:
            failures.append(f"summary must say {service_state!r} is not counted as deployed")
        if "이 상태만으로는 전체 실행이 실패로 표시되지 않습니다" not in text:
            failures.append(f"summary must say the run is not failed by {service_state!r}")
        if "| Gateway | 배포됨" in text:
            failures.append(f"table must not show Gateway as 배포됨 for {service_state!r}")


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
    check_gate_flags()
    check_missing_and_summary()
    check_migration_gate()
    if failures:
        for message in failures:
            print(f"FAIL: {message}", file=sys.stderr)
        return 1
    print("PASS: dev release status states, failed/blocked/skipped/unknown, manual publish-only, migration gate")
    return 0


if __name__ == "__main__":
    sys.exit(main())
