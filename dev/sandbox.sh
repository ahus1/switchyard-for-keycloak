#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Builds the project and runs the developer sandbox in the foreground (R-SBX-2); see docs/sandbox.md.
set -euo pipefail
cd "$(dirname "$0")/.."
echo "Building switchyard and starting the sandbox …"
exec ./mvnw -q -B -DskipTests -pl switchyard-e2e -am package exec:java
