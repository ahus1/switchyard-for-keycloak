#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Reloads the rules file of the running sandbox's controller, dev/.generated/rules/switchyard-rules.yaml, after an edit (R-SBX-23);
# when the controller refuses the file, its answer names the rule and the error, and the rules in use stay.
set -euo pipefail
if [ $# -ne 0 ]; then
  echo "Usage: $0 (no arguments)" >&2
  exit 2
fi
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
status=0
request POST "$MANAGEMENT_URL/q/switchyard/rules/reload" || status=$?
echo
exit "$status"
