#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Shows the proxy status of the running sandbox (R-SBX-5).
set -euo pipefail
if [ $# -ne 0 ]; then
  echo "Usage: $0 (no arguments; to change the mode, use dev/cutover.sh)" >&2
  exit 2
fi
. "${SANDBOX_ENV_FILE:-$(dirname "$0")/.generated/sandbox.env}"
curl -sS --fail-with-body -H @<(printf 'Authorization: Bearer %s\n' "$SWITCHYARD_SECRET") "$MANAGEMENT_URL/q/switchyard/status" || status=$?
echo
exit "${status:-0}"
