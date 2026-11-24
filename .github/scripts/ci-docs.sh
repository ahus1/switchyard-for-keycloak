#!/usr/bin/env bash
# Checks the Markdown files: style, relative links, and the IDs of the specs; the CI job docs and dev/ci.sh call it (R-DEV-15).
# Usage: ci-docs.sh
# Needs Node.js with npm, lychee and Java on the PATH.
set -euo pipefail
cd "$(dirname "$0")/../.."

npm ci
npx markdownlint-cli2
# the Compose job unpacks the ZIP under dev/.generated/ and checks it on its own
lychee --no-progress --exclude-path '^dev/\.generated/' '**/*.md'
java .github/scripts/CheckIds.java
