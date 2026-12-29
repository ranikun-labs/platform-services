#!/usr/bin/env python3
"""Static contract checks for the document hub DEV release caller and rollback workflows (RPL-633).

Checks the triggers, the pinned shared-workflow commit, the switches, the inputs that must stay empty for a database-less
product, the absence of secrets, the job permissions, and the result classifier table.
It does not run GitHub Actions and does not touch AWS. Run from the repository root:
    python3 scripts/test-dev-document-hub-release-contract.py
"""
import re
import subprocess
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parent.parent
RELEASE = ROOT / ".github/workflows/dev-document-hub-release.yml"
ROLLBACK = ROOT / ".github/workflows/dev-document-hub-rollback.yml"
CLASSIFY = ROOT / "scripts/deploy/dev-document-hub-classify.sh"
SHARED = "ranikun-labs/platform-infra/.github/workflows/dev-lambda-release.yml@"
# Pinned to the platform-infra dev commit that supports document-hub (lib.sh). Changing it means re-reading the doc.
PINNED = "412c089e18b2f91de3cac9dcca904140fddd0448"
SHA40 = re.compile(r"^[0-9a-f]{40}$")


def load(path):
    text = path.read_text(encoding="utf-8")
    data = yaml.safe_load(text)
    # PyYAML reads the bare key `on` as the boolean True.
    triggers = data.get("on", data.get(True))
    return text, data, triggers


class DocumentHubReleaseContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rel_text, cls.rel, cls.rel_on = load(RELEASE)
        cls.rb_text, cls.rb, cls.rb_on = load(ROLLBACK)

    def test_pin_is_a_full_sha_and_is_the_only_shared_ref(self):
        self.assertRegex(PINNED, SHA40)
        for text in (self.rel_text, self.rb_text):
            refs = re.findall(re.escape(SHARED) + r"([^\s]+)", text)
            self.assertTrue(refs)
            for ref in refs:
                self.assertEqual(ref, PINNED)

    def test_no_secrets_are_passed(self):
        # Structural check: no job or called workflow has a `secrets` key (comments are not inspected).
        for data in (self.rel, self.rb):
            for name, job in data["jobs"].items():
                self.assertNotIn("secrets", job, name)

    def test_top_level_permissions_are_empty(self):
        self.assertEqual(self.rel.get("permissions"), {})
        self.assertEqual(self.rb.get("permissions"), {})

    def test_release_triggers_only_on_dev_push_with_hub_paths(self):
        self.assertEqual(set(self.rel_on.keys()), {"push"})
        self.assertEqual(self.rel_on["push"]["branches"], ["dev"])
        # RPL-633 PR 251 M1: no path filter. The shared zip includes other modules, so a doc-only path filter drops deploys.
        self.assertNotIn("paths", self.rel_on["push"])
        self.assertNotIn("paths-ignore", self.rel_on["push"])

    def test_rollback_is_manual_only(self):
        self.assertEqual(set(self.rb_on.keys()), {"workflow_dispatch"})

    def test_release_call_is_document_hub_release_with_no_database_inputs(self):
        release = self.rel["jobs"]["release"]
        self.assertEqual(release["uses"], SHARED + PINNED)
        w = release["with"]
        self.assertEqual(w["product"], "document-hub")
        self.assertEqual(w["mode"], "release")
        self.assertEqual(w["test_sha"], "${{ github.sha }}")
        self.assertEqual(w["migration_path_regex"], "")
        self.assertEqual(w["db_applied_sha"], "")
        self.assertEqual(w["db_applied_sha_ssm_parameter"], "")

    def test_rollback_and_release_use_separate_concurrency_groups(self):
        self.assertEqual(self.rel["concurrency"]["group"], "caller-dev-document-hub-release")
        self.assertEqual(self.rb["concurrency"]["group"], "caller-dev-document-hub-rollback")

    def test_test_job_runs_the_document_hub_module_tests(self):
        commands = " ".join(step.get("run", "") for step in self.rel["jobs"]["test"]["steps"])
        self.assertIn(":document-hub:test", commands)

    def test_summaries_check_the_switch_result(self):
        for data in (self.rel, self.rb):
            summary = data["jobs"]["summary"]
            self.assertIn("switch", str(summary["needs"]))
        self.assertIn("SWITCH_RESULT", self.rel_text)
        self.assertIn("SWITCH_RESULT", self.rb_text)
        self.assertIn("스위치 확인 실패", self.rel_text)
        self.assertIn("스위치 확인 실패", self.rb_text)

    def test_rollback_call_is_document_hub_rollback(self):
        rollback = self.rb["jobs"]["rollback"]
        self.assertEqual(rollback["uses"], SHARED + PINNED)
        self.assertEqual(rollback["with"]["product"], "document-hub")
        self.assertEqual(rollback["with"]["mode"], "rollback")

    def test_only_the_release_call_gets_id_token_write(self):
        for name, job in self.rel["jobs"].items():
            perms = job.get("permissions") or {}
            if name == "release":
                self.assertEqual(perms.get("id-token"), "write")
            else:
                self.assertNotEqual(perms.get("id-token"), "write", name)
        self.assertEqual(self.rb["jobs"]["rollback"]["permissions"].get("id-token"), "write")

    def test_only_the_shared_switch_gates_the_release_and_the_rollback(self):
        # RPL-647: the document-hub-only switch is removed; its first-introduction role is done.
        self.assertIn("vars.DEV_LAMBDA_RELEASE_ENABLED", self.rel_text)
        self.assertNotIn("DEV_LAMBDA_RELEASE_DOCUMENT_HUB_ENABLED", self.rel_text)
        # m3: the rollback reads only the shared switch and fails (exit 1) when it is off.
        self.assertIn("vars.DEV_LAMBDA_RELEASE_ENABLED", self.rb_text)
        self.assertNotIn("DEV_LAMBDA_RELEASE_DOCUMENT_HUB_ENABLED", self.rb_text)
        self.assertIn("ROLLBACK_RESULT", self.rb_text)
        self.assertIn("exit 1", self.rb_text)
        for name in ("test", "build", "release"):
            self.assertIn("needs.switch.outputs.enabled == 'true'", self.rel["jobs"][name]["if"])
        self.assertIn("needs.switch.outputs.enabled == 'true'", self.rb["jobs"]["rollback"]["if"])

    def test_switch_value_must_be_exactly_true(self):
        # Runs the same condition as the workflow's switch step: off, empty, case and spacing typos all stay off.
        line = '[[ "$SHARED_SWITCH" == "true" ]]'
        self.assertIn(line, self.rel_text)
        script = f'SHARED_SWITCH="$1"; if {line}; then echo on; else echo off; fi'
        for value, want in (("true", "on"), ("", "off"), ("false", "off"), ("True", "off"),
                            (" true", "off"), ("truee", "off"), ("1", "off")):
            got = subprocess.run(["bash", "-c", script, "bash", value], capture_output=True, text=True,
                                 check=True).stdout.strip()
            self.assertEqual(got, want, repr(value))

    def test_no_job_uses_the_shared_concurrency_group_name(self):
        for data in (self.rel, self.rb):
            group = data["concurrency"]["group"]
            self.assertFalse(group.startswith("dev-lambda-release-"))
            self.assertFalse(data["concurrency"]["cancel-in-progress"])

    def test_classifier_table(self):
        cases = [
            ("success", "deployed", "SUCCESS"),
            ("success", "rolled_back", "SUCCESS"),
            ("success", "already_deployed", "SUCCESS"),
            ("success", "already_at_target", "SKIPPED"),
            ("success", "superseded", "SKIPPED"),
            ("success", "deployed_unverified", "FAILED"),
            ("failure", "deployed_unverified", "FAILED"),
            ("failure", "reverted", "FAILED"),
            ("failure", "failed_manual_required", "FAILED"),
            ("failure", "blocked_db_migration", "BLOCKED"),
            ("failure", "", "FAILED"),
            ("success", "", "FAILED"),
            ("cancelled", "", "FAILED"),
            ("success", "something_new", "FAILED"),
            ("failure", "deployed", "FAILED"),
        ]
        for result, state, want in cases:
            with self.subTest(result=result, state=state):
                out = subprocess.run(["bash", str(CLASSIFY), result, state], capture_output=True, text=True, check=True)
                self.assertEqual(out.stdout.strip(), want)


if __name__ == "__main__":
    unittest.main()
