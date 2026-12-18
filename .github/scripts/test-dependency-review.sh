#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Checks dependency-review gating and diagnostics without GitHub or a project build.
set -euo pipefail
cd "$(dirname "$0")/../.."

python3 - <<'PY'
import os
from pathlib import Path
import re
import subprocess
import textwrap
import unittest

workflow = Path(".github/workflows/ci.yml").read_text()
jobs_text = workflow.split("jobs:\n", 1)[1]
parts = re.split(r"^  ([a-z-]+):$", jobs_text, flags=re.M)
jobs = dict(zip(parts[1::2], parts[2::2]))
review_job = jobs["dependency-review"]
summary_job = jobs["summary"]
summary_script = textwrap.dedent(summary_job.split("        run: |\n", 1)[1])
diagnostic_script = textwrap.dedent(
    review_job.split("      - name: Explain dependency-review failures\n", 1)[1]
    .split("        run: |\n", 1)[1]
)


class DependencyReviewTest(unittest.TestCase):
    def run_summary(self, *, event, review, failed="false"):
        env = {
            **os.environ,
            "FAILED": failed,
            "EVENT": event,
            "DEPENDENCY_REVIEW": review,
            "NIGHTLY_REQUIRED": "false",
            "NIGHTLY": "success",
        }
        return subprocess.run(["bash", "-c", summary_script], env=env, text=True,
                              capture_output=True)

    def test_job_reviews_every_pull_request_independently_of_change_filter(self):
        self.assertIn("    if: github.event_name == 'pull_request'", review_job)
        self.assertNotRegex(review_job, r"(?m)^\s+needs:")
        self.assertIn("actions/dependency-review-action@bbc44d14a204704ccc493733616cd1e93a0321ec", review_job)
        self.assertIn("          fail-on-severity: low", review_job)
        self.assertIn("          fail-on-scopes: runtime,development,unknown", review_job)
        self.assertNotIn("pull-requests:", review_job)
        self.assertNotIn("secrets.", review_job)
        permissions = re.search(r"(?m)^    permissions:\n((?:      .+\n)+)", review_job)
        self.assertIsNotNone(permissions)
        self.assertEqual(permissions.group(1).strip(), "contents: read")

    def test_required_summary_includes_review_and_explicit_pr_result_gate(self):
        needs = re.search(r"(?m)^    needs: \[([^\]]+)\]", summary_job)
        self.assertIsNotNone(needs)
        self.assertIn("dependency-review", needs.group(1))
        self.assertIn("needs.dependency-review.result", summary_job)
        self.assertIn('"$EVENT" == "pull_request" && "$DEPENDENCY_REVIEW" != "success"', summary_script)
        self.assertNotIn("scorecard", needs.group(1))

    def test_successful_review_passes_the_summary_for_a_pull_request(self):
        result = self.run_summary(event="pull_request", review="success")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_skipped_or_missing_review_fails_the_summary_for_a_pull_request(self):
        for outcome in ("skipped", ""):
            with self.subTest(outcome=outcome):
                result = self.run_summary(event="pull_request", review=outcome)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("Dependency review is required", result.stdout)

    def test_failed_or_cancelled_job_fails_the_summary(self):
        for event, review in (("pull_request", "failure"), ("pull_request", "cancelled"),
                              ("push", "failure")):
            with self.subTest(event=event, review=review):
                result = self.run_summary(event=event, review=review, failed="true")
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("A job failed or was cancelled.", result.stdout)

    def test_intentional_non_pull_request_skip_is_allowed(self):
        result = self.run_summary(event="push", review="skipped")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_failure_diagnostic_names_dependency_graph_recovery(self):
        result = subprocess.run(["bash", "-c", diagnostic_script], text=True,
                                capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Dependency Review failed", result.stdout)
        self.assertIn("enable the GitHub dependency graph", result.stdout)
        self.assertIn("dependency submissions", result.stdout)


unittest.main(verbosity=2)
PY
