#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Downloads the Trivy release that .github/tools.env pins, checks its checksum and puts it into <directory>.
# It is not installed through aquasecurity/trivy-action, whose actions were compromised in March 2026 (D-187).
# Usage: install-trivy.sh <directory>
set -euo pipefail
cd "$(dirname "$0")/../.."
# shellcheck source=/dev/null
. .github/tools.env

directory=$1
mkdir -p "$directory"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
curl -sSfL -o "$work/trivy.tar.gz" "https://github.com/aquasecurity/trivy/releases/download/v${TRIVY_VERSION}/trivy_${TRIVY_VERSION}_Linux-64bit.tar.gz"
echo "$TRIVY_SHA256  $work/trivy.tar.gz" | sha256sum -c -
tar xzf "$work/trivy.tar.gz" -C "$directory" trivy
