#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Sets the capture state through the controller of the running sandbox (R-SBX-10), printing the request it sends; dev/wake.sh and dev/sleep.sh call it.
set -euo pipefail
if [ $# -ne 1 ] || { [ "$1" != RECORDING ] && [ "$1" != SLEEPING ]; }; then
  echo "Usage: $0 RECORDING|SLEEPING" >&2
  exit 2
fi
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
status=0
request POST "$MANAGEMENT_URL/q/switchyard/capture" "{\"state\":\"$1\"}" || status=$?
echo
exit "$status"
