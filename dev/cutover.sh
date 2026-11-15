#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Requests a cutover mode from the proxy of the running sandbox (R-SBX-5), for example: dev/cutover.sh DRAINING_TO_GREEN
set -euo pipefail
if [ $# -ne 1 ]; then
  echo "Usage: $0 BLUE|DRAINING_TO_GREEN|GREEN|DRAINING_TO_BLUE" >&2
  exit 2
fi
. "${SANDBOX_ENV_FILE:-$(dirname "$0")/.generated/sandbox.env}"
curl -sS --fail-with-body -X POST -H @<(printf 'Authorization: Bearer %s\n' "$SWITCHYARD_SECRET") "$MANAGEMENT_URL/q/switchyard/cutover?mode=$1" || status=$?
echo
exit "${status:-0}"
