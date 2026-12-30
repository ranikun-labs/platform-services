#!/usr/bin/env python3
"""Static contract checks for the identity (login server) DEV release caller and rollback workflows (RPL-647).

Same style as scripts/test-dev-document-hub-release-contract.py. Checks the triggers, the pinned shared-workflow commit,
the single shared switch, the shared allowlist gate (skip or refuse until platform-infra allows identity), the inputs
(database and stored-format markers), the absence of secrets, the job permissions and the summary wording.
It does not run GitHub Actions, does not touch AWS and does not read any AWS value. Run from the repository root:
    python3 scripts/test-dev-identity-release-contract.py
"""
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parent.parent
RELEASE = ROOT / ".github/workflows/dev-identity-release.yml"
ROLLBACK = ROOT / ".github/workflows/dev-identity-rollback.yml"
DOC_HUB_RELEASE = ROOT / ".github/workflows/dev-document-hub-release.yml"
ECS_RELEASE = ROOT / ".github/workflows/dev-ecs-release.yml"
CLASSIFY = ROOT / "scripts/deploy/dev-document-hub-classify.sh"
SHARED = "ranikun-labs/platform-infra/.github/workflows/dev-lambda-release.yml@"
# Same pinned platform-infra commit as the document hub callers (docs/dev-lambda-release.md 12절).
PINNED = "412c089e18b2f91de3cac9dcca904140fddd0448"
CHECKOUT_SHARED_LIST = "ranikun-labs/platform-infra"
RELEASE_CALLER = "ranikun-labs/platform-services/.github/workflows/dev-identity-release.yml"
ROLLBACK_CALLER = "ranikun-labs/platform-services/.github/workflows/dev-identity-rollback.yml"
MIGRATION_REGEX = "^platform-core/identity/src/main/resources/db/migration/"
SHA40 = re.compile(r"^[0-9a-f]{40}$")

# The same jq filters the switch steps run (checked against the YAML text below).
RELEASE_FILTER = '.products.identity.caller_workflows.release | index($f) != null'
ROLLBACK_FILTER = '.products.identity.caller_workflows.rollback | index($f) != null'
# The same enabled rule the switch steps run.
ENABLED_RULE = '[[ "$switch_on" == "true" && "$shared_allowed" == "true" ]]'


def load(path):
    text = path.read_text(encoding="utf-8")
    data = yaml.safe_load(text)
    # PyYAML reads the bare key `on` as the boolean True.
    triggers = data.get("on", data.get(True))
    return text, data, triggers


def run_jq(filter_text, caller, doc):
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "products.json"
        path.write_text(doc, encoding="utf-8")
        result = subprocess.run(["jq", "-e", "--arg", "f", caller, filter_text, str(path)],
                                capture_output=True, text=True)
        return result.returncode


class IdentityReleaseContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rel_text, cls.rel, cls.rel_on = load(RELEASE)
        cls.rb_text, cls.rb, cls.rb_on = load(ROLLBACK)
        cls.doc_text = DOC_HUB_RELEASE.read_text(encoding="utf-8")
        cls.ecs_text = ECS_RELEASE.read_text(encoding="utf-8")

    def test_pin_is_a_full_sha_and_matches_the_document_hub_callers(self):
        self.assertRegex(PINNED, SHA40)
        for text in (self.rel_text, self.rb_text, self.doc_text):
            for ref in re.findall(re.escape(SHARED) + r"([^\s]+)", text):
                self.assertEqual(ref, PINNED)
        # The shared product list is read at the same pinned commit (checkout ref in both switch jobs).
        self.assertEqual(self.rel_text.count(f"ref: {PINNED}"), 1)
        self.assertEqual(self.rb_text.count(f"ref: {PINNED}"), 1)
        self.assertEqual(self.rel_text.count(f"repository: {CHECKOUT_SHARED_LIST}"), 1)
        self.assertEqual(self.rb_text.count(f"repository: {CHECKOUT_SHARED_LIST}"), 1)

    def test_no_secrets_are_passed(self):
        for data in (self.rel, self.rb):
            for name, job in data["jobs"].items():
                self.assertNotIn("secrets", job, name)

    def test_top_level_permissions_are_empty(self):
        self.assertEqual(self.rel.get("permissions"), {})
        self.assertEqual(self.rb.get("permissions"), {})

    def test_release_triggers_only_on_dev_push_for_platform_core(self):
        self.assertEqual(set(self.rel_on.keys()), {"push"})
        self.assertEqual(self.rel_on["push"]["branches"], ["dev"])
        # The identity zip is built from platform-core only (:app:lambdaZip). Docs-only pushes do not start the run.
        self.assertEqual(self.rel_on["push"]["paths"], ["platform-core/**"])

    def test_rollback_is_manual_only(self):
        self.assertEqual(set(self.rb_on.keys()), {"workflow_dispatch"})

    def test_release_call_is_identity_release_with_the_database_markers(self):
        release = self.rel["jobs"]["release"]
        self.assertEqual(release["uses"], SHARED + PINNED)
        w = release["with"]
        self.assertEqual(w["product"], "identity")
        self.assertEqual(w["mode"], "release")
        self.assertEqual(w["test_sha"], "${{ github.sha }}")
        self.assertEqual(w["artifact_name"], "dev-lambda-identity")
        self.assertEqual(w["migration_path_regex"], MIGRATION_REGEX)
        # Same regex as dev-ecs-release (identity Flyway migrations).
        self.assertIn(f"migration_path_regex: '{MIGRATION_REGEX}'", self.ecs_text)
        self.assertEqual(w["db_applied_sha"], "${{ vars.DB_APPLIED_SHA_CORE }}")
        self.assertEqual(w["db_applied_sha_ssm_parameter"], "")
        self.assertEqual(w["db_or_format_change"], "true")
        self.assertEqual(w["release_confirm_config_diff"], "false")
        self.assertNotIn("rollback_version", w)

    def test_rollback_call_is_identity_rollback_without_database_inputs(self):
        rollback = self.rb["jobs"]["rollback"]
        self.assertEqual(rollback["uses"], SHARED + PINNED)
        self.assertEqual(rollback["with"]["product"], "identity")
        self.assertEqual(rollback["with"]["mode"], "rollback")
        self.assertEqual(rollback["with"]["rollback_version"], "${{ needs.validate.outputs.rollback_version }}")
        self.assertEqual(rollback["with"]["rollback_confirm_config_diff"], "${{ inputs.confirm_config_diff }}")
        self.assertNotIn("migration_path_regex", rollback["with"])
        self.assertNotIn("db_or_format_change", rollback["with"])

    def test_rollback_and_release_use_separate_concurrency_groups(self):
        self.assertEqual(self.rel["concurrency"]["group"], "caller-dev-identity-release")
        self.assertEqual(self.rb["concurrency"]["group"], "caller-dev-identity-rollback")
        for data in (self.rel, self.rb):
            self.assertFalse(data["concurrency"]["cancel-in-progress"])
            self.assertNotIn("document-hub", data["concurrency"]["group"])
            self.assertFalse(data["concurrency"]["group"].startswith("dev-lambda-release-"))

    def test_test_job_runs_the_identity_tests_not_the_document_hub_ones(self):
        commands = " ".join(step.get("run", "") for step in self.rel["jobs"]["test"]["steps"])
        self.assertIn(":identity:test", commands)
        self.assertIn(":app:lambdaTestTask", commands)
        self.assertNotIn(":document-hub:test", commands)

    def test_only_the_shared_switch_is_read(self):
        # RPL-647: no new switch. The only repository variables read are the switch and the applied DB SHA.
        used = set(re.findall(r"vars\.([A-Z0-9_]+)", self.rel_text))
        self.assertEqual(used, {"DEV_LAMBDA_RELEASE_ENABLED", "DB_APPLIED_SHA_CORE"})
        used_rb = set(re.findall(r"vars\.([A-Z0-9_]+)", self.rb_text))
        self.assertEqual(used_rb, {"DEV_LAMBDA_RELEASE_ENABLED"})
        for name in ("test", "build", "release"):
            self.assertIn("needs.switch.outputs.enabled == 'true'", self.rel["jobs"][name]["if"])
        self.assertIn("needs.switch.outputs.enabled == 'true'", self.rb["jobs"]["rollback"]["if"])

    def test_switch_value_must_be_exactly_true(self):
        line = '[[ "$SHARED_SWITCH" == "true" ]]'
        self.assertIn(line, self.rel_text)
        self.assertIn(line, self.rb_text)
        script = f'SHARED_SWITCH="$1"; if {line}; then echo on; else echo off; fi'
        for value, want in (("true", "on"), ("", "off"), ("false", "off"), ("True", "off"),
                            (" true", "off"), ("truee", "off"), ("1", "off")):
            got = subprocess.run(["bash", "-c", script, "bash", value], capture_output=True, text=True,
                                 check=True).stdout.strip()
            self.assertEqual(got, want, repr(value))

    def test_allowlist_filters_decide_identity_per_file(self):
        self.assertIn(RELEASE_FILTER, self.rel_text)
        self.assertIn(ROLLBACK_FILTER, self.rb_text)
        self.assertIn("jq -e . \"$LIST\"", self.rel_text)
        allowed = ('{"products":{"identity":{"caller_workflows":{"release":["%s"],"rollback":["%s"]}}}}'
                   % (RELEASE_CALLER, ROLLBACK_CALLER))
        not_allowed = '{"products":{"identity":{"caller_workflows":{"release":[],"rollback":[]}}}}'
        other_file = ('{"products":{"identity":{"caller_workflows":{"release":["ranikun-labs/platform-services/'
                      '.github/workflows/other.yml"],"rollback":[]}}}}')
        no_identity = '{"products":{"document-hub":{}}}'
        self.assertEqual(run_jq(RELEASE_FILTER, RELEASE_CALLER, allowed), 0)
        self.assertNotEqual(run_jq(RELEASE_FILTER, RELEASE_CALLER, not_allowed), 0)
        self.assertNotEqual(run_jq(RELEASE_FILTER, RELEASE_CALLER, other_file), 0)
        self.assertNotEqual(run_jq(RELEASE_FILTER, RELEASE_CALLER, no_identity), 0)
        # A release-only entry does not allow the rollback file, and the other way round.
        release_only = ('{"products":{"identity":{"caller_workflows":{"release":["%s"],"rollback":[]}}}}' % RELEASE_CALLER)
        self.assertNotEqual(run_jq(ROLLBACK_FILTER, ROLLBACK_CALLER, release_only), 0)
        self.assertEqual(run_jq(RELEASE_FILTER, RELEASE_CALLER, release_only), 0)

    def test_enabled_needs_both_the_switch_and_the_shared_allowance(self):
        self.assertIn(ENABLED_RULE, self.rel_text)
        self.assertIn(ENABLED_RULE, self.rb_text)
        script = f'switch_on="$1"; shared_allowed="$2"; enabled=false; if {ENABLED_RULE}; then enabled=true; fi; echo "$enabled"'
        cases = (("true", "true", "true"), ("true", "false", "false"),
                 ("false", "true", "false"), ("false", "false", "false"))
        for on, allowed, want in cases:
            got = subprocess.run(["bash", "-c", script, "bash", on, allowed], capture_output=True, text=True,
                                 check=True).stdout.strip()
            self.assertEqual(got, want, (on, allowed))

    def test_release_skips_and_rollback_fails_when_not_allowed_or_off(self):
        # Release: off or not allowed is a skip (exit 0), never a failure of the shared deploy.
        self.assertIn("배포 안 함(공용 도구가 identity 호출 파일을 아직 허용하지 않음, 배포 성공 아님)", self.rel_text)
        self.assertIn("배포 안 함(스위치 꺼짐, 배포 성공 아님)", self.rel_text)
        # Rollback: never silent. Off or not allowed ends with exit 1.
        self.assertIn("되돌리지 않음(공용 도구가 identity 되돌리기 호출 파일을 아직 허용하지 않음, 실패로 표시)", self.rb_text)
        off_block = self.rb_text.split('if [[ "$ENABLED" != "true" ]]; then', 1)[1].split("label=", 1)[0]
        self.assertEqual(off_block.count("exit 1"), 1)

    def test_release_summary_has_the_switch_and_classifier_paths(self):
        self.assertIn("bash scripts/deploy/dev-document-hub-classify.sh", self.rel_text)
        self.assertIn("bash scripts/deploy/dev-document-hub-classify.sh", self.rb_text)
        self.assertTrue(CLASSIFY.exists())
        # Two spot checks of the shared classifier table (same script, same answers as the document hub callers).
        for result, state, want in (("success", "deployed", "SUCCESS"), ("failure", "blocked_db_migration", "BLOCKED"),
                                    ("success", "superseded", "SKIPPED"), ("success", "", "FAILED")):
            out = subprocess.run(["bash", str(CLASSIFY), result, state], capture_output=True, text=True, check=True)
            self.assertEqual(out.stdout.strip(), want)

    def test_rollback_version_input_is_checked_before_any_aws_step(self):
        self.assertIn("^[1-9][0-9]{0,8}$", self.rb_text)
        self.assertEqual(self.rb["jobs"]["rollback"]["needs"], ["validate", "switch"])

    def test_only_the_shared_release_and_rollback_calls_get_id_token_write(self):
        for name, job in self.rel["jobs"].items():
            perms = job.get("permissions") or {}
            if name == "release":
                self.assertEqual(perms.get("id-token"), "write")
            else:
                self.assertNotEqual(perms.get("id-token"), "write", name)
        self.assertEqual(self.rb["jobs"]["rollback"]["permissions"].get("id-token"), "write")
        for name, job in self.rb["jobs"].items():
            if name != "rollback":
                self.assertNotEqual((job.get("permissions") or {}).get("id-token"), "write", name)


if __name__ == "__main__":
    unittest.main()
