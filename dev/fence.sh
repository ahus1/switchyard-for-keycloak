#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Reports an externally fenced proxy to the controller; pass the JSON body described in the reference.
set -euo pipefail
if [ $# -ne 1 ]; then
  echo "Usage: $0 JSON_BODY" >&2
  exit 2
fi
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
status=0
request POST "$MANAGEMENT_URL/q/switchyard/proxies/fence" "$1" || status=$?
echo
exit "$status"
