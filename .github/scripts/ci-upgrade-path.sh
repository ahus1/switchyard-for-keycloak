#!/usr/bin/env bash
# Runs the end-to-end tests with one upgrade path; the CI job upgrade-paths and dev/ci.sh call it (R-DEV-15).
# Usage: ci-upgrade-path.sh BLUE_VERSION GREEN_VERSION
set -euo pipefail
cd "$(dirname "$0")/../.."

if [ "$#" -ne 2 ]; then
  echo "Usage: $0 BLUE_VERSION GREEN_VERSION" >&2
  exit 2
fi

./mvnw -B verify -pl switchyard-e2e -am \
  -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false \
  -Dkeycloak.blue.version="$1" -Dkeycloak.green.version="$2"
