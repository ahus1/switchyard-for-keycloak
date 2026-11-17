#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Puts Switchyard to sleep in the running sandbox: no cluster records changes (R-SBX-10).
set -euo pipefail
if [ $# -ne 0 ]; then
  echo "Usage: $0 (no arguments; to wake Switchyard, use dev/wake.sh)" >&2
  exit 2
fi
exec "$(dirname "$0")/capture.sh" SLEEPING
