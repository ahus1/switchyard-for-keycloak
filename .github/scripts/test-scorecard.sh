#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Checks the Scorecard workflow's trust boundary and executes its outcome reporting with local fixtures.
# Needs bash and python3, not GitHub or a scan.
set -euo pipefail
cd "$(dirname "$0")/../.."
mkdir -p dev/.generated

python3 - <<'PY'
import os
from pathlib import Path
import re
import subprocess
import tempfile
import textwrap
import unittest

workflow = Path(".github/workflows/scorecard.yml").read_text()
analysis, reporting = workflow.split("  analysis:\n", 1)[1].split("  report:\n", 1)
script_lines = reporting.split("        run: |\n", 1)[1].splitlines()
script = textwrap.dedent("\n".join(script_lines))


class ScorecardTest(unittest.TestCase):
    def run_report(self, *, step="success", job="success", produced="true",
                   published="true", status="200"):
        with tempfile.TemporaryDirectory(prefix="scorecard-", dir="dev/.generated") as directory:
            summary = Path(directory) / "summary"
            env = {
                **os.environ,
                "ANALYSIS_RESULT": job,
                "SCAN_OUTCOME": step,
                "REPORT_PRODUCED": produced,
                "RESULTS_PUBLISHED": published,
                "PUBLICATION_STATUS": status,
                "GITHUB_SERVER_URL": "https://github.com",
                "GITHUB_REPOSITORY": "ahus1/switchyard-for-keycloak",
                "GITHUB_RUN_ID": "123",
                "GITHUB_STEP_SUMMARY": str(summary),
            }
            result = subprocess.run(["bash", "-c", script], env=env, text=True,
                                    capture_output=True)
            self.assertTrue(summary.is_file(), result.stderr)
            return result.returncode, result.stdout, summary.read_text()

    def test_published_findings_are_informational(self):
        code, output, summary = self.run_report()
        self.assertEqual(code, 0)
        self.assertIn("Scan: completed.", summary)
        self.assertIn("Publication: published (HTTP 200).", summary)
        self.assertIn("findings are informational", summary)
        self.assertIn("/actions/runs/123", summary)
        self.assertIn(summary, output)

    def test_rejection_is_not_a_failed_scan(self):
        code, output, summary = self.run_report(step="failure", job="failure",
                                               published="false", status="403")
        self.assertNotEqual(code, 0)
        self.assertIn("Scan: completed.", summary)
        self.assertIn("Publication: rejected (HTTP 403)", summary)
        self.assertIn("Report: produced", summary)
        self.assertIn("::error::", output)

    def test_transient_publication_failure_does_not_refresh_the_badge(self):
        for status in ["error", "408", "429", "503"]:
            with self.subTest(status=status):
                code, output, summary = self.run_report(published="false", status=status)
                self.assertEqual(code, 0)
                self.assertIn("Scan: completed.", summary)
                self.assertIn("temporarily unavailable", summary)
                self.assertIn("badge was not refreshed", summary)
                self.assertIn("::warning::", output)

    def test_failed_scan_has_no_published_assessment(self):
        code, _, summary = self.run_report(step="failure", job="failure",
                                          produced="false", published="", status="")
        self.assertNotEqual(code, 0)
        self.assertIn("Scan: failed.", summary)
        self.assertIn("Publication: unconfirmed", summary)
        self.assertIn("Report: not confirmed", summary)

    def test_partial_report_does_not_prove_scan_completion(self):
        code, _, summary = self.run_report(step="failure", job="failure",
                                          published="", status="")
        self.assertNotEqual(code, 0)
        self.assertIn("completion unconfirmed", summary)

    def test_skipped_publication_is_not_success(self):
        code, _, summary = self.run_report(published="false", status="skipped")
        self.assertNotEqual(code, 0)
        self.assertIn("Scan: completed.", summary)
        self.assertIn("Publication: not attempted", summary)

    def test_cancelled_analysis_is_reported(self):
        code, _, summary = self.run_report(step="", job="cancelled",
                                          produced="false", published="", status="")
        self.assertNotEqual(code, 0)
        self.assertIn("Scan: cancelled.", summary)

    def test_upload_failure_does_not_hide_successful_publication(self):
        code, _, summary = self.run_report(job="failure")
        self.assertNotEqual(code, 0)
        self.assertIn("Publication: published", summary)
        self.assertIn("Analysis job: failure", summary)

    def test_unrecognized_publication_status_does_not_claim_success(self):
        code, _, summary = self.run_report(status="unexpected")
        self.assertNotEqual(code, 0)
        self.assertIn("Publication: unconfirmed", summary)
        self.assertNotIn("unexpected", summary)

    def test_workflow_preserves_trust_and_publication_boundaries(self):
        guard = ("github.repository == 'ahus1/switchyard-for-keycloak' && "
                 "github.ref == format('refs/heads/{0}', github.event.repository.default_branch)")
        self.assertEqual(re.search(r"(?m)^    if: (.+)$", analysis).group(1), guard)
        self.assertEqual(re.search(r"(?m)^    if: (.+)$", reporting).group(1),
                         "always() && " + guard)
        self.assertRegex(workflow, r"(?m)^  workflow_dispatch:$")
        self.assertNotRegex(workflow, r"(?m)^  (pull_request|pull_request_target):")
        self.assertIn("permissions: {}", workflow.split("jobs:", 1)[0])
        self.assertIn("    permissions: {}", reporting)
        permissions = re.search(r"(?m)^    permissions:\n((?:      .+\n)+)", analysis)
        self.assertIsNotNone(permissions)
        self.assertEqual(dict(line.strip().split(": ", 1)
                              for line in permissions.group(1).splitlines()),
                         {"contents": "read", "security-events": "write", "id-token": "write"})
        self.assertNotRegex(analysis, r"(?m)^\s+(run|env|defaults|services|container):")
        self.assertIn("          persist-credentials: false", analysis)
        self.assertNotIn("secrets.", workflow)
        allowed = {"actions/checkout", "ossf/scorecard-action",
                   "actions/upload-artifact", "github/codeql-action/upload-sarif"}
        for action, pin in re.findall(r"(?m)^\s+uses: (\S+)@(\S+)", analysis):
            self.assertIn(action, allowed)
            self.assertRegex(pin, r"^[0-9a-f]{40}$")
        for upload in analysis.split("      - name: ")[2:]:
            self.assertIn("if: always() && hashFiles('results.sarif') != ''", upload)
        self.assertIn("          publish_results: true", analysis)
        self.assertIn("          fail_on_publish_error: true", analysis)
        self.assertIn("          retention-days: 7", analysis)
        self.assertIn("          category: scorecard", analysis)
        self.assertIn("steps.evidence.outcome == 'success'", analysis)
        ci = Path(".github/workflows/ci.yml").read_text()
        self.assertNotRegex(ci, r"(?m)^\s+needs:.*scorecard")

    def test_manual_guard_for_repositories_and_refs(self):
        guard = re.search(r"(?m)^    if: (.+)$", analysis).group(1)
        match = re.fullmatch(
            r"github\.repository == '([^']+)' && github\.ref == "
            r"format\('([^']+)', github\.event\.repository\.default_branch\)", guard)
        self.assertIsNotNone(match)
        repository, branch_format = match.groups()
        for actual_repository, ref, allowed in [
            ("ahus1/switchyard-for-keycloak", "refs/heads/main", True),
            ("ahus1/switchyard-for-keycloak", "refs/heads/MAIN", True),
            ("ahus1/switchyard-for-keycloak", "refs/heads/feature", False),
            ("ahus1/switchyard-for-keycloak", "refs/tags/main", False),
            ("other/switchyard-for-keycloak", "refs/heads/main", False),
        ]:
            with self.subTest(repository=actual_repository, ref=ref):
                matches = (actual_repository.lower() == repository.lower()
                           and ref.lower() == branch_format.format("main").lower())
                self.assertEqual(matches, allowed)


unittest.main(verbosity=2)
PY
