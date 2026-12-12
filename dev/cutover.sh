#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Requests a cutover mode from the controller of the running sandbox, with a JSON body (R-SBX-5, R-SBX-27), for example: dev/cutover.sh GREEN [DRAIN], where DRAIN is a drain time such as 0s or 5m
set -euo pipefail
if [ $# -lt 1 ] || [ $# -gt 2 ]; then
  echo "Usage: $0 BLUE|GREEN [DRAIN]" >&2
  exit 2
fi
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
status=0
body="{\"mode\":\"$1\""
[ $# -lt 2 ] || body+=",\"drain\":\"$2\""
request POST "$MANAGEMENT_URL/q/switchyard/cutover" "$body}" || status=$?
echo
exit "$status"
