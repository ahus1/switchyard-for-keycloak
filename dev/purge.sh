#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Purges the queued batches for one cluster through the proxy of the running sandbox (R-SBX-10), for example: dev/purge.sh GREEN
set -euo pipefail
if [ $# -ne 1 ] || { [ "$1" != BLUE ] && [ "$1" != GREEN ]; }; then
  echo "Usage: $0 BLUE|GREEN" >&2
  exit 2
fi
. "${SANDBOX_ENV_FILE:-$(dirname "$0")/.generated/sandbox.env}"
curl -sS --fail-with-body -X POST -H @<(printf 'Authorization: Bearer %s\n' "$SWITCHYARD_SECRET") -H 'Content-Type: application/json' \
  --data "{\"target\":\"$1\"}" "$MANAGEMENT_URL/q/switchyard/queue/purge" || status=$?
echo
exit "${status:-0}"
