#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Wakes Switchyard in the running sandbox: both clusters record changes (R-SBX-10).
set -euo pipefail
if [ $# -ne 0 ]; then
  echo "Usage: $0 (no arguments; to put Switchyard to sleep, use dev/sleep.sh)" >&2
  exit 2
fi
exec "$(dirname "$0")/capture.sh" RECORDING
