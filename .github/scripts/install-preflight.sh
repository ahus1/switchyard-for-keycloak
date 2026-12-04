#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Downloads the Red Hat Preflight release that .github/tools.env pins, checks its checksum and puts it into <directory>.
# Usage: install-preflight.sh <directory>
set -euo pipefail
cd "$(dirname "$0")/../.."
# shellcheck source=/dev/null
. .github/tools.env

directory=$1
mkdir -p "$directory"
curl -sSfL -o "$directory/preflight" "https://github.com/redhat-openshift-ecosystem/openshift-preflight/releases/download/${PREFLIGHT_VERSION}/preflight-linux-amd64"
echo "$PREFLIGHT_SHA256  $directory/preflight" | sha256sum -c -
chmod +x "$directory/preflight"
