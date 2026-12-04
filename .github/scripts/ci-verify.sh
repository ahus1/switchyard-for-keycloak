#!/usr/bin/env bash
# Builds all modules and runs every test, the end-to-end tests included; the CI job verify and dev/ci.sh call it (R-DEV-15).
# It ends with the check of the bundled dependencies against the CNCF licence allowlist (check-licenses.sh).
# Usage: ci-verify.sh [Maven arguments]
set -euo pipefail
cd "$(dirname "$0")/../.."

./mvnw -B verify "$@"
.github/scripts/check-licenses.sh
