#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Wakes Switchyard in the running sandbox: both clusters record changes (R-SBX-10).
# Then waits until the serving cluster's database is ready to clone, as a clone taken earlier never receives changes (R-CAP-27).
set -euo pipefail
if [ $# -ne 0 ]; then
  echo "Usage: $0 (no arguments; to put Switchyard to sleep, use dev/sleep.sh)" >&2
  exit 2
fi
"$(dirname "$0")/capture.sh" RECORDING
# shellcheck source=/dev/null # dev/lib.sh, which shellcheck does not follow without -x
. "$(dirname "$0")/lib.sh"
echo "Waiting until the status shows cloneReady true, before you clone." >&2
deadline=$((SECONDS + 300))
until request GET "$MANAGEMENT_URL/q/switchyard/status" 2>/dev/null | grep -Eq '"cloneReady": ?true'; do
  if [ "$SECONDS" -ge "$deadline" ]; then
    echo "The database is not ready to clone after 300 seconds; status.sh shows what cloneReadiness waits for." >&2
    exit 1
  fi
  sleep 2
done
echo "cloneReady is true: the database of the serving cluster may be cloned."
