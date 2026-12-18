#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Focused checks of the npm, GitHub Actions and Maven update policies in dependabot.yml (R-CI-50, D-350).
set -euo pipefail
cd "$(dirname "$0")/../.."

python3 - <<'PY'
import re
from pathlib import Path

text = Path(".github/dependabot.yml").read_text()
matches = list(re.finditer(r"(?m)^  - package-ecosystem: ([^\n]+)$", text))
entries = {}
for index, match in enumerate(matches):
    end = matches[index + 1].start() if index + 1 < len(matches) else len(text)
    block = text[match.end():end]
    directory = re.search(r"(?m)^    directory: ([^\n]+)$", block)
    assert directory, f"{match.group(1)} has no directory"
    entries[(match.group(1), directory.group(1))] = block

expected = [
    ("github-actions", "/"),
    ("npm", "/"),
    ("npm", "/docs/slides"),
    ("maven", "/"),
]
assert list(entries) == expected, f"unexpected ecosystem directories: {list(entries)}"

for key in expected:
    block = entries[key]
    expected_interval = "daily" if key[0] == "maven" else "weekly"
    assert re.search(rf"(?m)^      interval: {expected_interval}$", block), f"{key} schedule differs"
    assert re.search(r"(?m)^      default-days: 7$", block), f"{key} cooldown differs"

maven = entries[("maven", "/")]
assert 'exclude: ["io.quarkus.platform:*"]' in maven
assert 'dependency-name: "io.quarkus.platform:*"\n        update-types: ["version-update:semver-major", "version-update:semver-minor"]' in maven
for dependency in (
    "org.keycloak:*",
    "org.keycloak.testframework:*",
    "com.fasterxml.jackson.core:*",
    "io.micrometer:*",
    "org.infinispan:*",
):
    assert f'dependency-name: "{dependency}"' in maven, f"existing ignore rule missing: {dependency}"
PY
