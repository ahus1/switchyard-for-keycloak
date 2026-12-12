#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Builds the project and runs the developer sandbox in the foreground (R-SBX-2); see docs/sandbox.md.
# --debug opens a debug port in each Keycloak cluster and in the controller (R-SBX-13).
set -euo pipefail
cd "$(dirname "$0")/.."
options=()
for arg in "$@"; do
  case "$arg" in
    --debug) options+=(-Dswitchyard.debug=true) ;;
    *) echo "Unknown option $arg; the only option is --debug" >&2; exit 2 ;;
  esac
done
echo "Building Switchyard and starting the sandbox …"
exec ./mvnw -q -B -DskipTests -pl switchyard-e2e -am package exec:java ${options[@]+"${options[@]}"}
