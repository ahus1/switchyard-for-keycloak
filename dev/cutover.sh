#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Requests a cutover mode from the proxy of the running sandbox (R-SBX-5), for example: dev/cutover.sh DRAINING_TO_NEW
set -euo pipefail
if [ $# -ne 1 ]; then
  echo "Usage: $0 OLD|DRAINING_TO_NEW|NEW|DRAINING_TO_OLD" >&2
  exit 2
fi
. "${SANDBOX_ENV_FILE:-$(dirname "$0")/.generated/sandbox.env}"
curl -sS --fail-with-body -X POST -H @<(printf 'Authorization: Bearer %s\n' "$SWITCHYARD_SECRET") "$MANAGEMENT_URL/q/switchyard/cutover?mode=$1"
echo
