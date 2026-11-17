#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Sets the capture state through the proxy of the running sandbox (R-SBX-10); dev/wake.sh and dev/sleep.sh call it.
set -euo pipefail
if [ $# -ne 1 ] || { [ "$1" != RECORDING ] && [ "$1" != SLEEPING ]; }; then
  echo "Usage: $0 RECORDING|SLEEPING" >&2
  exit 2
fi
. "${SANDBOX_ENV_FILE:-$(dirname "$0")/.generated/sandbox.env}"
curl -sS --fail-with-body -X POST -H @<(printf 'Authorization: Bearer %s\n' "$SWITCHYARD_SECRET") -H 'Content-Type: application/json' \
  --data "{\"state\":\"$1\"}" "$MANAGEMENT_URL/q/switchyard/capture" || status=$?
echo
exit "${status:-0}"
