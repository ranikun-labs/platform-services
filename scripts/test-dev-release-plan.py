#!/usr/bin/env python3
"""Self-test for scripts/dev_release_plan.py (RPL-651). Pure decision cases, no GitHub or git calls.

Run from the repository root: python3 scripts/test-dev-release-plan.py
"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from dev_release_plan import decide  # noqa: E402

OLD = "a" * 40
NEW = "b" * 40

failures = []


def expect(name, got, want):
    if got[0] != want:
        failures.append(f"{name}: expected deploy={want}, got {got}")


def push(service, changed, baseline=OLD, head=NEW):
    return decide(service, "push", baseline, head, changed)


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

    # Core always deploys (a successful Core run does not prove the code was deployed).
    expect("core: docs only still deploys", push("core", ["docs/a.md"]), True)
    expect("core: test-only still deploys", push("core", ["platform-core/identity/src/test/A.java"]), True)

    if failures:
        for message in failures:
            print(f"FAIL: {message}", file=sys.stderr)
        return 1
    print("PASS: dev release plan decisions")
    return 0


if __name__ == "__main__":
    sys.exit(main())
