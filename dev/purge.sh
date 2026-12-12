#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Purges the queued batches for one cluster through the controller of the running sandbox (R-SBX-10), for example: dev/purge.sh GREEN
set -euo pipefail
if [ $# -ne 1 ] || { [ "$1" != BLUE ] && [ "$1" != GREEN ]; }; then
  echo "Usage: $0 BLUE|GREEN" >&2
  exit 2
fi
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
status=0
request POST "$MANAGEMENT_URL/q/switchyard/queue/purge" "{\"target\":\"$1\"}" || status=$?
echo
exit "$status"
