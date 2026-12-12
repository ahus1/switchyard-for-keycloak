#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Shows the controller status of the running sandbox (R-SBX-5).
set -euo pipefail
if [ $# -ne 0 ]; then
  echo "Usage: $0 (no arguments; to change the mode, use cutover.sh)" >&2
  exit 2
fi
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
status=0
if command -v jq >/dev/null; then
  # a failed request prints an error body that is not JSON, so show it as it comes
  body="$(request GET "$MANAGEMENT_URL/q/switchyard/status")" || status=$?
  printf '%s\n' "$body" | { jq . 2>/dev/null || printf '%s\n' "$body"; }
else
  request GET "$MANAGEMENT_URL/q/switchyard/status" || status=$?
  echo
fi
exit "$status"
