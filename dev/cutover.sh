#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Requests a cutover mode from the proxy of the running sandbox (R-SBX-5), for example: dev/cutover.sh DRAINING_TO_GREEN
set -euo pipefail
if [ $# -ne 1 ]; then
  echo "Usage: $0 BLUE|DRAINING_TO_GREEN|GREEN|DRAINING_TO_BLUE" >&2
  exit 2
fi
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
status=0
request POST "$MANAGEMENT_URL/q/switchyard/cutover?mode=$1" || status=$?
echo
exit "$status"
